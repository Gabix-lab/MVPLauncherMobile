package me.gabix.mvplauncher

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.RectF
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A szerkesztő vászna: a HUD-dal azonos [TouchControlsView] (ugyanaz a
 * rajzolás és relayout), de a relayout után értesíti a szerkesztőt, hogy a
 * fogantyút és az action row-t a gomb új helyére/szélességére igazítsa
 * (a Pojav ControlLayout "onLayouted" viselkedése).
 */
class EditorCanvasView(context: Context) : TouchControlsView(context) {
    var onRelayouted: (() -> Unit)? = null

    public override fun relayout() {
        super.relayout()
        onRelayouted?.invoke()
    }

    /** Relayout + újrarajzolás (a Pojav `refreshLayout` mintájára). */
    fun refreshLayout() {
        relayout()
        invalidate()
    }
}

/** A Pojav `ControlHandleView` másolata: 22u-s átméretező fogantyú. */
@SuppressLint("ViewConstructor")
class EditorHandleView(context: Context, private val unit: Float) : View(context) {
    private val rect = RectF()

    init {
        visibility = View.GONE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        ControlsRenderer.drawHandle(canvas, rect)
    }

    fun show() {
        visibility = View.VISIBLE
    }

    fun hide() {
        visibility = View.GONE
    }
}

/**
 * A Pojav `ActionRow` másolata: a kijelölt elem körül lebegő műveletsor
 * (Delete / Clone / Add sub-button), 40u magas, fekvő, 3 egyenlő súlyú gombbal.
 */
