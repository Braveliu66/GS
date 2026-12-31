package com.shijing.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.*
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import kotlin.math.*

const val PAPER = 0xffeff5ef.toInt()
const val MUTED = 0xffabc0bd.toInt()
const val INK = 0xff0c181a.toInt()
const val PANEL = 0xff192b2d.toInt()
const val PANEL2 = 0xff263e40.toInt()
const val MINT = 0xffb3f2bc.toInt()
const val AMBER = 0xffffbd74.toInt()
const val FILL = LinearLayout.LayoutParams.MATCH_PARENT
const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT

fun Context.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
fun Context.shape(color: Int, radius: Int = 16) = GradientDrawable().apply {
    cornerRadius = dp(radius).toFloat()
    setColor(color)
}

fun View.tap(color: Int = PANEL, radius: Int = 16, action: () -> Unit) {
    background = RippleDrawable(ColorStateList.valueOf(0x33808080), context.shape(color, radius), null)
    isFocusable = true
    setOnClickListener { action() }
}

fun Context.label(title: String, sp: Int = 15, tint: Int = PAPER, bold: Boolean = false) =
    TextView(this).apply {
        text = title
        textSize = sp.toFloat()
        setTextColor(tint)
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        setLineSpacing(dp(3).toFloat(), 1f)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

fun Context.button(title: String, bg: Int = PANEL, text: Int = PAPER, click: () -> Unit) =
    label(title, 15, text, true).apply {
        gravity = Gravity.CENTER
        minimumHeight = dp(49)
        setPadding(dp(9), dp(6), dp(9), dp(6))
        tap(bg, 16, click)
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        }
    }

fun Context.stack(row: Boolean = false) = LinearLayout(this).apply {
    orientation = if (row) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    gravity = if (row) Gravity.CENTER_VERTICAL else Gravity.TOP
}

fun LinearLayout.place(child: View, w: Int = FILL, h: Int = WRAP, weight: Float = 0f,
                       top: Int = 0, start: Int = 0) {
    addView(child, LinearLayout.LayoutParams(w, h, weight).apply {
        topMargin = context.dp(top)
        marginStart = context.dp(start)
    })
}

fun decode(file: File, limit: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
    val size = info.size
    val ratio = min(1.0, limit.toDouble() / max(size.width, size.height))
    decoder.setTargetSize(max(1, (size.width * ratio).roundToInt()), max(1, (size.height * ratio).roundToInt()))
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
}

class Diagram(context: Context, private val space: Boolean) : View(context) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.5f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    override fun onDraw(canvas: Canvas) {
        val s = min(width, height) / 100f
        canvas.scale(s, s)
        line.color = if (space) AMBER else MINT
        line.style = Paint.Style.STROKE
        fun path(vararg xy: Int) {
            val shape = Path()
            shape.moveTo(xy[0].toFloat(), xy[1].toFloat())
            for (i in 2 until xy.size step 2) shape.lineTo(xy[i].toFloat(), xy[i+1].toFloat())
            canvas.drawPath(shape, line)
        }
        if (space) {
            path(7, 67, 7, 29, 48, 8, 88, 28, 88, 67, 48, 88, 7, 67)
            path(7, 67, 48, 46, 88, 67)
            path(48, 8, 48, 46)
            path(15, 36, 33, 27, 33, 43, 15, 52, 15, 36)
            path(56, 28, 70, 35, 70, 57)
            line.alpha = 100
            for (k in 1..3) {
                path(7 + 10*k, 67 - 5*k, 48 + 10*k, 88 - 5*k)
                path(7 + 10*k, 67 + 5*k, 48 + 10*k, 46 + 5*k)
            }
            line.alpha = 255
            path(21, 66, 37, 57, 51, 64, 66, 58)
            line.style = Paint.Style.FILL
            canvas.drawCircle(66f, 58f, 3.5f, line)
        } else {
            line.alpha = 90
            canvas.drawCircle(49f, 48f, 32f, line)
            canvas.drawOval(31f, 16f, 67f, 80f, line)
            canvas.drawOval(17f, 34f, 81f, 62f, line)
            line.alpha = 255
            line.strokeWidth = 2f
            path(31, 39, 49, 29, 67, 39, 67, 58, 49, 68, 31, 58, 31, 39)
            path(31, 39, 49, 49, 67, 39)
            path(49, 49, 49, 68)
            canvas.rotate(-28f, 49f, 48f)
            canvas.drawArc(3f, 32f, 95f, 64f, -40f, 260f, false, line)
            line.style = Paint.Style.FILL
            canvas.drawCircle(90f, 41f, 4f, line)
        }
    }
}

