package me.gabix.mvplauncher

import android.content.SharedPreferences
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.min

/**
 * PojavLauncher-minta szerinti „Custom controls” adatmodell.
 *
 * A mezőnevek és a JSON formátum a PojavLauncher `ControlData`,
 * `ControlDrawerData`, `ControlJoystickData`, `CustomControls` és
 * `LayoutConverter` osztályainak felelnek meg (v8), így a Pojav által
 * exportált controlmap-ek beolvashatók, a mieink pedig ott is használhatók.
 */

/** A Pojav `ControlData.SPECIALBTN_*` konstansai. */
object Specials {
    const val KEYBOARD = -1
    const val TOGGLECTRL = -2
    const val MOUSEPRI = -3
    const val MOUSESEC = -4
    const val VIRTUALMOUSE = -5
    const val MOUSEMID = -6
    const val SCROLLUP = -7
    const val SCROLLDOWN = -8
    const val MENU = -9

    /** A Pojav `ControlData.buildSpecialButtonArray()` fordított listája. */
    val names: List<String> = listOf(
        "SPECIAL_Menu",
        "SPECIAL_SCROLLDOWN",
        "SPECIAL_SCROLLUP",
        "SPECIAL_MID",
        "SPECIAL_Mouse",
        "SPECIAL_SEC",
        "SPECIAL_PRI",
        "SPECIAL_GUI",
        "SPECIAL_Keyboard",
    )
}

/**
 * A Pojav `EfficientAndroidLWJGLKeycode` 106 elemes listája: Android
 * `KeyEvent`-nevek (`KEYCODE_` nélkül) és a hozzájuk tartozó GLFW kódok,
 * pontosan a Pojav sorrendjében. A „Send custom keycode” dialógus és a
 * Mapping-választó is ezt használja.
 */
fun customKeycodeEntries(): List<Pair<String, Int>> {
    val out = ArrayList<Pair<String, Int>>(106)
    fun add(kc: Int, glfw: Int) {
        out += KeyEvent.keyCodeToString(kc).removePrefix("KEYCODE_") to glfw
    }
    // Pojav: GLFW_KEY_UNKNOWN = 0 (a megjegyzés szerint -1 lenne, de az
    // érték 0, ezért az UNKNOWN elem is 0-t küld).
    add(KeyEvent.KEYCODE_UNKNOWN, 0)
    add(KeyEvent.KEYCODE_HOME, 268) // GLFW_KEY_HOME
    add(KeyEvent.KEYCODE_BACK, 256) // GLFW_KEY_ESCAPE
    for (i in 0..9) add(KeyEvent.KEYCODE_0 + i, 48 + i)
    add(KeyEvent.KEYCODE_POUND, 51) // GLFW_KEY_3
    add(KeyEvent.KEYCODE_DPAD_UP, 265)
    add(KeyEvent.KEYCODE_DPAD_DOWN, 264)
    add(KeyEvent.KEYCODE_DPAD_LEFT, 263)
    add(KeyEvent.KEYCODE_DPAD_RIGHT, 262)
    for (i in 0..25) add(KeyEvent.KEYCODE_A + i, 65 + i)
    add(KeyEvent.KEYCODE_COMMA, 44)
    add(KeyEvent.KEYCODE_PERIOD, 46)
    add(KeyEvent.KEYCODE_ALT_LEFT, 342)
    add(KeyEvent.KEYCODE_ALT_RIGHT, 346)
    add(KeyEvent.KEYCODE_SHIFT_LEFT, 340)
    add(KeyEvent.KEYCODE_SHIFT_RIGHT, 344)
    add(KeyEvent.KEYCODE_TAB, 258)
    add(KeyEvent.KEYCODE_SPACE, 32)
    add(KeyEvent.KEYCODE_ENTER, 257)
    add(KeyEvent.KEYCODE_DEL, 259) // GLFW_KEY_BACKSPACE
    add(KeyEvent.KEYCODE_GRAVE, 96) // GLFW_KEY_GRAVE_ACCENT
    add(KeyEvent.KEYCODE_MINUS, 45)
    add(KeyEvent.KEYCODE_EQUALS, 61) // GLFW_KEY_EQUAL
    add(KeyEvent.KEYCODE_LEFT_BRACKET, 91)
    add(KeyEvent.KEYCODE_RIGHT_BRACKET, 93)
    add(KeyEvent.KEYCODE_BACKSLASH, 92)
    add(KeyEvent.KEYCODE_SEMICOLON, 59)
    add(KeyEvent.KEYCODE_APOSTROPHE, 39)
    add(KeyEvent.KEYCODE_SLASH, 47)
    add(KeyEvent.KEYCODE_AT, 50) // GLFW_KEY_2
    add(KeyEvent.KEYCODE_PLUS, 334) // GLFW_KEY_KP_ADD
    add(KeyEvent.KEYCODE_PAGE_UP, 266)
    add(KeyEvent.KEYCODE_PAGE_DOWN, 267)
    add(KeyEvent.KEYCODE_ESCAPE, 256)
    add(KeyEvent.KEYCODE_CTRL_LEFT, 341) // GLFW_KEY_LEFT_CONTROL
    add(KeyEvent.KEYCODE_CTRL_RIGHT, 345) // GLFW_KEY_RIGHT_CONTROL
    add(KeyEvent.KEYCODE_CAPS_LOCK, 280)
    add(KeyEvent.KEYCODE_BREAK, 284) // GLFW_KEY_PAUSE
    add(KeyEvent.KEYCODE_MOVE_HOME, 268)
    add(KeyEvent.KEYCODE_MOVE_END, 269)
    add(KeyEvent.KEYCODE_INSERT, 260)
    for (i in 0..11) add(KeyEvent.KEYCODE_F1 + i, 290 + i)
    add(KeyEvent.KEYCODE_NUM_LOCK, 282)
    for (i in 0..9) add(KeyEvent.KEYCODE_NUMPAD_0 + i, 320 + i)
    add(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 331)
    add(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 332)
    add(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 333)
    add(KeyEvent.KEYCODE_NUMPAD_ADD, 334)
    add(KeyEvent.KEYCODE_NUMPAD_DOT, 330) // GLFW_KEY_KP_DECIMAL
    add(KeyEvent.KEYCODE_NUMPAD_COMMA, 44)
    add(KeyEvent.KEYCODE_NUMPAD_ENTER, 335) // GLFW_KEY_KP_ENTER
    add(KeyEvent.KEYCODE_NUMPAD_EQUALS, 61)
    return out
}