@SuppressLint("ViewConstructor")
class ActionRowView(
    context: Context,
    unit: Float,
    private val onDeleteClick: () -> Unit,
    private val onCloneClick: () -> Unit,
    private val onAddSubClick: () -> Unit,
) : LinearLayout(context) {

    private val deleteButton = Button(context)
    private val cloneButton = Button(context)
    private val addSubButton = Button(context)
    private var followed: TouchControlsView.Button? = null

    init {
        orientation = HORIZONTAL
        translationZ = 11f
        elevation = 5f
        visibility = View.GONE

        val minW = (40f * unit).roundToInt()
        val padH = (12f * unit).roundToInt()
        val textPx = 12f * unit
        setupButton(deleteButton, "Delete", true, minW, padH, textPx)
        setupButton(cloneButton, "Clone", true, minW, padH, textPx)
        setupButton(addSubButton, "Add sub-button", false, minW, padH, textPx)

        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        addView(deleteButton, lp)
        addView(cloneButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        addView(addSubButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        deleteButton.setOnClickListener { onDeleteClick() }
        cloneButton.setOnClickListener { onCloneClick() }
        addSubButton.setOnClickListener { onAddSubClick() }
    }

    private fun setupButton(
        b: Button,
        text: String,
        allCaps: Boolean,
        minW: Int,
        padH: Int,
        textPx: Float,
    ) {
        b.text = text
        b.isAllCaps = allCaps
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx)
        b.setTextColor(Color.WHITE)
        b.setPadding(padH, 0, padH, 0)
        b.minWidth = minW
        b.visibility = View.GONE
    }

    /** A követett elem beállítása (a Pojav `setFollowedButton` mintájára). */
    fun setFollowedButton(b: TouchControlsView.Button?) {
        followed = b
        deleteButton.visibility = if (b != null) View.VISIBLE else View.GONE
        cloneButton.visibility = if (b != null) View.VISIBLE else View.GONE
        addSubButton.visibility =
            if (b != null && b.kind == TouchControlsView.Kind.DRAWER) View.VISIBLE else View.GONE
        visibility = if (b != null) View.VISIBLE else View.GONE
    }

    fun clearFollowedButton() {
        setFollowedButton(null)
    }

    fun hasFollowed(): Boolean = followed != null
}

/**
 * A PojavLauncher "Custom controls" képernyőjének másolata: teljes képernyős
 * szerkesztő a HUD fölött (#181818 háttér), a Pojav `ControlLayout` +
 * `CustomControlsActivity` viselkedésével.
 *
 * Gyerekek Z szerint: [canvas] (a HUD-bal azonos rajzolás, minden elem
 * látható), jobbra igazított tipp szöveg, fent középen a fogaskerék
 * ([DrawerPullButtonView], menü), [EditSidePanel] (10), [EditorHandleView]
 * (10.5), [ActionRowView] (11), [ColorSelectorPanel] (11) és a menü (100).
 */
@SuppressLint("ViewConstructor")
class ControlEditorView(
    context: Context,
    private val unit: Float,
    private val onExit: () -> Unit,
) : FrameLayout(context) {

    // --- Állapot ---
    private var layout: CustomControls? = null
    private var fileName: String = ControlMaps.DEFAULT_NAME
    private var modified: Boolean = false
    private var selected: TouchControlsView.Button? = null

    private var dragNode: TouchControlsView.Button? = null
    private var canTriggerLongClick: Boolean = false
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var activePointerId: Int = INVALID_POINTER
    private var handleXOff: Float = 0f
    private var handleYOff: Float = 0f
    private var imeVisible: Boolean = false
    private var suppressColorCallback: Boolean = false

    // --- Nézetek ---
    private val canvas = EditorCanvasView(context)
    private val hintView = TextView(context)
    private val drawerPull = DrawerPullButtonView(context, unit)
    private val exitButton = TextView(context)
    private val sidePanel = EditSidePanel(context, this, unit, 10f)
    private val colorPanel = ColorSelectorPanel(context, this, unit, 11f)
    private val handle = EditorHandleView(context, unit)
    private val actionRow = ActionRowView(context, unit, ::deleteSelected, ::cloneSelected, ::addSubButton)
    private val menuHost = FrameLayout(context)

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        positionHandle()
        positionActionRow()
        positionExitButton()
        true
    }

    @SuppressLint("ClickableViewAccessibility")
    private val handleTouchListener = OnTouchListener { v, ev ->
        val b = selected
        if (b == null) return@OnTouchListener false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handleXOff = ev.x
                handleYOff = ev.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isNonFreeSub(b)) {
                    val left = b.rect.left
                    val top = b.rect.top
                    val minSize = 1f * unit
                    val newX = max(v.x + ev.x - handleXOff, left + minSize)
                    val newY = max(v.y + ev.y - handleYOff, top + minSize)
                    b.data.setWidthPx(newX - left)
                    b.data.setHeightPx(newY - top)
                    b.data.dynamicX = DynamicPos.generateX(left, b.data.widthPx, canvas.width)
                    b.data.dynamicY = DynamicPos.generateY(top, b.data.heightPx, canvas.height)
                    // A refreshLayout -> relayout -> onRelayouted a fogantyút is
                    // az új (rect.right, rect.bottom) pontra teszi.
                    canvas.refreshLayout()
                    sidePanel.updateSizeFromData()
                    markModified()
                }
            }
        }
        true
    }

    init {
        setBackgroundColor(Color.rgb(0x18, 0x18, 0x18))

        // --- Vászon ---
        canvas.onRelayouted = { positionHandle() }
        canvas.setOnTouchListener { _, ev ->
            handleCanvasTouch(ev)
            true
        }
        addView(canvas, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // --- Tipp szöveg (jobb felül) ---
        hintView.text = HINT_TEXT
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12f * unit)
        hintView.setTextColor(Color.WHITE)
        hintView.isClickable = false
        hintView.isFocusable = false
        hintView.setPadding(0, dp(8f), dp(8f), 0)
        addView(
            hintView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END),
        )

        // --- Fent középen a fogaskerék (menü) ---
        drawerPull.translationZ = 10f
        drawerPull.setOnClickListener { openMenu() }
        addView(
            drawerPull,
            LayoutParams(dp(40f), dp(20f), Gravity.TOP or Gravity.CENTER_HORIZONTAL),
        )

        // --- Kilépés gomb (a fogaskerék mellett, mindig látható) ---
        exitButton.text = "Exit"
        exitButton.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12f * unit)
        exitButton.setTextColor(Color.WHITE)
        exitButton.gravity = Gravity.CENTER
        exitButton.isClickable = true
        exitButton.isFocusable = false
        exitButton.setPadding(dp(10f), 0, dp(10f), 0)
        exitButton.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 4f * unit
            setColor(Color.rgb(0x42, 0x42, 0x42))
        }
        exitButton.translationZ = 10f
        exitButton.setOnClickListener {
            hideSoftKeyboardQuiet()
            askToExit()
        }
        addView(exitButton, LayoutParams(dp(54f), dp(20f)))

        // --- Oldalpanel és színválasztó ---
        sidePanel.onModified = { markModified() }
        sidePanel.onRelayoutNeeded = { canvas.refreshLayout() }
        sidePanel.onPickBackground = { data -> openColorPicker(data, true) }
        sidePanel.onPickStroke = { data -> openColorPicker(data, false) }

        // --- Átméretező fogantyú ---
        handle.visibility = View.GONE
        handle.setOnTouchListener(handleTouchListener)
        addView(
            handle,
            LayoutParams(dp(22f), dp(22f)).apply { translationZ = 10.5f },
        )

        // --- Műveletsor ---
        actionRow.visibility = View.GONE
        addView(actionRow, LayoutParams(LayoutParams.WRAP_CONTENT, dp(40f)))

        // --- Menü ---
        buildMenu()
        addView(menuHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // --- IME figyelése (a háttér-koppintás először a billentyűzetet zárja) ---
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("NewApi")
            setOnApplyWindowInsetsListener { _, insets ->
                imeVisible = insets.isVisible(WindowInsets.Type.ime())
                insets
            }
        } else {
            viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
                if (newFocus is EditText) {
                    imeVisible = true
                } else if (newFocus == null) {
                    postDelayed({ imeVisible = false }, 30L)
                }
            }
        }

        canvas.viewTreeObserver.addOnPreDrawListener(preDrawListener)
    }

    private fun dp(v: Float): Int = (v * unit).roundToInt()

    // --- Megnyitás / bezárás ---

    /** A szerkesztő megnyitása: az aktív (default) térkép betöltése. */
    fun open() {
        val ctx = context
        ControlMaps.ensureDefault(ctx)
        val lay = ControlMaps.loadActive(ctx)
        layout = lay
        fileName = ControlMaps.defaultMapName(ctx)
        modified = false
        cleanupEditWindowNow()
        closeMenu()
        selected = null
        dragNode = null
        activePointerId = INVALID_POINTER
        imeVisible = false
        canvas.load(lay, true)
        visibility = View.VISIBLE
        requestFocus()
    }

    /** A szerkesztő azonnali bezárása (a HUD újratöltését a GameActivity végzi). */
    fun close() {
        cleanupEditWindowNow()
        closeMenu()
        hideSoftKeyboardQuiet()
        imeVisible = false
        selected = null
        dragNode = null
        activePointerId = INVALID_POINTER
        visibility = View.GONE
    }

    private fun cleanupEditWindowNow() {
        sidePanel.destroyNow()
        colorPanel.destroyNow()
        actionRow.clearFollowedButton()
        handle.hide()
    }

    private fun markModified() {
        modified = true
    }

    // --- Menü (a Pojav CustomControlsActivity drawer-listája) ---

    private fun buildMenu() {
        menuHost.visibility = View.GONE
        menuHost.isClickable = true
        menuHost.setBackgroundColor(Color.TRANSPARENT)
        menuHost.translationZ = 100f
        menuHost.setOnClickListener { closeMenu() }

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(0x42, 0x42, 0x42))
            isClickable = true
            setOnClickListener { /* a panelen belüli koppintás nem zár */ }
        }
        val entries: List<Pair<String, () -> Unit>> = listOf(
            "Add button" to { addButton() },
            "Add button drawer" to { addDrawer() },
            "Add joystick" to { addJoystick() },
            "Load" to { openLoadDialog() },
            "Save" to { openSaveDialog(false) },
            "Select default controlmap" to { openDefaultDialog() },
            "Export controlmap" to { exportControlmap() },
        )
        val padH = dp(16f)
        val minH = dp(48f)
        for ((label, action) in entries) {
            val row = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 12f * unit)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER_VERTICAL
                isSingleLine = true
                minHeight = minH
                setPadding(padH, 0, padH, 0)
                isClickable = true
                setOnClickListener {
                    closeMenu()
                    action()
                }
            }
            panel.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        menuHost.addView(
            panel,
            LayoutParams(dp(200f), LayoutParams.MATCH_PARENT, Gravity.END),
        )
    }

    private fun openMenu() {
        menuHost.visibility = View.VISIBLE
    }

    private fun closeMenu() {
        menuHost.visibility = View.GONE
    }

    // --- Szerkesztő ablak (oldalpanel, színválasztó, handle, action row) ---

    /**
     * A Pojav `ControlLayout.editControlButton`: a kijelölt elem paneljének
     * megjelenítése a megfelelő oldalról (a bal félen lévő elem → jobb panel),
     * az értékek betöltése, a színválasztó elrejtése, a fogantyú beállítása.
     */
    private fun selectNode(b: TouchControlsView.Button) {
        selected = b
        val fromRight = b.rect.centerX() < canvas.width / 2f
        sidePanel.appear(fromRight)
        sidePanel.loadFor(b)
        colorPanel.disappear(false)
        if (isNonFreeSub(b)) {
            handle.hide()
        } else {
            handle.show()
            handle.x = b.rect.right
            handle.y = b.rect.bottom
        }
        actionRow.setFollowedButton(b)
        positionActionRow()
    }

    /** A panel átsvájolása, ha a húzott elem átkerül a képernyő másik felére. */
    private fun adaptPanelPosition() {
        val b = selected ?: return
        if (!sidePanel.isDisplaying) return
        val fromRight = b.rect.centerX() < canvas.width / 2f
        sidePanel.appear(fromRight)
        if (colorPanel.isDisplaying) {
            // Pojav: a háttérszínt adja át a színválasztónak.
            showColorPickerPanel(fromRight, b.data.bgColor)
        }
    }

    /** Pojav `EditControlSideDialog.disappearLayer`: true, ha az utolsó réteg tűnik el. */
    private fun disappearLayer(): Boolean {
        if (colorPanel.isDisplaying) {
            colorPanel.disappear(false)
            return false
        }
        sidePanel.disappear(false)
        return true
    }

    /** Pojav `ControlLayout.removeEditWindow`: minden szerkesztő-ablak bezárása. */
    private fun removeEditWindow() {
        hideSoftKeyboardQuiet()
        colorPanel.disappear(false)
        sidePanel.disappear(true)
        actionRow.clearFollowedButton()
        handle.hide()
        selected = null
    }

    private fun isNonFreeSub(b: TouchControlsView.Button): Boolean =
        b.kind == TouchControlsView.Kind.SUB &&
            b.drawerData?.orientation != ControlDrawerData.Orientation.FREE

    private fun positionHandle() {
        val b = selected ?: return
        if (handle.visibility != View.VISIBLE) return
        handle.x = b.rect.right
        handle.y = b.rect.bottom
    }

    /** A Pojav `ActionRow.setNewPosition` + `pickSide`. */
    private fun positionActionRow() {
        val b = selected ?: return
        if (actionRow.visibility != View.VISIBLE) return
        val rowW = actionRow.width.toFloat()
        val rowH = actionRow.height.toFloat()
        if (rowH <= 0f) return
        val hostW = (if (width > 0) width else CcMetrics.physicalW).toFloat()
        val hostH = (if (height > 0) height else CcMetrics.physicalH).toFloat()
        val futurePos = b.rect.top - rowH
        val sideTop = if (futurePos + rowH > hostH + rowH / 2f) {
            true
        } else {
            futurePos >= -rowH / 2f
        }
        val y = if (sideTop) futurePos else b.rect.bottom
        val x = (b.rect.centerX() - rowW / 2f).coerceIn(0f, max(0f, hostW - rowW))
        actionRow.x = x
        actionRow.y = y
    }

    /** Az Exit gomb a fent középen lévő fogaskerék alatt, középre igazítva. */
    private fun positionExitButton() {
        val w = canvas.width
        if (w <= 0) return
        exitButton.x = w / 2f - exitButton.width / 2f
        exitButton.y = 24f * unit
    }

    // --- Vászon érintés (Pojav ControlInterface.injectTouchEventBehavior) ---

    private fun handleCanvasTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (menuHost.visibility == View.VISIBLE) {
                    closeMenu()
                    return
                }
                val idx = ev.actionIndex
                activePointerId = ev.getPointerId(idx)
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                downRawX = x
                downRawY = y
                val node = canvas.hitButton(x, y)
                dragNode = node
                if (node != null) {
                    canTriggerLongClick = true
                    downX = x - node.rect.left
                    downY = y - node.rect.top
                } else {
                    canTriggerLongClick = false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == INVALID_POINTER) return
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) return
                val node = dragNode ?: return
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                if (abs(x - downRawX) > 8f || abs(y - downRawY) > 8f) {
                    canTriggerLongClick = false
                }
                adaptPanelPosition()
                val w = canvas.width.toFloat()
                val h = canvas.height.toFloat()
                val nx = (x - downX).coerceIn(0f, max(0f, w - node.rect.width()))
                val ny = (y - downY).coerceIn(0f, max(0f, h - node.rect.height()))
                snapAndAlign(node, nx, ny)
            }
            MotionEvent.ACTION_UP -> {
                finishTapOrSelect()
                resetTouch()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = ev.actionIndex
                if (ev.getPointerId(idx) == activePointerId) {
                    finishTapOrSelect()
                    resetTouch()
                }
            }
            MotionEvent.ACTION_CANCEL -> resetTouch()
        }
    }

    private fun resetTouch() {
        dragNode = null
        activePointerId = INVALID_POINTER
    }

    private fun finishTapOrSelect() {
        val node = dragNode
        if (node != null) {
            if (canTriggerLongClick) selectNode(node)
            return
        }
        // Háttér-koppintás: először az IME záródik, különben a legfelső panel.
        if (hideImeIfShown()) return
        if (disappearLayer()) {
            actionRow.clearFollowedButton()
            handle.hide()
            selected = null
        }
    }

    /**
     * A Pojav `ControlInterface.snapAndAlign`: a húzott elemet a szomszédos
     * elemekhez igazítja (6u tűrés, 2u margó), és dinamikus pozícióvá alakítja.
     * Nem FREE módú sub-gombnál nem csinál semmit (a drawer pozíciója dönt).
     */
    private fun snapAndAlign(node: TouchControlsView.Button, x: Float, y: Float) {
        if (isNonFreeSub(node)) return
        val sw = canvas.width
        val sh = canvas.height
        val minDist = 6f * unit
        val wPx = node.data.widthPx
        val hPx = node.data.heightPx
        val genX = DynamicPos.generateX(x, wPx, sw)
        val genY = DynamicPos.generateY(y, hPx, sh)
        var dynamicX = genX
        var dynamicY = genY

        val selfLeft = x
        val selfTop = y
        val selfRight = x + wPx
        val selfBottom = y + hPx
        val selfCx = selfLeft + wPx / 2f
        val selfCy = selfTop + hPx / 2f

        for (other in canvas.allNodes()) {
            if (other === node) continue
            // A drawer a saját sub-gombjaira nem pattint (ControlDrawer.canSnap).
            if (node.kind == TouchControlsView.Kind.DRAWER && other.parentDrawer === node) continue

            val ow = other.rect.width()
            val oh = other.rect.height()
            val ocx = other.rect.left + ow / 2f
            val ocy = other.rect.top + oh / 2f
            val maxDist = max(ow / 2f + wPx / 2f, oh / 2f + hPx / 2f) + minDist
            if (hypot(ocx - selfCx, ocy - selfCy) > maxDist) continue

            val oData = other.data
            val bTop = other.rect.top
            val bBottom = bTop + oh
            val bLeft = other.rect.left
            val bRight = bLeft + ow

            if (abs(selfTop - bBottom) < minDist) {
                dynamicY = DynamicPos.applySize(oData.dynamicY, oData) +
                    DynamicPos.applySize(" + \${height}", oData) + " + \${margin}"
            } else if (abs(bTop - selfBottom) < minDist) {
                dynamicY = DynamicPos.applySize(oData.dynamicY, oData) + " - \${height} - \${margin}"
            }
            if (dynamicY != genY) {
                if (abs(bLeft - selfLeft) < minDist) {
                    dynamicX = DynamicPos.applySize(oData.dynamicX, oData)
                } else if (abs(bRight - selfRight) < minDist) {
                    dynamicX = DynamicPos.applySize(oData.dynamicX, oData) +
                        DynamicPos.applySize(" + \${width}", oData) + " - \${width}"
                }
            }
            if (abs(bLeft - selfRight) < minDist) {
                dynamicX = DynamicPos.applySize(oData.dynamicX, oData) + " - \${width} - \${margin}"
            } else if (abs(selfLeft - bRight) < minDist) {
                dynamicX = DynamicPos.applySize(oData.dynamicX, oData) +
                    DynamicPos.applySize(" + \${width}", oData) + " + \${margin}"
            }
            if (dynamicX != genX) {
                if (abs(bTop - selfTop) < minDist) {
                    dynamicY = DynamicPos.applySize(oData.dynamicY, oData)
                } else if (abs(bBottom - selfBottom) < minDist) {
                    dynamicY = DynamicPos.applySize(oData.dynamicY, oData) +
                        DynamicPos.applySize(" + \${height}", oData) + " - \${height}"
                }
            }
        }

        if (dynamicX != node.data.dynamicX || dynamicY != node.data.dynamicY) markModified()
        node.data.dynamicX = dynamicX
        node.data.dynamicY = dynamicY
        canvas.refreshLayout()
    }

    // --- Színválasztó ---

    private fun openColorPicker(data: ControlData, background: Boolean) {
        colorPanel.onColorSelected = { color ->
            if (!suppressColorCallback) {
                if (background) data.bgColor = color else data.strokeColor = color
                markModified()
                canvas.refreshLayout()
            }
        }
        colorPanel.setAlphaEnabled(background)
        val start = if (background) {
            data.bgColor
        } else if (data.strokeColor == -1) {
            Color.WHITE
        } else {
            data.strokeColor
        }
        showColorPickerPanel(sidePanel.isAtRight(), start)
    }

    /** A `show` kezdeti szín-visszahívása nem számít módosításnak. */
    private fun showColorPickerPanel(fromRight: Boolean, color: Int) {
        suppressColorCallback = true
        colorPanel.show(fromRight, color)
        suppressColorCallback = false
    }

    // --- Strukturális műveletek (Delete / Clone / Add sub-button / menü) ---

    private fun deleteSelected() {
        val b = selected ?: return
        val lay = layout ?: return
        when (b.kind) {
            TouchControlsView.Kind.BUTTON -> lay.mControlDataList.remove(b.data)
            TouchControlsView.Kind.JOYSTICK -> lay.mJoystickDataList.remove(b.data)
            TouchControlsView.Kind.DRAWER -> lay.mDrawerDataList.remove(b.drawerData)
            TouchControlsView.Kind.SUB -> b.drawerData?.buttonProperties?.remove(b.data)
        }
        markModified()
        removeEditWindow()
        reloadCanvas(false)
    }

    private fun cloneSelected() {
        val b = selected ?: return
        val lay = layout ?: return
        when (b.kind) {
            TouchControlsView.Kind.BUTTON -> {
                val c = b.data.copyData()
                c.dynamicX = CENTER_X
                c.dynamicY = CENTER_Y
                lay.mControlDataList.add(c)
            }
            TouchControlsView.Kind.SUB -> {
                val dd = b.drawerData ?: return
                val c = b.data.copyData()
                c.dynamicX = CENTER_X
                c.dynamicY = CENTER_Y
                dd.buttonProperties.add(c)
            }
            TouchControlsView.Kind.DRAWER -> {
                val dd = b.drawerData ?: return
                val c = dd.copyData()
                c.properties.dynamicX = CENTER_X
                c.properties.dynamicY = CENTER_Y
                lay.mDrawerDataList.add(c)
            }
            TouchControlsView.Kind.JOYSTICK -> {
                val j = b.joystickData ?: return
                lay.mJoystickDataList.add(ControlJoystickData(j))
            }
        }
        markModified()
        removeEditWindow()
        reloadCanvas(false)
    }

    private fun addSubButton() {
        val b = selected ?: return
        if (b.kind != TouchControlsView.Kind.DRAWER) return
        val dd = b.drawerData ?: return
        dd.buttonProperties.add(ControlData())
        markModified()
        reloadCanvas(true)
    }

    private fun addButton() {
        val lay = layout ?: return
        lay.mControlDataList.add(ControlData("New"))
        markModified()
        reloadCanvas(true)
    }

    private fun addDrawer() {
        val lay = layout ?: return
        lay.mDrawerDataList.add(ControlDrawerData())
        markModified()
        reloadCanvas(true)
    }

    private fun addJoystick() {
        val lay = layout ?: return
        lay.mJoystickDataList.add(ControlJoystickData())
        markModified()
        reloadCanvas(true)
    }

    /**
     * A vászon újratöltése a modellből. `reselect` esetén a korábban
     * kijelölt elem adatobjektumát keressük vissza az új node-ok között, és
     * a panelt/fogantyút/action row-t ahhoz igazítjuk.
     */
    private fun reloadCanvas(reselect: Boolean) {
        val lay = layout ?: return
        val prev: ControlData? = if (reselect) selected?.data else null
        if (!reselect) selected = null
        canvas.load(lay, true)
        if (prev != null) {
            val found = canvas.allNodes().firstOrNull { it.data === prev }
            if (found != null) {
                selected = found
                if (sidePanel.isDisplaying) sidePanel.loadFor(found)
                if (isNonFreeSub(found)) handle.hide() else handle.show()
                actionRow.setFollowedButton(found)
                positionHandle()
                positionActionRow()
            } else {
                selected = null
                handle.hide()
                actionRow.clearFollowedButton()
            }
        } else {
            handle.hide()
            actionRow.clearFollowedButton()
        }
    }

    // --- Dialógusok ---

    /** Pojav `ControlLayout.openSaveDialog`: név bekérése és mentés. */
    private fun openSaveDialog(exitAfter: Boolean) {
        val ctx = context
        val edit = EditText(ctx).apply {
            isSingleLine = true
            setText(fileName)
        }
        val builder = AlertDialog.Builder(ctx)
            .setTitle("Save")
            .setView(edit)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (exitAfter) builder.setNeutralButton("Save and exit", null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            val listener = OnClickListener {
                val name = edit.text.toString()
                if (name.isEmpty()) {
                    edit.error = "This field can't be empty"
                    return@OnClickListener
                }
                try {
                    val file = ControlMaps.fileFor(ctx, name)
                    ControlMaps.saveFile(file, layout!!)
                    Toast.makeText(ctx, "Save: " + file.absolutePath, Toast.LENGTH_SHORT).show()
                    modified = false
                    dialog.dismiss()
                    if (exitAfter) onExit()
                } catch (t: Throwable) {
                    Toast.makeText(ctx, t.message ?: t.toString(), Toast.LENGTH_SHORT).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(listener)
            if (exitAfter) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(listener)
        }
        dialog.show()
    }

    /** Pojav `ControlLayout.openLoadDialog`. */
    private fun openLoadDialog() {
        val ctx = context
        val files = ControlMaps.listFiles(ctx)
        if (files.isEmpty()) {
            Toast.makeText(ctx, "No controlmaps found", Toast.LENGTH_SHORT).show()
            return
        }
        val names = files.map { it.name }.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("Load")
            .setPositiveButton("CANCEL", null)
            .setItems(names) { _, which ->
                val file = files[which]
                try {
                    val cc = ControlMaps.loadFile(file)
                    layout = cc
                    fileName = file.name.removeSuffix(".json")
                    modified = false
                    removeEditWindow()
                    canvas.load(cc, true)
                } catch (t: Throwable) {
                    Toast.makeText(ctx, t.message ?: t.toString(), Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    /** Pojav `ControlLayout.openSetDefaultDialog`. */
    private fun openDefaultDialog() {
        val ctx = context
        val files = ControlMaps.listFiles(ctx)
        if (files.isEmpty()) {
            Toast.makeText(ctx, "No controlmaps found", Toast.LENGTH_SHORT).show()
            return
        }
        val names = files.map { it.name }.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("Select default controlmap")
            .setPositiveButton("CANCEL", null)
            .setItems(names) { _, which ->
                val file = files[which]
                val baseName = file.name.removeSuffix(".json")
                try {
                    val cc = ControlMaps.loadFile(file)
                    ControlMaps.prefs(ctx).edit().putString(ControlMaps.PREF_DEFAULT, baseName).apply()
                    layout = cc
                    fileName = baseName
                    modified = false
                    removeEditWindow()
                    canvas.load(cc, true)
                } catch (t: Throwable) {
                    Toast.makeText(ctx, t.message ?: t.toString(), Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    /** Pojav export: mentés a saját fájlba, majd megosztás szövegként. */
    private fun exportControlmap() {
        val ctx = context
        val lay = layout ?: return
        try {
            val file = ControlMaps.fileFor(ctx, fileName)
            ControlMaps.saveFile(file, lay)
            modified = false
            val text = file.readText()
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra(Intent.EXTRA_TITLE, fileName)
                putExtra(Intent.EXTRA_SUBJECT, fileName)
            }
            ctx.startActivity(Intent.createChooser(send, fileName))
        } catch (t: Throwable) {
            Toast.makeText(ctx, t.message ?: t.toString(), Toast.LENGTH_SHORT).show()
        }
    }

    /** Pojav `ControlLayout.askToExit`: módosítás esetén mentés, különben kilépés. */
    fun askToExit() {
        if (modified) {
            openSaveDialog(true)
        } else {
            AlertDialog.Builder(context)
                .setTitle("Leaving?")
                .setMessage("Are you sure you want to exit?")
                .setPositiveButton("Yes") { _, _ -> onExit() }
                .setNegativeButton("No", null)
                .show()
        }
    }

    // --- IME ---

    private fun hideSoftKeyboardQuiet() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    /**
     * A Pojav `ControlLayout.onTouchEvent` IME-kezelése: ha a billentyűzet
     * látszik (vagy a rejtés sikeres volt), csak az IME záródik, a panel marad.
     */
    private fun hideImeIfShown(): Boolean {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (imm != null && imm.hideSoftInputFromWindow(windowToken, 0)) return true
        if (imeVisible) return true
        val f = findFocus()
        if (f is EditText) f.clearFocus()
        return false
    }

    companion object {
        private const val INVALID_POINTER = -1
        private const val CENTER_X = "0.5 * \${screen_width}"
        private const val CENTER_Y = "0.5 * \${screen_height}"
        private const val HINT_TEXT =
            "Touch the top center cogwheel to open the context menu ⚙\n" +
                "Tap a button to customize: edit, resize, remove, or change its keybind."
    }
}
