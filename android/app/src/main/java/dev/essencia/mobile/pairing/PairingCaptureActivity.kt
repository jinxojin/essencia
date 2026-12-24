package dev.essencia.mobile.pairing

import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.hardware.Camera
import android.view.Gravity
import android.view.MotionEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.camera.CameraSettings
import dev.essencia.mobile.R
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import java.util.Locale
import kotlin.math.roundToInt

/** Default exposure compensation while scanning (EV). Pairing
 *  codes are usually shown on a bright computer/other-device
 *  screen, where auto-exposure blows the QR out to white; ZXing's
 *  own exposure handling only ever brightens (+1.5 EV in the
 *  dark), so we apply negative compensation ourselves. The
 *  on-screen −/+ controls adjust live while the camera is open. */
const val PAIRING_CAPTURE_DEFAULT_EV = -1.5f

/** Adjustable range while scanning (EV). */
const val PAIRING_CAPTURE_MIN_EV = -3.0f
const val PAIRING_CAPTURE_MAX_EV = 1.0f

/** One tap on −/+ shifts exposure by this much (EV). */
const val PAIRING_CAPTURE_EV_STEP = 0.5f

/**
 * Converts a target EV to camera exposure-compensation steps for
 * a device whose one step is [stepEv] EV, clamped to the device
 * range [[minSteps], [maxSteps]]. Returns 0 when the device
 * reports no usable step/range. Pure — JVM-unit-tested.
 */
fun exposureCompensationSteps(
    targetEv: Float,
    stepEv: Float,
    minSteps: Int,
    maxSteps: Int,
): Int {
    if (stepEv <= 0f || maxSteps <= minSteps) return 0
    return (targetEv / stepEv).roundToInt().coerceIn(minSteps, maxSteps)
}

/** Applies [targetEv] to live camera [params]; false when the
 *  device exposes no exposure compensation (caller stays quiet —
 *  scanning still works with auto-exposure). */
fun applyExposureCompensation(params: Camera.Parameters, targetEv: Float): Boolean {
    val steps = exposureCompensationSteps(
        targetEv = targetEv,
        stepEv = params.exposureCompensationStep,
        minSteps = params.minExposureCompensation,
        maxSteps = params.maxExposureCompensation,
    )
    if (params.exposureCompensationStep <= 0f) return false
    params.setExposureCompensation(steps)
    return true
}

fun formatExposureEv(ev: Float): String = String.format(Locale.US, "%+.1f EV", ev)

/**
 * Focus-mode preference for scanning (values mirror
 * `Camera.Parameters.FOCUS_MODE_*`): macro first — QR codes are
 * held at arm's length off another screen, and ZXing's
 * AutoFocusManager only polls `autoFocus()` in auto/macro modes.
 * With ZXing's AUTO default this device's legacy HAL settled in
 * a continuous mode whose CAF never engaged, leaving the preview
 * permanently at its initial (far) focus (reported 2026-12-13).
 * Pure — JVM-unit-tested.
 */
val SCANNER_FOCUS_PREFERENCE: List<String> = listOf(
    Camera.Parameters.FOCUS_MODE_MACRO,
    Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE,
    Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
    Camera.Parameters.FOCUS_MODE_EDOF,
    Camera.Parameters.FOCUS_MODE_AUTO,
)

fun chooseScannerFocusMode(supported: Collection<String>): String? =
    SCANNER_FOCUS_PREFERENCE.firstOrNull { it in supported }

/**
 * A tap-to-focus rectangle in Camera1 area coordinates
 * (−1000..1000 across the preview), weight 1000. Pure data so
 * the mapping is JVM-testable without stubbed Android classes.
 */
data class TapAreaSpec(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val weight: Int = 1000
}

/** Maps a tap at ([tapX], [tapY]) inside ([left], [top])..([right],
 *  [bottom]) to a ±200 (of 2000) area centred on the tap,
 *  clamped inside the −1000..1000 preview space. Pure. */
fun tapAreaSpec(tapX: Float, tapY: Float, left: Int, top: Int, right: Int, bottom: Int): TapAreaSpec {
    val width = (right - left).coerceAtLeast(1)
    val height = (bottom - top).coerceAtLeast(1)
    val cx = (((tapX - left) / width) * 2000f - 1000f).roundToInt().coerceIn(-800, 800)
    val cy = (((tapY - top) / height) * 2000f - 1000f).roundToInt().coerceIn(-800, 800)
    return TapAreaSpec(
        left = (cx - 200).coerceAtLeast(-1000),
        top = (cy - 200).coerceAtLeast(-1000),
        right = (cx + 200).coerceAtMost(1000),
        bottom = (cy + 200).coerceAtMost(1000),
    )
}

