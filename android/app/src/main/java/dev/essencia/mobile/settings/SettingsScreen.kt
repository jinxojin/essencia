package dev.essencia.mobile.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.BuildConfig
import dev.essencia.mobile.components.AdwHeaderBar
import dev.essencia.mobile.components.AdwNavigationRow
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.capture.CaptureNotification
import dev.essencia.mobile.capture.EngineAlwaysOn
import dev.essencia.mobile.capture.GesturePrewarm
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.NativeCpuGate
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.PairedDeviceFfi
import uniffi.essencia_mobile.TransportHandle

/**
 * Settings tab, desktop settings anatomy: the root is two grouped menu
 * panels (PREFERENCES / DEVICE & DATA) of tall tappable rows (icon tile +
 * title + subtitle + live current value + chevron, hairlines inset to the
 * text); selecting a row drills into a "Settings" back header plus that
 * group's own cards, one card per section with airy spacing (ADR-0028).
 * All prefs/live state is hoisted above the rendering, so drilling in or
 * back out loses nothing. Every row shows real state read from the
 * core/registry/filesystem — no decorative placeholders.
 */
@Composable
fun SettingsScreen(
    core: CoreHandle?,
    deviceId: String?,
    transport: TransportHandle?,
    // Scaffold-hoisted Local Models controller (ADR-0108 phase 2):
    // in-flight downloads survive page/tab swaps; the page renders it.
    modelsController: ModelsController,
    trashCount: Int,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenTrash: () -> Unit,
    // Scaffold refresh after a workspace-mutating Settings action
    // (backup import, ADR-0075): reloads notes/tasks/trash count.
    onDataChanged: () -> Unit = {},
    // Vault-key recovery/rotation (ADR-0110 §6.3): scaffold-owned
    // operations for the Settings > Sync "Vault key" group.
    vaultActions: VaultKeyActions? = null,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    extraDark: Boolean,
    onExtraDarkChange: (Boolean) -> Unit,
    iconPack: EssenciaIconPack,
    onIconPackChange: (EssenciaIconPack) -> Unit,
    // Launcher icon picker (2026-12-24 handout): scaffold-owned state,
    // applied through AppIconManager's activity-alias toggles.
    appIcon: AppIcon,
    onAppIconChange: (AppIcon) -> Unit,
    // Drill-down page hoisted to the scaffold (ADR-0035) so returning
    // from the full-screen Trash/Pairing swaps (and tab switches)
    // lands back on the detail page the user came from.
    pageName: String?,
    onPageChange: (String?) -> Unit,
    // Clipboard suggestion toggle changes (ADR-0089): the scaffold
    // owns probe/clear since the processor hosts intake there.
    onClipboardSuggestChange: (Boolean) -> Unit = {},
    // Experimental engine (2026-12-19): scaffold-owned LiteRT-LM
    // probe + one-tap switch back to Stable, threaded to the Local
    // Models page's Standard tier (Engine check & Diagnostics
    // probe). The fallback notice renders scaffold-wide.
    onProbeLiteRtEngine: ((LiteRtProbeResult) -> Unit) -> Unit = {},
    onProbeCustomEndpoint: ((LiteRtProbeResult) -> Unit) -> Unit = {},
    onLiteRtFallbackToStable: () -> Unit = {},
    onReleaseLiteRtDriver: () -> Unit = {},
    // Setup guide (ADR-0108 phase 4): Settings > About reopens the
    // first-install tour in revisit mode (scaffold-owned).
    onOpenSetupGuide: () -> Unit,
    inboundSyncTick: Int = 0,
) {
    val context = LocalContext.current
    var peers by remember { mutableStateOf<List<PairedDeviceFfi>>(emptyList()) }
    var storage by remember { mutableStateOf<DeviceStorageSizes?>(null) }
    // Storage re-measure trigger (2026-12-23 handout): bump from the
    // Storage page's data-changed hook so imports/deletes refresh the
    // numbers immediately, without leaving the page.
    var storageRefreshTick by remember { mutableStateOf(0) }
    // Live local API server state (ADR-0105): the root row's trailing
    // value reads the service-pushed holder, never a poll.
    val localApiStatus by LocalApiStateHolder.status.collectAsState()

    // Hoisted root-visible preferences only; subpage-only prefs and
    // Binder IPC live inside the LocalModels / Capture branch hosts so
    // the Settings root pays zero unused reads on first composition.
    var autoProcess by remember {
        mutableStateOf(AutoProcessQueue.isEnabled(context))
    }
    var tapeKindDefault by remember {
        mutableStateOf(EngineConfigStore.loadTapeKindDefault(context))
    }
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Resolved off the main thread after first composition so the root
    // Capture row reflects live service status without Binder IPC on
    // frame 1.
    var accessibilityOn by remember { mutableStateOf(false) }
    LaunchedEffect(resumeTick) {
        accessibilityOn = withContext(Dispatchers.IO) {
            isEssentialKeyServiceEnabled(context)
        }
    }

    LaunchedEffect(core) {
        if (core != null) {
            peers = withContext(Dispatchers.IO) {
                runCatching { core.pairedDevices() }.getOrDefault(emptyList())
            }
        }
    }

    val page = pageName?.let { name ->
        SettingsPage.entries.firstOrNull { it.name == name }
    }
    BackHandler(enabled = page != null) { onPageChange(null) }

    // Re-measure when the Storage page opens or its data changes
    // (2026-12-23 handout): backup imports and model deletes shift
    // bytes while the page is showing.
    LaunchedEffect(page, storageRefreshTick) {
        // Null page = Settings root (2026-12-23 sweep): returning
        // there after a model delete refreshes the Storage row too.
        if (page == SettingsPage.Storage || page == null) {
            storage = measureDeviceStorage(context)
        }
    }

    // Desktop settings anatomy: root = grouped menu rows in one panel;
    // detail = back header + the selected group's card. key(page) resets
    // the scroll position per page.
    key(page) {
        if (page == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                val currentValues = remember(
                    themeMode,
                    autoProcess,
                    accessibilityOn,
                    tapeKindDefault,
                    storage,
                    peers.size,
                    localApiStatus.running,
                ) {
                    mapOf(
                        SettingsPage.Appearance to themeMode.label,
                        SettingsPage.LocalModels to if (autoProcess) "Auto" else "Manual",
                        SettingsPage.Capture to if (accessibilityOn) "On" else "Off",
                        // Single clean value (2026-12-31 settings cleanup):
                        // the tape kind alone — the speakers toggle lives in
                        // the Tape page, never compounded into the hub row.
                        SettingsPage.Tape to tapeKindDefault.label,
                        SettingsPage.Storage to (storage?.let {
                            formatBytes(it.totalBytes)
                        } ?: "Measuring"),
                        SettingsPage.Sync to when (peers.size) {
                            0 -> "Not paired"
                            1 -> "1 paired"
                            else -> "${peers.size} paired"
                        },
                        SettingsPage.LocalApi to if (localApiStatus.running) "On" else "Off",
                        SettingsPage.About to BuildConfig.VERSION_NAME,
                    )
                }
                val groups = SETTINGS_GROUPS
                groups.forEachIndexed { groupIndex, (groupLabel, entries) ->
                    if (groupIndex > 0) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
                    }
                    AdwPreferencesGroup(title = groupLabel) {
                        entries.forEachIndexed { index, entry ->
                            if (index > 0) {
                                EssenciaDivider()
                            }
                            AdwNavigationRow(
                                title = entry.label,
                                subtitle = entry.subtitle,
                                icon = entry.icon,
                                value = currentValues.getValue(entry),
                                onClick = { onPageChange(entry.name) },
                            )
                        }
                    }
                }
                Spacer(
                    modifier = Modifier.height(
                        EssenciaSpacing.xxxl + EssenciaSpacing.xl,
                    ),
                )
            }
        } else {
            val current = checkNotNull(page) { "detail page requires a page" }
            Column(modifier = Modifier.fillMaxSize()) {
                AdwHeaderBar(
                    title = current.label,
                    onBack = { onPageChange(null) },
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    when (current) {
                        SettingsPage.Appearance -> SettingsAppearancePage(
                            themeMode = themeMode,
                            onThemeModeChange = onThemeModeChange,
                            extraDark = extraDark,
                            onExtraDarkChange = onExtraDarkChange,
                            iconPack = iconPack,
                            onIconPackChange = onIconPackChange,
                            appIcon = appIcon,
                            onAppIconChange = onAppIconChange,
                        )
                        SettingsPage.LocalModels -> SettingsLocalModelsPageHost(
                            controller = modelsController,
                            autoProcess = autoProcess,
                            onAutoProcessChange = { autoProcess = it },
                            transport = transport,
                            onProbeLiteRtEngine = onProbeLiteRtEngine,
                            onProbeCustomEndpoint = onProbeCustomEndpoint,
                            onLiteRtFallbackToStable = onLiteRtFallbackToStable,
                            onReleaseLiteRtDriver = onReleaseLiteRtDriver,
                        )
                        SettingsPage.Capture -> SettingsCapturePageHost(
                            accessibilityOn = accessibilityOn,
                            resumeTick = resumeTick,
                            onClipboardSuggestChange = onClipboardSuggestChange,
                        )
                        SettingsPage.Tape -> SettingsTapePage(
                            core = core,
                            modelsController = modelsController,
                            tapeKindDefault = tapeKindDefault,
                            onTapeKindDefaultChange = { preference ->
                                tapeKindDefault = preference
                                EngineConfigStore.saveTapeKindDefault(context, preference)
                            },
                            onOpenLocalModels = {
                                onPageChange(SettingsPage.LocalModels.name)
                            },
                            inboundSyncTick = inboundSyncTick,
                        )
                        SettingsPage.Storage -> SettingsStoragePage(
                            storage = storage,
                            core = core,
                            trashCount = trashCount,
                            onOpenTrash = onOpenTrash,
                            onDataChanged = {
                                onDataChanged()
                                storageRefreshTick++
                            },
                        )
                        SettingsPage.Sync -> SettingsSyncPage(
                            core = core,
                            deviceId = deviceId,
                            transport = transport,
                            peers = peers,
                            onSyncNow = onSyncNow,
                            onOpenPairing = onOpenPairing,
                            onDataChanged = onDataChanged,
                            vaultActions = vaultActions,
                        )
                        SettingsPage.LocalApi -> SettingsLocalApiPage()
                        SettingsPage.About -> SettingsAboutPage(
                            onOpenSetupGuide = onOpenSetupGuide,
                        )
                    }
                    // Bottom clearance so the last card scrolls clear above the
                    // floating dock overlay (ADR-0015).
                    Spacer(
                        modifier = Modifier.height(
                            EssenciaSpacing.xxxl + EssenciaSpacing.xl,
                        ),
                    )
                }
            }
        }
    }
}

