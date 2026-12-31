package com.shijing.capture

import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.ORB
import kotlin.math.*

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(v: Vec3) = Vec3(x + v.x, y + v.y, z + v.z)
    operator fun minus(v: Vec3) = Vec3(x - v.x, y - v.y, z - v.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    infix fun dot(v: Vec3) = x * v.x + y * v.y + z * v.z
    val length get() = sqrt(this dot this)
    fun unit() = this * (1 / length.coerceAtLeast(1e-10))
}

data class Observation(val number: Int, val width: Int, val height: Int, val rgb: IntArray,
                       val focal: Double, val lens: String)
data class ColoredPoint(val position: Vec3, val color: Int)
data class Sight(val number: Int, val center: Vec3, val forward: Vec3)
data class Survey(val cloud: List<ColoredPoint>, val path: List<Sight>, val attempted: Int,
                  val parts: Int, val skipped: Int = 0)

/** Independent connected fragments. Only the strongest one is shown, never joined by invented poses. */
class SparseMapper {
    private class Frame(val input: Observation, val keys: Array<KeyPoint>, val desc: Mat) {
        val known = arrayOfNulls<Vec3>(keys.size)
        var pose = Pose.identity
        val cx = input.width / 2.0
        val cy = input.height / 2.0
        val f = input.focal
        fun pixel(i: Int) = keys[i].pt
        fun color(i: Int) = pixel(i).let { input.rgb[it.y.toInt() * input.width + it.x.toInt()] }
        fun ray(p: Point) = pose.world(Vec3((p.x - cx) / f, (p.y - cy) / f, 1.0)).unit()
        fun sight() = Sight(input.number, pose.center, pose.world(Vec3(0.0, 0.0, 1.0)))
        fun residual(p: Point, x: Vec3): Double {
            val local = pose.local(x - pose.center)
            if (local.z <= 0.001) return Double.POSITIVE_INFINITY
            return hypot(local.x * f / local.z + cx - p.x, local.y * f / local.z + cy - p.y)
        }
    }