/**
 * Focus-mode preference after a tap: single-shot friendly modes
 * first (macro/auto — the ones that honour focus areas and that
 * ZXing's autofocus polling drives), continuous modes last.
 * Pure — JVM-unit-tested.
 */
val TAP_FOCUS_PREFERENCE: List<String> = listOf(
    Camera.Parameters.FOCUS_MODE_MACRO,
    Camera.Parameters.FOCUS_MODE_AUTO,
    Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE,
    Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
    Camera.Parameters.FOCUS_MODE_EDOF,
)

fun chooseTapFocusMode(supported: Collection<String>): String? =
    TAP_FOCUS_PREFERENCE.firstOrNull { it in supported }

/**
 * Applies the scanner focus choice. Without a tap ([tapArea]
 * null) only the mode is set — deliberately NO focus/metering
 * areas: on this HAL, areas present correlate with autofocus
 * never converging (preview permanently soft, reported
 * 2026-12-13), and ZXing's own metering (enabled via settings)
 * already centres metering. Macro mode puts the lens at close
 * focus for arm's-length screen QRs even before AF polling
 * converges.
 *
 * After a tap, focus+metering areas are set at the tapped point
 * under a single-shot-friendly mode (areas are ignored by
 * continuous modes on most HALs, hence the separate preference).
 * Each step is isolated best-effort: a rejected mode/area never
 * breaks the preview.
 */
@Suppress("DEPRECATION")
private fun applyScannerFocus(params: Camera.Parameters, tapArea: TapAreaSpec? = null) {
    val supported = params.supportedFocusModes.orEmpty()
    try {
        val mode = if (tapArea != null) {
            chooseTapFocusMode(supported)
        } else {
            chooseScannerFocusMode(supported)
        }
        if (mode != null) {
            params.focusMode = mode
        }
    } catch (e: Exception) {
        // Best-effort only; never break the preview over a focus mode.
    }
    if (tapArea == null) return
    val rect = Rect(tapArea.left, tapArea.top, tapArea.right, tapArea.bottom)
    try {
        if (params.maxNumFocusAreas > 0 && params.focusMode in TAP_FOCUS_PREFERENCE.take(2)) {
            params.focusAreas = listOf(Camera.Area(rect, tapArea.weight))
        }
    } catch (e: Exception) {
        // HAL rejected focus areas; mode-only focus still applies.
    }
    try {
        if (params.maxNumMeteringAreas > 0) {
            params.meteringAreas = listOf(Camera.Area(rect, tapArea.weight))
        }
    } catch (e: Exception) {
        // Metering areas are best-effort (EV compensation still applies).
    }
}

/**
 * ZXing capture activity tuned for pairing (2026-12-13): portrait
 * (manifest), macro focus with autofocus polling, tap-to-focus
 * on the preview, and negative exposure compensation by
 * default — the other device's screen is the light source, and
 * at EV 0 its QR blows out unreadably. −/+ buttons (56dp
 * translucent circles below the viewfinder, exposure-pill
 * readout between them) adjust exposure live while the camera
 * stays open; the setting is per-scan only and resets to the
 * −1.5 EV default next time.
 */
class PairingCaptureActivity : CaptureActivity() {

    private var exposureEv = PAIRING_CAPTURE_DEFAULT_EV
    private var barcodeView: DecoratedBarcodeView? = null
    private var exposureLabel: TextView? = null

    /** Last tap-to-focus area; null until the user taps the
     *  preview. Preserved across EV adjustments. */
    private var tapArea: TapAreaSpec? = null

    /** Re-applies EV + focus (incl. any tapped area) to the
     *  live camera through ZXing's parameter callback. */
    private fun refreshCameraParameters() {
        val ev = exposureEv
        val area = tapArea
        barcodeView?.changeCameraParameters { params ->
            @Suppress("DEPRECATION")
            applyExposureCompensation(params, ev)
            @Suppress("DEPRECATION")
            applyScannerFocus(params, area)
            params
        }
    }