/** A „Mapping” választó listája: a 9 speciális gomb, majd a 106 keycode. */
object KeycodeList {
    val entries: List<Pair<String, Int>> by lazy { customKeycodeEntries() }
    val labels: List<String> by lazy { Specials.names + entries.map { it.first } }
    val specialCount: Int get() = Specials.names.size

    /** Pojav `loadValues`: keycode → kiválasztó index. */
    fun positionOf(keycode: Int): Int =
        if (keycode < 0) keycode + specialCount
        else indexByValue(keycode) + specialCount

    /** Pojav listener: kiválasztó index → keycode. */
    fun valueAt(position: Int): Int =
        if (position < specialCount) position - specialCount
        else entries[(position - specialCount).coerceIn(0, entries.size - 1)].second

    /** Pojav `getIndexByValue`: lineáris keresés, nem találat → 0. */
    fun indexByValue(lwjglKey: Int): Int {
        val i = entries.indexOfFirst { it.second == lwjglKey }
        return if (i >= 0) i else 0
    }
}

/**
 * Képernyő-metrikák a dinamikus pozíciók kiértékeléséhez. A `unit` a
 * 800×360-as tervezési egység (u): px = dp-érték × unit.
 */
object CcMetrics {
    var physicalW: Int = 0
    var physicalH: Int = 0
    var unit: Float = 1f

    fun configure(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        physicalW = w
        physicalH = h
        unit = min(w / 800f, h / 360f)
    }

    fun dpToPx(v: Float): Float = v * unit
    fun pxToDp(v: Float): Float = if (unit > 0f) v / unit else v
    fun marginPx(): Int = dpToPx(2f).toInt()
    fun centerXStr(): String = (physicalW / 2f).toString()
    fun centerYStr(): String = (physicalH / 2f).toString()
}

