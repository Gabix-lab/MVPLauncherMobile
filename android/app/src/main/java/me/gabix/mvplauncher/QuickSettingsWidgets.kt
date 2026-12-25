package me.gabix.mvplauncher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * A PojavLauncher „Quick settings” csúszkájának megfelelője (CustomSeekbar):
 * - a sáv 2u magas, a fogantyú 6u sugarú kör, a haladás színe #80CBC4, a
 *   háttérsáv #494949 (a Pojav mérési értékei);
 * - diszkrét értékek (min..max, step), a csúszka 100%-a a view két szélétől
 *   16u behúzással ér véget;
 * - érintésre / húzásra azonnal frissül az érték, a szülő ScrollView nem
 *   lopja el a vízszintes húzást.
 */
class PojavSeekBar(
    context: Context,
    private val unit: Float,
    val min: Int,
    val max: Int,
    val step: Int,
    initial: Int,
) : View(context) {

    var value: Int = snap(initial)
        set(v) {
            val n = snap(v)
            if (n != field) {
                field = n
                invalidate()
            }
        }

    /** Felhasználói változás (nem hívódik a [value] programozott beállításakor). */
    var onValueChanged: ((Int) -> Unit)? = null

    private val trackColor = Color.rgb(73, 73, 73)
    private val activeColor = Color.rgb(128, 203, 196)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val padH = 16f * unit
    private val thumbR = 6f * unit
    private val trackH = 2f * unit

    init {
        isClickable = true
    }

    private fun snap(v: Int): Int {
        val c = v.coerceIn(min, max)
        val steps = ((c - min).toFloat() / step).roundToInt()
        return (min + steps * step).coerceIn(min, max)
    }

    private fun valueFromX(x: Float): Int {
        val left = padH
        val right = width - padH
        val span = (right - left).coerceAtLeast(1f)
        val f = ((x - left) / span).coerceIn(0f, 1f)
        return snap(min + (f * (max - min)).roundToInt())
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val hSpec = MeasureSpec.getSize(heightMeasureSpec)
        val h = if (hSpec > 0) hSpec else (36f * unit).roundToInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val left = padH
        val right = width - padH
        val fraction = (value - min).toFloat() / (max - min).coerceAtLeast(1)
        val x = left + fraction * (right - left)

        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = trackH
        paint.color = trackColor
        if (right > left) canvas.drawLine(left, cy, right, cy, paint)

        paint.color = activeColor
        if (x > left) canvas.drawLine(left, cy, x, cy, paint)

        paint.style = Paint.Style.FILL
        canvas.drawCircle(x, cy, thumbR, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressed = true
                updateFromTouch(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateFromTouch(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                updateFromTouch(event.x)
                isPressed = false
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(x: Float) {
        if (width <= 0) return
        val v = valueFromX(x)
        if (v != value) {
            value = v
            onValueChanged?.invoke(v)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * A PojavLauncher „Quick settings” kapcsolója (platform Switch helyett, hogy
 * a színek/méretek a Pojavhoz illeszkedjenek):
 * - 32u × 20u, a sáv 26u × 13u-es pill, a fogantyú 20u átmérőjű kör;
 * - kikapcsolva #5E5E5E sáv + #B9B9B9 fogantyú (balra), bekapcsolva
 *   #384E4C sáv + #80CBC4 fogantyú (jobbra).
 */
class PojavSwitch(
    context: Context,
    private val unit: Float,
) : View(context) {

    var checked: Boolean = false
        set(v) {
            if (v != field) {
                field = v
                invalidate()
            }
        }

    var onCheckedChanged: ((Boolean) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackOff = Color.rgb(94, 94, 94)
    private val trackOn = Color.rgb(56, 78, 76)
    private val thumbOff = Color.rgb(185, 185, 185)
    private val thumbOn = Color.rgb(128, 203, 196)
    private var downX = 0f
    private var downY = 0f

    init {
        isClickable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wSpec = MeasureSpec.getSize(widthMeasureSpec)
        val hSpec = MeasureSpec.getSize(heightMeasureSpec)
        val w = if (wSpec > 0) wSpec else (32f * unit).roundToInt()
        val h = if (hSpec > 0) hSpec else (20f * unit).roundToInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val pillW = 26f * unit
        val pillH = 13f * unit
        val pillLeft = (width - pillW) / 2f
        val pillTop = (height - pillH) / 2f
        val r = pillH / 2f

        paint.style = Paint.Style.FILL
        paint.color = if (checked) trackOn else trackOff
        canvas.drawRoundRect(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH, r, r, paint)

        val thumbR = 10f * unit
        val travel = width - 2f * thumbR
        val cx = thumbR + (if (checked) travel else 0f)
        paint.color = if (checked) thumbOn else thumbOff
        canvas.drawCircle(cx, cy, thumbR, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                isPressed = true
                return true
            }
            MotionEvent.ACTION_UP -> {
                isPressed = false
                val moved = hypot(event.x - downX, event.y - downY) > 24f * unit
                if (!moved && event.x >= 0f && event.x <= width && event.y >= 0f && event.y <= height) {
                    checked = !checked
                    onCheckedChanged?.invoke(checked)
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