private val SETTINGS_GROUPS = listOf(
    "Preferences" to listOf(
        SettingsPage.Appearance,
        SettingsPage.LocalModels,
        SettingsPage.Capture,
        SettingsPage.Tape,
    ),
    "Device & data" to listOf(
        SettingsPage.Storage,
        SettingsPage.Sync,
        SettingsPage.LocalApi,
        SettingsPage.About,
    ),
)

@Composable
private fun SettingsLocalModelsPageHost(
    controller: ModelsController,
    autoProcess: Boolean,
    onAutoProcessChange: (Boolean) -> Unit,
    transport: TransportHandle?,
    onProbeLiteRtEngine: ((LiteRtProbeResult) -> Unit) -> Unit,
    onProbeCustomEndpoint: ((LiteRtProbeResult) -> Unit) -> Unit,
    onLiteRtFallbackToStable: () -> Unit,
    onReleaseLiteRtDriver: () -> Unit,
) {
    val context = LocalContext.current
    var gesturePrewarm by remember {
        mutableStateOf(GesturePrewarm.isEnabled(context))
    }
    var engineAlwaysOn by remember {
        mutableStateOf(EngineAlwaysOn.isEnabled(context))
    }
    val settingsScope = rememberCoroutineScope()

    // Turning "always on" on warms right now (same selection + gate
    // the processor uses), so the user feels it immediately instead
    // of at the next app launch. Best-effort, off the main thread.
    fun warmEngineNow() {
        val currentTransport = transport ?: return
        settingsScope.launch {
            val registry = ModelRegistry(context)
            if (!NativeCpuGate.deviceSupported()) return@launch
            val textPath = registry.resolvedModelPath(ModelTask.TEXT) ?: ""
            val speechPath = registry.resolvedModelPath(ModelTask.SPEECH) ?: ""
            if (textPath.isEmpty() && speechPath.isEmpty()) return@launch
            withContext(Dispatchers.IO) {
                try {
                    currentTransport.warmProcessingEngine(
                        textPath,
                        speechPath,
                    )
                } catch (_: Throwable) {
                    // Best-effort prewarm; failures surface when processing runs.
                }
            }
        }
    }

    SettingsLocalModelsPage(
        controller = controller,
        autoProcess = autoProcess,
        onAutoProcessChange = onAutoProcessChange,
        gesturePrewarm = gesturePrewarm,
        onGesturePrewarmChange = { gesturePrewarm = it },
        engineAlwaysOn = engineAlwaysOn,
        onEngineAlwaysOnChange = { engineAlwaysOn = it },
        onWarmEngine = { warmEngineNow() },
        transport = transport,
        onProbeLiteRtEngine = onProbeLiteRtEngine,
        onProbeCustomEndpoint = onProbeCustomEndpoint,
        onLiteRtFallbackToStable = onLiteRtFallbackToStable,
        onReleaseLiteRtDriver = onReleaseLiteRtDriver,
    )
}