class PreviewBox(context: Context) : FrameLayout(context) {
    val texture = TextureView(context)
    var aspect = 0.75f
        set(value) { field = value; requestLayout() }
    init {
        addView(texture)
        setBackgroundColor(Color.BLACK)
    }
    override fun onMeasure(w: Int, h: Int) {
        super.onMeasure(w, h)
        val width = min(measuredWidth, (measuredHeight * aspect).roundToInt())
        val height = min(measuredHeight, (width / aspect).roundToInt())
        texture.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val x = (measuredWidth - texture.measuredWidth) / 2
        val y = (measuredHeight - texture.measuredHeight) / 2
        texture.layout(x, y, x + texture.measuredWidth, y + texture.measuredHeight)
    }
}

@SuppressLint("ClickableViewAccessibility")
class CloudView(context: Context, private val survey: Survey) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private val center = survey.cloud.map { it.position }.run {
        fun mid(list: List<Double>) = list.sorted()[size / 2]
        Vec3(mid(map { it.x }), mid(map { it.y }), mid(map { it.z }))
    }
    private val radius = survey.cloud.map { (it.position - center).length }
        .sorted()[(survey.cloud.size * 0.94).toInt()].coerceAtLeast(0.01)
    private var yaw = 0.0
    private var pitch = 0.0
    private var zoom = 1f
    private var lastX = 0f
    private var lastY = 0f
    var cameraPath = false
        set(v) { field = v; invalidate() }
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoom = (zoom * d.scaleFactor).coerceIn(0.15f, 12f)
            invalidate()
            return true
        }
    })
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount == 1 && !pinch.isInProgress) {
            yaw += (e.x - lastX) * 0.008
            pitch = (pitch - (e.y - lastY) * 0.008).coerceIn(-1.57, 1.57)
            invalidate()
        }
        lastX = e.x
        lastY = e.y
        return true
    }
    fun reset() { yaw = 0.0; pitch = 0.0; zoom = 1f; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val cy = cos(yaw)
        val sy = sin(yaw)
        val cp = cos(pitch)
        val sp = sin(pitch)
        canvas.translate(width / 2f, height / 2f)
        val bounds = if (cameraPath) max(radius, survey.path.maxOf { (it.center - center).length }) else radius
        val scale = min(width, height) * zoom * 0.44 / bounds
        val size = resources.displayMetrics.density * if (survey.cloud.size > 1300) 1.35f else 2.3f
        for (point in survey.cloud) {
            val p = point.position - center
            val z = p.z * cy - p.x * sy
            val x = ((p.x * cy + p.z * sy) * scale).toFloat()
            val y = ((p.y * cp + z * sp) * scale).toFloat()
            brush.color = point.color
            canvas.drawCircle(x, y, size, brush)
        }
        if (cameraPath) {
            for (view in survey.path) {
                val p = view.center - center
                val z = p.z * cy - p.x * sy
                val x = ((p.x * cy + p.z * sy) * scale).toFloat()
                val y = ((p.y * cp + z * sp) * scale).toFloat()
                brush.color = AMBER
                canvas.drawCircle(x, y, context.dp(4).toFloat(), brush)
            }
        }
    }
}

@SuppressLint("ClickableViewAccessibility")
class PhotoView(context: Context) : ImageView(context) {
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var px = 0f
    private var py = 0f
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom = (zoom * detector.scaleFactor).coerceIn(1f, 8f)
            return true
        }
    })
    init { scaleType = ScaleType.FIT_CENTER }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount == 1) {
            offsetX += e.x - px
            offsetY += e.y - py
        }
        offsetX = offsetX.coerceIn(-width * (zoom-1)/2, width * (zoom-1)/2)
        offsetY = offsetY.coerceIn(-height * (zoom-1)/2, height * (zoom-1)/2)
        px = e.x
        py = e.y
        invalidate()
        return true
    }
    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(zoom, zoom, width / 2f, height / 2f)
        super.onDraw(canvas)
        canvas.restore()
    }
}
