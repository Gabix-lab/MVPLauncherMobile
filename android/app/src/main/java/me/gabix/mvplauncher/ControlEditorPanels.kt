package me.gabix.mvplauncher

import android.animation.Animator
import android.app.AlertDialog
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pojav-minta szerinti oldalról beúszó panel (a Pojav `SideDialogView`
 * másolata): 280u széles, 20u távolságra a képernyő szélétől, 12u fent és
 * lent, #181818 háttér 8u sarokkal és 2u shape paddinggel, 600 ms-os
 * AccelerateDecelerate x-animáció. A tartalom lusta inflálással jön létre az
 * első megjelenéskor, és a ScrollView-ban görgethető.
 */
abstract class SlideDialogView(
    protected val hostView: ViewGroup,
    protected val unit: Float,
    private val z: Float,
) {
    protected val context: Context get() = hostView.context

    /** A panel külső view-ja (a host FrameLayout gyereke). */
    protected var outer: FrameLayout? = null
    protected var scroll: ScrollView? = null
    private var animator: ObjectAnimator? = null
    private var instantiated = false

    var isDisplaying: Boolean = false
        private set

    protected val marginPx: Int get() = (20f * unit).toInt()
    protected val verticalMarginPx: Int get() = (12f * unit).toInt()
    protected val panelWidthPx: Int get() = (280f * unit).toInt()

    /** A tartalom elkészítése (a ScrollView-ba kerül). */
    protected abstract fun createContent(scroll: ScrollView)

    protected open fun onAppear() {}
    protected open fun onDisappear() {}
    protected open fun onDestroy() {}

    protected fun hostWidth(): Int =
        if (hostView.width > 0) hostView.width else CcMetrics.physicalW.coerceAtLeast(1)

    protected fun hostHeight(): Int =
        if (hostView.height > 0) hostView.height else CcMetrics.physicalH.coerceAtLeast(1)

    private fun currentPanelWidth(): Float {
        val w = outer?.width ?: 0
        return if (w > 0) w.toFloat() else panelWidthPx.toFloat()
    }

    private fun inflateLayout() {
        if (instantiated) return
        val c = context
        val panel = FrameLayout(c)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * unit
            setColor(COLOR_PANEL_BG)
        }
        val pad = (2f * unit).toInt()
        panel.background = bg
        panel.setPadding(pad, pad, pad, pad)
        panel.clipToPadding = true
        panel.elevation = 10f
        panel.translationZ = z

        val sv = EditorScrollView(c)
        sv.overScrollMode = View.OVER_SCROLL_NEVER
        sv.isVerticalScrollBarEnabled = false
        sv.isFillViewport = true
        panel.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        scroll = sv

        createContent(sv)

        outer = panel
        instantiated = true

        hostView.addView(panel, FrameLayout.LayoutParams(panelWidthPx, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.TOP).apply {
            topMargin = verticalMarginPx
            bottomMargin = verticalMarginPx
        })
        panel.x = -currentPanelWidth()
        panel.visibility = View.VISIBLE
    }

    private fun deflateLayout() {
        if (!instantiated) return
        val o = outer
        animator?.let {
            it.removeAllListeners()
            it.cancel()
        }
        animator = null
        if (o != null && o.parent === hostView) hostView.removeView(o)
        outer = null
        scroll = null
        instantiated = false
    }

    private fun animateX(target: Float, end: (() -> Unit)? = null) {
        val o = outer ?: return
        animator?.let {
            it.removeAllListeners()
            it.cancel()
        }
        val a = ObjectAnimator.ofFloat(o, "x", o.x, target).setDuration(600L)
        a.interpolator = AccelerateDecelerateInterpolator()
        if (end != null) {
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    a.removeListener(this)
                    end()
                }
            })
        }
        animator = a
        a.start()
    }

    /** A panel láthatóra csúsztatása a megadott oldalról. */
    fun appear(fromRight: Boolean) {
        if (!instantiated) {
            inflateLayout()
            onAppear()
        }
        val hw = hostWidth().toFloat()
        val w = currentPanelWidth()
        if (fromRight) {
            if (!isDisplaying || !isAtRight()) {
                animateX(hw - w - marginPx)
                isDisplaying = true
            }
        } else {
            if (!isDisplaying || isAtRight()) {
                animateX(marginPx.toFloat())
                isDisplaying = true
            }
        }
    }

    /** A panel qjobbra csúsztatása; [destroy] esetén animáció után megsemmisül. */
    fun disappear(destroy: Boolean) {
        if (!instantiated) return
        if (!isDisplaying) {
            if (destroy) {
                onDisappear()
                onDestroy()
                deflateLayout()
            }
            return
        }
        isDisplaying = false
        val hw = hostWidth().toFloat()
        val w = currentPanelWidth()
        val target = if (isAtRight()) hw else -w
        if (destroy) {
            onDisappear()
            onDestroy()
            animateX(target) { deflateLayout() }
        } else {
            animateX(target)
        }
    }

    /** Animáció nélküli azonnali eltűnés és megsemmisítés (a szerkesztő bezárásakor). */
    fun destroyNow() {
        if (!instantiated) return
        onDisappear()
        onDestroy()
        isDisplaying = false
        deflateLayout()
    }

    fun isAtRight(): Boolean {
        val o = outer ?: return false
        return o.x > hostWidth() / 2f
    }

    companion object {
        val COLOR_PANEL_BG: Int = Color.rgb(0x18, 0x18, 0x18)
    }
}