/** Egy gomb adatai (Pojav `ControlData`, v8 mezőnevek). */
open class ControlData(
    var name: String = "button",
    keycodes: IntArray = IntArray(0),
    var dynamicX: String = CcMetrics.centerXStr(),
    var dynamicY: String = CcMetrics.centerYStr(),
    var width: Float = 50f,
    var height: Float = 50f,
) {
    /** Mindig 4 elem; a hiányzó helyek 0-k (GLFW_KEY_UNKNOWN). */
    var keycodes: IntArray = inflateKeycodes(keycodes)
    var isToggle: Boolean = false
    var opacity: Float = 1f
    var bgColor: Int = 0x4D000000
    var strokeColor: Int = -1
    var strokeWidth: Float = 0f
    var cornerRadius: Float = 0f
    var isSwipeable: Boolean = false
    var passThruEnabled: Boolean = false
    var displayInGame: Boolean = true
    var displayInMenu: Boolean = true

    /** Csak futáskor számolt (JSON-ba nem kerül): elrejthető-e a TOGGLECTRL-lel. */
    var isHideable: Boolean = false

    val widthPx: Float get() = CcMetrics.dpToPx(width)
    val heightPx: Float get() = CcMetrics.dpToPx(height)

    fun setWidthPx(px: Float) {
        width = CcMetrics.pxToDp(px)
    }

    fun setHeightPx(px: Float) {
        height = CcMetrics.pxToDp(px)
    }

    fun containsKeycode(keycode: Int): Boolean = keycodes.contains(keycode)

    /** Pojav `preProcessProperties` láthatósági szabálya. */
    open fun computeHideable() {
        isHideable = !containsKeycode(Specials.TOGGLECTRL) && !containsKeycode(Specials.VIRTUALMOUSE)
    }

    /** Pojav deep copy konstruktor: az `isHideable` nem másolódik. */
    open fun copyData(): ControlData {
        val c = ControlData(name, keycodes, dynamicX, dynamicY, width, height)
        c.isToggle = isToggle
        c.opacity = opacity
        c.bgColor = bgColor
        c.strokeColor = strokeColor
        c.strokeWidth = strokeWidth
        c.cornerRadius = cornerRadius
        c.isSwipeable = isSwipeable
        c.passThruEnabled = passThruEnabled
        c.displayInGame = displayInGame
        c.displayInMenu = displayInMenu
        return c
    }

    companion object {
        fun inflateKeycodes(keycodes: IntArray): IntArray {
            val out = intArrayOf(0, 0, 0, 0)
            for (i in 0 until min(keycodes.size, 4)) out[i] = keycodes[i]
            return out
        }
    }
}

/** Gombdrawer adatai (Pojav `ControlDrawerData`). */
class ControlDrawerData(
    val buttonProperties: ArrayList<ControlData> = ArrayList(),
    val properties: ControlData = ControlData("Drawer"),
    var orientation: Orientation = Orientation.LEFT,
) {
    enum class Orientation { DOWN, LEFT, UP, RIGHT, FREE }

    fun copyData(): ControlDrawerData {
        val subs = ArrayList<ControlData>(buttonProperties.size)
        for (d in buttonProperties) subs.add(d.copyData())
        return ControlDrawerData(subs, properties.copyData(), orientation)
    }

    companion object {
        fun getOrientations(): Array<Orientation> = arrayOf(Orientation.DOWN, Orientation.LEFT, Orientation.UP, Orientation.RIGHT, Orientation.FREE)

        fun orientationToInt(o: Orientation): Int = when (o) {
            Orientation.DOWN -> 0
            Orientation.LEFT -> 1
            Orientation.UP -> 2
            Orientation.RIGHT -> 3
            Orientation.FREE -> 4
        }

        fun intToOrientation(i: Int): Orientation? = when (i) {
            0 -> Orientation.DOWN
            1 -> Orientation.LEFT
            2 -> Orientation.UP
            3 -> Orientation.RIGHT
            4 -> Orientation.FREE
            else -> null
        }
    }
}

/** Joystick adatai (Pojav `ControlJoystickData`). */
class ControlJoystickData : ControlData {
    var forwardLock: Boolean = false
    var absolute: Boolean = false

    constructor() : super()

    constructor(other: ControlJoystickData) : super(
        other.name, other.keycodes, other.dynamicX, other.dynamicY, other.width, other.height,
    ) {
        isToggle = other.isToggle
        opacity = other.opacity
        bgColor = other.bgColor
        strokeColor = other.strokeColor
        strokeWidth = other.strokeWidth
        cornerRadius = other.cornerRadius
        isSwipeable = other.isSwipeable
        passThruEnabled = other.passThruEnabled
        displayInGame = other.displayInGame
        displayInMenu = other.displayInMenu
        forwardLock = other.forwardLock
        absolute = other.absolute
    }

    override fun computeHideable() {
        isHideable = true
    }

    override fun copyData(): ControlJoystickData = ControlJoystickData(this)
}

/** Egy teljes controlmap (Pojav `CustomControls`). */
class CustomControls {
    var version: Int = -1
    var scaledAt: Float = 100f
    var mControlDataList: MutableList<ControlData> = ArrayList()
    var mDrawerDataList: MutableList<ControlDrawerData> = ArrayList()
    var mJoystickDataList: MutableList<ControlJoystickData> = ArrayList()
}

/**
 * Dinamikus pozíció-kifejezés kiértékelése (a Pojav exp4j + `${változó}`
 * helyettesítésének megfelelője). Támogatott: + - * /, zárójelek, unárius
 * mínusz, számok, `px(x)` és `dp(x)`.
 */
object DynamicPos {
    private class Parser(private val s: String) {
        private var i = 0

        fun parse(): Double {
            val v = expr()
            skipWs()
            if (i < s.length) throw IllegalArgumentException("unexpected: ${s.substring(i)}")
            return v
        }

        private fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun peek(c: Char): Boolean = i < s.length && s[i] == c