    override fun initializeContent(): DecoratedBarcodeView {
        val view = super.initializeContent()
        barcodeView = view
        // Focus: macro + ZXing's autofocus polling (see
        // SCANNER_FOCUS_PREFERENCE); metering on so the centred
        // QR area drives exposure with the EV compensation.
        // Must go through the SETTER: CameraInstance keeps its
        // own settings copy and only DecoratedBarcodeView's
        // setter syncs both (getter mutation alone left the
        // config at AUTO — verified in logcat 2026-12-13).
        val settings = view.cameraSettings
        settings.setFocusMode(CameraSettings.FocusMode.MACRO)
        settings.setAutoFocusEnabled(true)
        settings.setMeteringEnabled(true)
        view.cameraSettings = settings
        refreshCameraParameters()
        // Decode tuning for screen QRs (ADR-0091): QR-only formats
        // cut per-frame work, TRY_HARDER spends the budget on
        // blurry/moiré frames, ALSO_INVERTED covers light-on-dark
        // codes. Slower per frame, far more first-try reads.
        view.setDecoderFactory(
            DefaultDecoderFactory(
                listOf(BarcodeFormat.QR_CODE),
                mapOf(
                    DecodeHintType.TRY_HARDER to true,
                    DecodeHintType.ALSO_INVERTED to true,
                ),
                null,
                0,
            ),
        )
        // Exposure controls sit directly below the viewfinder
        // square (not pinned over the prompt at the screen
        // bottom): position from the viewfinder's own framing
        // rect once laid out, re-placed on layout changes.
        val controls = exposureControls()
        view.addView(controls, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ))
        fun placeBelowViewfinder() {
            val rect = framingRectOrNull(view)
            val topMargin = if (rect != null) {
                rect.bottom + dp(16f)
            } else {
                // Fallback: centre + ~30% of width (viewfinder is
                // a centred square a bit under full width).
                view.height / 2 + (view.width * 0.3f).toInt() + dp(16f)
            }
            val lp = controls.layoutParams as FrameLayout.LayoutParams
            if (lp.topMargin != topMargin) {
                lp.topMargin = topMargin
                controls.layoutParams = lp
            }
        }
        view.post { placeBelowViewfinder() }
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            placeBelowViewfinder()
        }
        // Tap-to-focus: tapping the preview focuses+meters at
        // that point (mapped inside the viewfinder rect when
        // available). EV buttons are children and consume their
        // own touches, so they never trigger this.
        view.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val rect = framingRectOrNull(view)
                tapArea = if (rect != null) {
                    tapAreaSpec(event.x, event.y, rect.left, rect.top, rect.right, rect.bottom)
                } else {
                    tapAreaSpec(event.x, event.y, 0, 0, view.width, view.height)
                }
                refreshCameraParameters()
                true
            } else {
                false
            }
        }
        return view
    }

    private fun dp(value: Float): Int =
        (value * resources.displayMetrics.density).toInt()

    /** ZXing's framing rect (protected field, no getter) in
     *  DecoratedBarcodeView coordinates — the viewfinder fills
     *  the view, so origins coincide. Null when unavailable. */
    private fun framingRectOrNull(view: DecoratedBarcodeView): Rect? = try {
        val finder = view.viewFinder ?: return null
        @Suppress("JavaReflectionMemberAccess")
        val field = finder.javaClass.getDeclaredField("framingRect")
        field.isAccessible = true
        field.get(finder) as? Rect
    } catch (e: Exception) {
        null
    }

    private fun exposureControls(): LinearLayout {
        // Large bold −/+ glyphs in translucent circles: instantly
        // readable over any preview (the first sun± icons read as
        // asterisks at scanner distance; the full-width black bar
        // behind them was removed 2026-12-13 — per-control pills
        // only, transparent row).
        fun exposureButton(glyph: String, description: String, delta: Float): Button =
            Button(this).apply {
                text = glyph
                textSize = 26f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = ContextCompat.getDrawable(context, R.drawable.bg_exposure_button)
                contentDescription = description
                minimumWidth = dp(56f)
                minimumHeight = dp(56f)
                layoutParams = LinearLayout.LayoutParams(dp(56f), dp(56f))
                setPadding(0, 0, 0, dp(4f))
                setOnClickListener { adjustExposure(delta) }
            }

        val label = TextView(this).apply {
            text = formatExposureEv(exposureEv)
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6f), 0, 0, 0)
        }
        exposureLabel = label
        val labelPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_exposure_label)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            addView(ImageView(this@PairingCaptureActivity).apply {
                setImageResource(EssenciaIcons.resource(EssenciaIcons.savedIconPack(this@PairingCaptureActivity), UiIcon.Exposure))
                layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f))
            })
            addView(label)
        }
        val pillParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            setMargins(dp(12f), 0, dp(12f), 0)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            addView(exposureButton("-", "Decrease exposure", -PAIRING_CAPTURE_EV_STEP))
            addView(labelPill, pillParams)
            addView(exposureButton("+", "Increase exposure", PAIRING_CAPTURE_EV_STEP))
        }
    }

    private fun adjustExposure(deltaEv: Float) {
        exposureEv = (exposureEv + deltaEv).coerceIn(
            PAIRING_CAPTURE_MIN_EV,
            PAIRING_CAPTURE_MAX_EV,
        )
        exposureLabel?.text = formatExposureEv(exposureEv)
        refreshCameraParameters()
    }
}
