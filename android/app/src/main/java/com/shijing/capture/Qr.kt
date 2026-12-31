package com.shijing.capture

import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

/** Decode luminance only; camera frames are neither saved nor sent. */
fun readQr(buffer: ByteBuffer, width: Int, height: Int, row: Int, step: Int): String? {
    val source = buffer.duplicate()
    val start = source.position()
    val bytes = ByteArray(width * height)
    for (y in 0 until height) {
        val offset = start + y * row
        if (step == 1) {
            source.position(offset)
            source.get(bytes, y * width, width)
        } else for (x in 0 until width) bytes[y * width + x] = source.get(offset + x * step)
    }
    val luma = PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(luma))).text
    } catch (_: ReaderException) { null }
}
