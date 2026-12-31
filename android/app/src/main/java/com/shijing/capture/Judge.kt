package com.shijing.capture

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/** Small, exposure-normalized signature plus luminance/edge checks from the camera Y plane. */
data class Quality(val mean: Double, val contrast: Double, val edges: Double, val signature: IntArray) {
    fun distance(other: Quality): Double {
        val delta = signature.indices.sumOf { i ->
            abs((signature[i] - mean) - (other.signature[i] - other.mean))
        }
        return delta / signature.size
    }

    companion object {
        fun measure(buffer: ByteBuffer, width: Int, height: Int, stride: Int, step: Int): Quality {
            require(width >= 48 && height >= 36 && step > 0 && stride >= width * step)
            val start = buffer.position()
            fun sample(x: Int, y: Int) = buffer.get(start + stride * y + x * step).toInt() and 255
            var sum = 0.0
            var sq = 0.0
            var edges = 0.0
            val samples = IntArray(40 * 30)
            for (row in 0 until 30) {
                val y = 1 + (height - 3) * (2 * row + 1) / 60
                for (col in 0 until 40) {
                    val x = 1 + (width - 3) * (2 * col + 1) / 80
                    val v = sample(x, y)
                    samples[row * 40 + col] = v
                    sum += v
                    sq += v * v
                    edges += abs(4 * v - sample(x + 1, y) - sample(x - 1, y) -
                        sample(x, y - 1) - sample(x, y + 1))
                }
            }
            val mean = sum / samples.size
            return Quality(mean, sqrt((sq / samples.size - mean * mean).coerceAtLeast(0.0)),
                edges / samples.size, samples)
        }
    }
}

enum class Advice(val prompt: String) {
    DARK("光线偏暗，请移到亮处"), BRIGHT("高光过亮，避开直射光"),
    PLAIN("纹理太少，带入一些背景"), BLUR("画面偏糊，请停稳对焦"),
    FAST("慢一点，保持画面平稳"), SAME("换个位置，保持画面重叠"),
    WAIT("稍停，保持主体清晰"), READY("画面清晰，可以拍摄")
}

/** Motion and visual novelty trigger a *candidate*. Geometry is verified independently. */
class Judge {
    private var last: Quality? = null
    private var previous: Quality? = null
    private var savedAt = Long.MIN_VALUE

    fun saved(quality: Quality, nowMs: Long) {
        last = quality
        savedAt = nowMs
    }

    fun inspect(quality: Quality, gyroRad: Float, focusBusy: Boolean, nowMs: Long): Advice {
        val former = previous
        previous = quality
        val distance = last?.let { quality.distance(it) }
        return when {
            quality.mean < 42 -> Advice.DARK
            quality.mean > 224 -> Advice.BRIGHT
            gyroRad > 0.74f -> Advice.FAST
            quality.contrast < 11.0 -> Advice.PLAIN
            focusBusy || quality.edges < 3.5 -> Advice.BLUR
            former == null || quality.distance(former) > 42 -> Advice.WAIT
            distance != null && distance < 13.0 -> Advice.SAME
            last != null && nowMs - savedAt < 850 -> Advice.WAIT
            else -> Advice.READY
        }
    }
}