/** A Pojav `DefocusableScrollView` megfelelője: a fókuszált EditText-re nem görget. */
class EditorScrollView(context: Context) : ScrollView(context) {
    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean = false
}

/** Jobbra mutató nyíl a színválasztó sorok végén (20u). */
class ChevronView(context: Context, private val unit: Float) : View(context) {
    var color: Int = Color.WHITE

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = (20f * unit).roundToInt()
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(widthMeasureSpec) else s
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec) else s
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ControlsRenderer.drawChevron(canvas, width / 2f, height / 2f, 20f * unit, color)
    }
}

/**
 * A Pojav `EditControlSideDialog` másolata: a kijelölt gomb szerkesztőpanelje
 * (Name, Size, Mapping, Orientation, kapcsolók, színek, csúszkák, Visibility).
 * A mezők láthatósága a szerkesztett elem típusától függ (gomb, drawer,
 * sub-gomb, joystick).
 */
@SuppressLint("ViewConstructor")
class EditSidePanel(
    context: Context,
    host: ViewGroup,
    unit: Float,
    z: Float,
) : SlideDialogView(host, unit, z) {

    /** Értesítések a szerkesztő felé. */
    var onModified: (() -> Unit)? = null
    var onRelayoutNeeded: (() -> Unit)? = null
    var onPickBackground: ((ControlData) -> Unit)? = null
    var onPickStroke: ((ControlData) -> Unit)? = null

    private var currentlyEdited: TouchControlsView.Button? = null
    var internalChanges: Boolean = false

    private val px12 get() = 12f * unit
    private val px14 get() = 14f * unit

    private fun sizePx(v: Float): Int = (v * unit).roundToInt()

    private fun label(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER_VERTICAL
        isSingleLine = true
        setPadding(0, 0, sizePx(5f), 0)
    }

    private fun editText(hintText: String? = null, numberDecimal: Boolean = false): EditText = EditText(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, px14)
        setTextColor(Color.WHITE)
        setHintTextColor(0x99FFFFFF.toInt())
        gravity = Gravity.CENTER
        isSingleLine = true
        setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI)
        if (numberDecimal) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        else if (hintText != null) hint = hintText
        setPadding(0, 0, 0, 0)
    }

    // --- Mezők ---
    private lateinit var nameLabel: TextView
    private lateinit var nameEdit: EditText
    private lateinit var sizeLabel: TextView
    private lateinit var sizeRow: LinearLayout
    private lateinit var sizeX: TextView
    private lateinit var widthEdit: EditText
    private lateinit var heightEdit: EditText
    private lateinit var mappingLabel: TextView
    private lateinit var mappingGrid: LinearLayout
    private val mappingCells = arrayOfNulls<TextView>(4)
    private lateinit var orientationLabel: TextView
    private lateinit var orientationRow: LinearLayout
    private lateinit var orientationText: TextView
    private lateinit var toggleRow: LinearLayout
    private lateinit var toggleSwitch: PojavSwitch
    private lateinit var passRow: LinearLayout
    private lateinit var passSwitch: PojavSwitch
    private lateinit var swipeRow: LinearLayout
    private lateinit var swipeSwitch: PojavSwitch
    private lateinit var forwardRow: LinearLayout
    private lateinit var forwardSwitch: PojavSwitch
    private lateinit var absoluteRow: LinearLayout
    private lateinit var absoluteSwitch: PojavSwitch
    private lateinit var bgRow: LinearLayout
    private lateinit var strokeRow: LinearLayout
    private lateinit var strokeLabel: TextView
    private lateinit var strokeBar: PojavSeekBar
    private lateinit var strokePercent: TextView
    private lateinit var cornerLabel: TextView
    private lateinit var cornerBar: PojavSeekBar
    private lateinit var cornerPercent: TextView
    private lateinit var opacityLabel: TextView
    private lateinit var opacityBar: PojavSeekBar
    private lateinit var opacityPercent: TextView
    private lateinit var visibilityLabel: TextView
    private lateinit var inGameCheck: CheckBox
    private lateinit var inMenuCheck: CheckBox

    override fun createContent(scroll: ScrollView) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(sizePx(6f), sizePx(6f), sizePx(6f), sizePx(6f))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        scroll.addView(content)

        // --- Name ---
        nameLabel = label("Name")
        nameEdit = editText("Button Name")
        content.addView(nameLabel)
        content.addView(nameEdit, matchWrap())
        nameEdit.addTextChangedListener(textWatcher { s ->
            if (internalChanges) return@textWatcher
            val d = currentData() ?: return@textWatcher
            d.name = s
            onModified?.invoke()
            onRelayoutNeeded?.invoke()
        })

        // --- Size ---
        sizeLabel = label("Size")
        sizeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        widthEdit = editText(numberDecimal = true)
        sizeX = TextView(context).apply {
            text = "x"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px14)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(sizePx(4f), 0, sizePx(4f), 0)
        }
        heightEdit = editText(numberDecimal = true)
        sizeRow.addView(widthEdit, LinearLayout.LayoutParams(sizePx(134f), ViewGroup.LayoutParams.WRAP_CONTENT))
        sizeRow.addView(sizeX, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        sizeRow.addView(heightEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(sizeLabel)
        content.addView(sizeRow, matchWrap())

        widthEdit.addTextChangedListener(textWatcher { s ->
            if (internalChanges) return@textWatcher
            val d = currentData() ?: return@textWatcher
            val w = safeParseFloat(s)
            if (w >= 0f) {
                d.setWidthPx(w)
                if (d is ControlJoystickData) d.setHeightPx(w)
                onModified?.invoke()
                onRelayoutNeeded?.invoke()
            }
        })
        heightEdit.addTextChangedListener(textWatcher { s ->
            if (internalChanges) return@textWatcher
            val d = currentData() ?: return@textWatcher
            val h = safeParseFloat(s)
            if (h >= 0f) {
                d.setHeightPx(h)
                if (d is ControlJoystickData) d.setWidthPx(h)
                onModified?.invoke()
                onRelayoutNeeded?.invoke()
            }
        })

        // --- Mapping (2×2 rácsozat) ---
        mappingLabel = label("Mapping")
        mappingGrid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (rowIdx in 0 until 2) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (colIdx in 0 until 2) {
                val i = rowIdx * 2 + colIdx
                val cell = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, px14)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.MARQUEE
                    isClickable = true
                    isFocusable = true
                    setPadding(sizePx(2f), 0, sizePx(2f), 0)
                    setOnClickListener { openMappingDialog(i) }
                }
                mappingCells[i] = cell
                row.addView(cell, LinearLayout.LayoutParams(0, sizePx(30f), 1f))
            }
            mappingGrid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        content.addView(mappingLabel)
        content.addView(mappingGrid, matchWrap())

        // --- Orientation (csak drawer) ---
        orientationLabel = label("Orientation")
        orientationRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { openOrientationDialog() }
        }
        orientationText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px14)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isSingleLine = true
        }
        orientationRow.addView(orientationText, LinearLayout.LayoutParams(0, sizePx(30f), 1f))
        orientationRow.addView(ChevronView(context, unit), LinearLayout.LayoutParams(sizePx(20f), sizePx(30f)))
        content.addView(orientationLabel)
        content.addView(orientationRow, matchWrap())

        // --- Kapcsolós sorok ---
        toggleRow = switchRow("Toggleable", 0) { on -> setToggleValue(on) }
        toggleSwitch = toggleRow.getChildAt(1) as PojavSwitch
        passRow = switchRow("Mouse pass-thru", 1) { on -> setPassValue(on) }
        passSwitch = passRow.getChildAt(1) as PojavSwitch
        swipeRow = switchRow("Swipeable", 2) { on -> setSwipeValue(on) }
        swipeSwitch = swipeRow.getChildAt(1) as PojavSwitch
        forwardRow = switchRow("Forward lock", 3) { on -> setForwardValue(on) }
        forwardSwitch = forwardRow.getChildAt(1) as PojavSwitch
        absoluteRow = switchRow("Absolute finger tracking", 4) { on -> setAbsoluteValue(on) }
        absoluteSwitch = absoluteRow.getChildAt(1) as PojavSwitch
        content.addView(toggleRow, fixedHeight(36f))
        content.addView(passRow, fixedHeight(36f))
        content.addView(swipeRow, fixedHeight(36f))
        content.addView(forwardRow, fixedHeight(36f))
        content.addView(absoluteRow, fixedHeight(36f))

        // --- Szín sorok ---
        bgRow = colorRow("Background color") {
            currentData()?.let { onPickBackground?.invoke(it) }
        }
        strokeRow = colorRow("Stroke color") {
            currentData()?.let { onPickStroke?.invoke(it) }
        }
        content.addView(bgRow, fixedHeight(35f))
        content.addView(strokeRow, fixedHeight(35f))

        // --- Stroke width ---
        val strokeHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        strokeLabel = label("Stroke width")
        strokePercent = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        strokeHeader.addView(strokeLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        strokeHeader.addView(strokePercent, LinearLayout.LayoutParams(sizePx(50f), ViewGroup.LayoutParams.WRAP_CONTENT))
        strokeBar = PojavSeekBar(context, unit, 0, 100, 1, 0)
        content.addView(strokeHeader, matchWrap())
        content.addView(strokeBar, fixedHeight(36f))
        strokeBar.onValueChanged = { progress ->
            if (!internalChanges) {
                currentData()?.let { d ->
                    d.strokeWidth = progress / 10f
                    setPercentText(strokePercent, progress)
                    onModified?.invoke()
                    onRelayoutNeeded?.invoke()
                }
            }
        }

        // --- Corner radius ---
        val cornerHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cornerLabel = label("Corner radius")
        cornerPercent = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        cornerHeader.addView(cornerLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cornerHeader.addView(cornerPercent, LinearLayout.LayoutParams(sizePx(50f), ViewGroup.LayoutParams.WRAP_CONTENT))
        cornerBar = PojavSeekBar(context, unit, 0, 100, 1, 0)
        content.addView(cornerHeader, matchWrap())
        content.addView(cornerBar, fixedHeight(36f))
        cornerBar.onValueChanged = { progress ->
            if (!internalChanges) {
                currentData()?.let { d ->
                    d.cornerRadius = progress.toFloat()
                    setPercentText(cornerPercent, progress)
                    onModified?.invoke()
                    onRelayoutNeeded?.invoke()
                }
            }
        }

        // --- Button Opacity ---
        val opacityHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        opacityLabel = label("Button Opacity")
        opacityPercent = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        opacityHeader.addView(opacityLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        opacityHeader.addView(opacityPercent, LinearLayout.LayoutParams(sizePx(50f), ViewGroup.LayoutParams.WRAP_CONTENT))
        opacityBar = PojavSeekBar(context, unit, 0, 100, 1, 0)
        content.addView(opacityHeader, matchWrap())
        content.addView(opacityBar, fixedHeight(36f))
        opacityBar.onValueChanged = { progress ->
            if (!internalChanges) {
                currentData()?.let { d ->
                    d.opacity = progress / 100f
                    setPercentText(opacityPercent, progress)
                    onModified?.invoke()
                    onRelayoutNeeded?.invoke()
                }
            }
        }

        // --- Visibility ---
        visibilityLabel = TextView(context).apply {
            text = "Visibility"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            isSingleLine = true
            setOnClickListener(null)
        }
        inGameCheck = CheckBox(context).apply {
            text = "In-game"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                if (internalChanges) return@setOnCheckedChangeListener
                currentData()?.let { d ->
                    d.displayInGame = checked
                    onModified?.invoke()
                    onRelayoutNeeded?.invoke()
                }
            }
        }
        inMenuCheck = CheckBox(context).apply {
            text = "In menus"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                if (internalChanges) return@setOnCheckedChangeListener
                currentData()?.let { d ->
                    d.displayInMenu = checked
                    onModified?.invoke()
                    onRelayoutNeeded?.invoke()
                }
            }
        }
        content.addView(visibilityLabel, matchWrap())
        content.addView(inGameCheck, matchWrap())
        content.addView(inMenuCheck, matchWrap())
    }

    // --- Segédek ---

    private fun matchWrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun fixedHeight(u: Float): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, sizePx(u))

    private fun textWatcher(after: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = after(s?.toString() ?: "")
    }

    private fun switchRow(text: String, idx: Int, onToggle: (Boolean) -> Unit) : LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tv = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        val sw = PojavSwitch(context, unit)
        sw.onCheckedChanged = { on -> if (!internalChanges) onToggle(on) }
        row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw, LinearLayout.LayoutParams(sizePx(32f), sizePx(20f)))
        return row
    }

    private fun colorRow(text: String, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { onClick() }
        }
        val tv = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px12)
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(ChevronView(context, unit), LinearLayout.LayoutParams(sizePx(20f), sizePx(20f)))
        return row
    }

    private fun setPercentText(tv: TextView, progress: Int) {
        tv.text = "$progress%"
    }

    private fun safeParseFloat(s: String): Float = try {
        s.toFloat()
    } catch (_: NumberFormatException) {
        -1f
    }

    private fun currentData(): ControlData? = currentlyEdited?.data

    private fun currentJoystick(): ControlJoystickData? =
        (currentlyEdited?.data as? ControlJoystickData)

    // --- Kapcsolók ---

    private fun setToggleValue(on: Boolean) {
        if (internalChanges) return
        currentData()?.let { it.isToggle = on; onModified?.invoke(); onRelayoutNeeded?.invoke() }
    }
    private fun setPassValue(on: Boolean) {
        if (internalChanges) return
        currentData()?.let { it.passThruEnabled = on; onModified?.invoke(); onRelayoutNeeded?.invoke() }
    }
    private fun setSwipeValue(on: Boolean) {
        if (internalChanges) return
        currentData()?.let { it.isSwipeable = on; onModified?.invoke(); onRelayoutNeeded?.invoke() }
    }
    private fun setForwardValue(on: Boolean) {
        if (internalChanges) return
        currentJoystick()?.let { it.forwardLock = on; onModified?.invoke(); onRelayoutNeeded?.invoke() }
    }
    private fun setAbsoluteValue(on: Boolean) {
        if (internalChanges) return
        currentJoystick()?.let { it.absolute = on; onModified?.invoke(); onRelayoutNeeded?.invoke() }
    }

    // --- Betöltés ---

    /** A kijelölt elem beállításainak betöltése (Pojav `loadEditValues`). */
    fun loadFor(b: TouchControlsView.Button) {
        currentlyEdited = b
        internalChanges = true
        try {
            when (b.kind) {
                TouchControlsView.Kind.DRAWER -> loadDrawerValues(b.drawerData!!)
                TouchControlsView.Kind.JOYSTICK -> loadJoystickValues(b.joystickData!!)
                TouchControlsView.Kind.SUB -> loadSubButtonValues(b.data, b.drawerData!!.orientation)
                TouchControlsView.Kind.BUTTON -> loadValues(b.data)
            }
        } finally {
            internalChanges = false
        }
    }

    private fun setDefaultVisibilitySetting() {
        for (i in 0 until contentChildCount()) showChild(i, true)
        orientationText.visibility = View.VISIBLE
    }

    private fun contentChildCount(): Int {
        val sv = scroll ?: return 0
        val c = sv.getChildAt(0) as? ViewGroup ?: return 0
        return c.childCount
    }

    private fun showChild(i: Int, visible: Boolean) {
        val sv = scroll ?: return
        val c = sv.getChildAt(0) as? ViewGroup ?: return
        if (i < c.childCount) c.getChildAt(i).visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun showView(v: View, visible: Boolean) {
        v.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun loadValues(data: ControlData) {
        setDefaultVisibilitySetting()
        showView(orientationLabel, false)
        showView(orientationRow, false)
        showView(forwardRow, false)
        showView(absoluteRow, false)

        nameEdit.setText(data.name)
        widthEdit.setText(data.widthPx.toString())
        heightEdit.setText(data.heightPx.toString())

        val alpha = (data.opacity * 100f).toInt().coerceIn(0, 100)
        val stroke = ((data.strokeWidth * 10f).toInt()).coerceIn(0, 100)
        val corner = data.cornerRadius.toInt().coerceIn(0, 100)
        opacityBar.value = alpha
        strokeBar.value = stroke
        cornerBar.value = corner
        setPercentText(opacityPercent, alpha)
        setPercentText(strokePercent, stroke)
        setPercentText(cornerPercent, corner)

        toggleSwitch.checked = data.isToggle
        passSwitch.checked = data.passThruEnabled
        swipeSwitch.checked = data.isSwipeable

        inGameCheck.isChecked = data.displayInGame
        inMenuCheck.isChecked = data.displayInMenu

        refreshMappingLabels()
    }

    private fun loadDrawerValues(dd: ControlDrawerData) {
        loadValues(dd.properties)
        showView(orientationLabel, true)
        showView(orientationRow, true)
        orientationText.text = dd.orientation.name
        showView(mappingLabel, false)
        showView(mappingGrid, false)
        showView(swipeRow, false)
        showView(passRow, false)
        showView(toggleRow, false)
    }

    private fun loadJoystickValues(jd: ControlJoystickData) {
        loadValues(jd)
        showView(mappingLabel, false)
        showView(mappingGrid, false)
        showView(nameLabel, false)
        showView(nameEdit, false)
        showView(cornerLabel, false)
        showView(cornerBar, false)
        showView(cornerPercent, false)
        showView(swipeRow, false)
        showView(passRow, false)
        showView(toggleRow, false)
        showView(forwardRow, true)
        forwardSwitch.checked = jd.forwardLock
        showView(absoluteRow, true)
        absoluteSwitch.checked = jd.absolute
    }

    private fun loadSubButtonValues(data: ControlData, drawerOrientation: ControlDrawerData.Orientation) {
        loadValues(data)
        if (drawerOrientation != ControlDrawerData.Orientation.FREE) {
            showView(sizeLabel, false)
            showView(sizeX, false)
            showView(widthEdit, false)
            showView(heightEdit, false)
        }
        showView(visibilityLabel, false)
        showView(inMenuCheck, false)
        showView(inGameCheck, false)
    }

    private fun refreshMappingLabels() {
        val d = currentData() ?: return
        for (i in 0 until 4) {
            val pos = KeycodeList.positionOf(d.keycodes[i])
            mappingCells[i]?.text = KeycodeList.labels.getOrElse(pos) { "" }
        }
    }

    /** A méret mezők frissítése a handle-húzás után (a felhasználó gépelése nélkül). */
    fun updateSizeFromData() {
        val d = currentData() ?: return
        internalChanges = true
        try {
            val w = d.widthPx
            val h = d.heightPx
            if (safeParseFloat(widthEdit.text.toString()) != w) widthEdit.setText(w.toString())
            if (safeParseFloat(heightEdit.text.toString()) != h) heightEdit.setText(h.toString())
        } finally {
            internalChanges = false
        }
    }

    // --- Dialógusok ---

    private fun openMappingDialog(index: Int) {
        val d = currentData() ?: return
        val labels = KeycodeList.labels.toTypedArray()
        val checked = KeycodeList.positionOf(d.keycodes[index]).coerceIn(0, labels.size - 1)
        AlertDialog.Builder(context)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                d.keycodes[index] = KeycodeList.valueAt(which)
                refreshMappingLabels()
                onModified?.invoke()
                onRelayoutNeeded?.invoke()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openOrientationDialog() {
        val dd = currentlyEdited?.drawerData ?: return
        val orientations = ControlDrawerData.getOrientations()
        val labels = orientations.map { it.name }.toTypedArray()
        val checked = ControlDrawerData.orientationToInt(dd.orientation)
        AlertDialog.Builder(context)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val o = ControlDrawerData.intToOrientation(which) ?: return@setSingleChoiceItems
                dd.orientation = o
                orientationText.text = o.name
                onModified?.invoke()
                onRelayoutNeeded?.invoke()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

// =====================================================================
// Színválasztó (a Pojav ColorSelector és nézeteinek másolata)
// =====================================================================

private val checkerPaint = Paint()

/** Kockás átlátszóság-háttér: 10u négyzetek #FFFFFF / #CCCCCC. */
internal fun drawCheckerboard(canvas: Canvas, w: Int, h: Int, unit: Float) {
    if (w <= 0 || h <= 0) return
    val sq = (10f * unit).roundToInt().coerceAtLeast(1)
    val white = Color.WHITE
    val grey = Color.rgb(0xCC, 0xCC, 0xCC)
    var y = 0
    var row = 0
    while (y < h) {
        var x = 0
        var col = row
        val y2 = (y + sq).coerceAtMost(h).toFloat()
        while (x < w) {
            checkerPaint.color = if (col and 1 == 0) white else grey
            canvas.drawRect(x.toFloat(), y.toFloat(), (x + sq).coerceAtMost(w).toFloat(), y2, checkerPaint)
            x += sq
            col++
        }
        y += sq
        row++
    }
}

/** Telítettség / fényerő négyszög (a Pojav `SVRectangleView` másolata). */
class SvRectView(context: Context, private val unit: Float) : View(context) {
    var onLumInt: ((Float, Float) -> Unit)? = null

    private val colorPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val pointerPaint = Paint().apply {
        color = Color.BLACK
        strokeWidth = 3f * unit
    }
    private val pointerSize = 6f * unit
    private var bitmap: Bitmap? = null
    private var fingerX = 0f
    private var fingerY = 0f
    private var wInv = 1f
    private var hInv = 1f
    private val viewSize = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewSize.set(0f, 0f, w.toFloat(), h.toFloat())
        wInv = if (w > 0) 1f / w else 1f
        hInv = if (h > 0) 1f / h else 1f
        if (w > 0 && h > 0) regenerateRectangle(w, h)
    }

    private fun regenerateRectangle(w: Int, h: Int) {
        val old = bitmap
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap = bmp
        old?.recycle()
        val rectPaint = Paint()
        val c = Canvas(bmp)
        val h2 = h / 2f
        val w2 = w / 2f
        rectPaint.shader = LinearGradient(0f, h2, w.toFloat(), h2, Color.WHITE, 0, Shader.TileMode.CLAMP)
        c.drawRect(viewSize, rectPaint)
        rectPaint.shader = LinearGradient(w2, 0f, w2, h.toFloat(), Color.BLACK, 0, Shader.TileMode.CLAMP)
        c.drawRect(viewSize, rectPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        fingerX = (event.x * wInv).coerceIn(0f, 1f)
        fingerY = (event.y * hInv).coerceIn(0f, 1f)
        onLumInt?.invoke(fingerY, fingerX)
        invalidate()
        return true
    }

    fun setLuminosityIntensity(luminosity: Float, intensity: Float) {
        fingerX = intensity
        fingerY = luminosity
        invalidate()
    }

    fun setColor(color: Int, invalidateNow: Boolean) {
        colorPaint.color = color
        if (invalidateNow) invalidate()
    }

    private fun drawPointer(canvas: Canvas, x: Float, y: Float) {
        canvas.drawLine(pointerSize * 2 + x, y, pointerSize + x, y, pointerPaint)
        canvas.drawLine(x - pointerSize * 2, y, x - pointerSize, y, pointerPaint)
        canvas.drawLine(x, pointerSize * 2 + y, x, pointerSize + y, pointerPaint)
        canvas.drawLine(x, y - pointerSize * 2, x, y - pointerSize, pointerPaint)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(viewSize, colorPaint)
        bitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        drawPointer(canvas, viewSize.right * fingerX, viewSize.bottom * fingerY)
    }
}

/** Átlátszóság csík (a Pojav `AlphaView` másolata). */
class AlphaStripView(context: Context, private val unit: Float) : View(context) {
    var onAlpha: ((Int) -> Unit)? = null

    private val shaderPaint = Paint()
    private val blackPaint = Paint().apply {
        color = Color.BLACK
        strokeWidth = 3f * unit
    }
    private val viewSize = RectF()
    private var selectedAlpha = 0
    private var alphaDiv = 0f
    private var screenDiv = 0f
    private var widthThird = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        selectedAlpha = (alphaDiv * event.y).coerceIn(0f, 255f).toInt()
        onAlpha?.invoke(selectedAlpha)
        invalidate()
        return true
    }

    fun setAlphaValue(alpha: Int) {
        selectedAlpha = alpha
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewSize.set(0f, 0f, w.toFloat(), h.toFloat())
        if (h > 0) {
            shaderPaint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0, Color.WHITE, Shader.TileMode.REPEAT)
            alphaDiv = 255f / h
            screenDiv = h / 255f
        }
        widthThird = w / 3f
    }

    override fun onDraw(canvas: Canvas) {
        drawCheckerboard(canvas, width, height, unit)
        canvas.drawRect(viewSize, shaderPaint)
        val linePos = selectedAlpha * screenDiv
        canvas.drawLine(0f, linePos, widthThird, linePos, blackPaint)
        canvas.drawLine(widthThird * 2, linePos, width.toFloat(), linePos, blackPaint)
    }
}

/** Színárnyalat csík (a Pojav `HueView` másolata). */
class HueStripView(context: Context, private val unit: Float) : View(context) {
    var onHue: ((Float) -> Unit)? = null

    private val blackPaint = Paint().apply {
        color = Color.BLACK
        strokeWidth = 3f * unit
    }
    private var gamma: Bitmap? = null
    private var selectedHue = 0f
    private var heightHueRatio = 0f
    private var hueHeightRatio = 0f
    private var w = 0f
    private var wThird = 0f

    fun setHue(hue: Float) {
        selectedHue = hue
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        selectedHue = event.y * heightHueRatio
        invalidate()
        onHue?.invoke(selectedHue)
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        this.w = w.toFloat()
        wThird = w / 3f
        regenerateGamma(w, h)
    }

    private fun regenerateGamma(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val old = gamma
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        gamma = bmp
        old?.recycle()
        val paint = Paint()
        val c = Canvas(bmp)
        heightHueRatio = 360f / height
        hueHeightRatio = height / 360f
        val hsv = floatArrayOf(0f, 1f, 1f)
        var i = 0f
        while (i < height) {
            hsv[0] = i * heightHueRatio
            paint.color = Color.HSVToColor(hsv)
            c.drawLine(0f, i, width.toFloat(), i, paint)
            i += 1f
        }
    }

    override fun onDraw(canvas: Canvas) {
        gamma?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        val linePos = selectedHue * hueHeightRatio
        canvas.drawLine(0f, linePos, wThird, linePos, blackPaint)
        canvas.drawLine(wThird * 2, linePos, w, linePos, blackPaint)
    }
}

/** Előnézet: fent a tömör, lent az eredeti átlátszóságú szín (Pojav `ColorSideBySideView`). */
class ColorPreviewView(context: Context, private val unit: Float) : View(context) {
    private val paint = Paint()
    private var color = 0
    private var opaqueColor = 0
    private var halfHeight = 0f

    fun setColor(c: Int) {
        color = c
        opaqueColor = c or 0xFF000000.toInt()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        halfHeight = h / 2f
    }

    override fun onDraw(canvas: Canvas) {
        drawCheckerboard(canvas, width, height, unit)
        paint.color = opaqueColor
        canvas.drawRect(0f, 0f, width.toFloat(), halfHeight, paint)
        paint.color = color
        canvas.drawRect(0f, halfHeight, width.toFloat(), height.toFloat(), paint)
    }
}

/**
 * A színválasztó panel tartalma (a Pojav `dialog_color_selector.xml`
 * ConstraintLayout-jának kézi elrendezése): bal oldalon a telítettség/fényerő
 * négyszög, alatta az előnézet és a hex mező, jobb szélén az alpha és a hue
 * csík a teljes magasságban.
 */
class ColorSelectorBody(
    context: Context,
    private val unit: Float,
    private val sv: View,
    private val preview: View,
    private val hex: View,
    private val alpha: View,
    private val hue: View,
) : ViewGroup(context) {

    private val pad = (6f * unit).roundToInt()

    init {
        addView(sv)
        addView(preview)
        addView(hex)
        addView(alpha)
        addView(hue)
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            (288f * unit).roundToInt()
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val innerW = (w - 2 * pad).coerceAtLeast(1)
        val leftW = (innerW - (66f * unit).roundToInt()).coerceAtLeast(1)
        val svH = (150f * unit).roundToInt()
        val previewH = (94f * unit).roundToInt()
        val gap = (8f * unit).roundToInt()
        val stripW = (25f * unit).roundToInt()

        sv.measure(
            MeasureSpec.makeMeasureSpec(leftW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(svH, MeasureSpec.EXACTLY),
        )
        preview.measure(
            MeasureSpec.makeMeasureSpec(leftW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(previewH, MeasureSpec.EXACTLY),
        )
        hex.measure(
            MeasureSpec.makeMeasureSpec(leftW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val hexH = maxOf(hex.measuredHeight, (48f * unit).roundToInt())

        val contentH = pad + svH + gap + previewH + hexH + pad
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            maxOf(MeasureSpec.getSize(heightMeasureSpec), contentH)
        } else {
            contentH
        }
        val innerH = (h - 2 * pad).coerceAtLeast(1)

        alpha.measure(
            MeasureSpec.makeMeasureSpec(stripW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(innerH, MeasureSpec.EXACTLY),
        )
        hue.measure(
            MeasureSpec.makeMeasureSpec(stripW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(innerH, MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val innerW = (r - l - 2 * pad).coerceAtLeast(1)
        val leftW = sv.measuredWidth
        val svH = sv.measuredHeight
        val previewH = preview.measuredHeight
        val gap = (8f * unit).roundToInt()
        val hexH = maxOf(hex.measuredHeight, (48f * unit).roundToInt())
        val stripW = (25f * unit).roundToInt()
        val innerH = (b - t - 2 * pad).coerceAtLeast(1)

        val left = pad
        val svTop = pad
        val previewTop = svTop + svH + gap
        val hexTop = previewTop + previewH
        sv.layout(left, svTop, left + leftW, svTop + svH)
        preview.layout(left, previewTop, left + leftW, previewTop + previewH)
        hex.layout(left, hexTop, left + leftW, hexTop + hexH)

        val hueLeft = pad + innerW - stripW
        val alphaLeft = hueLeft - (8f * unit).roundToInt() - stripW
        alpha.layout(alphaLeft, pad, alphaLeft + stripW, pad + innerH)
        hue.layout(hueLeft, pad, hueLeft + stripW, pad + innerH)
    }
}

/**
 * A Pojav `ColorSelector` másolata: oldalról beúszó színválasztó panel.
 * A [show] megjeleníti és a megadott színre állítja; minden változásnál
 * (négyszög, hue, alpha, hex) a [onColorSelected] hívódik.
 */
class ColorSelectorPanel(
    context: Context,
    host: ViewGroup,
    unit: Float,
    z: Float,
) : SlideDialogView(host, unit, z) {

    var onColorSelected: ((Int) -> Unit)? = null

    var color: Int = Color.RED
        private set

    private lateinit var svView: SvRectView
    private lateinit var previewView: ColorPreviewView
    private lateinit var hexEdit: EditText
    private lateinit var alphaStrip: AlphaStripView
    private lateinit var hueStrip: HueStripView
    private var textColors: ColorStateList? = null

    private val hueTemplate = floatArrayOf(0f, 1f, 1f)
    private val hsvSelected = floatArrayOf(360f, 1f, 1f)
    private var alphaSelected = 0xFF
    private var alphaEnabled = true
    private var watch = true

    override fun createContent(scroll: ScrollView) {
        val c = context
        watch = true
        svView = SvRectView(c, unit)
        previewView = ColorPreviewView(c, unit)
        hexEdit = EditText(c).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 14f * unit)
            setTextColor(Color.WHITE)
            setHintTextColor(0x99FFFFFF.toInt())
            hint = "FFFF0000"
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            minHeight = (48f * unit).roundToInt()
            inputType = InputType.TYPE_CLASS_TEXT
            setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI)
            isSingleLine = true
            setPadding(0, 0, 0, 0)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        alphaStrip = AlphaStripView(c, unit)
        hueStrip = HueStripView(c, unit)

        val body = ColorSelectorBody(c, unit, svView, previewView, hexEdit, alphaStrip, hueStrip)
        scroll.addView(
            body,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        // Pojav: a kezdő (piros) szín beállítása még a listenerek előtt.
        runColor(Color.RED)

        hueStrip.onHue = { h -> onHue(h) }
        svView.onLumInt = { lum, int -> onLumInt(lum, int) }
        alphaStrip.onAlpha = { a -> onAlpha(a) }
        hexEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = onHexChanged(s?.toString() ?: "")
        })
        textColors = hexEdit.textColors
        alphaStrip.visibility = if (alphaEnabled) View.VISIBLE else View.GONE
    }

    /** Megjelenítés a megadott oldalról, a [previousColor] színre állítva. */
    fun show(fromRight: Boolean, previousColor: Int) {
        appear(fromRight)
        runColor(previousColor)
        dispatchColorChange()
    }

    /** Az alpha csík láthatósága (background: igen, stroke: nem). */
    fun setAlphaEnabled(enabled: Boolean) {
        alphaEnabled = enabled
        if (::alphaStrip.isInitialized) {
            alphaStrip.visibility = if (enabled) View.VISIBLE else View.GONE
            alphaStrip.setAlphaValue(255)
        }
    }

    private fun runColor(color: Int) {
        Color.RGBToHSV(Color.red(color), Color.green(color), Color.blue(color), hsvSelected)
        hueTemplate[0] = hsvSelected[0]
        hueStrip.setHue(hsvSelected[0])
        svView.setColor(Color.HSVToColor(hueTemplate), false)
        svView.setLuminosityIntensity(hsvSelected[2], hsvSelected[1])
        alphaSelected = Color.alpha(color)
        alphaStrip.setAlphaValue(if (alphaEnabled) alphaSelected else 255)
        previewView.setColor(color)
    }

    private fun dispatchColorChange() {
        val c = Color.HSVToColor(alphaSelected, hsvSelected)
        color = c
        previewView.setColor(c)
        watch = false
        hexEdit.setText(String.format(Locale.US, "%08X", c))
        // A programozott beallitas ne hagyja pirosan a hex mezot (pl. korabbi
        // ervenytelen beiras utan).
        textColors?.let { hexEdit.setTextColor(it) }
        onColorSelected?.invoke(c)
    }

    private fun onHue(hue: Float) {
        hsvSelected[0] = hue
        hueTemplate[0] = hue
        svView.setColor(Color.HSVToColor(hueTemplate), true)
        dispatchColorChange()
    }

    private fun onLumInt(lum: Float, int: Float) {
        hsvSelected[1] = int
        hsvSelected[2] = lum
        dispatchColorChange()
    }

    private fun onAlpha(a: Int) {
        alphaSelected = a
        dispatchColorChange()
    }

    private fun onHexChanged(s: String) {
        if (!watch) {
            watch = true
            return
        }
        try {
            // Long, hogy a 8 jegyű, FFFF0000-hoz hasonló értékek is elférjenek
            // (a Pojav Integer.parseInt-ja itt kivételt dobna).
            val parsed = java.lang.Long.parseLong(s, 16)
            if (parsed < 0L || parsed > 0xFFFFFFFFL) throw NumberFormatException()
            hexEdit.setTextColor(textColors)
            runColor(parsed.toInt())
            // Szándékos eltérés a Pojavtól: a hex azonnal érvényesül és a
            // color listener is hívódik (Pojavban csak a következő húzásra).
            dispatchColorChange()
        } catch (_: NumberFormatException) {
            hexEdit.setTextColor(Color.RED)
        }
    }
}