        private fun expr(): Double {
            var v = term()
            while (true) {
                skipWs()
                if (peek('+')) {
                    i++
                    v += term()
                } else if (peek('-')) {
                    i++
                    v -= term()
                } else break
            }
            return v
        }

        private fun term(): Double {
            var v = factor()
            while (true) {
                skipWs()
                if (peek('*')) {
                    i++
                    v *= factor()
                } else if (peek('/')) {
                    i++
                    v /= factor()
                } else break
            }
            return v
        }

        private fun factor(): Double {
            skipWs()
            if (peek('+')) {
                i++
                return factor()
            }
            if (peek('-')) {
                i++
                return -factor()
            }
            if (peek('(')) {
                i++
                val v = expr()
                skipWs()
                if (!peek(')')) throw IllegalArgumentException("missing )")
                i++
                return v
            }
            if (i < s.length && (s[i].isLetter() || s[i] == '_')) {
                val start = i
                while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                val fn = s.substring(start, i)
                skipWs()
                if (!peek('(')) throw IllegalArgumentException("missing ( after $fn")
                i++
                val arg = expr()
                skipWs()
                if (!peek(')')) throw IllegalArgumentException("missing ) after $fn")
                i++
                return when (fn) {
                    "px" -> CcMetrics.dpToPx(arg.toFloat()).toDouble()
                    "dp" -> CcMetrics.pxToDp(arg.toFloat()).toDouble()
                    else -> throw IllegalArgumentException("unknown function $fn")
                }
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' ||
                    ((s[i] == '+' || s[i] == '-') && i > start && (s[i - 1] == 'e' || s[i - 1] == 'E')))
            ) i++
            if (i == start) throw IllegalArgumentException("number expected at $i in $s")
            return s.substring(start, i).toDouble()
        }
    }

    /**
     * A Pojav `insertDynamicPos` megfelelője. A `screenW/screenH` a
     * `${screen_width}` / `${screen_height}`, a `scaledAt` a
     * `${preferred_scale}`.
     */
    fun insert(
        data: ControlData,
        expr: String,
        scaledAt: Float = 100f,
        screenW: Int = CcMetrics.physicalW,
        screenH: Int = CcMetrics.physicalH,
    ): Float {
        val wPx = CcMetrics.dpToPx(data.width)
        val hPx = CcMetrics.dpToPx(data.height)
        val values = HashMap<String, String>(10)
        values["top"] = "0"
        values["left"] = "0"
        values["right"] = (screenW - wPx).toString()
        values["bottom"] = (screenH - hPx).toString()
        values["width"] = wPx.toString()
        values["height"] = hPx.toString()
        values["screen_width"] = screenW.toString()
        values["screen_height"] = screenH.toString()
        values["margin"] = CcMetrics.marginPx().toString()
        values["preferred_scale"] = scaledAt.toString()
        val filled = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}").replace(expr) { m ->
            values[m.groupValues[1]] ?: throw IllegalArgumentException("unknown variable ${m.value}")
        }
        return Parser(filled).parse().toFloat()
    }

    /** Kiértékelés hiba esetén a képernyő közepére esik vissza (mint a döntésünk). */
    fun xPos(data: ControlData, scaledAt: Float, screenW: Int = CcMetrics.physicalW, screenH: Int = CcMetrics.physicalH): Float =
        try {
            insert(data, data.dynamicX, scaledAt, screenW, screenH)
        } catch (_: Throwable) {
            screenW / 2f
        }

    fun yPos(data: ControlData, scaledAt: Float, screenW: Int = CcMetrics.physicalW, screenH: Int = CcMetrics.physicalH): Float =
        try {
            insert(data, data.dynamicY, scaledAt, screenW, screenH)
        } catch (_: Throwable) {
            screenH / 2f
        }

    /** Pojav `generateDynamicX`: abszolút x → dinamikus kifejezés. */
    fun generateX(x: Float, wPx: Float, sw: Int): String {
        val swf = sw.toFloat()
        return if (x + wPx / 2f > swf / 2f) {
            ((x + wPx) / swf).toString() + " * \${screen_width} - \${width}"
        } else {
            (x / swf).toString() + " * \${screen_width}"
        }
    }

    /** Pojav `generateDynamicY`. */
    fun generateY(y: Float, hPx: Float, sh: Int): String {
        val shf = sh.toFloat()
        return if (y + hPx / 2f > shf / 2f) {
            ((y + hPx) / shf).toString() + " * \${screen_height} - \${height}"
        } else {
            (y / shf).toString() + " * \${screen_height}"
        }
    }

    /**
     * Pojav `applySize`: egy másik gomb dinamikus kifejezésének előkészítése,
     * hogy a saját gombunk méreteire/preferred_scale-jére érvényes legyen.
     */
    fun applySize(equation: String, button: ControlData, preferredScale: Float = 100f): String =
        equation
            .replace("\${right}", "(\${screen_width} - \${width})")
            .replace("\${bottom}", "(\${screen_height} - \${height})")
            .replace("\${height}", "(px(" + CcMetrics.pxToDp(CcMetrics.dpToPx(button.height)) + ") /" + preferredScale + " * \${preferred_scale})")
            .replace("\${width}", "(px(" + CcMetrics.pxToDp(CcMetrics.dpToPx(button.width)) + ") / " + preferredScale + " * \${preferred_scale})")
}

