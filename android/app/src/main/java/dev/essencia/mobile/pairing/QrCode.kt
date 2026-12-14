package dev.essencia.mobile.pairing

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR rendering for the `ESSA2:` pairing payload (ADR-0007/0091; ESSA1 payloads still decode).
 *
 * [qrMatrix] is pure ZXing (JVM-testable: encode here, decode with
 * `QRCodeReader` in tests). [qrBitmap] is the Android-only step that
 * rasterizes the matrix at a requested pixel size; ZXing scales the
 * matrix (with quiet-zone margin) to the requested dimensions.
 */
fun qrMatrix(payload: String, sizePx: Int = 512): BitMatrix {
    val hints = mapOf(
        EncodeHintType.MARGIN to 2,
        EncodeHintType.CHARACTER_SET to "UTF-8",
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
    )
    return QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
}

fun qrBitmap(payload: String, sizePx: Int): Bitmap {
    val matrix = qrMatrix(payload, sizePx)
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    for (y in 0 until sizePx) {
        for (x in 0 until sizePx) {
            bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
        }
    }
    return bitmap
}
