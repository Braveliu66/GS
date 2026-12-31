package com.shijing.capture

import nu.pattern.OpenCV
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import kotlin.random.Random

class GeometryTest {
    companion object {
        @BeforeClass @JvmStatic fun init() = OpenCV.loadLocally()
    }

    // Generate only the input pixels. The mapper receives no depth, poses or correspondence labels.
    private fun picture(index: Int, flat: Boolean = false, lens: String = "wide"): Observation {
        val w = 720
        val h = 540
        val pixels = IntArray(w * h) { 0xff484848.toInt() }
        val random = Random(101)
        for (row in 0 until 7) for (col in 0 until 10) {
            val offset = if (flat) 18 else listOf(14, 24, 32)[row % 3]
            val left = col * 67 + 65 - index * offset
            for (y in 0 until 42) for (x in 0 until 42) {
                val value = random.nextInt(0, 256)
                val px = left + x
                val py = row * 67 + 43 + y
                if (px in 0 until w) pixels[py * w + px] =
                    0xff000000.toInt() or (value shl 16) or (value shl 8) or (value / 2)
            }
        }
        return Observation(index, w, h, pixels, 575.0, lens)
    }

    @Test fun variedDepthProducesRgbAndAPoseChain() {
        val mapper = SparseMapper()
        val progress = mutableListOf<Int>()
        val cloud = mapper.reconstruct(3, { picture(it) }, { progress += it })
        assertEquals(listOf(1, 2, 3), progress)
        assertEquals(1, cloud.parts)
        assertEquals(3, cloud.path.size)
        assertTrue(cloud.cloud.size >= 40)
        assertTrue(cloud.cloud.map { it.color }.distinct().size > 8)
        assertTrue(cloud.cloud.all { it.position.z > 0 && it.position.length.isFinite() })
        assertTrue(cloud.path.last().center.x > cloud.path[1].center.x)
    }

    @Test fun noParallaxProducesNoGeometry() {
        assertTrue(SparseMapper().reconstruct(4, { picture(0) }, {}).cloud.isEmpty())
        assertTrue(SparseMapper().reconstruct(2, { picture(it, flat = true) }, {}).cloud.isEmpty())
    }

    @Test fun cameraChangesAndUnreadableFramesDoNotConnect() {
        val cloud = SparseMapper().reconstruct(3, {
            when (it) {
                0 -> picture(0)
                1 -> null
                else -> picture(1, lens = "tele")
            }
        }, {})
        assertEquals(1, cloud.skipped)
        assertTrue(cloud.path.isEmpty())
    }
}
