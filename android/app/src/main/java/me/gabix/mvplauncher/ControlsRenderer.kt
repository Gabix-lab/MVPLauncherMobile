package me.gabix.mvplauncher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.min

/**
 * A PojavLauncher-szerű vezérlőgombok, joystickok és szerkesztő-elemek közös
 * canvas-rajzolása. A HUD ([TouchControlsView]) és a szerkesztő
 * ([ControlEditorView]) is ezt használja, így a kinézet mindkettőben azonos.
 *
 * A Pojav `ControlButton` egy TextView: fehér felirat (14sp, középre igazítva,
 * 4px padding), a háttér egy GradientDrawable (`bgColor`, `strokeWidth` dp
 * vastagságú `strokeColor` keret, `cornerRadius` % = a rövidebb oldal felének
 * ennyi százaléka). A lenyomott állapot és a bekapcsolt (toggled) állapot
 * szöveg FÖLÉTTI lekerekített réteg: nem-toggle lenyomva fehér 60/255, toggle
 * bekapcsolva accent (0x802E9E8F). A teljes gomb `opacity` átlátszósága a
 * tartalomra (háttér + szöveg + réteg) együtt vonatkozik.
 */
object ControlsRenderer {
    /** A Pojav colorAccent (teal) a kapcsoló-réteghez. */
    val ACCENT: Int = Color.rgb(0x2E, 0x9E, 0x8F)
    val TOGGLE_OVERLAY: Int = Color.argb(128, 0x2E, 0x9E, 0x8F)
    val PRESSED_OVERLAY: Int = Color.argb(60, 0xFF, 0xFF, 0xFF)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        color = Color.WHITE
    }
    private val path = Path()
    private val gearPath = Path()
    private val gearTeeth = Path()
    private val gearPart = Path()
    private val gearHole = Path()
    private val gearMatrix = Matrix()

    /** A Pojav `computeCornerRadius`: a rövidebb oldal felének `radiusInPercent` %-a. */
    fun cornerRadius(r: RectF, radiusInPercent: Float): Float =
        if (r.width() <= 0f || r.height() <= 0f) 0f
        else (min(r.width(), r.height()) / 2f) * (radiusInPercent / 100f)

    private fun drawRounded(canvas: Canvas, r: RectF, rad: Float, paint: Paint) {
        if (rad > 0.5f) canvas.drawRoundRect(r, rad, rad, paint) else canvas.drawRect(r, paint)
    }

    /**
     * Egy gomb kirajzolása. [alpha] a gomb opacity-je (a szerkesztőben 1).
     * [activated] = a nyomva tartás állapota, [toggled] = toggle bekapcsolva,
     * [keyboardActive] = a KEYBOARD (keycode -1) gomb kiemelése nyitott IME-nél.
     */
    fun drawButton(
        canvas: Canvas,
        r: RectF,
        d: ControlData,
        unit: Float,
        alpha: Float = 1f,
        activated: Boolean = false,
        toggled: Boolean = false,
        keyboardActive: Boolean = false,
    ) {
        if (r.width() <= 0f || r.height() <= 0f) return
        val rad = cornerRadius(r, d.cornerRadius)
        val a = alpha.coerceIn(0f, 1f)
        val layer = if (a < 0.999f) canvas.saveLayerAlpha(r.left, r.top, r.right, r.bottom, (a * 255f).toInt()) else -1

        // Háttér (bgColor).
        fill.color = d.bgColor
        drawRounded(canvas, r, rad, fill)

        // Keret: strokeWidth (dp) × unit px, ha legalább 1 px.
        val sw = (d.strokeWidth * unit).toInt()
        if (sw > 0) {
            stroke.color = d.strokeColor
            stroke.strokeWidth = sw.toFloat()
            drawRounded(canvas, r, rad, stroke)
        }

        // Felirat / glyph (fehér, 14u, a szélességhez igazítva).
        textPaint.color = Color.WHITE
        when (d.name) {
            "▲", "▼", "◀", "▶" -> drawTriangle(canvas, r, d.name, unit)
            "◇" -> drawDiamond(canvas, r, unit, Color.WHITE)
            else -> {
                textPaint.textSize = fitTextSize(d.name, r.width() * 0.90f, 14f * unit)
                val fm = textPaint.fontMetrics
                canvas.drawText(d.name, r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2f, textPaint)
            }
        }

        // Szöveg FÖLÉTTI réteg: toggle bekapcsolva → accent; nem-toggle nyomva
        // → fehér 60/255; a KEYBOARD gomb nyitott IME-nél → accent.
        val showToggle = d.isToggle && toggled
        val showPress = !d.isToggle && activated
        val showKeyboard = keyboardActive && d.containsKeycode(Specials.KEYBOARD) && !showToggle
        if (showToggle || showKeyboard) {
            fill.color = TOGGLE_OVERLAY
            drawRounded(canvas, r, rad, fill)
        } else if (showPress) {
            fill.color = PRESSED_OVERLAY
            drawRounded(canvas, r, rad, fill)
        }

        if (layer >= 0) canvas.restoreToCount(layer)
    }

    fun drawTriangle(canvas: Canvas, r: RectF, label: String, unit: Float) {
        val cx = r.centerX()
        val cy = r.centerY()
        val w = 4f * unit
        val h = 4f * unit
        val p = path
        p.reset()
        when (label) {
            "▲" -> {
                p.moveTo(cx, cy - h)
                p.lineTo(cx + w, cy + h)
                p.lineTo(cx - w, cy + h)
            }
            "▼" -> {
                p.moveTo(cx - w, cy - h)
                p.lineTo(cx + w, cy - h)
                p.lineTo(cx, cy + h)
            }
            "◀" -> {
                p.moveTo(cx - w, cy)
                p.lineTo(cx + w, cy - h)
                p.lineTo(cx + w, cy + h)
            }
            else -> {
                p.moveTo(cx + w, cy)
                p.lineTo(cx - w, cy - h)
                p.lineTo(cx - w, cy + h)
            }
        }
        p.close()
        fill.color = Color.WHITE
        canvas.drawPath(p, fill)
    }

    fun drawDiamond(canvas: Canvas, r: RectF, unit: Float, color: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val h = 4f * unit
        val p = path
        p.reset()
        p.moveTo(cx, cy - h)
        p.lineTo(cx + h, cy)
        p.lineTo(cx, cy + h)
        p.lineTo(cx - h, cy)
        p.close()
        stroke.color = color
        stroke.strokeWidth = 1.2f * unit
        canvas.drawPath(p, stroke)
    }

    fun fitTextSize(text: String, maxWidth: Float, wantedSize: Float): Float {
        textPaint.textSize = wantedSize
        val w = textPaint.measureText(text)
        return if (w > maxWidth && w > 0f) wantedSize * maxWidth / w else wantedSize
    }

    /**
     * Joystick (a Pojav `ControlJoystick` / JoystickView rajza): a view háttere
     * `bgColor`, a kör alakú terület sugara a rövidebb oldal fele, a keret
     * sugara ennek 0.75-e (`strokeColor`, `strokeWidth` px), a fogantyú fekete
     * kör, sugara a rövidebb oldal negyede, a [knobDx]/[knobDy] eltolással a
     * [centerX]/[centerY] középponttól.
     */
    fun drawJoystick(
        canvas: Canvas,
        r: RectF,
        d: ControlData,
        unit: Float,
        alpha: Float = 1f,
        centerX: Float,
        centerY: Float,
        knobDx: Float,
        knobDy: Float,
    ) {
        if (r.width() <= 0f || r.height() <= 0f) return
        val a = alpha.coerceIn(0f, 1f)
        val layer = if (a < 0.999f) canvas.saveLayerAlpha(r.left, r.top, r.right, r.bottom, (a * 255f).toInt()) else -1

        // A view háttere (setBackgroundColor(bgColor)).
        fill.color = d.bgColor
        canvas.drawRect(r, fill)

        val side = min(r.width(), r.height())
        val borderR = side / 2f * 0.75f
        val knobR = side / 2f * 0.25f
        val bw = (d.strokeWidth * unit).toInt()
        if (bw > 0) {
            stroke.color = d.strokeColor
            stroke.strokeWidth = bw.toFloat()
            canvas.drawCircle(centerX, centerY, borderR, stroke)
        }
        fill.color = Color.BLACK
        canvas.drawCircle(centerX + knobDx, centerY + knobDy, knobR, fill)
        if (layer >= 0) canvas.restoreToCount(layer)
    }

    /** Pojav-stílusú fogaskerék ikon (ic_sharp_settings_24). */
    fun drawGear(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        val bodyR = radius * 0.70f
        gearPath.reset()
        gearPath.addCircle(cx, cy, bodyR, Path.Direction.CW)

        gearTeeth.reset()
        val toothHalf = radius * 0.18f
        for (i in 0 until 8) {
            gearPart.reset()
            gearPart.addRect(
                cx - toothHalf, cy - radius, cx + toothHalf, cy - bodyR * 0.6f,
                Path.Direction.CW,
            )
            gearMatrix.reset()
            gearMatrix.setRotate(i * 45f, cx, cy)
            gearPart.transform(gearMatrix)
            gearTeeth.op(gearPart, Path.Op.UNION)
        }
        gearPath.op(gearTeeth, Path.Op.UNION)
        gearHole.reset()
        gearHole.addCircle(cx, cy, radius * 0.30f, Path.Direction.CW)
        gearPath.op(gearHole, Path.Op.DIFFERENCE)
        fill.color = color
        canvas.drawPath(gearPath, fill)
    }

    /** Az ic_view_handle (a szerkesztő átméretező fogantyúja) közelítése: tömör accent korong. */
    fun drawHandle(canvas: Canvas, r: RectF) {
        fill.color = ACCENT
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.36f
        canvas.drawCircle(cx, cy, rad, fill)
        // kis „fogás" csúcs bal felül (a Pojav ikon blobjának hegye)
        val p = path
        p.reset()
        p.moveTo(cx - rad * 0.9f, cy - rad * 0.9f)
        p.lineTo(cx - rad * 0.15f, cy - rad * 0.75f)
        p.lineTo(cx - rad * 0.75f, cy - rad * 0.15f)
        p.close()
        canvas.drawPath(p, fill)
    }

    /** Jobbra mutató nyíl („›") a színválasztó sorokhoz (spinner_arrow_right). */
    fun drawChevron(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
        stroke.color = color
        stroke.strokeWidth = size * 0.14f
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeJoin = Paint.Join.ROUND
        val p = path
        p.reset()
        p.moveTo(cx - size * 0.25f, cy - size * 0.5f)
        p.lineTo(cx + size * 0.25f, cy)
        p.lineTo(cx - size * 0.25f, cy + size * 0.5f)
        canvas.drawPath(p, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
    }
}

/**
 * A Pojav `DrawerPullButton` másolata (a szerkesztő fent középen lévő
 * fogaskereke): 40×20u méret, 6u padding, alpha 0.33; fekete félkör a
 * képernyő tetején + fehér fogaskerék ikon. A koppintás a szerkesztő
 * jobb oldali menülistáját nyitja.
 */
class DrawerPullButtonView(context: Context, private val unit: Float) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }

    init {
        alpha = 0.33f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = 6f * unit
        // Pojav: canvas.drawArc(padL, -h + padB, w - padR, h - padB, 0, 180, true)
        canvas.drawArc(pad, -h + pad, w - pad, h - pad, 0f, 180f, true, bgPaint)
        // mDrawable.setBounds(padL/2, padT/2, h - padR/2, h - padB/2)
        val left = pad / 2f
        val top = pad / 2f
        val size = h - pad / 2f - pad / 2f
        val cx = left + size / 2f + (w - h) / 2f
        val cy = top + size / 2f - pad / 2f
        ControlsRenderer.drawGear(canvas, cx, cy, size / 2f, Color.WHITE)
    }
}