/** JSON mentés/betöltés (Pojav Gson-mezőnevek, v8) és a régi verziók átalakítása. */
object ControlJson {
    private fun numOr(o: JSONObject, key: String, def: Float): Float =
        if (o.has(key) && !o.isNull(key)) o.optDouble(key, def.toDouble()).toFloat() else def

    private fun boolOr(o: JSONObject, key: String, def: Boolean): Boolean =
        if (o.has(key) && !o.isNull(key)) o.optBoolean(key, def) else def

    private fun strOr(o: JSONObject, key: String, def: String): String =
        if (o.has(key) && !o.isNull(key)) o.optString(key, def) else def

    private fun writeControl(o: JSONObject, d: ControlData) {
        o.put("dynamicX", d.dynamicX)
        o.put("dynamicY", d.dynamicY)
        o.put("isToggle", d.isToggle)
        o.put("passThruEnabled", d.passThruEnabled)
        o.put("name", d.name)
        o.put("keycodes", JSONArray().apply { for (k in d.keycodes) put(k) })
        o.put("opacity", d.opacity.toDouble())
        o.put("bgColor", d.bgColor)
        o.put("strokeColor", d.strokeColor)
        o.put("strokeWidth", d.strokeWidth.toDouble())
        o.put("cornerRadius", d.cornerRadius.toDouble())
        o.put("isSwipeable", d.isSwipeable)
        o.put("displayInGame", d.displayInGame)
        o.put("displayInMenu", d.displayInMenu)
        o.put("width", d.width.toDouble())
        o.put("height", d.height.toDouble())
    }

    /** Gson-viselkedés: csak a JSON-ban jelenlévő mezőket írjuk felül. */
    private fun readControl(o: JSONObject, d: ControlData) {
        if (o.has("dynamicX") && !o.isNull("dynamicX")) d.dynamicX = o.optString("dynamicX")
        if (o.has("dynamicY") && !o.isNull("dynamicY")) d.dynamicY = o.optString("dynamicY")
        d.isToggle = boolOr(o, "isToggle", d.isToggle)
        d.passThruEnabled = boolOr(o, "passThruEnabled", d.passThruEnabled)
        if (o.has("name") && !o.isNull("name")) d.name = o.optString("name")
        if (o.has("keycodes") && !o.isNull("keycodes")) {
            val arr = o.optJSONArray("keycodes")
            if (arr != null) {
                val ks = IntArray(arr.length())
                for (i in 0 until arr.length()) ks[i] = arr.optInt(i, 0)
                d.keycodes = ControlData.inflateKeycodes(ks)
            }
        }
        d.opacity = numOr(o, "opacity", d.opacity)
        if (o.has("bgColor") && !o.isNull("bgColor")) d.bgColor = o.optInt("bgColor", d.bgColor)
        if (o.has("strokeColor") && !o.isNull("strokeColor")) d.strokeColor = o.optInt("strokeColor", d.strokeColor)
        d.strokeWidth = numOr(o, "strokeWidth", d.strokeWidth)
        d.cornerRadius = numOr(o, "cornerRadius", d.cornerRadius)
        d.isSwipeable = boolOr(o, "isSwipeable", d.isSwipeable)
        d.displayInGame = boolOr(o, "displayInGame", d.displayInGame)
        d.displayInMenu = boolOr(o, "displayInMenu", d.displayInMenu)
        d.width = numOr(o, "width", d.width)
        d.height = numOr(o, "height", d.height)
    }

    private fun parseControl(o: JSONObject): ControlData {
        val d = ControlData()
        readControl(o, d)
        return d
    }

    private fun parseJoystick(o: JSONObject): ControlJoystickData {
        val d = ControlJoystickData()
        readControl(o, d)
        d.forwardLock = boolOr(o, "forwardLock", d.forwardLock)
        d.absolute = boolOr(o, "absolute", d.absolute)
        return d
    }

