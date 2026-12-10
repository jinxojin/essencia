package dev.essencia.mobile

import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.essencia.mobile.pairing.qrMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeTest {

    @Test
    fun matrixRoundTripsThroughDecoder() {
        // Realistic ESSA1 payload shape (SYNC_PROTOCOL §2).
        val payload = "ESSA1:eyJ2IjoxLCJsYWJlbCI6IlBpeGVsIDgiLCJkZXZpY2VfaWQiOiI5" +
            "ZjJjNGExYjdkMGVhMzY4IiwieDI1NTE5X3B1YmxpYyI6IkFMTC1hYmNkZWZn" +
            "aGlqa2xtbm9wcXJzdHV2d3h5eiIsInZhdWx0X2tleSI6IkFMTC1hYmNkZWZn" +
            "aGlqa2xtbm9wcXJzdHV2d3h5eiIsIm5vZGVfaWQiOm51bGwsInNlcnZlcl91" +
            "cmwiOm51bGwsImNyZWF0ZWRfYXQiOjE3OTOTOTOTOTl9"
        val matrix = qrMatrix(payload)
        assertTrue(matrix.width > 0)
        assertTrue(matrix.height > 0)

        // Minimal LuminanceSource over the matrix (black = 0, white = 255).
        val source = object : LuminanceSource(matrix.width, matrix.height) {
            override fun getRow(y: Int, row: ByteArray?): ByteArray {
                val bytes = row ?: ByteArray(width)
                for (x in 0 until width) {
                    bytes[x] = if (matrix.get(x, y)) 0 else 255.toByte()
                }
                return bytes
            }

            override fun getMatrix(): ByteArray {
                val bytes = ByteArray(width * height)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        bytes[y * width + x] = if (matrix.get(x, y)) 0 else 255.toByte()
                    }
                }
                return bytes
            }
        }
        val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
        assertEquals(payload, decoded.text)
    }
}