    /** OpenCV poses are world to camera. Store the center and the row vectors of R. */
    private class Pose(val i: Vec3, val j: Vec3, val k: Vec3, val t: Vec3) {
        fun world(v: Vec3) = i * v.x + j * v.y + k * v.z
        fun local(v: Vec3) = Vec3(i dot v, j dot v, k dot v)
        val center = world(t) * -1.0
        companion object {
            val identity = Pose(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 1.0), Vec3(0.0, 0.0, 0.0))
            fun read(r: Mat, t: Mat): Pose {
                val d = DoubleArray(9)
                val v = DoubleArray(3)
                r.get(0, 0, d)
                t.get(0, 0, v)
                return Pose(Vec3(d[0], d[1], d[2]), Vec3(d[3], d[4], d[5]),
                    Vec3(d[6], d[7], d[8]), Vec3(v[0], v[1], v[2]))
            }
        }
    }

    private class Mats : AutoCloseable {
        private val allocated = mutableListOf<Mat>()
        fun <M : Mat> keep(m: M) = m.also { allocated += it }
        fun mat() = keep(Mat())
        override fun close() = allocated.forEach { it.release() }
    }

    private val detector = ORB.create(2000)
    private val matcher = BFMatcher.create(Core.NORM_HAMMING, false)

    private fun describe(input: Observation): Frame? = Mats().use { mats ->
        val gray = mats.keep(Mat(input.height, input.width, CvType.CV_8UC1))
        gray.put(0, 0, ByteArray(input.rgb.size) { i ->
            val c = input.rgb[i]
            (((c shr 16 and 255) * 77 + (c shr 8 and 255) * 150 + (c and 255) * 29) shr 8).toByte()
        })
        val points = mats.keep(MatOfKeyPoint())
        val desc = Mat()
        detector.detectAndCompute(gray, mats.mat(), points, desc)
        if (desc.rows() < 45) {
            desc.release()
            return null
        }
        Frame(input, points.toArray(), desc)
    }

    private fun matches(a: Frame, b: Frame): List<DMatch> {
        val neighbors = mutableListOf<MatOfDMatch>()
        try {
            matcher.knnMatch(a.desc, b.desc, neighbors, 2)
            return neighbors.mapNotNull {
                val m = it.toArray()
                if (m.size == 2 && m[0].distance < m[1].distance * 0.78f && m[0].distance < 62f) m[0] else null
            }.sortedBy { it.distance }.distinctBy { it.trainIdx }
        } finally { neighbors.forEach { it.release() } }
    }

    private fun locate(a: Frame, b: Frame, seed: Boolean): List<ColoredPoint>? = Mats().use { mats ->
        if (a.input.lens != b.input.lens || a.input.width != b.input.width ||
            a.input.height != b.input.height || abs(a.f / b.f - 1) > 0.03) return null
        val pairs = matches(a, b)
        if (pairs.size < 24) return null
        val k = mats.keep(Mat.eye(3, 3, CvType.CV_64F)).apply {
            put(0, 0, b.f, 0.0, b.cx, 0.0, b.f, b.cy, 0.0, 0.0, 1.0)
        }
        val rotation = mats.mat()
        val translation = mats.mat()
        val mask = mats.mat()
        if (seed) {
            val left = mats.keep(MatOfPoint2f(*pairs.map { a.pixel(it.queryIdx) }.toTypedArray()))
            val right = mats.keep(MatOfPoint2f(*pairs.map { b.pixel(it.trainIdx) }.toTypedArray()))
            // A single homography explains pure rotation and many flat subjects. Neither gives
            // enough evidence for a trustworthy 3D preview with our approximate intrinsics.
            mats.keep(Calib3d.findHomography(left, right, Calib3d.RANSAC, 2.6, mask))
            if (!mask.empty() && Core.countNonZero(mask) > pairs.size * 0.87) return null
            val e = mats.keep(Calib3d.findEssentialMat(left, right, k, Calib3d.RANSAC, 0.999, 1.3, 1000, mask))
            if (e.rows() != 3) return null
            val inliers = Calib3d.recoverPose(e, left, right, k, rotation, translation, mask)
            if (inliers < max(22, pairs.size / 3)) return null
        } else {
            val known = pairs.filter { a.known[it.queryIdx] != null }
            if (known.size < 10) return null
            val src = mats.keep(MatOfPoint3f(*known.map {
                val v = a.known[it.queryIdx]!!
                Point3(v.x, v.y, v.z)
            }.toTypedArray()))
            val dst = mats.keep(MatOfPoint2f(*known.map { b.pixel(it.trainIdx) }.toTypedArray()))
            val axis = mats.mat()
            val ok = Calib3d.solvePnPRansac(src, dst, k, mats.keep(MatOfDouble()), axis, translation,
                false, 160, 2.8f, 0.995, mask, Calib3d.SOLVEPNP_EPNP)
            if (!ok || mask.rows() < max(9, known.size / 2)) return null
            Calib3d.Rodrigues(axis, rotation)
        }
        b.pose = Pose.read(rotation, translation)
        val baseline = b.pose.center - a.pose.center
        if (!baseline.length.isFinite() || baseline.length < 0.04) return null
        val chosen = mutableListOf<Pair<Int, Vec3>>()
        val added = mutableListOf<ColoredPoint>()
        for ((index, m) in pairs.withIndex()) {
            if (seed && mask.get(index, 0)[0] == 0.0) continue
            val left = a.pixel(m.queryIdx)
            val right = b.pixel(m.trainIdx)
            val old = a.known[m.queryIdx]
            val u = a.ray(left)
            val v = b.ray(right)
            val cos = u dot v
            // Require at least 1.5 degrees of parallax and positive depth in both cameras.
            if (cos !in 0.50..0.999657) continue
            val x = if (old != null) old else {
                val p = u dot baseline
                val q = v dot baseline
                val da = (p - cos * q) / (1 - cos * cos)
                val db = (cos * p - q) / (1 - cos * cos)
                if (da <= 0 || db <= 0) continue
                (a.pose.center + u * da + b.pose.center + v * db) * 0.5
            }
            if (a.residual(left, x) > 2.8 || b.residual(right, x) > 2.8) continue
            chosen += m.trainIdx to x
            if (old == null) added += ColoredPoint(x, b.color(m.trainIdx))
        }
        if (chosen.size < 18 || chosen.size < pairs.size / 5) return null
        chosen.forEach { (i, point) -> b.known[i] = point }
        added
    }

    fun reconstruct(count: Int, read: (Int) -> Observation?, progress: (Int) -> Unit): Survey {
        var best = Survey(emptyList(), emptyList(), count, 0)
        val cloud = mutableListOf<ColoredPoint>()
        val path = mutableListOf<Sight>()
        var previous: Frame? = null
        var misses = 0
        var skipped = 0
        var segments = 0
        fun finish() {
            if (path.size >= 2) {
                segments++
                if (path.size > best.path.size || path.size == best.path.size && cloud.size > best.cloud.size) {
                    best = Survey(cloud.toList(), path.toList(), count, segments)
                }
            }
            path.clear()
            cloud.clear()
            misses = 0
        }
        try {
            for (i in 0 until count) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val current = read(i)?.let { describe(it) }
                progress(i + 1)
                if (current == null) { skipped++; continue }
                val prior = previous
                if (prior != null) {
                    val added = try { locate(prior, current, path.isEmpty()) }
                        catch (_: CvException) { null }
                    if (added == null) {
                        if (++misses < 3) { current.desc.release(); continue }
                        finish()
                        current.pose = Pose.identity
                    } else {
                        if (path.isEmpty()) path += prior.sight()
                        path += current.sight()
                        if (cloud.size < 12000) cloud += added.take(12000 - cloud.size)
                        misses = 0
                    }
                    prior.desc.release()
                }
                previous = current
            }
            finish()
            return best.copy(parts = segments, skipped = skipped)
        } finally {
            previous?.desc?.release()
        }
    }
}