    private fun parseDrawer(o: JSONObject): ControlDrawerData {
        val subs = ArrayList<ControlData>()
        val arr = o.optJSONArray("buttonProperties")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val so = arr.optJSONObject(i) ?: continue
                subs.add(parseControl(so))
            }
        }
        val propsObj = o.optJSONObject("properties")
        val props = if (propsObj != null) parseControl(propsObj) else ControlData("Drawer")
        var orientation = ControlDrawerData.Orientation.LEFT
        if (o.has("orientation") && !o.isNull("orientation")) {
            val s = o.optString("orientation")
            orientation = try {
                ControlDrawerData.Orientation.valueOf(s)
            } catch (_: Throwable) {
                ControlDrawerData.Orientation.LEFT
            }
        }
        return ControlDrawerData(subs, props, orientation)
    }

    /** Gson stílusú parse: az inicializált alapértékeket csak a jelenlévő mezők írják felül. */
    private fun parseGson(root: JSONObject): CustomControls {
        val layout = CustomControls()
        if (root.has("version") && !root.isNull("version")) layout.version = root.optInt("version", -1)
        if (root.has("scaledAt") && !root.isNull("scaledAt")) layout.scaledAt = root.optDouble("scaledAt", 100.0).toFloat()
        if (root.has("mControlDataList") && !root.isNull("mControlDataList")) {
            val arr = root.optJSONArray("mControlDataList")
            if (arr != null) {
                val list = ArrayList<ControlData>(arr.length())
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(parseControl(it)) }
                layout.mControlDataList = list
            }
        }
        if (root.has("mDrawerDataList") && !root.isNull("mDrawerDataList")) {
            val arr = root.optJSONArray("mDrawerDataList")
            if (arr != null) {
                val list = ArrayList<ControlDrawerData>(arr.length())
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(parseDrawer(it)) }
                layout.mDrawerDataList = list
            }
        }
        if (root.has("mJoystickDataList") && !root.isNull("mJoystickDataList")) {
            val arr = root.optJSONArray("mJoystickDataList")
            if (arr != null) {
                val list = ArrayList<ControlJoystickData>(arr.length())
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(parseJoystick(it)) }
                layout.mJoystickDataList = list
            }
        }
        return layout
    }

    private fun isValidString(s: String?): Boolean = !s.isNullOrEmpty()

    // --- LayoutConverter: v1 ---
    private fun convertV1(root: JSONObject): CustomControls {
        val empty = CustomControls()
        val arr = root.optJSONArray("mControlDataList") ?: return empty
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            val n = ControlData()
            val keycodes = intArrayOf(0, 0, 0, 0)
            n.dynamicX = if (b.has("dynamicX")) b.optString("dynamicX") else ""
            n.dynamicY = if (b.has("dynamicY")) b.optString("dynamicY") else ""
            if (!isValidString(n.dynamicX) && b.has("x")) {
                val ratio = b.optDouble("x", 0.0) / CcMetrics.physicalW
                n.dynamicX = "$ratio * \${screen_width}"
            }
            if (!isValidString(n.dynamicY) && b.has("y")) {
                val ratio = b.optDouble("y", 0.0) / CcMetrics.physicalH
                n.dynamicY = "$ratio * \${screen_height}"
            }
            n.name = if (b.has("name")) b.optString("name") else "button"
            n.opacity = ((b.optInt("transparency", 0) - 100) * -1) / 100f
            n.passThruEnabled = b.optBoolean("passThruEnabled", false)
            n.isToggle = b.optBoolean("isToggle", false)
            n.setHeightPx(b.optInt("height", 50).toFloat())
            n.setWidthPx(b.optInt("width", 50).toFloat())
            n.bgColor = 0x4d000000
            n.strokeWidth = 0f
            if (b.optBoolean("isRound", false)) n.cornerRadius = 35f
            var next = 0
            if (b.optBoolean("holdShift", false) && next < 4) keycodes[next++] = 340
            if (b.optBoolean("holdCtrl", false) && next < 4) keycodes[next++] = 341
            if (b.optBoolean("holdAlt", false) && next < 4) keycodes[next++] = 342
            if (next < 4) keycodes[next] = b.optInt("keycode", 0)
            n.keycodes = keycodes
            empty.mControlDataList.add(n)
        }
        if (root.has("scaledAt")) empty.scaledAt = root.optDouble("scaledAt", 100.0).toFloat()
        empty.version = 3
        return empty
    }

    // --- LayoutConverter: v2 ---
    private fun convertV2(root: JSONObject, layout: CustomControls) {
        val mainArray = root.optJSONArray("mControlDataList")
        if (mainArray != null) {
            for (i in 0 until min(mainArray.length(), layout.mControlDataList.size)) {
                val b = mainArray.optJSONObject(i) ?: continue
                val n = layout.mControlDataList[i]
                if (!isValidString(n.dynamicX) && b.has("x")) {
                    val ratio = b.optDouble("x", 0.0) / CcMetrics.physicalW
                    n.dynamicX = "$ratio * \${screen_width}"
                }
                if (!isValidString(n.dynamicY) && b.has("y")) {
                    val ratio = b.optDouble("y", 0.0) / CcMetrics.physicalH
                    n.dynamicY = "$ratio * \${screen_height}"
                }
            }
        }
        val drawerArray = root.optJSONArray("mDrawerDataList")
        if (drawerArray != null) {
            for (i in 0 until min(drawerArray.length(), layout.mDrawerDataList.size)) {
                val b = drawerArray.optJSONObject(i) ?: continue
                val bp = b.optJSONObject("properties") ?: continue
                val n = layout.mDrawerDataList[i].properties
                if (!isValidString(n.dynamicX) && bp.has("x")) {
                    val ratio = bp.optDouble("x", 0.0) / CcMetrics.physicalW
                    n.dynamicX = "$ratio * \${screen_width}"
                }
                if (!isValidString(n.dynamicY) && bp.has("y")) {
                    val ratio = bp.optDouble("y", 0.0) / CcMetrics.physicalH
                    n.dynamicY = "$ratio * \${screen_height}"
                }
            }
        }
        convertStrokeWidth(layout)
        layout.version = 3
    }

    private fun computeStrokeWidth(widthInPercent: Float, wPx: Float, hPx: Float): Int {
        val maxSize = maxOf(wPx, hPx)
        return ((maxSize / 2f) * (widthInPercent / 100f)).toInt()
    }

    private fun convertStrokeWidth(layout: CustomControls) {
        for (d in layout.mControlDataList) {
            d.strokeWidth = CcMetrics.pxToDp(computeStrokeWidth(d.strokeWidth, CcMetrics.dpToPx(d.width), CcMetrics.dpToPx(d.height)).toFloat())
        }
        for (dd in layout.mDrawerDataList) {
            val p = dd.properties
            p.strokeWidth = CcMetrics.pxToDp(computeStrokeWidth(p.strokeWidth, CcMetrics.dpToPx(p.width), CcMetrics.dpToPx(p.height)).toFloat())
            for (sub in dd.buttonProperties) {
                // Pojav typo: a sub-buttonnál a drawer szélességét használja kétszer.
                sub.strokeWidth = CcMetrics.pxToDp(computeStrokeWidth(sub.strokeWidth, CcMetrics.dpToPx(p.width), CcMetrics.dpToPx(p.width)).toFloat())
            }
        }
    }

    // --- LayoutConverter: v6/v7 -> v8 ---
    private fun convertV6_7(layout: CustomControls) {
        for (j in layout.mJoystickDataList) {
            val wPx = CcMetrics.dpToPx(j.width)
            val hPx = CcMetrics.dpToPx(j.height)
            if (hPx > wPx) {
                val ratio = hPx / wPx
                j.dynamicX = j.dynamicX.replace("\${height}", "($ratio * \${height})")
                j.dynamicY = j.dynamicY.replace("\${height}", "($ratio * \${height})") + " + (" + (ratio - 1) + " * \${height})"
                j.height = j.width
            }
        }
        layout.version = 8
    }

    /** Fájl beolvasása szükség esetén átalakítással (v1/v2 esetén visszaírás). */
    fun parse(text: String, rewrite: ((String) -> Unit)? = null): CustomControls {
        val root = JSONObject(text)
        if (!root.has("version")) {
            val layout = convertV1(root)
            layout.version = 8
            rewrite?.invoke(toJson(layout))
            return layout
        }
        val version = root.optInt("version", -1)
        return when (version) {
            2 -> {
                val layout = parseGson(root)
                convertV2(root, layout)
                layout.version = 8
                rewrite?.invoke(toJson(layout))
                layout
            }
            3, 4, 5 -> {
                val layout = parseGson(root)
                convertStrokeWidth(layout)
                layout.version = 6
                layout
            }
            6, 7 -> {
                val layout = parseGson(root)
                convertV6_7(layout)
                layout
            }
            8 -> parseGson(root)
            else -> throw IllegalArgumentException("Unsupported control layout version: $version")
        }
    }

    fun toJson(layout: CustomControls): String {
        val root = JSONObject()
        root.put("version", 8)
        layout.version = 8
        root.put("scaledAt", layout.scaledAt.toDouble())
        root.put("mControlDataList", JSONArray().apply { for (d in layout.mControlDataList) put(JSONObject().also { writeControl(it, d) }) })
        root.put("mDrawerDataList", JSONArray().apply {
            for (dd in layout.mDrawerDataList) {
                val o = JSONObject()
                o.put("buttonProperties", JSONArray().apply { for (s in dd.buttonProperties) put(JSONObject().also { writeControl(it, s) }) })
                o.put("properties", JSONObject().also { writeControl(it, dd.properties) })
                o.put("orientation", dd.orientation.name)
                put(o)
            }
        })
        root.put("mJoystickDataList", JSONArray().apply {
            for (j in layout.mJoystickDataList) {
                val o = JSONObject()
                writeControl(o, j)
                o.put("forwardLock", j.forwardLock)
                o.put("absolute", j.absolute)
                put(o)
            }
        })
        return root.toString()
    }
}

