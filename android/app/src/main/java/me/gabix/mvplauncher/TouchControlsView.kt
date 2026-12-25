package me.gabix.mvplauncher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import org.lwjgl.glfw.CallbackBridge
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * PojavLauncher-minta szerinti, adatvezérelt képernyős vezérlő (HUD) és a
 * szerkesztő ([ControlEditorView]) alapnézete.
 *
 * A [CustomControls] controlmap gombjai ([Kind.BUTTON]), gombdrawerjei és
 * sub-gombjai ([Kind.SUB]), valamint joystickjai ([Kind.JOYSTICK]) a Pojav
 * `ControlLayout` működését követik:
 * - a pozíciók dinamikus kifejezésekből ([DynamicPos]) számolódnak;
 * - a HUD láthatósága a `displayInGame`/`displayInMenu`, a TOGGLECTRL
 *   (globális rejtés) és a grab állapot szerint dől el;
 * - a gombok a Pojav `ControlButton` érintéskezelését másolják (toggle,
 *   swipe, pass-thru, speciális keycode-ok);
 * - a joystick a Pojav `ControlJoystick`/`JoystickView` működését követi
 *   (deadzone 35, 8 irány, forward lock = bal Ctrl).
 *
 * A teljes képernyős érintést a [GameActivity] kapja, és a gombra eső ujjakat
 * ide irányítja (`hitButton` / `press` / `moveButton` / `release`). A fent
 * középen lévő fogaskerék (Pojav `DrawerPullButton`) nem a controlmap része:
 * a [GameActivity] kezeli (`hitGear` / `pressGear` / `releaseGear`).
 */
@SuppressLint("ViewConstructor")
open class TouchControlsView(context: Context) : View(context) {

    enum class Kind { BUTTON, SUB, DRAWER, JOYSTICK }

    /** Egy controlmap-elem futáskori burka (a Pojav view-jainak megfelelője). */
    inner class Button internal constructor(
        val data: ControlData,
        val kind: Kind,
        val drawerData: ControlDrawerData? = null,
        val joystickData: ControlJoystickData? = null,
    ) {
        val rect = RectF()
        var activated: Boolean = false
        var toggled: Boolean = false
        var outOfBounds: Boolean = false
        var swipeTarget: Button? = null
        val subButtons = ArrayList<Button>()
        var areButtonsVisible: Boolean = false
        var parentDrawer: Button? = null
        // Joystick állapot (view-koordináták).
        var centerX: Float = 0f
        var centerY: Float = 0f
        var defaultCenterX: Float = 0f
        var defaultCenterY: Float = 0f
        var knobDx: Float = 0f
        var knobDy: Float = 0f
        var currentDirection: Int = -1
        var forwardLockActive: Boolean = false
        var lastX: Float = 0f
        var lastY: Float = 0f
        var touching: Boolean = false
    }

    /** A jobb oldali menüpanel (a fogaskerék) ki-/bekapcsolása. */
    var onMenuToggle: (() -> Unit)? = null

    /** Az emulált egér (touchpad mód) ki-/bekapcsolása (a VIRTUALMOUSE keycode). */
    var onVirtualMouseToggle: (() -> Unit)? = null

    /** A képernyő-billentyűzet (IME) ki-/bekapcsolása (a KEYBOARD keycode). */
    var onSoftKeyboardToggle: (() -> Unit)? = null

    /** Relatív nézés (pass-thru gomb grab módban). */
    var onLookBy: ((Float, Float) -> Unit)? = null

    var virtualMouseActive: Boolean = false
        private set

    var softKeyboardActive: Boolean = false
        private set

    var isActive: Boolean = false
        private set

    var alwaysVisible: Boolean = false
        private set

    /** Szerkesztő mód: minden elem látszik és [relayout] hívható. */
    var modifiable: Boolean = false
        protected set

    /** A TOGGLECTRL (globális rejtés) állapota. */
    var controlsHidden: Boolean = false
        protected set

    var unit: Float = 1f
        protected set

    var lastW: Int = 0
        protected set

    var lastH: Int = 0
        protected set

    var controlMap: CustomControls? = null
        protected set

