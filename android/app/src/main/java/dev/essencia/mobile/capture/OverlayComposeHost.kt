package dev.essencia.mobile.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaTheme

/** Screen edge hosting the trigger for the pre-start outline wrap:
 *  RIGHT for the power button / Essential Key, LEFT for volume-down,
 *  TOP for shade triggers (notification actions, QS tile) that enter
 *  from the top of the screen. */
internal enum class OutlineOriginEdge {
    RIGHT,
    LEFT,
    TOP,
}

/**
 * Dynamic anchor point where the pre-start yellow outline wraps from before
 * shrinking together with the screenshot. [yFraction] is the anchor
 * fraction along the trigger edge: vertical for RIGHT/LEFT, horizontal
 * for TOP.
 */
internal data class OutlineOrigin(
    val edge: OutlineOriginEdge,
    val yFraction: Float,
) {
    companion object {
        val DEFAULT = OutlineOrigin(OutlineOriginEdge.RIGHT, 0.58f)

        /** Shade triggers (notification / QS tile) wrap from top-center. */
        val TOP_CENTER = OutlineOrigin(OutlineOriginEdge.TOP, 0.5f)
    }
}

private data class DeviceButtonLayout(
    val powerY: Float,
    val volumeDownY: Float,
    val essentialKeyY: Float,
    val essentialKeyEdge: OutlineOriginEdge = OutlineOriginEdge.RIGHT,
)

private val DEFAULT_BUTTON_LAYOUT = DeviceButtonLayout(
    powerY = 0.42f,
    volumeDownY = 0.36f,
    essentialKeyY = 0.58f,
)

/**
 * Resolves the hardware button origin along the screen edge from the trigger
 * source and Nothing device model/codename so the yellow outline always wraps
 * out from the button that was actually pressed.
 */
internal fun resolveOutlineOrigin(
    source: PushToTalkSource,
    model: String = Build.MODEL.orEmpty(),
    device: String = Build.DEVICE.orEmpty(),
): OutlineOrigin {
    val key = "${model.trim().uppercase()}|${device.trim().uppercase()}"
    val layout = when {
        // Nothing Phone (3a) / (3a) Pro
        key.contains("A059P") || key.contains("A059") || key.contains("ASTEROIDS") ->
            DeviceButtonLayout(powerY = 0.42f, volumeDownY = 0.36f, essentialKeyY = 0.58f)
        // Nothing Phone (3)
        key.contains("A024") || key.contains("METROID") ->
            DeviceButtonLayout(powerY = 0.40f, volumeDownY = 0.35f, essentialKeyY = 0.56f)
        // CMF Phone 2 Pro
        key.contains("A001") ->
            DeviceButtonLayout(powerY = 0.42f, volumeDownY = 0.36f, essentialKeyY = 0.58f)
        // Nothing Phone (1) / (2) / (2a) / (2a) Plus (no physical Essential Key)
        key.contains("A063") || key.contains("A065") || key.contains("A142") ->
            DeviceButtonLayout(powerY = 0.40f, volumeDownY = 0.35f, essentialKeyY = 0.58f)
        else -> DEFAULT_BUTTON_LAYOUT
    }
    return when (source) {
        PushToTalkSource.ESSENTIAL_KEY ->
            OutlineOrigin(layout.essentialKeyEdge, layout.essentialKeyY)
        PushToTalkSource.POWER_BUTTON ->
            OutlineOrigin(OutlineOriginEdge.RIGHT, layout.powerY)
        PushToTalkSource.VOLUME_DOWN ->
            OutlineOrigin(OutlineOriginEdge.LEFT, layout.volumeDownY)
    }
}

/**
 * Shared palette resolution for every composer host ([CaptureComposerActivity],
 * [OverlayComposeHost], and [dev.essencia.mobile.assistant.EssenciaAssistSession]).
 */
internal fun resolveComposerPalette(context: Context): EssenciaPalette {
    val themePrefs = context.getSharedPreferences("essencia_theme", Context.MODE_PRIVATE)
    val themeMode = themePrefs.getString("theme_mode", "system") ?: "system"
    val extraDark = themePrefs.getBoolean("extra_dark", false)
    val systemDark = (context.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    return when (themeMode) {
        "light" -> EssenciaPalette.Light
        "dark" -> if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
        else -> if (systemDark) {
            if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
        } else {
            EssenciaPalette.Light
        }
    }
}

/**
 * Converts a hardware-backed [Bitmap] into a software `ARGB_8888` copy so
 * cropping, JPEG compression, and Compose rendering can safely read pixels
 * after the source `HardwareBuffer` is closed.
 */
internal fun copyToSoftwareBitmap(source: Bitmap): Bitmap? = try {
    source.copy(Bitmap.Config.ARGB_8888, false)
} catch (_: Exception) {
    null
}

/**
 * Lightweight lifecycle state machine backing overlay `ComposeView` hosts.
 * Uses [LifecycleRegistry.createUnsafe] so transitions are testable on JVM
 * without Android Looper/main-thread enforcement.
 */
internal class OverlayViewTreeOwner :
    LifecycleOwner,
    SavedStateRegistryOwner,
    ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry.createUnsafe(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private var attached = false
    private var destroyed = false

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    override val viewModelStore: ViewModelStore
        get() = store

    fun currentState(): Lifecycle.State = lifecycleRegistry.currentState

    fun attachTo(view: View) {
        if (destroyed) return
        ensureCreated()
        view.setViewTreeLifecycleOwner(this)
        view.setViewTreeSavedStateRegistryOwner(this)
        view.setViewTreeViewModelStoreOwner(this)
    }

    fun moveToResumed() {
        if (destroyed) return
        ensureCreated()
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED) &&
            lifecycleRegistry.currentState != Lifecycle.State.RESUMED
        ) {
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        }
    }

    fun moveToPaused() {
        if (destroyed) return
        if (lifecycleRegistry.currentState == Lifecycle.State.RESUMED) {
            lifecycleRegistry.currentState = Lifecycle.State.STARTED
        }
    }

    fun moveToDestroyed() {
        if (destroyed) return
        destroyed = true
        if (lifecycleRegistry.currentState == Lifecycle.State.INITIALIZED) {
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
        } else if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
        }
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        store.clear()
    }

    private fun ensureCreated() {
        if (!attached) {
            attached = true
            savedStateController.performAttach()
            savedStateController.performRestore(null)
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
        }
    }
}