@Composable
private fun SettingsCapturePageHost(
    accessibilityOn: Boolean,
    resumeTick: Int,
    onClipboardSuggestChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var volumeShortcut by remember {
        mutableStateOf(CaptureAccessibles.volumeShortcut(context))
    }
    var assistAction by remember {
        mutableStateOf(CaptureAccessibles.assistAction(context))
    }
    // Configurable Essential Key gestures (ADR-0037): stored action
    // per press pattern, edited via the picker sheet below.
    var essentialActions by remember {
        mutableStateOf(
            listOf(
                CaptureAccessibles.GESTURE_SINGLE,
                CaptureAccessibles.GESTURE_HOLD,
                CaptureAccessibles.GESTURE_DOUBLE,
                CaptureAccessibles.GESTURE_TRIPLE,
            ).associateWith { gesture ->
                CaptureAccessibles.essentialGestureAction(context, gesture)
            },
        )
    }
    var captureNotif by remember {
        mutableStateOf(CaptureAccessibles.notificationEnabled(context))
    }
    var holdToTalk by remember {
        mutableStateOf(CaptureAccessibles.holdToTalk(context))
    }
    var clipboardSuggest by remember {
        mutableStateOf(CaptureAccessibles.clipboardSuggestEnabled(context))
    }
    val nothingPackages = remember(resumeTick) { nothingPackageStates(context) }
    val singlePressFreed = nothingPackages.isNotEmpty() &&
        nothingPackages.all { !it.enabled }

    fun setCaptureNotif(enabled: Boolean) {
        captureNotif = enabled
        CaptureAccessibles.setNotificationEnabled(context, enabled)
        if (enabled) {
            CaptureNotification.show(context)
        } else {
            CaptureNotification.cancel(context)
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            setCaptureNotif(true)
        }
    }
    val notifPermissionNeeded = remember(resumeTick) {
        Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
    }

    SettingsCapturePage(
        accessibilityOn = accessibilityOn,
        singlePressFreed = singlePressFreed,
        nothingPackages = nothingPackages,
        volumeShortcut = volumeShortcut,
        onVolumeShortcutChange = { volumeShortcut = it },
        holdToTalk = holdToTalk,
        onHoldToTalkChange = { holdToTalk = it },
        clipboardSuggest = clipboardSuggest,
        onClipboardSuggestChange = { enabled ->
            clipboardSuggest = enabled
            onClipboardSuggestChange(enabled)
        },
        captureNotif = captureNotif,
        notifPermissionNeeded = notifPermissionNeeded,
        onCaptureNotifChange = { setCaptureNotif(it) },
        onRequestCaptureNotifPermission = {
            notifPermissionLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS,
            )
        },
        essentialActions = essentialActions,
        onEssentialActionChange = { gesture, action ->
            essentialActions = essentialActions + (gesture to action)
        },
        assistAction = assistAction,
        onAssistActionChange = { assistAction = it },
    )
}