/** A beépített alap controlmap (800×360-as tervezőtérből generált dinamikus pozíciókkal). */
object DefaultControlLayout {
    fun build(): CustomControls {
        val cc = CustomControls()
        cc.version = 8
        cc.scaledAt = 100f
        val sw = 800
        val sh = 360

        fun add(name: String, x: Int, y: Int, w: Int, h: Int, key: Int, toggle: Boolean = false) {
            val d = ControlData(
                name = name,
                keycodes = intArrayOf(key),
                dynamicX = DynamicPos.generateX(x.toFloat(), w.toFloat(), sw),
                dynamicY = DynamicPos.generateY(y.toFloat(), h.toFloat(), sh),
                width = w.toFloat(),
                height = h.toFloat(),
            )
            d.isToggle = toggle
            cc.mControlDataList.add(d)
        }

        // Bal felső menüsor: DEBUG, CHAT, KEYBOARD, TAB, alatta 3RD.
        add("DEBUG", 3, 3, 80, 30, 292)
        add("CHAT", 85, 3, 80, 30, 84)
        add("KEYBOARD", 167, 3, 80, 30, Specials.KEYBOARD)
        add("TAB", 249, 3, 80, 30, 258)
        add("3RD", 3, 35, 80, 30, 294)
        // Jobb felül: MOUSE (emulált egér ki/be).
        add("MOUSE", 720, 3, 80, 30, Specials.VIRTUALMOUSE)
        // Bal alsó 3×3 D-pad.
        add("PRI", 3, 205, 50, 50, Specials.MOUSEPRI)
        add("▲", 55, 205, 50, 50, 87)
        add("SEC", 107, 205, 50, 50, Specials.MOUSESEC)
        add("◀", 3, 257, 50, 50, 65)
        add("◇", 55, 257, 50, 50, 340)
        add("▶", 107, 257, 50, 50, 68)
        add("GUI", 3, 309, 50, 50, Specials.TOGGLECTRL)
        add("▼", 55, 309, 50, 50, 83)
        add("INV", 107, 309, 50, 50, 69)
        // Jobb alsó: JUMP (SPACE), felirata a Pojav-os „⬛” glyph.
        add("⬛", 697, 260, 50, 50, 32)
        return cc
    }
}