/**
 * Container [FrameLayout] that intercepts `KEYCODE_BACK` (`ACTION_UP`) before
 * handing events to child Compose/EditText views so overlay hosts always honor
 * the composer's animated cancel flow.
 */
internal class OverlayRootLayout(
    context: Context,
    private val onBackPressed: () -> Unit,
) : FrameLayout(context) {

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                onBackPressed()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

/**
 * Hosts a `ComposeView` directly inside an `AccessibilityService` using
 * `TYPE_ACCESSIBILITY_OVERLAY`: draws above all apps and system bars with zero
 * extra permissions, avoiding Activity task switches and starting-window flash.
 */
internal class OverlayComposeHost(
    private val context: Context,
) {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: OverlayRootLayout? = null
    private var treeOwner: OverlayViewTreeOwner? = null
    private var onCleanup: (() -> Unit)? = null
    private var cancelHandler: (() -> Unit)? = null
    private var screenOffReceiver: BroadcastReceiver? = null
    private var backInvokedCallback: OnBackInvokedCallback? = null

    val isShowing: Boolean
        get() = rootView != null

    /**
     * Attaches and resumes a new overlay window, replacing any existing one
     * cleanly. Returns `false` if the WindowManager rejected attachment so
     * callers can fall back to [CaptureComposerActivity].
     */
    fun show(
        onDismissCleanup: () -> Unit = {},
        content: @Composable (
            registerCancel: ((() -> Unit)?) -> Unit,
            onWindowAlpha: (Float) -> Unit,
            finish: () -> Unit,
        ) -> Unit,
    ): Boolean {
        // Single-instance guard: replace cleanly rather than leaking windows.
        dismiss()

        val owner = OverlayViewTreeOwner()
        val requestCancel = {
            val cancel = cancelHandler
            if (cancel != null) cancel() else dismiss()
        }
        val root = OverlayRootLayout(context, requestCancel)
        root.isFocusableInTouchMode = true
        // Keep invisible until Compose renders the aligned full-screen frame so
        // the black surround never flashes before the screenshot texture lands.
        root.alpha = 0f

        val composeView = ComposeView(context)
        owner.attachTo(root)
        owner.attachTo(composeView)

        val params = buildLayoutParams()
        val palette = resolveComposerPalette(context)
        val iconPack = EssenciaIcons.savedIconPack(context)

        composeView.setContent {
            EssenciaTheme(palette, iconPack) {
                content(
                    { cancelHandler = it },
                    { alpha -> updateAlpha(alpha) },
                    { dismiss() },
                )
            }
        }
        root.addView(
            composeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        return try {
            windowManager.addView(root, params)
            owner.moveToResumed()
            rootView = root
            treeOwner = owner
            onCleanup = onDismissCleanup
            registerScreenOffReceiver()
            registerBackInvokedCallback(root, requestCancel)
            root.requestFocus()
            true
        } catch (_: Exception) {
            owner.moveToDestroyed()
            cancelHandler = null
            onDismissCleanup()
            false
        }
    }

    fun updateAlpha(alpha: Float) {
        val root = rootView ?: return
        val clamped = alpha.coerceIn(0f, 1f)
        // Drive RenderThread view alpha directly (no SurfaceView punch-hole
        // anymore) so entry/exit fades avoid WindowManager Binder relayout IPC
        // on every frame.
        if (root.alpha != clamped) {
            root.alpha = clamped
        }
    }

    /** Idempotent teardown: destroys lifecycle, clears ViewModels, removes view. */
    fun dismiss() {
        val root = rootView ?: return
        val owner = treeOwner
        val cleanup = onCleanup
        unregisterScreenOffReceiver()
        unregisterBackInvokedCallback(root)
        rootView = null
        treeOwner = null
        onCleanup = null
        cancelHandler = null

        try {
            windowManager.removeViewImmediate(root)
        } catch (_: IllegalArgumentException) {
            // Already removed by system teardown.
        }
        owner?.moveToDestroyed()
        cleanup?.invoke()
    }

    private fun registerScreenOffReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    dismiss()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            screenOffReceiver = receiver
        } catch (_: Exception) {
            screenOffReceiver = null
        }
    }

    private fun unregisterScreenOffReceiver() {
        val receiver = screenOffReceiver ?: return
        screenOffReceiver = null
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
    }

    private fun registerBackInvokedCallback(root: View, onBack: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val callback = OnBackInvokedCallback { onBack() }
        try {
            root.findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
            backInvokedCallback = callback
        } catch (_: Exception) {
            backInvokedCallback = null
        }
    }

    private fun unregisterBackInvokedCallback(root: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val callback = backInvokedCallback ?: return
        backInvokedCallback = null
        try {
            root.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback)
        } catch (_: Exception) {
            // Dispatcher already detached.
        }
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        // Keep IME resize routed directly into the focused overlay window.
        params.softInputMode = softInputModeResize()
        return params
    }

    private fun softInputModeResize(): Int =
        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
}
