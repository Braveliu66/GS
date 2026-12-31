package com.shijing.capture

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class PairingTest {
    private fun qr(endpoint: String) = """{"v":1,"url":"$endpoint","sha256":"${"1".repeat(64)}","code":"${"a".repeat(64)}"}"""

    @Test fun onlyCanonicalPrivateOriginsPass() {
        for (host in listOf("192.168.20.9", "10.0.0.10", "172.16.1.1", "172.31.255.8")) {
            val endpoint = "https://$host:38381"
            assertEquals(endpoint, PairCode.parse(qr(endpoint)).url)
        }
        val urls = listOf("http://192.168.1.1:8080", "https://10.1.1.1:0", "https://10.1.1.1:65536",
            "https://010.1.1.2:443", "https://172.32.0.2:443", "https://127.0.0.1:443",
            "https://192.168.1.9:443@host.invalid", "https://192.168.1.9:443/?x=yes",
            "https://[::1]:443", "https://10.0.1.999:80", "https://sample.invalid:443")
        for (url in urls) assertThrows(Exception::class.java) { PairCode.parse(qr(url)) }
        val data = qr("https://10.1.2.3:443")
        assertThrows(Exception::class.java) { PairCode.parse(data.replace("1".repeat(64), "not-a-hash")) }
        assertThrows(Exception::class.java) { PairCode.parse(data.replace("a".repeat(64), "short")) }
    }

    @Test fun cameraLuminanceWithPaddingDecodesExactQr() {
        val text = qr("https://192.168.0.5:38381")
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 390, 390)
        val bytes = ByteArray(400 * 390 + 3)
        val buf = ByteBuffer.wrap(bytes).apply { position(3) }
        assertNull(readQr(buf, 390, 390, 400, 1))
        for (y in 0 until 390) for (x in 0 until 390)
            bytes[3 + 400 * y + x] = if (matrix[x, y]) 0 else -1
        assertEquals(text, readQr(buf, 390, 390, 400, 1))
        assertEquals(3, buf.position())
    }
}
