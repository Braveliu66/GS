package com.shijing.capture

import nu.pattern.OpenCV
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt

/** Desktop diagnostic. Input files must already be upright and share one lens. No outputs are persisted. */
fun main(args: Array<String>) {
    require(args.size in 1..2) { "Provide a JPEG directory and optional focal-length/long-side ratio." }
    val files = File(args[0]).listFiles().orEmpty().filter {
        it.isFile && it.extension.lowercase() in listOf("jpeg", "jpg")
    }.sortedBy { it.name }
    require(files.size >= 2)
    val focal = args.getOrNull(1)?.toDouble() ?: 0.85
    OpenCV.loadLocally()
    val start = System.nanoTime()
    val result = SparseMapper().reconstruct(files.size, { index ->
        val image = ImageIO.read(files[index]) ?: return@reconstruct null
        val scale = minOf(1.0, 800.0 / max(image.width, image.height))
        val w = (image.width * scale).roundToInt()
        val h = (image.height * scale).roundToInt()
        val pixels = IntArray(w * h) { i -> image.getRGB((i % w / scale).toInt(), (i / w / scale).toInt()) }
        Observation(index + 1, w, h, pixels, focal * max(w, h), "camera")
    }, {})
    println("desktop OpenCV · took ${(System.nanoTime()-start)/1_000_000} ms")
    println("input=${files.size} parts=${result.parts} skipped=${result.skipped} " +
        "best_views=${result.path.size} best_points=${result.cloud.size}")
    println("registered input indices=${result.path.joinToString { it.number.toString() }}")
    check(result.cloud.isNotEmpty()) { "No geometry verified" }
}