    val joysticks = ArrayList<Button>()
    val plainButtons = ArrayList<Button>()
    val drawers = ArrayList<Button>()

    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorVisible = false
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(0xFF, 0x10, 0x12, 0x19)
    }
    private val cursorPath = Path()
    private var gearPressed = false

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    // --- Betöltés és elrendezés ---

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastW = w
        lastH = h
        if (w > 0 && h > 0) {
            CcMetrics.configure(w, h)
            unit = CcMetrics.unit
            relayout()
        }
    }

    /** A teljes controlmap betöltése (a Pojav `ControlLayout.loadLayout` sorrendjében). */
    fun load(map: CustomControls, modifiable: Boolean = false) {
        releaseAll()
        controlMap = map
        this.modifiable = modifiable
        controlsHidden = false
        joysticks.clear()
        plainButtons.clear()
        drawers.clear()
        map.scaledAt = 100f
        if (lastW > 0 && lastH > 0) {
            CcMetrics.configure(lastW, lastH)
            unit = CcMetrics.unit
        }
        // Sorrend: joystickok, gombok, majd drawerek a sub-gombjaikkal
        // (mint a Pojav loadLayout + getButtonChildren view-sorrendje).
        for (j in map.mJoystickDataList) {
            j.computeHideable()
            joysticks.add(Button(j, Kind.JOYSTICK, joystickData = j))
        }
        for (d in map.mControlDataList) {
            d.computeHideable()
            plainButtons.add(Button(d, Kind.BUTTON))
        }
        for (dd in map.mDrawerDataList) {
            dd.properties.computeHideable()
            dd.properties.isHideable = true
            val drawer = Button(dd.properties, Kind.DRAWER, drawerData = dd)
            drawer.areButtonsVisible = modifiable
            for (s in dd.buttonProperties) {
                s.computeHideable()
                val sub = Button(s, Kind.SUB, drawerData = dd)
                sub.parentDrawer = drawer
                drawer.subButtons.add(sub)
            }
            drawers.add(drawer)
        }
        if (lastW > 0 && lastH > 0) relayout()
        invalidate()
    }

    /**
     * A rect-ek újraszámolása a dinamikus pozíciókból. A joystickok és a
     * drawerek sub-gombjai a Pojav `syncButtons` szerint igazodnak.
     */
    protected open fun relayout() {
        if (lastW <= 0 || lastH <= 0) return
        CcMetrics.configure(lastW, lastH)
        unit = CcMetrics.unit
        val sw = lastW
        val sh = lastH
        val scaledAt = controlMap?.scaledAt ?: 100f
        for (j in joysticks) {
            val x = DynamicPos.xPos(j.data, scaledAt, sw, sh)
            val y = DynamicPos.yPos(j.data, scaledAt, sw, sh)
            j.rect.set(x, y, x + j.data.widthPx, y + j.data.heightPx)
            val r = j.rect
            val side = min(r.width(), r.height())
            j.centerX = r.left + r.width() / 2f
            j.centerY = r.top + r.height() - side / 2f
            j.defaultCenterX = j.centerX
            j.defaultCenterY = j.centerY
            j.knobDx = 0f
            j.knobDy = 0f
        }
        for (b in plainButtons) place(b, scaledAt, sw, sh)
        for (d in drawers) {
            place(d, scaledAt, sw, sh)
            alignDrawer(d, sw, sh)
        }
    }

    private fun place(b: Button, scaledAt: Float, sw: Int, sh: Int) {
        val x = DynamicPos.xPos(b.data, scaledAt, sw, sh)
        val y = DynamicPos.yPos(b.data, scaledAt, sw, sh)
        b.rect.set(x, y, x + b.data.widthPx, y + b.data.heightPx)
    }

    /** A drawer sub-gombjainak igazítása/méretezése (Pojav `ControlDrawer.syncButtons`). */
    private fun alignDrawer(drawer: Button, sw: Int, sh: Int) {
        val dd = drawer.drawerData ?: return
        val props = dd.properties
        val subs = drawer.subButtons
        if (dd.orientation == ControlDrawerData.Orientation.FREE) {
            for (s in subs) {
                val x = DynamicPos.xPos(s.data, 100f, sw, sh)
                val y = DynamicPos.yPos(s.data, 100f, sw, sh)
                s.rect.set(x, y, x + s.data.widthPx, y + s.data.heightPx)
            }
            return
        }
        val margin = (2f * unit).toInt().toFloat()
        val wPx = props.widthPx
        val hPx = props.heightPx
        val drawerW = drawer.rect.width()
        val drawerH = drawer.rect.height()
        for ((i, s) in subs.withIndex()) {
            s.data.width = props.width
            s.data.height = props.height
            val step = (i + 1).toFloat()
            val left: Float
            val top: Float
            when (dd.orientation) {
                ControlDrawerData.Orientation.RIGHT -> {
                    left = drawer.rect.left + (drawerW + margin) * step
                    top = drawer.rect.top
                }
                ControlDrawerData.Orientation.LEFT -> {
                    left = drawer.rect.left - (drawerW + margin) * step
                    top = drawer.rect.top
                }
                ControlDrawerData.Orientation.UP -> {
                    left = drawer.rect.left
                    top = drawer.rect.top - (drawerH + margin) * step
                }
                ControlDrawerData.Orientation.DOWN -> {
                    left = drawer.rect.left
                    top = drawer.rect.top + (drawerH + margin) * step
                }
                ControlDrawerData.Orientation.FREE -> {
                    left = drawer.rect.left
                    top = drawer.rect.top
                }
            }
            s.data.dynamicX = DynamicPos.generateX(left, wPx, sw)
            s.data.dynamicY = DynamicPos.generateY(top, hPx, sh)
            s.rect.set(left, top, left + wPx, top + hPx)
        }
    }

    // --- Láthatóság és találat ---

    /** Minden controlmap-elem a Pojav view-sorrendjében (joystick, gomb, drawer + subok). */
    fun allNodes(): List<Button> {
        val out = ArrayList<Button>(joysticks.size + plainButtons.size + drawers.size + 8)
        out.addAll(joysticks)
        out.addAll(plainButtons)
        for (d in drawers) {
            out.add(d)
            out.addAll(d.subButtons)
        }
        return out
    }

    /**
     * Az elem látható-e (és fogadhat-e érintést). Szerkesztő módban minden
     * látszik; a HUD-ban a `alwaysVisible` + a Pojav láthatósági szabálya
     * (isHideable, displayInGame/displayInMenu, grab, TOGGLECTRL) dönt.
     */
    fun isShown(b: Button): Boolean {
        if (modifiable) return true
        if (!alwaysVisible) return false
        val d = b.data
        val visRule = if (!d.isHideable) true else {
            !controlsHidden && ((d.displayInGame && CallbackBridge.isGrabbing) ||
                (d.displayInMenu && !CallbackBridge.isGrabbing))
        }
        if (!visRule) return false
        if (b.kind == Kind.SUB) {
            val pd = b.parentDrawer ?: return false
            if (!isShown(pd)) return false
            if (!pd.areButtonsVisible) return false
        }
        return true
    }

    /** A megadott képernyőponton lévő, látható elem (vagy `null`, ha szabad terület). */
    fun hitButton(x: Float, y: Float): Button? {
        val nodes = allNodes()
        for (i in nodes.indices.reversed()) {
            val b = nodes[i]
            if (isShown(b) && b.rect.contains(x, y)) return b
        }
        return null
    }

    /** A fent középen lévő fogaskerék (40×20u) találata; csak HUD-ban. */
    fun hitGear(x: Float, y: Float): Boolean {
        if (!alwaysVisible || modifiable) return false
        val u = unit
        val cx = width / 2f
        val half = 20f * u
        return x >= cx - half && x <= cx + half && y >= 0f && y <= 20f * u
    }

    fun pressGear() {
        gearPressed = true
        invalidate()
    }

    fun releaseGear() {
        if (!gearPressed) return
        gearPressed = false
        invalidate()
    }

    // --- Érintés (Pojav ControlButton / ControlLayout / ControlJoystick) ---

    /** Ujj lenyomása az elemen. */
    fun press(b: Button, x: Float, y: Float) {
        when (b.kind) {
            Kind.JOYSTICK -> pressJoystick(b, x, y)
            Kind.DRAWER -> {
                // A Pojav ControlDrawer a DOWN/MOVE eseményekre nem csinál semmit.
            }
            Kind.BUTTON, Kind.SUB -> {
                b.lastX = x
                b.lastY = y
                if (!b.data.isToggle) sendKeyPresses(b, true)
            }
        }
        invalidate()
    }

    /** Ujj mozgatása a lenyomott elemen (view-koordináta). */
    fun moveButton(b: Button, id: Int, x: Float, y: Float) {
        when (b.kind) {
            Kind.JOYSTICK -> updateJoystickInternal(b, x, y)
            Kind.DRAWER -> return
            Kind.BUTTON, Kind.SUB -> {
                if (b.data.passThruEnabled && CallbackBridge.isGrabbing) {
                    onLookBy?.invoke(x - b.lastX, y - b.lastY)
                }
                b.lastX = x
                b.lastY = y
                val r = b.rect
                val inside = x >= r.left && x <= r.right && y >= r.top && y <= r.bottom
                if (!inside) {
                    if (b.data.isSwipeable && !b.outOfBounds) {
                        if (!triggerToggle(b)) sendKeyPresses(b, false)
                    }
                    b.outOfBounds = true
                    swipeOnMove(b, x, y)
                    invalidate()
                    return
                }
                if (b.outOfBounds) {
                    swipeOnMove(b, x, y)
                    if (b.data.isSwipeable && !b.data.isToggle) sendKeyPresses(b, true)
                }
                b.outOfBounds = false
                invalidate()
            }
        }
    }

    /** Ujj felengedése az elemen. */
    fun release(b: Button, id: Int, x: Float, y: Float) {
        when (b.kind) {
            Kind.JOYSTICK -> releaseJoystick(b)
            Kind.DRAWER -> {
                if (!modifiable) {
                    b.areButtonsVisible = !b.areButtonsVisible
                    invalidate()
                }
            }
            Kind.BUTTON, Kind.SUB -> {
                if (b.outOfBounds) {
                    b.swipeTarget?.let { sendKeyPresses(it, false) }
                    b.swipeTarget = null
                }
                b.outOfBounds = false
                if (!triggerToggle(b)) sendKeyPresses(b, false)
                invalidate()
            }
        }
    }

    /** Minden nyomva tartott elem felengedése (grab-váltás, overlay, PC mód). */
    fun releaseAll() {
        var changed = false
        for (j in joysticks) {
            if (j.touching || j.currentDirection != -1 || j.forwardLockActive || j.knobDx != 0f || j.knobDy != 0f) {
                releaseJoystick(j)
                changed = true
            }
        }
        for (b in plainButtons) if (releaseButtonState(b)) changed = true
        for (d in drawers) {
            if (d.joystickData != null) continue
            for (s in d.subButtons) if (releaseButtonState(s)) changed = true
        }
        if (gearPressed) {
            gearPressed = false
            changed = true
        }
        if (changed) invalidate()
    }

    private fun releaseButtonState(b: Button): Boolean {
        var changed = false
        if (b.outOfBounds) {
            b.swipeTarget?.let { sendKeyPresses(it, false) }
            b.swipeTarget = null
            b.outOfBounds = false
            changed = true
        }
        if (!b.data.isToggle && b.activated) {
            sendKeyPresses(b, false)
            changed = true
        }
        return changed
    }

    /** Pojav `triggerToggle`: toggle esetén átbillenti és elküldi az új állapotot. */
    private fun triggerToggle(b: Button): Boolean {
        if (b.data.isToggle) {
            b.toggled = !b.toggled
            invalidate()
            sendKeyPresses(b, b.toggled)
            return true
        }
        return false
    }

    /** Pojav `ControlButton.sendKeyPresses`: minden keycode elküldése. */
    private fun sendKeyPresses(b: Button, isDown: Boolean) {
        b.activated = isDown
        for (code in b.data.keycodes) {
            if (code >= 0) {
                CallbackBridge.sendKey(
                    code,
                    if (isDown) CallbackBridge.GLFW_PRESS else CallbackBridge.GLFW_RELEASE,
                    0,
                )
            } else {
                sendSpecialKey(b, code, isDown)
            }
        }
    }

    /** Pojav `ControlButton.sendSpecialKey`. */
    private fun sendSpecialKey(b: Button, keycode: Int, isDown: Boolean) {
        when (keycode) {
            Specials.KEYBOARD -> if (isDown) onSoftKeyboardToggle?.invoke()
            Specials.TOGGLECTRL -> if (isDown) {
                controlsHidden = !controlsHidden
                invalidate()
            }
            Specials.VIRTUALMOUSE -> if (isDown) onVirtualMouseToggle?.invoke()
            Specials.MOUSEPRI -> CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, isDown)
            Specials.MOUSESEC -> CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_RIGHT, isDown)
            Specials.MOUSEMID -> CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_MIDDLE, isDown)
            Specials.SCROLLUP -> if (!isDown) CallbackBridge.sendScroll(0.0, -1.0)
            Specials.SCROLLDOWN -> if (!isDown) CallbackBridge.sendScroll(0.0, 1.0)
            Specials.MENU -> onMenuToggle?.invoke()
        }
    }

    /**
     * Pojav `ControlLayout.onTouch` MOVE-ág: az ujj alatti swipeable gomb
     * megkeresése (a joystickok és drawerek kimaradnak), a régi target
     * felengedése.
     */
    private fun swipeOnMove(owner: Button, x: Float, y: Float) {
        val cur = owner.swipeTarget
        if (cur != null && cur.rect.left < x && x < cur.rect.right && cur.rect.top < y && y < cur.rect.bottom) return
        if (cur != null) {
            sendKeyPresses(cur, false)
            owner.swipeTarget = null
        }
        for (n in allNodes()) {
            if (n === owner) continue
            if (n.kind == Kind.DRAWER || n.kind == Kind.JOYSTICK) continue
            if (!n.data.isSwipeable) continue
            if (!isShown(n)) continue
            if (n.rect.left < x && x < n.rect.right && n.rect.top < y && y < n.rect.bottom) {
                sendKeyPresses(n, true)
                owner.swipeTarget = n
                return
            }
        }
    }

    // --- Joystick (Pojav ControlJoystick / JoystickView) ---

    private fun pressJoystick(b: Button, x: Float, y: Float) {
        b.touching = true
        b.lastX = x
        b.lastY = y
        // Nem fix középpont esetén a lenyomás helye lesz az új középpont.
        if (b.joystickData?.absolute != true) {
            b.centerX = x
            b.centerY = y
        }
        updateJoystickInternal(b, x, y)
    }

    private fun updateJoystickInternal(b: Button, x: Float, y: Float) {
        val r = b.rect
        val side = min(r.width(), r.height())
        val borderR = side / 2f * 0.75f
        val cx = b.centerX
        val cy = b.centerY
        var dx = x - cx
        var dy = y - cy
        val rawDist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        var dist = rawDist
        if (dist > borderR && dist > 0f) {
            dx = dx * borderR / dist
            dy = dy * borderR / dist
            dist = borderR
        }
        b.knobDx = dx
        b.knobDy = dy

        // Forward lock: a nyers ujj-távolság >= 60u esetén előre + Ctrl.
        val jd = b.joystickData
        val lockDist = if (jd?.forwardLock == true) (60f * unit).toInt() else 0
        val lockActive = lockDist > 0 && rawDist >= lockDist
        if (b.forwardLockActive != lockActive) {
            b.forwardLockActive = lockActive
            CallbackBridge.sendKey(
                CallbackBridge.GLFW_KEY_LEFT_CONTROL,
                if (lockActive) CallbackBridge.GLFW_PRESS else CallbackBridge.GLFW_RELEASE,
                0,
            )
        }

        val angle: Int
        val strength: Int
        if (lockActive) {
            angle = 90
            strength = 100
        } else {
            var a = Math.toDegrees(atan2((cy - y).toDouble(), (x - cx).toDouble())).toInt()
            if (a < 0) a += 360
            angle = a
            strength = if (borderR == 0f) 0 else (100f * dist / borderR).toInt().coerceIn(0, 100)
        }
        // Deadzone: 35 alatt nincs irány.
        val effective = if (strength < 35) 0 else strength
        val dir = if (effective == 0) DIRECTION_NONE else (((angle + 22.5) / 45.0).toInt() % 8)
        val last = b.currentDirection
        if (last != dir) {
            b.currentDirection = dir
            sendJoystickDirection(last, false)
            sendJoystickDirection(dir, true)
        }
        invalidate()
    }

    private fun releaseJoystick(b: Button) {
        b.touching = false
        val last = b.currentDirection
        b.currentDirection = DIRECTION_NONE
        sendJoystickDirection(last, false)
        if (b.forwardLockActive) {
            b.forwardLockActive = false
            CallbackBridge.sendKey(CallbackBridge.GLFW_KEY_LEFT_CONTROL, CallbackBridge.GLFW_RELEASE, 0)
        }
        b.knobDx = 0f
        b.knobDy = 0f
        if (b.joystickData?.absolute != true) {
            b.centerX = b.defaultCenterX
            b.centerY = b.defaultCenterY
        }
        invalidate()
    }

    /** Pojav `ControlJoystick.sendDirectionalKeycode` (8 irány, W/A/S/D). */
    private fun sendJoystickDirection(direction: Int, isDown: Boolean) {
        val action = if (isDown) CallbackBridge.GLFW_PRESS else CallbackBridge.GLFW_RELEASE
        fun key(code: Int) = CallbackBridge.sendKey(code, action, 0)
        when (direction) {
            0 -> key(68) // EAST: D
            1 -> {
                key(87) // NORTH_EAST: W + D
                key(68)
            }
            2 -> key(87) // NORTH: W
            3 -> {
                key(87) // NORTH_WEST: W + A
                key(65)
            }
            4 -> key(65) // WEST: A
            5 -> {
                key(83) // SOUTH_WEST: S + A
                key(65)
            }
            6 -> key(83) // SOUTH: S
            7 -> {
                key(68) // SOUTH_EAST: D + S
                key(83)
            }
            else -> Unit // DIRECTION_NONE / ismeretlen: nincs billentyű
        }
    }

    // --- Rajzolás ---

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (n in allNodes()) {
            if (!isShown(n)) continue
            val alpha = if (modifiable) 1f else n.data.opacity
            if (n.kind == Kind.JOYSTICK) {
                ControlsRenderer.drawJoystick(
                    canvas, n.rect, n.data, unit, alpha,
                    n.centerX, n.centerY, n.knobDx, n.knobDy,
                )
            } else {
                ControlsRenderer.drawButton(
                    canvas, n.rect, n.data, unit, alpha,
                    activated = n.activated,
                    toggled = n.toggled,
                    keyboardActive = softKeyboardActive,
                )
            }
        }
        if (alwaysVisible && !modifiable) drawGear(canvas)
        if (cursorVisible) drawCursor(canvas)
    }

    private fun drawGear(canvas: Canvas) {
        val u = unit
        val cx = width / 2f
        val cy = 7.5f * u
        val color = if (gearPressed) GEAR_PRESSED_COLOR else GEAR_COLOR
        ControlsRenderer.drawGear(canvas, cx, cy, 5.5f * u, color)
    }

    /** Az emulált egér kurzorának pozíciója (view koordináta) és láthatósága. */
    fun setVirtualCursor(x: Float, y: Float, visible: Boolean) {
        if (cursorVisible == visible && cursorX == x && cursorY == y) return
        cursorVisible = visible
        cursorX = x
        cursorY = y
        invalidate()
    }

    private fun drawCursor(canvas: Canvas) {
        val u = unit
        val path = cursorPath
        path.reset()
        path.moveTo(cursorX, cursorY)
        path.lineTo(cursorX, cursorY + 15f * u)
        path.lineTo(cursorX + 4f * u, cursorY + 11.5f * u)
        path.lineTo(cursorX + 6.5f * u, cursorY + 17.5f * u)
        path.lineTo(cursorX + 9.5f * u, cursorY + 16f * u)
        path.lineTo(cursorX + 7f * u, cursorY + 10.5f * u)
        path.lineTo(cursorX + 12f * u, cursorY + 10.5f * u)
        path.close()
        cursorStroke.strokeWidth = 1.4f * u
        canvas.drawPath(path, cursorFill)
        canvas.drawPath(path, cursorStroke)
    }

    // --- Állapot ---

    /** Aktív állapot (grab vagy VM mód); kikapcsoláskor minden gomb felenged. */
    fun setActive(active: Boolean) {
        if (isActive == active) return
        isActive = active
        if (!active) releaseAll()
        invalidate()
    }

    /**
     * A HUD láthatósága (futó játék, nincs overlay, bekapcsolt vezérlők).
     * Kikapcsoláskor (pl. overlay nyílik vagy PC mód) minden nyomva tartott
     * gomb felenged.
     */
    fun setAlwaysVisible(visible: Boolean) {
        if (alwaysVisible == visible) return
        alwaysVisible = visible
        if (!visible) releaseAll()
        invalidate()
    }

    /** Az emulált egér állapotának beállítása. */
    fun setVirtualMouseActive(active: Boolean) {
        if (virtualMouseActive == active) return
        virtualMouseActive = active
        invalidate()
    }

    /** A képernyő-billentyűzet állapotának beállítása (KEYBOARD gomb kiemelése). */
    fun setSoftKeyboardActive(active: Boolean) {
        if (softKeyboardActive == active) return
        softKeyboardActive = active
        invalidate()
    }

    private companion object {
        const val DIRECTION_NONE = -1
        val GEAR_COLOR: Int = Color.argb(0x66, 0xFF, 0xFF, 0xFF)
        val GEAR_PRESSED_COLOR: Int = Color.argb(0xB3, 0xFF, 0xFF, 0xFF)
    }
}
