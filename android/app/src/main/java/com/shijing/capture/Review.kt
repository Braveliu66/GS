package com.shijing.capture

import kotlin.math.*

data class MissingArc(val sector: String, val near: Int, val degrees: Int)

/** Only name a missing direction when the recovered camera axes agree on an object center. */
fun missingArc(result: Survey): MissingArc? {
    val views = result.path
    if (result.parts != 1 || views.size < 8 || views.size * 4 < result.attempted * 3) return null
    var xx = 0.0
    var zz = 0.0
    var xz = 0.0
    var bx = 0.0
    var bz = 0.0
    for (v in views) {
        val norm = hypot(v.forward.x, v.forward.z)
        if (norm < 0.55) return null
        val nx = v.forward.z / norm
        val nz = -v.forward.x / norm
        val d = v.center.x * nx + v.center.z * nz
        xx += nx * nx
        xz += nx * nz
        zz += nz * nz
        bx += nx * d
        bz += nz * d
    }
    val det = xx * zz - xz * xz
    if (det < views.size * views.size * 0.08) return null
    val cx = (bx * zz - bz * xz) / det
    val cz = (bz * xx - bx * xz) / det
    val distances = mutableListOf<Double>()
    val angles = views.map {
        val x = it.center.x - cx
        val z = it.center.z - cz
        val d = hypot(x, z)
        distances += d
        val alignment = -(it.forward.x * x + it.forward.z * z) / (d * hypot(it.forward.x, it.forward.z))
        if (!alignment.isFinite() || alignment < 0.93) return null
        Math.toDegrees(atan2(x, -z)) to it.number
    }
    if (distances.max() > distances.min() * 2.2) return null
    val start = angles.first().first
    val sorted = angles.map { ((it.first - start + 360.0) % 360.0) to it.second }.sortedBy { it.first }
    val spans = (sorted + (360.0 to sorted.first().second)).zipWithNext().map { (a,b) -> b.first - a.first }
    val gap = spans.max()
    if (gap !in 42.0..155.0 || gap < spans.sorted()[spans.size / 2] * 1.8) return null
    val (angle, number) = sorted[spans.indexOf(gap)]
    val labels = listOf("正面", "右前方", "右侧", "右后方", "背面", "左后方", "左侧", "左前方")
    val sector = labels[((angle + gap / 2) / 45.0).roundToInt() % 8]
    return MissingArc(sector, number, gap.roundToInt())
}

fun reviewMessage(result: Survey, mode: Mode): String {
    if (result.path.isEmpty()) return "未能确认立体结构。请移到侧面拍摄，保留约七成重叠。"
    if (result.parts > 1 || result.path.size * 2 < result.attempted) {
        return if (mode == Mode.SPACE) "多张照片未连通。请站在转角两侧，补拍能同时看到前后区域的画面。"
            else "只连通了部分机位。请沿物件外圈缓慢侧移，补拍相邻角度。"
    }
    if (mode == Mode.OBJECT) {
        val arc = missingArc(result)
        if (arc != null) return "以第 ${result.path.first().number} 张为正面，${arc.sector}机位较少。请从第 ${arc.near} 张附近补拍。"
    }
    return "未能可靠判断缺口。可对照原片检查遮挡，必要时补拍。"
}