/** Controlmap-fájlok kezelése: a filesDir/controlmaps mappa json fájljai, aktív térkép a prefs-ben. */
object ControlMaps {
    const val PREFS = "mvp_controlmaps"
    const val PREF_DEFAULT = "default_controlmap"
    const val DEFAULT_NAME = "default"

    fun dir(filesDir: File): File = File(filesDir, "controlmaps").apply { mkdirs() }

    fun prefs(context: android.content.Context): SharedPreferences =
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)

    fun defaultMapName(context: android.content.Context): String =
        prefs(context).getString(PREF_DEFAULT, DEFAULT_NAME) ?: DEFAULT_NAME

    fun fileFor(context: android.content.Context, name: String): File =
        File(dir(context.filesDir), if (name.endsWith(".json")) name else "$name.json")

    /** Az alapértelmezett térkép neve fájlnév nélkül (pl. „default”). */
    fun ensureDefault(context: android.content.Context) {
        val f = fileFor(context, DEFAULT_NAME)
        if (!f.isFile) {
            try {
                f.writeText(ControlJson.toJson(DefaultControlLayout.build()))
            } catch (_: Throwable) {
            }
        }
    }

    /** Az aktív (default) térkép betöltése; hiba/hiányzó fájl esetén a beépített alap. */
    fun loadActive(context: android.content.Context): CustomControls {
        ensureDefault(context)
        val name = defaultMapName(context)
        val f = fileFor(context, name)
        if (f.isFile) {
            try {
                return loadFile(f)
            } catch (_: Throwable) {
            }
        }
        val def = fileFor(context, DEFAULT_NAME)
        if (name != DEFAULT_NAME && def.isFile) {
            try {
                return loadFile(def)
            } catch (_: Throwable) {
            }
        }
        return DefaultControlLayout.build()
    }

    fun loadFile(file: File): CustomControls {
        val text = file.readText()
        return ControlJson.parse(text) { newText -> try { file.writeText(newText) } catch (_: Throwable) {} }
    }

    fun saveFile(file: File, layout: CustomControls) {
        file.parentFile?.mkdirs()
        file.writeText(ControlJson.toJson(layout))
    }

    fun listFiles(context: android.content.Context): List<File> {
        ensureDefault(context)
        val files = dir(context.filesDir).listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray()
        return files.sortedBy { it.name.lowercase() }
    }
}
