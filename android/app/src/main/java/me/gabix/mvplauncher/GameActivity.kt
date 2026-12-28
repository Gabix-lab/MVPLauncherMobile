package me.gabix.mvplauncher

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import net.kdt.pojavlaunch.utils.JREUtils
import org.json.JSONObject
import org.lwjgl.glfw.CallbackBridge
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A saját folyamatú (`:game`) játékablak.
 *
 * A JVM folyamatonként egyszer hozható létre, ezért ez az Activity külön
 * folyamatban fut. A képernyő egy [SurfaceView], amelynek felületét a Pojav
 * natív hídja (`libpojavexec.so` → `JREUtils.setupBridgeWindow`) veszi át:
 * erre az EGL-felületre rajzol a GLFW stub + LWJGL + GL4ES + OpenAL.
 *
 * A játék indítása a felület létrejöttekor, háttérszálon történik:
 * 1. a `lwjgl-glfw-classes.jar` (Pojav-féle LWJGL + GLFW stub) kimásolása
 *    az assets-ből a `filesDir/runtime/lwjgl3/` alá,
 * 2. `NativeBridge.init(...)` a runtime infóval (natív könyvtár, képernyő),
 * 3. `NativeBridge.launchGame(version)` → JVM + Fabric `KnotClient`.
 *
 * A JVM kimenete a `logs/game-stdout.log`-ba kerül, az állapot a
 * `logs/game-status.json`-ba; ez a képernyő 500 ms-onként pollozza mindkettőt,
 * és a logcatbe (`mvp-game`) is továbbítja a sorokat. Futó játék közben az
 * állapotsáv eltűnik, hogy a játékot ne takarja.
 */
class GameActivity : Activity() {

    companion object {
        private const val POLL_MS = 500L
        private const val MAX_LOG_CHARS = 60_000
        private const val TAG = "mvp-game"
        // 32 bites ABI-n a JVM címtartománya nem bír el 1024 MB-ot (fölötte el sem indul).
        private const val RAM_MAX_32BIT = 768
        private const val LWJGL_ASSET = "lwjgl3/lwjgl-glfw-classes.jar"
        private const val PREFS = "mvp_prefs"
        private const val PREF_TOUCH_CONTROLS = "touch_controls"
        // Quick settings (PojavLauncher-minta) kulcsok a SharedPreferences-ben.
        private const val PREF_QUICK_RESOLUTION = "quick_resolution"
        private const val PREF_QUICK_MOUSE_SPEED = "quick_mouse_speed"
        private const val PREF_QUICK_GYRO = "quick_gyro"
        private const val PREF_QUICK_GYRO_INVERT_X = "quick_gyro_invert_x"
        private const val PREF_QUICK_GYRO_INVERT_Y = "quick_gyro_invert_y"
        private const val PREF_QUICK_GYRO_SENSITIVITY = "quick_gyro_sensitivity"
        private const val PREF_QUICK_DISABLE_GESTURES = "quick_disable_gestures"
        private const val PREF_QUICK_LONG_PRESS = "quick_long_press"
        // A Pojav csúszkáinak tartományai/lépései (integers.xml).
        private const val RES_MIN = 25
        private const val RES_MAX = 100
        private const val RES_STEP = 5
        private const val SENS_MIN = 25
        private const val SENS_MAX = 300
        private const val SENS_STEP = 5
        private const val DELAY_MIN = 100
        private const val DELAY_MAX = 1000
        private const val DELAY_STEP = 10
        // Emulált egér (MOUSE gomb): relatív kurzormozgatás alapérzékenysége
        // (a Quick settings „Mouse Speed” ezt szorozza 25–300%-kal).
        private const val VM_SENSITIVITY = 1.6f
        // Giroszkóp (Pojav GyroControl): alsó küszöbök és bemelegítés.
        private const val GYRO_SINGLE_AXIS_THRESHOLD = 1.13f
        private const val GYRO_MULTI_AXIS_THRESHOLD = 1.3f
        private const val GYRO_WARMUP = 2
        private val SUPPORTED_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")
        private val COLOR_BG = Color.parseColor("#101219")
        private val COLOR_CARD_HIGH = Color.parseColor("#2A2F45")
        private val COLOR_DANGER = Color.parseColor("#5A2330")
        private val COLOR_SUCCESS = Color.parseColor("#3DDC97")
        private val COLOR_ERROR = Color.parseColor("#FF6B7A")
        private val COLOR_TEXT = Color.parseColor("#ECEFF6")
        private val COLOR_MUTED = Color.parseColor("#9AA0B4")
        // A jobb oldali menüpanel (PojavLauncher-szerű): sötétszürke panel,
        // fehér sorok, világosabb elválasztó vonalak.
        private val COLOR_DRAWER = Color.parseColor("#424242")
        private val COLOR_DRAWER_DIVIDER = Color.parseColor("#4F4F4F")
        private val COLOR_ROW_PRESSED = Color.parseColor("#5C5C5C")
    }

    private val handler = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private var version = "1.19.4"
    private lateinit var logFile: File
    private lateinit var statusFile: File
    private lateinit var surfaceView: SurfaceView
    private lateinit var controlsView: TouchControlsView
    private lateinit var overlay: LinearLayout
    // Menüpanel (a fent középen lévő fogaskerék nyitja): teljes képernyős,
    // átlátszó befogadó (a bal oldali átlátszó részre koppintva záródik),
    // benne a jobb oldali menüpanel és a bal oldali „Quick settings” panel.
    // A vezérlő fölött, az overlay alatt van.
    private lateinit var drawerHost: FrameLayout
    private lateinit var drawerPanel: LinearLayout
    private lateinit var quickPanel: LinearLayout
    // Quick settings (Pojav-minta): jobb oldali panel csúszkákkal és
    // kapcsolókkal. Az értékek élőben érvényesülnek, OK ment, CANCEL visszaállít.
    private lateinit var quickResolutionBar: PojavSeekBar
    private lateinit var quickResolutionValue: TextView
    private lateinit var quickGyroRow: View
    private lateinit var quickGyroSwitch: PojavSwitch
    private lateinit var quickGyroInvertXRow: View
    private lateinit var quickGyroInvertXSwitch: PojavSwitch
    private lateinit var quickGyroInvertYRow: View
    private lateinit var quickGyroInvertYSwitch: PojavSwitch
    private lateinit var quickGyroSensLabelRow: View
    private lateinit var quickGyroSensBar: PojavSeekBar
    private lateinit var quickGyroSensValue: TextView
    private lateinit var quickMouseSpeedBar: PojavSeekBar
    private lateinit var quickMouseSpeedValue: TextView
    private lateinit var quickGesturesSwitch: PojavSwitch
    private lateinit var quickDelayLabelRow: View
    private lateinit var quickDelayBar: PojavSeekBar
    private lateinit var quickDelayValue: TextView
    private lateinit var quickScroll: ScrollView
    private var quickOrigResolution = 100
    private var quickOrigMouseSpeed = 100
    private var quickOrigGyro = false
    private var quickOrigGyroInvertX = false
    private var quickOrigGyroInvertY = false
    private var quickOrigGyroSensitivity = 100
    private var quickOrigDisableGestures = false
    private var quickOrigLongPress = 300
    // „Custom controls” szerkesztő (Pojav-minta): teljes képernyős overlay.
    private lateinit var editorView: ControlEditorView
    private var gearPointerId = -1
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var resumeButton: Button
    private lateinit var controlsButton: Button
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val logBuffer = StringBuilder()
    private var readOffset = 0L
    private var lastStatusSig = ""
    private var finished = false
    private var launchStarted = false
    private var gameRunning = false

    // --- Quick settings állapota (élő értékek, a prefs-ből töltve) ---
    private var resolutionPercent = 100
    private var mouseSpeedPercent = 100
    private var gyroEnabled = false
    private var gyroInvertX = false
    private var gyroInvertY = false
    private var gyroSensitivityPercent = 100
    private var disableGestures = false
    private var longPressMs = 300
    private var baseSurfaceW = 0
    private var baseSurfaceH = 0
    private var scaledSurfaceW = 0
    private var scaledSurfaceH = 0

    // --- Giroszkóp (Pojav GyroControl mintája) ---
    private var sensorManager: SensorManager? = null
    private var gyroSensor: Sensor? = null
    private var deviceSupportsGyro = false
    private var gyroListening = false
    private var gyroOrientationEnabled = false
    private var gyroWarmup = 0
    private var gyroSwapXY = false
    private var gyroXFactor = 1f
    private var gyroYFactor = 1f
    private var gyroStoredX = 0f
    private var gyroStoredY = 0f
    private val gyroPrevRotation = FloatArray(16)
    private val gyroCurRotation = FloatArray(16)
    private val gyroAngleDiff = FloatArray(3)

    // --- Érintés: képernyős vezérlő gombok + nézés/kurzor/koppintás ---
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private val pointerButtons = HashMap<Int, TouchControlsView.Button>()
    private val consumedPointers = HashSet<Int>()
    private var nonGrabPointerId = -1
    private var grabPointerId = -1
    private var grabStartX = 0f
    private var grabStartY = 0f
    private var grabLastX = 0f
    private var grabLastY = 0f
    private var grabDownTime = 0L
    private var grabMoved = false
    // HUD hotbar: a képernyő alján lévő slotra indított koppintás (0..8) vagy -1.
    private var grabHotbarSlot = -1
    private var tapPointerId = -1
    private var tapStartX = 0f
    private var tapStartY = 0f
    private var tapDownTime = 0L
    private var tapMoved = false
    private var lastGrabState = false
    // PC mód: a képernyős gombok rejtve, grab módban a szabad ujj/egér
    // lenyomása azonnali bal egérgomb (bányászat/ütés nyomvatartással).
    private var controlsEnabled = true
    private var grabMouseHeld = false
    // Valódi egér (USB/Bluetooth): hover, görgő, pointer capture.
    private var hasMouse = false
    private var pointerCaptured = false
    private var capturedButtons = 0
    // Emulált egér (MOUSE gomb): touchpad-szerű relatív kurzor + kattintások.
    // A kurzor a játék ablakának koordinátáiban (window coordinates) él.
    private var virtualMouse = false
    private var vmX = 0f
    private var vmY = 0f
    private var vmPointerId = -1
    private var vmSecondId = -1
    private var vmStartX = 0f
    private var vmStartY = 0f
    private var vmLastX = 0f
    private var vmLastY = 0f
    private var vmDownTime = 0L
    private var vmSecondDownTime = 0L
    private var vmSecondStartX = 0f
    private var vmSecondStartY = 0f
    private var vmMoved = false
    private var vmSecondMoved = false
    private var vmLeftHeld = false
    private var vmTapSuppressed = false
    private var vmSecondTouched = false
    private var vmHotbarSlot = -1

    // Képernyő-billentyűzet (HUD „KEYBOARD” gomb): egy rejtett, 1×1 px-es
    // szövegmező fogadja az IME beírását, és a szöveg különbségét karakterenként
    // (sendChar) / backspace-ként (GLFW 259) / Enterként (257) küldi a játékba.
    private lateinit var keyInput: EditText
    // A képernyő-billentyűzettel beírt szöveg nagy, olvasható sávja a képernyő
    // tetején (a játék chat sora a billentyűzet mögött lehet).
    private lateinit var keyPreview: TextView
    private var softKeyboardVisible = false
    private var keyInputLast = ""
    private var keyInputBusy = false
    private var softKeyboardShownAt = 0L
    @Volatile private var connSeq = 0
    @Volatile private var activeConnId = 0

    // A Minecraft GUI-skálájának gyorsítótára (options.txt guiScale + ablakméret).
    private var guiScaleCache = 0f
    private var guiScaleStamp = -1L
    private var guiScaleWinW = 0
    private var guiScaleWinH = 0

    /** Hosszú nyomás (emulált egér): a bal egérgomb nyomva tartása (bányászat, tárgy húzása). */
    private val vmHoldRunnable = Runnable {
        if (virtualMouse && vmPointerId >= 0 && !vmMoved && !vmTapSuppressed && vmSecondId < 0 &&
            !vmLeftHeld && vmHotbarSlot < 0 && !(CallbackBridge.isGrabbing && disableGestures)
        ) {
            vmLeftHeld = true
            if (!CallbackBridge.isGrabbing) CallbackBridge.sendCursorPos(vmX, vmY)
            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, true)
        }
    }

    /**
     * Hosszú nyomás grab módban (nem PC mód): a „Trigger long press delay”
     * letelte után a bal egérgomb lenyomva marad (bányászat/ütés), felengedéskor
     * felengedve. Mozgásra a hosszú nyomás nem indul (az nézés).
     */
    private val grabHoldRunnable = Runnable {
        if (CallbackBridge.isGrabbing && grabPointerId >= 0 && !grabMoved && !grabMouseHeld &&
            grabHotbarSlot < 0 && tapPointerId < 0 && controlsEnabled && !disableGestures
        ) {
            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, true)
            grabMouseHeld = true
        }
    }

    /** Giroszkóp figyelő (a Pojav GyroControl-jának átirata). */
    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!gyroEnabled || !gameRunning || isMenuOpen()) return
            val grabbing = CallbackBridge.isGrabbing
            if (!grabbing && !virtualMouse) return
            System.arraycopy(gyroCurRotation, 0, gyroPrevRotation, 0, 16)
            SensorManager.getRotationMatrixFromVector(gyroCurRotation, event.values)
            if (gyroWarmup > 0) {
                gyroWarmup--
                return
            }
            SensorManager.getAngleChange(gyroAngleDiff, gyroCurRotation, gyroPrevRotation)
            val gain = gyroSensitivityPercent / 100f
            gyroStoredX += gyroAngleDiff[1] * 1000f * gain
            gyroStoredY += gyroAngleDiff[2] * 1000f * gain

            var update = false
            var dx = 0f
            var dy = 0f
            val absX = abs(gyroStoredX)
            val absY = abs(gyroStoredY)
            if (absX + absY > GYRO_MULTI_AXIS_THRESHOLD) {
                dx = (if (gyroSwapXY) gyroStoredY else gyroStoredX) * gyroXFactor
                dy = (if (gyroSwapXY) gyroStoredX else gyroStoredY) * gyroYFactor
                gyroStoredX = 0f
                gyroStoredY = 0f
                update = true
            } else {
                if (absX > GYRO_SINGLE_AXIS_THRESHOLD) {
                    dx = (if (gyroSwapXY) gyroStoredY else gyroStoredX) * gyroXFactor
                    gyroStoredX = 0f
                    update = true
                }
                if (absY > GYRO_SINGLE_AXIS_THRESHOLD) {
                    dy = (if (gyroSwapXY) gyroStoredX else gyroStoredY) * gyroYFactor
                    gyroStoredY = 0f
                    update = true
                }
            }
            if (!update) return
            if (grabbing) {
                CallbackBridge.mouseX -= dx
                CallbackBridge.mouseY += dy
                CallbackBridge.sendCursorPos(CallbackBridge.mouseX, CallbackBridge.mouseY)
            } else if (virtualMouse) {
                val winW = CallbackBridge.windowWidth.takeIf { it > 0 } ?: return
                val winH = CallbackBridge.windowHeight.takeIf { it > 0 } ?: return
                // Ugyanaz a képlet, mint a grab módban (mouseX -= dx, mouseY += dy).
                vmX = (vmX - dx).coerceIn(0f, (winW - 1).coerceAtLeast(0).toFloat())
                vmY = (vmY + dy).coerceIn(0f, (winH - 1).coerceAtLeast(0).toFloat())
                CallbackBridge.sendCursorPos(vmX, vmY)
                updateVmCursorView()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Giroszkóp tengelyeinek igazítása a képernyő forgatásához (Pojav minta). */
    private val gyroOrientationListener: OrientationEventListener by lazy {
        object : OrientationEventListener(this, SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                if (!gyroEnabled || !gameRunning || isMenuOpen()) return
                if (!CallbackBridge.isGrabbing && !virtualMouse) return
                @Suppress("DEPRECATION")
                when (windowManager.defaultDisplay.rotation) {
                    Surface.ROTATION_90, Surface.ROTATION_270 -> {
                        gyroSwapXY = false
                        if (orientation in 226..314) {
                            gyroXFactor = -1f
                            gyroYFactor = 1f
                        } else if (orientation in 46..134) {
                            gyroXFactor = 1f
                            gyroYFactor = -1f
                        }
                    }
                    Surface.ROTATION_0, Surface.ROTATION_180 -> {
                        gyroSwapXY = true
                        if (orientation > 315 || orientation < 45) {
                            gyroXFactor = 1f
                            gyroYFactor = 1f
                        } else if (orientation in 136..224) {
                            gyroXFactor = -1f
                            gyroYFactor = -1f
                        }
                    }
                }
                if (gyroInvertX) gyroXFactor *= -1f
                if (gyroInvertY) gyroYFactor *= -1f
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollOnce()
            if (!finished) handler.postDelayed(this, POLL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        version = intent.getStringExtra("version")?.takeIf { it.isNotBlank() } ?: "1.19.4"
        controlsEnabled = prefs.getBoolean(PREF_TOUCH_CONTROLS, true)
        // Quick settings értékei (PojavLauncher defaultok: 100%, 100%, 100%,
        // 300 ms, gyro/gestures ki).
        resolutionPercent = prefs.getInt(PREF_QUICK_RESOLUTION, 100).coerceIn(RES_MIN, RES_MAX)
        mouseSpeedPercent = prefs.getInt(PREF_QUICK_MOUSE_SPEED, 100).coerceIn(SENS_MIN, SENS_MAX)
        gyroEnabled = prefs.getBoolean(PREF_QUICK_GYRO, false)
        gyroInvertX = prefs.getBoolean(PREF_QUICK_GYRO_INVERT_X, false)
        gyroInvertY = prefs.getBoolean(PREF_QUICK_GYRO_INVERT_Y, false)
        gyroSensitivityPercent = prefs.getInt(PREF_QUICK_GYRO_SENSITIVITY, 100)
            .coerceIn(SENS_MIN, SENS_MAX)
        disableGestures = prefs.getBoolean(PREF_QUICK_DISABLE_GESTURES, false)
        longPressMs = prefs.getInt(PREF_QUICK_LONG_PRESS, 300).coerceIn(DELAY_MIN, DELAY_MAX)
        // Giroszkóp: a Pojav a game rotation vectort használja; ha nincs
        // giroszkóp (pl. Redmi 9C), a kapcsoló rejtve marad.
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sensorManager = sm
        gyroSensor = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        deviceSupportsGyro = gyroSensor != null ||
            sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
        val logsDir = File(filesDir, "instances/$version/logs")
        logsDir.mkdirs()
        logFile = File(logsDir, "game-stdout.log")
        statusFile = File(logsDir, "game-status.json")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A képernyő-billentyűzet (IME) NE méretezze át az ablakot: különben a
        // játék felülete (és vele a Minecraft GUI-skálája) lezsugorodik, és
        // minden olvashatatlanul apró lesz. A játék végig teljes méretben fut,
        // a billentyűzet ráúszik; a beírt szöveget a [keyPreview] sáv mutatja.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        CallbackBridge.setApplicationContext(applicationContext)
        buildUi()
        applyImmersiveFullscreen()
        setStatus("Játék folyamat indul…", false)
        handler.post(pollRunnable)
    }

    override fun onDestroy() {
        disableGyro()
        handler.removeCallbacksAndMessages(null)
        bg.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    /** Back gomb: futó játékban ESC (pause menü), overlay nyitva → bezárás, különben kilépés. */
    @Deprecated("Az Activity back gombját a dispatchKeyEvent kezeli")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        // Nyitott képernyő-billentyűzet: Back csak a billentyűzetet rejti el.
        if (softKeyboardVisible) {
            hideSoftKeyboard()
            return
        }
        if (!gameRunning) {
            exitProcess()
            return
        }
        if (overlay.visibility == View.VISIBLE) {
            hideOverlay()
        } else if (isDrawerOpen()) {
            closeDrawer()
        } else if (editorView.visibility == View.VISIBLE) {
            editorView.askToExit()
        } else {
            CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_ESCAPE)
        }
    }

    private fun exitProcess() {
        markExitedIfActive()
        bg.shutdownNow()
        Process.killProcess(Process.myPid())
        finish()
    }

    /** „Force quit” a menüben: megerősítés után azonnal leállítja a játék folyamatát. */
    private fun confirmForceQuit() {
        closeDrawer()
        AlertDialog.Builder(this)
            .setTitle("Force quit")
            .setMessage("Kényszerítve leállítod a játék folyamatát. A nem mentett játék elveszik.")
            .setPositiveButton("Force quit") { _, _ -> forceQuit() }
            .setNegativeButton("Mégse", null)
            .show()
    }

    /**
     * Azonnali, kényszerített kilépés: a szándékos kilépést jelöljük (hogy a
     * főképernyő ne mutasson crash log ablakt), majd a játékot futtató
     * folyamatot (a ":game" folyamatot) SIGKILL-lel, a Minecraft saját
     * leállítási folyamata nélkül leállítjuk.
     */
    private fun forceQuit() {
        markExitedIfActive()
        try { bg.shutdownNow() } catch (_: Throwable) {}
        Process.killProcess(Process.myPid())
        Runtime.getRuntime().halt(0)
    }

    /**
     * Ha a felhasználó szándékosan lép ki (Back / "Folyamat leállítása"),
     * ne tűnjön összeomlásnak: a `starting` és a `running` állapotot `exited`-re
     * írjuk, így a főképernyő nem mutat crash log ablakot. A `failed`
     * állapotot meghagyjuk, hogy a hiba oka a launcherben is látszódjon.
     */
    private fun markExitedIfActive() {
        try {
            if (!::statusFile.isInitialized) return
            if (!statusFile.isFile) return
            val o = JSONObject(statusFile.readText())
            val state = o.optString("state")
            if (state == "starting" || state == "running") {
                o.put("state", "exited")
                o.put(
                    "message",
                    if (state == "starting") "Az indítás megszakítva." else "A játék leállítva."
                )
                o.put("updatedAt", System.currentTimeMillis())
                statusFile.writeText(o.toString())
            }
        } catch (_: Throwable) {
        }
    }

    /** Indítás előtti hiba (pl. hiányzó LWJGL jar): a státuszfájlba is beírjuk. */
    private fun writeFailedStatus(message: String) {
        try {
            if (!::statusFile.isInitialized) return
            val o = JSONObject().apply {
                put("state", "failed")
                put("message", message)
                put("version", version)
                put("logFile", if (::logFile.isInitialized) logFile.absolutePath else "")
                put("updatedAt", System.currentTimeMillis())
            }
            statusFile.writeText(o.toString())
        } catch (_: Throwable) {
        }
    }

    // --- Képernyő-billentyűzet (HUD „KEYBOARD” gomb) → GLFW ---

    /**
     * A HUD „KEYBOARD” gombja: a képernyő-billentyűzet (IME) ki-/bekapcsolása.
     * Bekapcsolva a rejtett [keyInput] mező fókuszt kap, rá jelenik meg az
     * IME, a beírt szöveg pedig a [onKeyInputChanged]-en át megy a játékba.
     */
    private fun toggleSoftKeyboard() {
        if (softKeyboardVisible) hideSoftKeyboard() else showSoftKeyboard()
    }

    private fun showSoftKeyboard() {
        if (!::keyInput.isInitialized || softKeyboardVisible) return
        // Új IME-kapcsolat jön létre; a korábbi kapcsolat késve érkező
        // closeConnection-je ne számítson zárolásnak (lásd onCreateInputConnection).
        activeConnId = 0
        softKeyboardVisible = true
        softKeyboardShownAt = SystemClock.uptimeMillis()
        controlsView.setSoftKeyboardActive(true)
        // Amíg a billentyűzet nyitva van, a vezérlő ne vegye el a fókuszt
        // érintésre (különben az IME elveszítené a beviteli kapcsolatot).
        controlsView.isFocusableInTouchMode = false
        keyInputClear()
        updateKeyPreview()
        keyInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(keyInput, InputMethodManager.SHOW_IMPLICIT)
        // Bizonyos esetekben (pl. menüből nyitva) a fókusz után kell kérni.
        keyInput.post {
            if (softKeyboardVisible && keyInput.isFocused) {
                imm?.showSoftInput(keyInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun hideSoftKeyboard() {
        if (!softKeyboardVisible) return
        activeConnId = 0
        softKeyboardVisible = false
        if (::controlsView.isInitialized) {
            controlsView.setSoftKeyboardActive(false)
            controlsView.isFocusableInTouchMode = true
        }
        if (::keyInput.isInitialized) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(keyInput.windowToken, 0)
            keyInput.clearFocus()
        }
        keyInputClear()
        updateKeyPreview()
    }

    /**
     * Az IME magától bezárult (pl. Back vagy a billentyűzet saját elrejtő
     * gombja): csak az állapotot állítjuk vissza, hide-et nem hívunk.
     */
    private fun onSoftKeyboardClosed() {
        if (!softKeyboardVisible) return
        activeConnId = 0
        softKeyboardVisible = false
        if (::controlsView.isInitialized) {
            controlsView.setSoftKeyboardActive(false)
            controlsView.isFocusableInTouchMode = true
        }
        if (::keyInput.isInitialized) keyInput.clearFocus()
        updateKeyPreview()
    }

    /**
     * Ha az IME magától bezárult (Back vagy a billentyűzet saját elrejtő
     * gombja), a WindowInsets IME-láthatóságából vesszük észre (API 30+), a
     * pollOnce hívja. A megnyitás utáni rövid türelmi idő alatt nem zárunk,
     * amíg az IME meg nem jelenik.
     */
    @Suppress("NewApi")
    private fun syncSoftKeyboardState() {
        if (!softKeyboardVisible || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (SystemClock.uptimeMillis() - softKeyboardShownAt < 1500L) return
        val insets = window.decorView.rootWindowInsets ?: return
        if (!insets.isVisible(WindowInsets.Type.ime())) onSoftKeyboardClosed()
    }

    /**
     * A rejtett mező szövegének változása → játékbeli input. A régi és az új
     * szöveg különbségét (közös előtag/utótag) számoljuk ki: a törölt részek
     * backspace-t (GLFW 259), a beszúrt karakterek `sendChar`-t adnak, a '\n'
     * és a '\t' pedig Entert (257) / Tabot (258). Így a billentyűzet
     * composing/javító frissítései (pl. szó kiegészítése, autocorrect) is
     * helyesen, csak a tényleges változással mennek át a játékba.
     */
    private fun onKeyInputChanged(text: String) {
        if (keyInputBusy) return
        val old = keyInputLast
        if (text == old) return
        var prefix = 0
        val maxPrefix = minOf(old.length, text.length)
        while (prefix < maxPrefix && old[prefix] == text[prefix]) prefix++
        var suffix = 0
        val maxSuffix = minOf(old.length, text.length) - prefix
        while (suffix < maxSuffix &&
            old[old.length - 1 - suffix] == text[text.length - 1 - suffix]
        ) {
            suffix++
        }
        val removed = old.length - prefix - suffix
        val added = text.substring(prefix, text.length - suffix)
        repeat(removed) { CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_BACKSPACE) }
        for (ch in added) {
            when (ch) {
                '\n' -> CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_ENTER)
                '\t' -> CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_TAB)
                else -> if (ch.code >= 32 && ch.code != 127) CallbackBridge.sendChar(ch, 0)
            }
        }
        keyInputLast = text
        updateKeyPreview()
        // Az invisibilis mező ne nőjön korlátlanul: hosszú szövegnél ürítjük.
        if (text.length > 256) keyInputClear()
    }

    /** A rejtett mező kiürítése (a különbség-számítás alaphelyzetbe állításával). */
    private fun keyInputClear() {
        if (!::keyInput.isInitialized) return
        keyInputBusy = true
        keyInputLast = ""
        keyInput.setText("")
        keyInputBusy = false
        updateKeyPreview()
    }

    /**
     * A képernyő-billentyűzet mellett a képernyő tetején megjelenő nagy sáv:
     * a beírt szöveget (vagy üres mezőnél egy halvány tippet) mutatja, hogy
     * olvasható legyen – a Minecraft saját chat sora a billentyűzet alatt lehet.
     */
    private fun updateKeyPreview() {
        if (!::keyPreview.isInitialized) return
        if (!softKeyboardVisible) {
            keyPreview.visibility = View.GONE
            return
        }
        val t = keyInputLast.replace('\n', ' ').replace('\t', ' ')
        keyPreview.visibility = View.VISIBLE
        if (t.isEmpty()) {
            keyPreview.text = "Írd be a szöveget…"
            keyPreview.setTextColor(COLOR_MUTED)
        } else {
            keyPreview.text = t
            keyPreview.setTextColor(COLOR_TEXT)
        }
    }

    // --- Hardver billentyűzet (USB/Bluetooth) → GLFW ---

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val kc = event.keyCode
        when (kc) {
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) handleBack()
                return true
            }
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE ->
                return super.dispatchKeyEvent(event)
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH ->
                return super.dispatchKeyEvent(event)
            // F10 / Menu billentyű: launcher overlay ki/be (PC módban is elérhető,
            // amikor a képernyős MENU gomb rejtve van).
            KeyEvent.KEYCODE_F10, KeyEvent.KEYCODE_MENU -> {
                if (gameRunning) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) toggleOverlay()
                    return true
                }
            }
        }
        if (softKeyboardVisible && keyInput.isFocused) {
            // Nyitott képernyő-billentyűzetnél a fókuszált rejtett mező kapja a
            // bemenetet (a hardver billentyűzetét is): az IME szövegét és a
            // gombokat a TextWatcher / editor action továbbítja a játékba.
            return super.dispatchKeyEvent(event)
        }
        if (!gameRunning || isMenuOpen()) {
            return super.dispatchKeyEvent(event)
        }
        val action = event.action
        if (action == KeyEvent.ACTION_MULTIPLE) return true
        val glfwKey = androidToGlfwKey(kc) ?: return super.dispatchKeyEvent(event)
        val mods = glfwMods(event.metaState)
        when (action) {
            KeyEvent.ACTION_DOWN -> {
                val glfwAction =
                    if (event.repeatCount == 0) CallbackBridge.GLFW_PRESS else CallbackBridge.GLFW_REPEAT
                CallbackBridge.sendKey(glfwKey, glfwAction, mods)
                if ((mods and (CallbackBridge.GLFW_MOD_CONTROL or CallbackBridge.GLFW_MOD_ALT)) == 0) {
                    val ch = event.unicodeChar
                    if (ch >= 32 && ch != 127) CallbackBridge.sendChar(ch.toChar(), mods)
                }
            }
            KeyEvent.ACTION_UP -> {
                if ((event.flags and KeyEvent.FLAG_CANCELED) == 0) {
                    CallbackBridge.sendKey(glfwKey, CallbackBridge.GLFW_RELEASE, mods)
                }
            }
        }
        return true
    }

    private fun glfwMods(meta: Int): Int {
        var m = 0
        if ((meta and KeyEvent.META_SHIFT_ON) != 0) m = m or CallbackBridge.GLFW_MOD_SHIFT
        if ((meta and KeyEvent.META_CTRL_ON) != 0) m = m or CallbackBridge.GLFW_MOD_CONTROL
        if ((meta and KeyEvent.META_ALT_ON) != 0) m = m or CallbackBridge.GLFW_MOD_ALT
        return m
    }

    /** Android keycode → GLFW billentyűkód (a gyakran használt billentyűk). */
    private fun androidToGlfwKey(kc: Int): Int? = when (kc) {
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> 256
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 257
        KeyEvent.KEYCODE_TAB -> 258
        KeyEvent.KEYCODE_DEL -> 259
        KeyEvent.KEYCODE_INSERT -> 260
        KeyEvent.KEYCODE_FORWARD_DEL -> 261
        KeyEvent.KEYCODE_DPAD_RIGHT -> 262
        KeyEvent.KEYCODE_DPAD_LEFT -> 263
        KeyEvent.KEYCODE_DPAD_DOWN -> 264
        KeyEvent.KEYCODE_DPAD_UP -> 265
        KeyEvent.KEYCODE_PAGE_UP -> 266
        KeyEvent.KEYCODE_PAGE_DOWN -> 267
        KeyEvent.KEYCODE_MOVE_HOME -> 268
        KeyEvent.KEYCODE_MOVE_END -> 269
        KeyEvent.KEYCODE_CAPS_LOCK -> 280
        KeyEvent.KEYCODE_SCROLL_LOCK -> 281
        KeyEvent.KEYCODE_NUM_LOCK -> 282
        KeyEvent.KEYCODE_SYSRQ -> 283
        KeyEvent.KEYCODE_BREAK -> 284
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 65 + (kc - KeyEvent.KEYCODE_A)
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 48 + (kc - KeyEvent.KEYCODE_0)
        KeyEvent.KEYCODE_SPACE -> 32
        KeyEvent.KEYCODE_MINUS -> 45
        KeyEvent.KEYCODE_EQUALS -> 61
        KeyEvent.KEYCODE_LEFT_BRACKET -> 91
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 93
        KeyEvent.KEYCODE_BACKSLASH -> 92
        KeyEvent.KEYCODE_SEMICOLON -> 59
        KeyEvent.KEYCODE_APOSTROPHE -> 39
        KeyEvent.KEYCODE_GRAVE -> 96
        KeyEvent.KEYCODE_COMMA -> 44
        KeyEvent.KEYCODE_PERIOD -> 46
        KeyEvent.KEYCODE_SLASH -> 47
        KeyEvent.KEYCODE_SHIFT_LEFT -> 340
        KeyEvent.KEYCODE_CTRL_LEFT -> 341
        KeyEvent.KEYCODE_ALT_LEFT -> 342
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 344
        KeyEvent.KEYCODE_CTRL_RIGHT -> 345
        KeyEvent.KEYCODE_ALT_RIGHT -> 346
        // A 348 (GLFW Menu) nem mehet a hidba: a Pojav keyDownBuffer-e 317
        // bájtos, és a 348-31=317 már túlindexelne. A Menu billentyű ezért
        // az overlay-t váltja (lásd dispatchKeyEvent).
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 290 + (kc - KeyEvent.KEYCODE_F1)
        else -> null
    }

    // --- HUD hotbar érintés: a képernyő alján lévő slotokra koppintva váltás ---

    /**
     * A Minecraft GUI-skálája: `options.txt` → `guiScale` (1..), vagy 0 = auto.
     * Auto esetén a legnagyobb skála, amivel a GUI legalább 320×240 GUI px
     * (ugyanaz, ahogy a Minecraft `Window.calculateScale` számol).
     */
    private fun guiScaleFor(winW: Int, winH: Int): Float {
        val opt = File(filesDir, "instances/$version/options.txt")
        val stamp = if (opt.isFile) opt.lastModified() else 0L
        if (guiScaleCache > 0f && stamp == guiScaleStamp &&
            winW == guiScaleWinW && winH == guiScaleWinH
        ) {
            return guiScaleCache
        }
        var forced = 0
        try {
            if (opt.isFile) {
                for (line in opt.readLines()) {
                    if (line.startsWith("guiScale:")) {
                        forced = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val scale = if (forced > 0) {
            forced.toFloat()
        } else {
            var s = 1
            while (s < 16 && winW / (s + 1) >= 320 && winH / (s + 1) >= 240) s++
            s.toFloat()
        }
        guiScaleCache = scale
        guiScaleStamp = stamp
        guiScaleWinW = winW
        guiScaleWinH = winH
        return scale
    }

    /**
     * A HUD hotbar (a képernyő alján középen lévő 9 slotos sáv) találati
     * tesztje ablak-koordinátában. A hotbar 182×22 GUI px, vízszintesen
     * középen, a képernyő aljára igazítva; a koppintás slotja 0..8, vagy -1.
     */
    private fun hotbarSlotAt(winX: Float, winY: Float, winW: Int, winH: Int): Int {
        if (winW <= 0 || winH <= 0) return -1
        val s = guiScaleFor(winW, winH)
        val barW = 182f * s
        val barH = 22f * s
        val left = (winW - barW) / 2f
        val top = winH - barH
        // Kis ráhagyás: a kijelölő keret 1 GUI px-szel kilóg, és ujjra is jobb.
        val padTop = 2f * s
        if (winY < top - padTop || winY > winH + padTop) return -1
        if (winX < left || winX > left + barW) return -1
        return ((winX - left) / (20f * s)).toInt().coerceIn(0, 8)
    }

    /** Hotbar slot kiválasztása (0..8) – ugyanaz, mint az 1..9 számbillentyűké. */
    private fun sendHotbarSlot(slot: Int) {
        val key = 49 + slot.coerceIn(0, 8) // GLFW 1..9
        CallbackBridge.sendKey(key, CallbackBridge.GLFW_PRESS, 0)
        CallbackBridge.sendKey(key, CallbackBridge.GLFW_RELEASE, 0)
    }

    // --- Érintés: Dalvik → libpojavexec input gyűrű → JVM glfwPollEvents ---

    /**
     * Érintéskezelés a teljes képernyős vezérlő View-n. A képernyős gombra eső
     * ujjakat a vezérlő kapja meg (nyomvatartás = PRESS/RELEASE), a többi ujj
     * a szabad területen:
     * - nem-grab módban (menük): az ujj az egérmutató, a lenyomás bal klikk;
     * - grab módban (világban): húzás = relatív nézés, rövid koppintás = bal
     *   klikk, két szabad ujj koppintása = jobb klikk, három szabad ujj =
     *   overlay ki/be.
     *
     * Ha az emulált egér be van kapcsolva (MOUSE gomb), a szabad terület
     * touchpadként működik: lásd [handleVirtualMouseTouch].
     */
    private fun handleTouch(view: View, e: MotionEvent): Boolean {
        syncGrabState()
        // Az overlay/menü nyitva mindent eltakar; a gombjai maguk fogyasztják
        // az érintést, ide ilyenkor nem szabad inputot küldeni.
        if (isMenuOpen()) return false
        val viewW = view.width.coerceAtLeast(1)
        val viewH = view.height.coerceAtLeast(1)
        val winW = CallbackBridge.windowWidth.takeIf { it > 0 } ?: viewW
        val winH = CallbackBridge.windowHeight.takeIf { it > 0 } ?: viewH
        val grabbing = CallbackBridge.isGrabbing

        if (virtualMouse) {
            return handleVirtualMouseTouch(e, grabbing, viewW, viewH, winW, winH)
        }

        fun mx(x: Float) = x * winW / viewW
        fun my(y: Float) = y * winH / viewH

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = e.actionIndex
                val id = e.getPointerId(idx)
                val x = e.getX(idx)
                val y = e.getY(idx)
                if (controlsEnabled && controlsView.hitGear(x, y)) {
                    gearPointerId = id
                    consumedPointers.add(id)
                    controlsView.pressGear()
                    toggleDrawer()
                    return true
                }
                val btn = if (controlsEnabled) controlsView.hitButton(x, y) else null
                if (btn != null) {
                    pointerButtons[id] = btn
                    consumedPointers.add(id)
                    controlsView.press(btn, x, y)
                    return true
                }
                if (grabbing) {
                    if (grabPointerId < 0) {
                        grabPointerId = id
                        grabStartX = x
                        grabStartY = y
                        grabLastX = x
                        grabLastY = y
                        grabDownTime = e.eventTime
                        grabMoved = false
                        // HUD hotbar: koppintás a képernyő alján lévő slotra =
                        // slotválasztás (nem bal klikk). PC módban ilyenkor a
                        // lenyomás nem indít rögtön bal egérgombot; húzásra
                        // (vagy ha nem a hotbarra esett) az megy a régi úton.
                        grabHotbarSlot = hotbarSlotAt(mx(x), my(y), winW, winH)
                        handler.removeCallbacks(grabHoldRunnable)
                        if (!controlsEnabled && grabHotbarSlot < 0) {
                            // PC mód: lenyomáskor azonnal bal egérgomb (ütés,
                            // blokk törése nyomvatartással), a húzás nézés.
                            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, true)
                            grabMouseHeld = true
                        } else if (controlsEnabled && grabHotbarSlot < 0 && !disableGestures) {
                            // Hosszú nyomás: a beállított késleltetés után LMB tartás.
                            handler.postDelayed(grabHoldRunnable, longPressMs.toLong())
                        }
                    } else if (tapPointerId < 0) {
                        tapPointerId = id
                        tapStartX = x
                        tapStartY = y
                        tapDownTime = e.eventTime
                        tapMoved = false
                    } else {
                        // Harmadik szabad ujj: overlay ki/be; a folyamatban lévő
                        // ujjakat elnyeljük, hogy ne mozduljon a nézet.
                        for (i in 0 until e.pointerCount) consumedPointers.add(e.getPointerId(i))
                        toggleOverlay()
                        return true
                    }
                } else if (nonGrabPointerId < 0) {
                    nonGrabPointerId = id
                    CallbackBridge.sendCursorPos(mx(x), my(y))
                    CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, true)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                // A nyomva tartott gombok mozgatása (swipe, pass-thru, joystick).
                if (pointerButtons.isNotEmpty()) {
                    val it = pointerButtons.entries.iterator()
                    while (it.hasNext()) {
                        val (id, btn) = it.next()
                        val idx = e.findPointerIndex(id)
                        if (idx >= 0) controlsView.moveButton(btn, id, e.getX(idx), e.getY(idx))
                    }
                }
                if (grabbing) {
                    if (grabPointerId >= 0) {
                        val idx = e.findPointerIndex(grabPointerId)
                        if (idx >= 0) {
                            val x = e.getX(idx)
                            val y = e.getY(idx)
                            if (!grabMoved) {
                                if (abs(x - grabStartX) > touchSlop || abs(y - grabStartY) > touchSlop) {
                                    grabMoved = true
                                    handler.removeCallbacks(grabHoldRunnable)
                                    if (grabHotbarSlot >= 0) {
                                        // Elhúzta az ujját a hotbarról: mégis nézés/bányászat.
                                        grabHotbarSlot = -1
                                        if (!controlsEnabled && !grabMouseHeld) {
                                            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, true)
                                            grabMouseHeld = true
                                        }
                                    }
                                    lookBy(mx(x - grabStartX), my(y - grabStartY))
                                }
                            } else {
                                lookBy(mx(x - grabLastX), my(y - grabLastY))
                            }
                            grabLastX = x
                            grabLastY = y
                        }
                    }
                    if (tapPointerId >= 0 && !tapMoved) {
                        val ti = e.findPointerIndex(tapPointerId)
                        if (ti >= 0 && (abs(e.getX(ti) - tapStartX) > touchSlop ||
                                    abs(e.getY(ti) - tapStartY) > touchSlop)
                        ) {
                            tapMoved = true
                        }
                    }
                } else if (nonGrabPointerId >= 0) {
                    val idx = e.findPointerIndex(nonGrabPointerId)
                    if (idx >= 0) CallbackBridge.sendCursorPos(mx(e.getX(idx)), my(e.getY(idx)))
                }
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val idx = e.actionIndex
                val id = e.getPointerId(idx)
                val btn = pointerButtons.remove(id)
                val wasConsumed = consumedPointers.remove(id)
                if (id == gearPointerId) {
                    gearPointerId = -1
                    controlsView.releaseGear()
                }
                if (btn != null) {
                    controlsView.release(btn, id, e.getX(idx), e.getY(idx))
                } else if (wasConsumed) {
                    // Elnyelt ujj (pl. harmadik ujj az overlay váltásakor).
                } else if (grabbing) {
                    if (id == grabPointerId) {
                        handler.removeCallbacks(grabHoldRunnable)
                        val dur = e.eventTime - grabDownTime
                        val moved = grabMoved ||
                            abs(e.getX(idx) - grabStartX) > touchSlop ||
                            abs(e.getY(idx) - grabStartY) > touchSlop
                        if (grabMouseHeld) {
                            // PC mód vagy hosszú nyomás: a nyomvatartott bal
                            // egérgomb felengedése.
                            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
                            grabMouseHeld = false
                        } else if (!moved && dur < longPressMs && tapPointerId < 0 && !disableGestures) {
                            if (grabHotbarSlot >= 0) {
                                // Koppintás a HUD hotbar slotjára: slotváltás.
                                sendHotbarSlot(grabHotbarSlot)
                            } else {
                                // Rövid koppintás: bal klikk (ütés).
                                CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, true)
                                CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
                            }
                        }
                        grabHotbarSlot = -1
                        grabPointerId = -1
                        // Ha egy másik szabad ujj maradt a képernyőn, az lesz az új nézőujj.
                        if (tapPointerId >= 0) {
                            val ti = e.findPointerIndex(tapPointerId)
                            if (ti >= 0) {
                                grabPointerId = tapPointerId
                                grabStartX = e.getX(ti)
                                grabStartY = e.getY(ti)
                                grabLastX = grabStartX
                                grabLastY = grabStartY
                                grabDownTime = e.eventTime
                                grabMoved = true
                                grabHotbarSlot = -1
                                if (!controlsEnabled) {
                                    CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, true)
                                    grabMouseHeld = true
                                }
                            }
                            tapPointerId = -1
                        }
                    } else if (id == tapPointerId) {
                        val dur = e.eventTime - tapDownTime
                        val moved = tapMoved ||
                            abs(e.getX(idx) - tapStartX) > touchSlop ||
                            abs(e.getY(idx) - tapStartY) > touchSlop
                        if (!moved && dur < longPressMs && !disableGestures) {
                            // Kétujjas koppintás: jobb klikk (a maradék ujj ne
                            // váltson hotbar-slotot is).
                            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_RIGHT, true)
                            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_RIGHT, false)
                            grabHotbarSlot = -1
                        }
                        tapPointerId = -1
                    }
                } else if (id == nonGrabPointerId) {
                    CallbackBridge.sendCursorPos(mx(e.getX(idx)), my(e.getY(idx)))
                    CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
                    nonGrabPointerId = -1
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(grabHoldRunnable)
                controlsView.releaseAll()
                pointerButtons.clear()
                consumedPointers.clear()
                gearPointerId = -1
                if (nonGrabPointerId >= 0 || grabMouseHeld) {
                    CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
                }
                grabMouseHeld = false
                nonGrabPointerId = -1
                grabPointerId = -1
                grabHotbarSlot = -1
                tapPointerId = -1
            }
        }
        return true
    }

    /**
     * Emulált egér (MOUSE gomb): a szabad terület touchpadként működik, a
     * kurzort a [vmX]/[vmY] (ablak-koordináta) tartja.
     * - menükben (nem-grab) a húzás relatívan mozgatja a játék saját
     *   egérmutatóját (`sendCursorPos`), így a hover és a klikk is oda ér;
     * - grab módban a húzás relatív nézés (`lookBy`), akárcsak egy igazi egér;
     * - rövid koppintás = bal klikk, hosszú nyomás (300 ms) = bal egérgomb
     *   nyomva tartva (bányászat / tárgy húzása), felengedéskor felengedve;
     * - kétujjas koppintás = jobb klikk, harmadik ujj = overlay ki/be.
     * A képernyős gombok (MOUSE, INV, ESC stb.) grab és nem-grab módban is
     * élnek, mert a szabad terület itt nem közvetlen érintés-egér.
     */
    private fun handleVirtualMouseTouch(
        e: MotionEvent,
        grabbing: Boolean,
        viewW: Int,
        viewH: Int,
        winW: Int,
        winH: Int,
    ): Boolean {
        fun sendVmCursor() = CallbackBridge.sendCursorPos(vmX, vmY)

        fun clickVm(button: Int) {
            if (!grabbing) sendVmCursor()
            CallbackBridge.sendMouseButton(button, true)
            CallbackBridge.sendMouseButton(button, false)
        }

        fun endVmGesture() {
            handler.removeCallbacks(vmHoldRunnable)
            if (vmLeftHeld) {
                CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
                vmLeftHeld = false
            }
            vmPointerId = -1
            vmSecondId = -1
            vmMoved = false
            vmSecondMoved = false
            vmTapSuppressed = false
            vmSecondTouched = false
            vmHotbarSlot = -1
        }

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = e.actionIndex
                val id = e.getPointerId(idx)
                val x = e.getX(idx)
                val y = e.getY(idx)
                // Emulált egérnél a képernyős gombok mindig élnek (pl. a MOUSE
                // gomb kikapcsolása, INV/ESC menüben), a szabad terület pedig
                // touchpad marad.
                if (controlsEnabled && controlsView.hitGear(x, y)) {
                    gearPointerId = id
                    consumedPointers.add(id)
                    controlsView.pressGear()
                    toggleDrawer()
                    return true
                }
                val btn = if (controlsEnabled) controlsView.hitButton(x, y) else null
                if (btn != null) {
                    pointerButtons[id] = btn
                    consumedPointers.add(id)
                    controlsView.press(btn, x, y)
                    return true
                }
                if (vmPointerId < 0) {
                    vmPointerId = id
                    vmStartX = x
                    vmStartY = y
                    vmLastX = x
                    vmLastY = y
                    vmDownTime = e.eventTime
                    vmMoved = false
                    vmTapSuppressed = false
                    vmSecondTouched = false
                    vmSecondId = -1
                    // HUD hotbar grab módban: koppintás a képernyő alján lévő
                    // slotra = slotváltás (nem bal klikk).
                    vmHotbarSlot = if (grabbing) {
                        hotbarSlotAt(x * winW / viewW, y * winH / viewH, winW, winH)
                    } else {
                        -1
                    }
                    handler.removeCallbacks(vmHoldRunnable)
                    if (!(grabbing && disableGestures)) {
                        handler.postDelayed(vmHoldRunnable, longPressMs.toLong())
                    }
                } else if (vmSecondId < 0 && !vmSecondTouched) {
                    vmSecondId = id
                    vmSecondTouched = true
                    vmSecondDownTime = e.eventTime
                    vmSecondStartX = x
                    vmSecondStartY = y
                    vmSecondMoved = false
                    // Két ujj esetén nincs hosszú nyomás (LMB tartás).
                    handler.removeCallbacks(vmHoldRunnable)
                } else {
                    // Harmadik ujj: overlay ki/be; a folyamatban lévő ujjakat elnyeljük.
                    for (i in 0 until e.pointerCount) consumedPointers.add(e.getPointerId(i))
                    endVmGesture()
                    toggleOverlay()
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                // A nyomva tartott gombok mozgatása (swipe, pass-thru, joystick).
                if (pointerButtons.isNotEmpty()) {
                    val it = pointerButtons.entries.iterator()
                    while (it.hasNext()) {
                        val (id, btn) = it.next()
                        val idx = e.findPointerIndex(id)
                        if (idx >= 0) controlsView.moveButton(btn, id, e.getX(idx), e.getY(idx))
                    }
                }
                val pi = e.findPointerIndex(vmPointerId)
                if (pi >= 0) {
                    val x = e.getX(pi)
                    val y = e.getY(pi)
                    if (!vmMoved &&
                        (abs(x - vmStartX) > touchSlop || abs(y - vmStartY) > touchSlop)
                    ) {
                        vmMoved = true
                        // Elhúzta az ujját a hotbarról: mégis nézés.
                        vmHotbarSlot = -1
                        handler.removeCallbacks(vmHoldRunnable)
                    }
                    val dx = x - vmLastX
                    val dy = y - vmLastY
                    if (vmMoved && (dx != 0f || dy != 0f)) {
                        moveVmCursor(dx, dy, grabbing, winW, winH, viewW, viewH)
                    }
                    vmLastX = x
                    vmLastY = y
                }
                if (vmSecondId >= 0 && !vmSecondMoved) {
                    val si = e.findPointerIndex(vmSecondId)
                    if (si >= 0 && (abs(e.getX(si) - vmSecondStartX) > touchSlop ||
                                abs(e.getY(si) - vmSecondStartY) > touchSlop)
                    ) {
                        vmSecondMoved = true
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val idx = e.actionIndex
                val id = e.getPointerId(idx)
                val btn = pointerButtons.remove(id)
                val wasConsumed = consumedPointers.remove(id)
                if (id == gearPointerId) {
                    gearPointerId = -1
                    controlsView.releaseGear()
                }
                if (btn != null) {
                    controlsView.release(btn, id, e.getX(idx), e.getY(idx))
                } else if (wasConsumed) {
                    // Elnyelt ujj (pl. harmadik ujj az overlay váltásakor).
                } else if (id == vmSecondId) {
                    val dur2 = e.eventTime - vmSecondDownTime
                    val dur1 = e.eventTime - vmDownTime
                    val moved2 = vmSecondMoved ||
                        abs(e.getX(idx) - vmSecondStartX) > touchSlop ||
                        abs(e.getY(idx) - vmSecondStartY) > touchSlop
                    vmSecondId = -1
                    if (!vmTapSuppressed && !moved2 && dur2 < longPressMs &&
                        !vmMoved && dur1 < longPressMs + 120 && !(grabbing && disableGestures)
                    ) {
                        // Kétujjas koppintás: jobb klikk.
                        clickVm(CallbackBridge.GLFW_MOUSE_BUTTON_RIGHT)
                    }
                    // A maradék első ujj ne klikkeljen külön.
                    vmTapSuppressed = true
                } else if (id == vmPointerId) {
                    handler.removeCallbacks(vmHoldRunnable)
                    val dur = e.eventTime - vmDownTime
                    val moved = vmMoved ||
                        abs(e.getX(idx) - vmStartX) > touchSlop ||
                        abs(e.getY(idx) - vmStartY) > touchSlop
                    if (vmLeftHeld) {
                        CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
                        vmLeftHeld = false
                    } else if (!vmTapSuppressed) {
                        if (vmSecondTouched) {
                            // Az első ujj lift előbb, mint a második: kétujjas koppintás.
                            val si = e.findPointerIndex(vmSecondId)
                            val sMoved = vmSecondMoved || (si >= 0 &&
                                (abs(e.getX(si) - vmSecondStartX) > touchSlop ||
                                    abs(e.getY(si) - vmSecondStartY) > touchSlop))
                            if (si >= 0 && !moved && !sMoved && dur < longPressMs &&
                                (e.eventTime - vmSecondDownTime) < longPressMs &&
                                !(grabbing && disableGestures)
                            ) {
                                clickVm(CallbackBridge.GLFW_MOUSE_BUTTON_RIGHT)
                            }
                        } else if (!moved && dur < longPressMs) {
                            if (vmHotbarSlot >= 0) {
                                // Koppintás a HUD hotbar slotjára: slotváltás.
                                sendHotbarSlot(vmHotbarSlot)
                            } else if (!(grabbing && disableGestures)) {
                                // Rövid koppintás: bal klikk.
                                clickVm(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT)
                            }
                        }
                    }
                    vmPointerId = -1
                    vmSecondId = -1
                    vmMoved = false
                    vmSecondMoved = false
                    vmTapSuppressed = false
                    vmSecondTouched = false
                    vmHotbarSlot = -1
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                controlsView.releaseAll()
                pointerButtons.clear()
                consumedPointers.clear()
                gearPointerId = -1
                endVmGesture()
            }
        }
        return true
    }

    /** Az emulált egér kurzorának mozgatása a touchpad-deltával. */
    private fun moveVmCursor(
        dxView: Float,
        dyView: Float,
        grabbing: Boolean,
        winW: Int,
        winH: Int,
        viewW: Int,
        viewH: Int,
    ) {
        val speed = VM_SENSITIVITY * (mouseSpeedPercent / 100f)
        val dx = dxView * winW / viewW * speed
        val dy = dyView * winH / viewH * speed
        if (grabbing) {
            // Grab módban a Minecraft a kurzorpozíciók különbségéből forgatja
            // a kamerát, ezért ugyanaz kell, mint egy igazi egérnek: relatív delta.
            lookBy(dx, dy)
            vmX = winW / 2f
            vmY = winH / 2f
        } else {
            vmX = (vmX + dx).coerceIn(0f, (winW - 1).coerceAtLeast(0).toFloat())
            vmY = (vmY + dy).coerceIn(0f, (winH - 1).coerceAtLeast(0).toFloat())
            CallbackBridge.sendCursorPos(vmX, vmY)
        }
        updateVmCursorView()
    }

    /**
     * Az emulált egér kurzornyilának frissítése a képernyős rétegen. Csak
     * menükben (nem-grab), futó játékban, overlay nélkül látszik: grab módban
     * a játék saját célkeresztje van, ott a nyíl felesleges lenne.
     */
    private fun updateVmCursorView() {
        if (!::controlsView.isInitialized || !::overlay.isInitialized) return
        val viewW = controlsView.width.coerceAtLeast(1)
        val viewH = controlsView.height.coerceAtLeast(1)
        val winW = CallbackBridge.windowWidth.takeIf { it > 0 } ?: viewW
        val winH = CallbackBridge.windowHeight.takeIf { it > 0 } ?: viewH
        val visible = virtualMouse && gameRunning && !CallbackBridge.isGrabbing &&
            !isMenuOpen()
        controlsView.setVirtualCursor(vmX * viewW / winW, vmY * viewH / winH, visible)
    }

    /** Az emulált egér ki-/bekapcsolása (MOUSE gomb). */
    private fun setVirtualMouse(enabled: Boolean) {
        if (virtualMouse == enabled) return
        virtualMouse = enabled
        cancelVmTouch()
        controlsView.setVirtualMouseActive(enabled)
        if (enabled && gameRunning) {
            val winW = CallbackBridge.windowWidth.takeIf { it > 0 } ?: controlsView.width
            val winH = CallbackBridge.windowHeight.takeIf { it > 0 } ?: controlsView.height
            vmX = winW / 2f
            vmY = winH / 2f
            if (!CallbackBridge.isGrabbing) CallbackBridge.sendCursorPos(vmX, vmY)
        }
        updateControlsActive()
        updateVmCursorView()
    }

    /** Az emulált egér ujjainak és nyomva tartott gombjának felengedése. */
    private fun cancelVmTouch() {
        handler.removeCallbacks(vmHoldRunnable)
        if (vmLeftHeld) {
            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
            vmLeftHeld = false
        }
        vmPointerId = -1
        vmSecondId = -1
        vmMoved = false
        vmSecondMoved = false
        vmTapSuppressed = false
        vmSecondTouched = false
        vmHotbarSlot = -1
    }

    /**
     * Relatív nézés grab módban. A Minecraft grab közben a kurzorpozíciók
     * különbségéből számolja a kamera mozgását, ezért a `CallbackBridge.mouseX/Y`
     * tükröt (az utolsó elküldött kurzorpozíciót) toljuk el a deltával.
     */
    private fun lookBy(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        CallbackBridge.sendCursorPos(CallbackBridge.mouseX + dx, CallbackBridge.mouseY + dy)
    }

    /**
     * Grab-állapot váltásakor a Minecraft `grabMouse()` / `releaseMouse()`
     * a kurzort a képernyő közepére állítja (natív `glfwSetCursorPos`), ezért
     * a tükörkurzort is középre tesszük.
     */
    private fun syncGrabState() {
        val grabbing = CallbackBridge.isGrabbing
        if (grabbing != lastGrabState) {
            lastGrabState = grabbing
            handler.removeCallbacks(grabHoldRunnable)
            gyroWarmup = GYRO_WARMUP
            gyroStoredX = 0f
            gyroStoredY = 0f
            val winW = CallbackBridge.windowWidth.takeIf { it > 0 } ?: surfaceView.width
            val winH = CallbackBridge.windowHeight.takeIf { it > 0 } ?: surfaceView.height
            CallbackBridge.mouseX = winW / 2f
            CallbackBridge.mouseY = winH / 2f
            // Grab-váltáskor (pl. inventory megnyílt) a nyomva tartott
            // képernyős gombok és a szabad ujjak állapota elavul.
            controlsView.releaseAll()
            pointerButtons.clear()
            consumedPointers.clear()
            if (nonGrabPointerId >= 0 || grabMouseHeld) {
                CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
            }
            grabMouseHeld = false
            nonGrabPointerId = -1
            grabPointerId = -1
            grabHotbarSlot = -1
            tapPointerId = -1
            // Emulált egér: a folyamatban lévő touchpad-gesztus elavul, a
            // kurzor a képernyő közepére kerül (menüben oda is küldjük).
            cancelVmTouch()
            vmX = winW / 2f
            vmY = winH / 2f
            if (virtualMouse && !grabbing && gameRunning && !isMenuOpen()) {
                CallbackBridge.sendCursorPos(vmX, vmY)
            }
        }
        updateControlsActive()
        updateVmCursorView()
    }

    /**
     * A képernyős vezérlő futó játékban, overlay nélkül és bekapcsolt
     * vezérlőkkel látszik. Minden gomb – a bal felül DEBUG, CHAT, KEYBOARD,
     * TAB, 3RD; a fent középen lévő fogaskerék; a jobb felül MOUSE; a bal
     * alsó 3×3 D-pad és a jobb alsó JUMP – grab és menü (nem-grab) módban
     * is mindig látszik. PC módban (`controlsEnabled == false`) minden gomb
     * rejtve van, minden érintés a szabad területre megy. A menüpanel nyitva
     * a HUD a panel mellett látható marad (mint a PojavLaunchernél), de a
     * panel a teljes érintést elnyeli.
     */
    private fun updateControlsActive() {
        val editorOpen = ::editorView.isInitialized && editorView.visibility == View.VISIBLE
        val visible = gameRunning && overlay.visibility != View.VISIBLE && controlsEnabled && !editorOpen
        controlsView.setAlwaysVisible(visible)
        val active = visible && (CallbackBridge.isGrabbing || virtualMouse)
        if (controlsView.isActive != active) {
            controlsView.setActive(active)
            if (!active) {
                pointerButtons.clear()
                consumedPointers.clear()
            }
        }
        updatePointerCapture()
    }

    /** Szabad (nem gombhoz tartozó) ujjak és a nyomva tartott egérgomb felengedése. */
    private fun resetFreePointers() {
        handler.removeCallbacks(grabHoldRunnable)
        controlsView.releaseAll()
        pointerButtons.clear()
        consumedPointers.clear()
        gearPointerId = -1
        if (nonGrabPointerId >= 0 || grabMouseHeld) {
            CallbackBridge.sendMouseButton(CallbackBridge.GLFW_MOUSE_BUTTON_LEFT, false)
        }
        grabMouseHeld = false
        nonGrabPointerId = -1
        grabPointerId = -1
        grabHotbarSlot = -1
        tapPointerId = -1
        cancelVmTouch()
    }

    private fun setControlsEnabled(enabled: Boolean) {
        controlsEnabled = enabled
        prefs.edit().putBoolean(PREF_TOUCH_CONTROLS, enabled).apply()
        // PC módban a MOUSE és a KEYBOARD gomb rejtve van, ezért ezek kikapcsolnak.
        if (!enabled) {
            setVirtualMouse(false)
            hideSoftKeyboard()
        }
        updateControlsButton()
        resetFreePointers()
        updateControlsActive()
    }

    private fun updateControlsButton() {
        if (!::controlsButton.isInitialized) return
        controlsButton.text = if (controlsEnabled) {
            "Képernyős gombok: BE"
        } else {
            "Képernyős gombok: KI (PC mód)"
        }
    }

    // --- Valódi egér (USB/Bluetooth, vagy SOURCE_MOUSE-t adó emulátor) ---

    /**
     * Grab módban a valódi egeret pointer capture alá vonjuk: ilyenkor a
     * mozgás relatív (AXIS_RELATIVE_X/Y) és nem kell nyomva tartani a gombot
     * a nézéshez. Csak akkor kérjük, ha tényleg láttunk egér-eseményt.
     */
    private fun updatePointerCapture() {
        val want = gameRunning && CallbackBridge.isGrabbing &&
            !isMenuOpen() && hasMouse && !softKeyboardVisible
        if (want == pointerCaptured) return
        try {
            if (want) {
                controlsView.requestFocus()
                controlsView.requestPointerCapture()
                pointerCaptured = controlsView.hasPointerCapture()
            } else {
                controlsView.releasePointerCapture()
                pointerCaptured = false
            }
        } catch (_: Throwable) {
            pointerCaptured = false
        }
        if (!pointerCaptured) releaseCapturedMouse()
    }

    private fun releaseCapturedMouse() {
        if (capturedButtons != 0) {
            for (i in 0..2) {
                if ((capturedButtons and (1 shl i)) != 0) {
                    CallbackBridge.sendMouseButton(i, false)
                }
            }
            capturedButtons = 0
        }
    }

    /** Captured pointer (grab mód, valódi egér): relatív nézés, gombok, görgő. */
    private fun handleCapturedPointer(e: MotionEvent): Boolean {
        if (!gameRunning || isMenuOpen()) {
            releaseCapturedMouse()
            return true
        }
        if (CallbackBridge.isGrabbing && e.actionMasked == MotionEvent.ACTION_MOVE) {
            val dx = e.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
            val dy = e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
            lookBy(dx, dy)
        }
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            CallbackBridge.sendScroll(0.0, e.getAxisValue(MotionEvent.AXIS_VSCROLL).toDouble())
        }
        val pressed = e.buttonState and (
            MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY
            )
        val changed = pressed xor capturedButtons
        for (i in 0..2) {
            val bit = 1 shl i
            if ((changed and bit) != 0) {
                CallbackBridge.sendMouseButton(i, (pressed and bit) != 0)
            }
        }
        capturedButtons = pressed
        return true
    }

    /**
     * Valódi egér nem-grab módban (menük): hover az egérmutató, görgő a
     * listákhoz. A kattintás `handleTouch`-en át megy (kurzor + bal klikk).
     */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            hasMouse = true
            if (gameRunning && !isMenuOpen()) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_HOVER_MOVE -> {
                        if (!CallbackBridge.isGrabbing && !pointerCaptured) {
                            val viewW = controlsView.width.coerceAtLeast(1)
                            val viewH = controlsView.height.coerceAtLeast(1)
                            val winW = CallbackBridge.windowWidth.takeIf { it > 0 } ?: viewW
                            val winH = CallbackBridge.windowHeight.takeIf { it > 0 } ?: viewH
                            CallbackBridge.sendCursorPos(
                                event.x * winW / viewW,
                                event.y * winH / viewH,
                            )
                        }
                        return true
                    }
                    MotionEvent.ACTION_SCROLL -> {
                        if (!pointerCaptured) {
                            CallbackBridge.sendScroll(
                                0.0,
                                event.getAxisValue(MotionEvent.AXIS_VSCROLL).toDouble(),
                            )
                        }
                        return true
                    }
                }
            }
            updatePointerCapture()
        }
        return super.onGenericMotionEvent(event)
    }

    private fun toggleOverlay() {
        if (overlay.visibility == View.VISIBLE) {
            if (gameRunning) hideOverlay()
        } else {
            showOverlay()
        }
    }

    // --- Menüpanel (a fent középen lévő fogaskerék) és a benne lévő menüpontok ---

    /** Bármelyik launcher-menü nyitva van-e (overlay, menüpanel, szerkesztő). */
    private fun isMenuOpen(): Boolean =
        (::overlay.isInitialized && overlay.visibility == View.VISIBLE) ||
            isDrawerOpen() ||
            (::editorView.isInitialized && editorView.visibility == View.VISIBLE)

    /** A jobb oldali menüpanel vagy a „Quick settings” panel látszik-e. */
    private fun isDrawerOpen(): Boolean =
        ::drawerHost.isInitialized && drawerHost.visibility == View.VISIBLE

    /** A jobb oldali menüpanel megnyitása (4 menüponttal). */
    private fun openDrawer() {
        hideSoftKeyboard()
        if (::controlsView.isInitialized) controlsView.releaseAll()
        resetFreePointers()
        quickPanel.visibility = View.GONE
        drawerPanel.visibility = View.VISIBLE
        drawerHost.visibility = View.VISIBLE
        updateControlsActive()
        updateVmCursorView()
    }

    /** A „Quick settings” panel (jobb oldalon, Pojav-minta) megnyitása. */
    private fun openQuickSettings() {
        hideSoftKeyboard()
        if (::controlsView.isInitialized) controlsView.releaseAll()
        resetFreePointers()
        // Pillanatkép az eredetiekről: CANCEL erre állít vissza.
        quickOrigResolution = resolutionPercent
        quickOrigMouseSpeed = mouseSpeedPercent
        quickOrigGyro = gyroEnabled
        quickOrigGyroInvertX = gyroInvertX
        quickOrigGyroInvertY = gyroInvertY
        quickOrigGyroSensitivity = gyroSensitivityPercent
        quickOrigDisableGestures = disableGestures
        quickOrigLongPress = longPressMs
        syncQuickWidgets()
        if (::quickScroll.isInitialized) quickScroll.scrollTo(0, 0)
        drawerPanel.visibility = View.GONE
        quickPanel.visibility = View.VISIBLE
        drawerHost.visibility = View.VISIBLE
        updateControlsActive()
        updateVmCursorView()
    }

    /** A „Quick settings” csúszkáinak/kapcsolóinak az élő értékekre állítása. */
    private fun syncQuickWidgets() {
        if (!::quickResolutionBar.isInitialized) return
        quickResolutionBar.value = resolutionPercent
        quickResolutionValue.text = "$resolutionPercent%"
        quickMouseSpeedBar.value = mouseSpeedPercent
        quickMouseSpeedValue.text = "$mouseSpeedPercent%"
        quickGyroSwitch.checked = gyroEnabled
        quickGyroInvertXSwitch.checked = gyroInvertX
        quickGyroInvertYSwitch.checked = gyroInvertY
        quickGyroSensBar.value = gyroSensitivityPercent
        quickGyroSensValue.text = "$gyroSensitivityPercent%"
        quickGesturesSwitch.checked = disableGestures
        quickDelayBar.value = longPressMs
        quickDelayValue.text = "$longPressMs ms"
        quickGyroRow.visibility = if (deviceSupportsGyro) View.VISIBLE else View.GONE
        updateQuickGyroRows()
        updateQuickGestureRows()
    }

    /** Giroszkóp al-sorok (Invert X/Y, sensitivity): csak bekapcsolt gyro mellett. */
    private fun updateQuickGyroRows() {
        if (!::quickGyroInvertXRow.isInitialized) return
        val vis = if (deviceSupportsGyro && gyroEnabled) View.VISIBLE else View.GONE
        quickGyroInvertXRow.visibility = vis
        quickGyroInvertYRow.visibility = vis
        quickGyroSensLabelRow.visibility = vis
        quickGyroSensBar.visibility = vis
    }

    /** „Disable gestures” bekapcsolva elrejti a hosszú nyomás késleltetését. */
    private fun updateQuickGestureRows() {
        if (!::quickDelayLabelRow.isInitialized) return
        val vis = if (disableGestures) View.GONE else View.VISIBLE
        quickDelayLabelRow.visibility = vis
        quickDelayBar.visibility = vis
    }

    /** A panel bezárása visszaállítással (CANCEL, Back, külső koppintás). */
    private fun closeDrawer() {
        if (!isDrawerOpen()) return
        if (quickPanel.visibility == View.VISIBLE) restoreQuickOriginals()
        hideDrawer()
    }

    /** A panel bezárása mentés/visszaállítás nélkül. */
    private fun hideDrawer() {
        drawerHost.visibility = View.GONE
        drawerPanel.visibility = View.GONE
        quickPanel.visibility = View.GONE
        resetFreePointers()
        updateControlsActive()
        updateVmCursorView()
    }

    /** CANCEL: az élő értékek visszaállítása a panel megnyitásakoriakra. */
    private fun restoreQuickOriginals() {
        resolutionPercent = quickOrigResolution
        mouseSpeedPercent = quickOrigMouseSpeed
        gyroEnabled = quickOrigGyro
        gyroInvertX = quickOrigGyroInvertX
        gyroInvertY = quickOrigGyroInvertY
        gyroSensitivityPercent = quickOrigGyroSensitivity
        disableGestures = quickOrigDisableGestures
        longPressMs = quickOrigLongPress
        applyResolutionScale()
        updateGyroOrientation()
        updateGyroListener()
    }

    /** OK: a Quick settings értékeinek mentése. */
    private fun saveQuickSettings() {
        prefs.edit()
            .putInt(PREF_QUICK_RESOLUTION, resolutionPercent)
            .putInt(PREF_QUICK_MOUSE_SPEED, mouseSpeedPercent)
            .putBoolean(PREF_QUICK_GYRO, gyroEnabled)
            .putBoolean(PREF_QUICK_GYRO_INVERT_X, gyroInvertX)
            .putBoolean(PREF_QUICK_GYRO_INVERT_Y, gyroInvertY)
            .putInt(PREF_QUICK_GYRO_SENSITIVITY, gyroSensitivityPercent)
            .putBoolean(PREF_QUICK_DISABLE_GESTURES, disableGestures)
            .putInt(PREF_QUICK_LONG_PRESS, longPressMs)
            .apply()
    }

    private fun confirmQuickSettings() {
        if (!isDrawerOpen()) return
        saveQuickSettings()
        hideDrawer()
    }

    private fun toggleDrawer() {
        if (isDrawerOpen()) closeDrawer() else openDrawer()
    }

    /** A felület méretezése a Resolution Scaler szerint (Pojav-minta). */
    private fun applyResolutionScale() {
        if (!::surfaceView.isInitialized) return
        val bw = baseSurfaceW
        val bh = baseSurfaceH
        if (bw <= 0 || bh <= 0) return
        val scale = resolutionPercent / 100f
        val w = (bw * scale).roundToInt().coerceAtLeast(1)
        val h = (bh * scale).roundToInt().coerceAtLeast(1)
        if (w == scaledSurfaceW && h == scaledSurfaceH) return
        scaledSurfaceW = w
        scaledSurfaceH = h
        try {
            surfaceView.holder.setFixedSize(w, h)
        } catch (_: Throwable) {
        }
    }

    /** A giroszkóp tengelyeinek igazítása a képernyő forgatásához és az invert flagokhez. */
    private fun updateGyroOrientation() {
        @Suppress("DEPRECATION")
        when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_0 -> {
                gyroSwapXY = true; gyroXFactor = 1f; gyroYFactor = 1f
            }
            Surface.ROTATION_90 -> {
                gyroSwapXY = false; gyroXFactor = -1f; gyroYFactor = 1f
            }
            Surface.ROTATION_180 -> {
                gyroSwapXY = true; gyroXFactor = -1f; gyroYFactor = -1f
            }
            Surface.ROTATION_270 -> {
                gyroSwapXY = false; gyroXFactor = 1f; gyroYFactor = -1f
            }
        }
        if (gyroInvertX) gyroXFactor *= -1f
        if (gyroInvertY) gyroYFactor *= -1f
    }

    /** A giroszkóp figyelő be-/kikapcsolása az állapot és a futó játék szerint. */
    private fun updateGyroListener() {
        val sm = sensorManager
        val sensor = gyroSensor
        val want = gyroEnabled && sensor != null && gameRunning
        if (want && !gyroListening && sm != null) {
            gyroWarmup = GYRO_WARMUP
            gyroStoredX = 0f
            gyroStoredY = 0f
            for (i in 0 until 16) {
                gyroPrevRotation[i] = 0f
                gyroCurRotation[i] = 0f
            }
            updateGyroOrientation()
            try {
                sm.registerListener(gyroListener, sensor, SensorManager.SENSOR_DELAY_GAME)
                gyroListening = true
            } catch (_: Throwable) {
                gyroListening = false
            }
            if (gyroListening && !gyroOrientationEnabled) {
                try {
                    gyroOrientationListener.enable()
                    gyroOrientationEnabled = true
                } catch (_: Throwable) {
                }
            }
        } else if (!want && gyroListening) {
            disableGyro()
        } else if (want) {
            updateGyroOrientation()
        }
    }

    private fun disableGyro() {
        if (gyroListening) {
            try {
                sensorManager?.unregisterListener(gyroListener)
            } catch (_: Throwable) {
            }
            gyroListening = false
        }
        if (gyroOrientationEnabled) {
            try {
                gyroOrientationListener.disable()
            } catch (_: Throwable) {
            }
            gyroOrientationEnabled = false
        }
        gyroStoredX = 0f
        gyroStoredY = 0f
    }

    /**
     * „Send custom keycode”: mint a PojavLauncherben – sötét dialógus a
     * „Send custom keycode” címmel és görgethető listával (a keycode nevek
     * fehérrel). Egy sorra koppintva a hozzá tartozó GLFW kód rövid
     * leütése megy a játékba.
     */
    private fun showCustomKeycodeDialog() {
        val entries = customKeycodeEntries()
        val names = entries.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Send custom keycode")
            .setItems(names) { _, which ->
                sendCustomKeycode(entries[which].second)
            }
            .show()
    }

    /** Lenyomás, majd rövid késleltetés után felengedés (egy billentyűleütés). */
    private fun sendCustomKeycode(code: Int) {
        CallbackBridge.sendKey(code, CallbackBridge.GLFW_PRESS, 0)
        handler.postDelayed({
            CallbackBridge.sendKey(code, CallbackBridge.GLFW_RELEASE, 0)
        }, 120L)
    }

    /** „Custom controls”: a Pojav-minta szerinti teljes képernyős szerkesztő. */
    private fun enterControlEditor() {
        if (!gameRunning) {
            Toast.makeText(this, "A szerkesztő futó játékban használható", Toast.LENGTH_SHORT).show()
            return
        }
        hideSoftKeyboard()
        closeDrawer()
        if (!controlsEnabled) setControlsEnabled(true)
        if (virtualMouse) setVirtualMouse(false)
        resetFreePointers()
        controlsView.setAlwaysVisible(false)
        controlsView.visibility = View.GONE
        editorView.open()
        updateControlsActive()
        updateVmCursorView()
    }

    /** A szerkesztő bezárása és a HUD újratöltése az aktív controlmappal. */
    private fun exitControlEditor() {
        if (!::editorView.isInitialized || editorView.visibility != View.VISIBLE) return
        editorView.close()
        controlsView.visibility = View.VISIBLE
        controlsView.load(ControlMaps.loadActive(this))
        resetFreePointers()
        updateControlsActive()
        updateVmCursorView()
    }

    private fun applyImmersiveFullscreen() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this)
        // A natív (skálázatlan) felületméret a view mérete; a Resolution
        // Scaler ehhez képest kisebb fix bufferméretet állít be.
        surfaceView.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l
            val h = b - t
            if (w > 0 && h > 0 && (w != baseSurfaceW || h != baseSurfaceH)) {
                baseSurfaceW = w
                baseSurfaceH = h
                applyResolutionScale()
            }
        }
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                // A natív híd a felület tulajdonjogát veszi át (ANativeWindow).
                try {
                    JREUtils.setupBridgeWindow(holder.surface)
                } catch (t: Throwable) {
                    runOnUiThread {
                        setStatus("A felület átadása nem sikerült: ${t.message ?: t.javaClass.simpleName}", true)
                    }
                    return
                }
                initInputBridge()
                startLaunchOnce()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                val dm = resources.displayMetrics
                CallbackBridge.physicalWidth = dm.widthPixels
                CallbackBridge.physicalHeight = dm.heightPixels
                val w = if (width > 0) width else dm.widthPixels
                val h = if (height > 0) height else dm.heightPixels
                if (w > 0 && h > 0) {
                    CallbackBridge.setWindowSize(w, h)
                    // A Minecraft Window a window-meretet a --width/--height-bol
                    // inicializalja; a Pojav GLFW callbackkel kell raallitani a
                    // tenyleges feluletmeretre, kulonben a kurzor-koordinatak
                    // rossz arannyal konvertalodnak (pl. 854x480 -> 720x1600).
                    CallbackBridge.sendUpdateWindowSize(w, h)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                try {
                    JREUtils.releaseBridgeWindow()
                } catch (_: Throwable) {
                }
            }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // A teljes képernyős vezérlő réteg fogja az összes érintést: a gombokat
        // rajzolja, a gombon kívüli ujjakat a handleTouch nézésként/kurzorként
        // kezeli. Az overlay fölötte van, ezért nyitva mindent eltakar.
        controlsView = TouchControlsView(this)
        controlsView.onMenuToggle = { toggleDrawer() }
        controlsView.onVirtualMouseToggle = { setVirtualMouse(!virtualMouse) }
        controlsView.onSoftKeyboardToggle = { toggleSoftKeyboard() }
        // Az aktív controlmap betöltése (alapból a beépített layout).
        controlsView.load(ControlMaps.loadActive(this))
        controlsView.onLookBy = { dx, dy ->
            val viewW = controlsView.width.coerceAtLeast(1)
            val viewH = controlsView.height.coerceAtLeast(1)
            val winW = CallbackBridge.windowWidth.takeIf { it > 0 } ?: viewW
            val winH = CallbackBridge.windowHeight.takeIf { it > 0 } ?: viewH
            lookBy(dx * winW / viewW, dy * winH / viewH)
        }
        controlsView.setOnTouchListener { v, ev -> handleTouch(v, ev) }
        // Valódi egér pointer capture-hoz fókuszálható kell legyen a View.
        controlsView.isFocusable = true
        controlsView.isFocusableInTouchMode = true
        controlsView.setOnCapturedPointerListener { _, ev -> handleCapturedPointer(ev) }
        root.addView(controlsView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Rejtett szövegbeviteli mező a képernyő-billentyűzethez: a HUD „KEYBOARD”
        // gombjára jelenik meg az IME, a beírt szöveg a TextWatcher-en át
        // karakterenként megy a játékba. 1×1 px, láthatatlan, az ablakot nem
        // méretezi át (adjustNothing).
        keyInput = object : EditText(this) {
            override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
                // Back a nyitott képernyő-billentyűzet mellett: csak elrejtjük.
                if (keyCode == KeyEvent.KEYCODE_BACK && softKeyboardVisible) {
                    if (event.action == KeyEvent.ACTION_UP) hideSoftKeyboard()
                    return true
                }
                return super.onKeyPreIme(keyCode, event)
            }

            override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
                // Hardver billentyűzet DEL-je üres mezőnél: a játékba küldjük
                // (a nem üres esetet a TextWatcher diff adja).
                if (keyCode == KeyEvent.KEYCODE_DEL && text.isNullOrEmpty()) {
                    CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_BACKSPACE)
                    return true
                }
                return super.onKeyDown(keyCode, event)
            }

            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
                val base = super.onCreateInputConnection(outAttrs) ?: return null
                val id = ++connSeq
                activeConnId = id
                return object : InputConnectionWrapper(base, true) {
                    // Csak az AKTUÁLIS kapcsolat bontása jelenti az IME
                    // bezárulását: a korábbi kapcsolatok closeConnection-je
                    // (pl. gyors ki-/bekapcsolásnál) késve, a már megnyitott új
                    // billentyűzet mellett is megérkezhet, ilyenkor nem
                    // állíthatjuk vissza a zárt állapotot.
                    override fun closeConnection() {
                        super.closeConnection()
                        val current = activeConnId == id
                        if (current) activeConnId = 0
                        // Az IME bezárult (pl. a billentyűzet küldés/tovább
                        // gombja): az állapotot visszaállítjuk.
                        post { if (current && activeConnId == 0) onSoftKeyboardClosed() }
                    }

                    // A mezőben lévő szöveg törlését a TextWatcher diff adja; ha
                    // a mező üres (a Minecraft chatjében viszont lehet szöveg),
                    // a maradék backspace-t közvetlenül a játékba küldjük.
                    private fun forwardExtraBackspace(beforeLength: Int) {
                        val canDelete = minOf(beforeLength, keyInput.selectionStart.coerceAtLeast(0))
                        val extra = beforeLength - canDelete
                        if (extra > 0) {
                            repeat(extra) {
                                CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_BACKSPACE)
                            }
                        }
                    }

                    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                        forwardExtraBackspace(beforeLength)
                        return super.deleteSurroundingText(beforeLength, afterLength)
                    }

                    override fun deleteSurroundingTextInCodePoints(
                        beforeLength: Int,
                        afterLength: Int,
                    ): Boolean {
                        forwardExtraBackspace(beforeLength)
                        return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                    }

                    override fun sendKeyEvent(event: KeyEvent): Boolean {
                        if (event.keyCode == KeyEvent.KEYCODE_DEL && !event.isCanceled) {
                            val empty = keyInput.text.isNullOrEmpty() ||
                                keyInput.selectionStart <= 0
                            if (empty) {
                                if (event.action == KeyEvent.ACTION_DOWN) {
                                    CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_BACKSPACE)
                                }
                                return true
                            }
                        }
                        return super.sendKeyEvent(event)
                    }
                }
            }
        }.apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_FULLSCREEN
            setSingleLine(true)
            isFocusable = true
            isFocusableInTouchMode = true
            alpha = 0f
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    onKeyInputChanged(s?.toString() ?: "")
                }
            })
            // Enter / a billentyűzet „küldés” gombja: Enter a játékba (chat
            // elküldése, mező jóváhagyása), majd a mező ürítése.
            setOnEditorActionListener { _, _, _ ->
                CallbackBridge.sendKeyPress(CallbackBridge.GLFW_KEY_ENTER)
                keyInputClear()
                true
            }
        }
        root.addView(keyInput, FrameLayout.LayoutParams(1, 1))

        // Nagy előnézeti sáv a tetején (a felső slot sor alatt): a beírt
        // szöveget olvasható méretben mutatja, amíg a képernyő-billentyűzet
        // nyitva van.
        keyPreview = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = rounded(0xE6101418.toInt(), 10)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
            visibility = View.GONE
        }
        root.addView(
            keyPreview,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(48)
            },
        )

        // Menüpanel: jobb oldali panel a 4 menüponttal (Log output, Send
        // custom keycode, Quick settings, Custom controls), valamint a szintén
        // jobb oldali „Quick settings” panel, teljes képernyős átlátszó
        // befogadóban; a panelen kívüli részre koppintva záródik (a Quick
        // settingsnél ez CANCEL). A HUD a panel mellett látható marad (mint a
        // PojavLaunchernél).
        val unit = min(
            resources.displayMetrics.widthPixels / 800f,
            resources.displayMetrics.heightPixels / 360f,
        )
        // PojavLauncher-méretek: a panel 198u széles (x = 602u..800u), a sorok
        // szövege sima fehér Roboto Regular 14u, bal padding 16u, egy soros;
        // az első sor 49u, utána 47u sor + 2u elválasztó (az elválasztók
        // y = 49-50, 98-99, 147-148, 196-197).
        val drawerW = (198f * unit).toInt()
        val quickW = (280f * unit).toInt()
        val firstRowH = (49f * unit).toInt()
        val rowH = (47f * unit).toInt()
        val rowPadLeft = (16f * unit).toInt()
        val rowPadRight = (8f * unit).toInt()
        val divH = (2f * unit).toInt().coerceAtLeast(1)

        fun divider(): View = View(this).apply {
            setBackgroundColor(COLOR_DRAWER_DIVIDER)
        }

        fun panelRow(label: String, action: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 14f * unit)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(rowPadLeft, 0, rowPadRight, 0)
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    android.graphics.drawable.ColorDrawable(COLOR_ROW_PRESSED),
                )
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            setOnClickListener { action() }
        }

        fun addPanelRow(panel: LinearLayout, row: View, first: Boolean) {
            panel.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, if (first) firstRowH else rowH))
            panel.addView(divider(), LinearLayout.LayoutParams(MATCH_PARENT, divH))
        }

        drawerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DRAWER)
            visibility = View.GONE
            isClickable = true
        }
        val drawerItems = listOf<Pair<String, () -> Unit>>(
            "Log output" to {
                closeDrawer()
                showOverlay()
            },
            "Send custom keycode" to { showCustomKeycodeDialog() },
            "Quick settings" to { openQuickSettings() },
            "Custom controls" to { enterControlEditor() },
            "Force quit" to { confirmForceQuit() },
        )
        drawerItems.forEachIndexed { i, (label, action) ->
            addPanelRow(drawerPanel, panelRow(label, action), first = i == 0)
        }

        // Quick settings panel (PojavLauncher-minta): jobb oldalon, 280u széles,
        // #181818 lekerekített panel; felül 44u címsor, 1u elválasztó, középen
        // görgethető tartalom, alul 48u CANCEL/OK sáv. A színek/méretek a
        // Pojav paneljének méréséből származnak (1600×720, u=2px).
        val quickPadH = (8f * unit).toInt()
        val qsLabelH = (18f * unit).toInt()
        val qsSeekH = (36f * unit).toInt()
        val qsLabelColor = Color.rgb(186, 186, 186)

        fun qsText(label: String, color: Int, sizeU: Float): TextView = TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sizeU * unit)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            setTextColor(color)
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL
        }

        fun qsValue(): TextView = qsText("", qsLabelColor, 14f).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }

        fun qsLabelRow(label: String, value: TextView): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val labelView = qsText(label, qsLabelColor, 14f)
            // A Pojav soránál a szöveg 1px-rel feljebb ül; padding helyett
            // eltolás, mert a padding leszűkítené a szöveg területét és
            // levágódnának a betűk szárai.
            val lift = -0.5f * unit
            labelView.translationY = lift
            value.translationY = lift
            addView(labelView, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(value, LinearLayout.LayoutParams((75f * unit).toInt(), MATCH_PARENT))
        }

        fun qsSeek(min: Int, max: Int, step: Int, initial: Int): PojavSeekBar =
            PojavSeekBar(this, unit, min, max, step, initial).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, qsSeekH)
            }

        fun qsSwitchRow(label: String, sw: PojavSwitch): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(qsText(label, Color.WHITE, 14f), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(
                sw,
                LinearLayout.LayoutParams((32f * unit).toInt(), (20f * unit).toInt()).apply {
                    rightMargin = (11.5f * unit).toInt()
                },
            )
        }

        fun qsLp(topMarginU: Float, heightPx: Int): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(MATCH_PARENT, heightPx).apply {
                topMargin = (topMarginU * unit).toInt()
            }

        val quickContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(quickPadH, 0, quickPadH, (12f * unit).toInt())
        }

        // Resolution Scaler
        quickResolutionValue = qsValue()
        quickContent.addView(
            qsLabelRow("Resolution Scaler", quickResolutionValue),
            qsLp(12f, qsLabelH),
        )
        quickResolutionBar = qsSeek(RES_MIN, RES_MAX, RES_STEP, resolutionPercent)
        quickResolutionBar.onValueChanged = { v ->
            resolutionPercent = v
            quickResolutionValue.text = "$v%"
            applyResolutionScale()
        }
        quickContent.addView(quickResolutionBar)

        // Enable gyroscope controls
        quickGyroSwitch = PojavSwitch(this, unit)
        quickGyroRow = qsSwitchRow("Enable gyroscope controls", quickGyroSwitch)
        quickContent.addView(quickGyroRow, qsLp(0f, qsSeekH))
        quickGyroSwitch.onCheckedChanged = { on ->
            gyroEnabled = on
            updateQuickGyroRows()
            updateGyroOrientation()
            updateGyroListener()
        }

        // Invert X axis
        quickGyroInvertXSwitch = PojavSwitch(this, unit)
        quickGyroInvertXRow = qsSwitchRow("Invert X axis", quickGyroInvertXSwitch)
        quickContent.addView(quickGyroInvertXRow, qsLp(0f, qsSeekH))
        quickGyroInvertXSwitch.onCheckedChanged = { on ->
            gyroInvertX = on
            updateGyroOrientation()
        }

        // Invert Y axis
        quickGyroInvertYSwitch = PojavSwitch(this, unit)
        quickGyroInvertYRow = qsSwitchRow("Invert Y axis", quickGyroInvertYSwitch)
        quickContent.addView(quickGyroInvertYRow, qsLp(0f, qsSeekH))
        quickGyroInvertYSwitch.onCheckedChanged = { on ->
            gyroInvertY = on
            updateGyroOrientation()
        }

        // Gyroscope controls sensitivity
        quickGyroSensValue = qsValue()
        quickGyroSensLabelRow = qsLabelRow("Gyroscope controls sensitivity", quickGyroSensValue)
        quickContent.addView(quickGyroSensLabelRow, qsLp(6f, qsLabelH))
        quickGyroSensBar = qsSeek(SENS_MIN, SENS_MAX, SENS_STEP, gyroSensitivityPercent)
        quickGyroSensBar.onValueChanged = { v ->
            gyroSensitivityPercent = v
            quickGyroSensValue.text = "$v%"
        }
        quickContent.addView(quickGyroSensBar)

        // Mouse Speed
        quickMouseSpeedValue = qsValue()
        quickContent.addView(
            qsLabelRow("Mouse Speed", quickMouseSpeedValue),
            qsLp(6f, qsLabelH),
        )
        quickMouseSpeedBar = qsSeek(SENS_MIN, SENS_MAX, SENS_STEP, mouseSpeedPercent)
        quickMouseSpeedBar.onValueChanged = { v ->
            mouseSpeedPercent = v
            quickMouseSpeedValue.text = "$v%"
        }
        quickContent.addView(quickMouseSpeedBar)

        // Disable gestures
        quickGesturesSwitch = PojavSwitch(this, unit)
        val quickGestureRow = qsSwitchRow("Disable gestures", quickGesturesSwitch)
        quickContent.addView(quickGestureRow, qsLp(0f, qsSeekH))
        quickGesturesSwitch.onCheckedChanged = { on ->
            disableGestures = on
            updateQuickGestureRows()
        }

        // Trigger long press delay
        quickDelayValue = qsValue()
        quickDelayLabelRow = qsLabelRow("Trigger long press delay", quickDelayValue)
        quickContent.addView(quickDelayLabelRow, qsLp(6f, qsLabelH))
        quickDelayBar = qsSeek(DELAY_MIN, DELAY_MAX, DELAY_STEP, longPressMs)
        quickDelayBar.onValueChanged = { v ->
            longPressMs = v
            quickDelayValue.text = "$v ms"
        }
        quickContent.addView(quickDelayBar)

        quickScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(quickContent, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun qsFooterButton(label: String, action: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 14f * unit)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (3.5f * unit).toInt())
            isClickable = true
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    android.graphics.drawable.ColorDrawable(0x26FFFFFF),
                )
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            setOnClickListener { action() }
        }

        val quickFooter = RelativeLayout(this)
        quickFooter.addView(
            qsFooterButton("CANCEL") { closeDrawer() },
            RelativeLayout.LayoutParams((88f * unit).toInt(), MATCH_PARENT).apply {
                addRule(RelativeLayout.ALIGN_PARENT_START)
                leftMargin = (2f * unit).toInt()
            },
        )
        quickFooter.addView(
            qsFooterButton("OK") { confirmQuickSettings() },
            RelativeLayout.LayoutParams((88f * unit).toInt(), MATCH_PARENT).apply {
                addRule(RelativeLayout.ALIGN_PARENT_END)
                rightMargin = (2f * unit).toInt()
            },
        )

        quickPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 8f * unit
                setColor(Color.rgb(24, 24, 24))
            }
            visibility = View.GONE
            isClickable = true
        }
        quickPanel.addView(
            qsText("Quick settings", Color.WHITE, 22f).apply {
                setPadding((8f * unit).toInt(), (2.5f * unit).toInt(), (8f * unit).toInt(), 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, (44f * unit).toInt() - 1),
        )
        quickPanel.addView(
            View(this).apply { setBackgroundColor(Color.rgb(52, 52, 52)) },
            LinearLayout.LayoutParams(MATCH_PARENT, (1f * unit).toInt().coerceAtLeast(1)).apply {
                leftMargin = (2f * unit).toInt()
                rightMargin = (2f * unit).toInt()
            },
        )
        quickPanel.addView(quickScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        quickPanel.addView(quickFooter, LinearLayout.LayoutParams(MATCH_PARENT, (48f * unit).toInt()))

        drawerHost = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeDrawer() }
        }
        drawerHost.addView(drawerPanel, FrameLayout.LayoutParams(drawerW, MATCH_PARENT, Gravity.END))
        drawerHost.addView(
            quickPanel,
            FrameLayout.LayoutParams(quickW, MATCH_PARENT, Gravity.END).apply {
                topMargin = (12f * unit).toInt()
                bottomMargin = (12f * unit).toInt()
                rightMargin = (16f * unit).toInt() - 1
            },
        )
        root.addView(drawerHost, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // „Custom controls” szerkesztő (Pojav-minta): teljes képernyős overlay,
        // a drawerHost fölött, az overlay alatt. Nyitva a HUD rejtve van.
        editorView = ControlEditorView(this, unit) { exitControlEditor() }
        editorView.visibility = View.GONE
        root.addView(editorView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }

        overlay.addView(TextView(this).apply {
            text = "Minecraft $version"
            textSize = 20f
            setTextColor(COLOR_TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        overlay.addView(TextView(this).apply {
            text = "Játék folyamat · M2 – renderelés (LWJGL + GLFW stub + GL4ES)"
            textSize = 12f
            setTextColor(COLOR_MUTED)
        })
        overlay.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(10))
        })

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(COLOR_TEXT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(COLOR_CARD_HIGH, 12)
        }
        overlay.addView(statusView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        overlay.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(10))
        })

        scroll = ScrollView(this)
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(COLOR_MUTED)
            text = "(még nincs napló)"
            setTextIsSelectable(true)
        }
        scroll.addView(logView, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        overlay.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        resumeButton = Button(this).apply {
            text = "Vissza a játékhoz"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = rounded(COLOR_CARD_HIGH, 10)
            setOnClickListener { hideOverlay() }
        }
        overlay.addView(resumeButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        overlay.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(8))
        })

        controlsButton = Button(this).apply {
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            setPadding(dp(14), dp(9), dp(14), dp(11))
            background = rounded(COLOR_CARD_HIGH, 10)
            setOnClickListener { setControlsEnabled(!controlsEnabled) }
        }
        updateControlsButton()
        overlay.addView(controlsButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        overlay.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(8))
        })

        val exit = Button(this).apply {
            text = "Folyamat leállítása"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = rounded(COLOR_DANGER, 10)
            setOnClickListener { exitProcess() }
        }
        overlay.addView(exit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        setContentView(root)
    }

    /**
     * Az input-híd előkészítése: a `libpojavexec.so` már betöltődött a
     * `JREUtils.setupBridgeWindow` hívásakor. A stack-queue mód kell, hogy a
     * Dalvik oldalról küldött eseményeket a JVM render-szálán futó
     * `glfwPollEvents` dolgozza fel (nem a UI-szálról hívott JVM callbackek).
     * Az ablakméret a GLFW ablakéval egyezik (a Pojav EGL-híd a felület
     * méretére állítja).
     */
    private fun initInputBridge() {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.takeIf { it > 0 } ?: 720
        val h = dm.heightPixels.takeIf { it > 0 } ?: 1600
        CallbackBridge.nativeSetUseInputStackQueue(true)
        CallbackBridge.setWindowSize(w, h)
        CallbackBridge.setPhysicalSize(w, h)
        CallbackBridge.sendUpdateWindowSize(w, h)
        CallbackBridge.mouseX = w / 2f
        CallbackBridge.mouseY = h / 2f
        lastGrabState = false
        Log.i(TAG, "input híd kész (stack-queue, ablak $w x $h)")
    }

    /** Az indítás csak egyszer (az első `surfaceCreated`-kor) történik meg. */
    private fun startLaunchOnce() {
        if (launchStarted) return
        launchStarted = true
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in SUPPORTED_ABIS }
            ?: Build.SUPPORTED_ABIS.firstOrNull()
            ?: "arm64-v8a"
        bg.execute {
            val jar = copyLwjglAssets()
            if (jar == null) {
                runOnUiThread {
                    setStatus("Az LWJGL jar nem másolható ki az assets-ből.", true)
                    finished = true
                }
                return@execute
            }
            val init = NativeBridge.init(
                filesDir.absolutePath,
                abi,
                // Az Activity kontextus kell: a jatekablak fekvo tajolasu, es az
                // applicationContext displayMetrics-e nem mindig koveti a forgatast.
                NativeBridge.runtimeInfo(this@GameActivity),
            )
            if (!init.optBoolean("ok", false)) {
                val err = init.optString("error").takeIf { it.isNotEmpty() } ?: "ismeretlen hiba"
                runOnUiThread {
                    setStatus("A natív réteg nem inicializálható: $err", true)
                    writeFailedStatus("A natív réteg nem inicializálható: $err")
                    finished = true
                }
                return@execute
            }
            // A natív oldal a JVM-et külön szálon indítja, ez a hívás csak az
            // előkészítés hibáját jelzi azonnal; a játék végét és állapotát a
            // status fájlt pollozó `pollOnce` követi (`running`/`exited`/`failed`).
            // A beállított RAM nem haladhatja meg az eszköz teljes memóriáját.
            val ramMb = clampRamToDevice()
            val result = NativeBridge.launchGame(version)
            val ok = result.optBoolean("ok", false)
            if (!ok) {
                val msg = result.optString("error").ifEmpty { "A JVM indítása nem sikerült." }
                runOnUiThread {
                    gameRunning = false
                    showOverlay()
                    setStatus(msg, true)
                    writeFailedStatus(msg)
                    finished = true
                    pollOnce()
                }
            } else {
                // Lebegő üzenet az indításkor a JVM számára allokált memóriáról.
                runOnUiThread {
                    Toast.makeText(
                        this@GameActivity,
                        "Allokált memória: $ramMb MB",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    /**
     * A beállított RAM-ot az eszköz teljes memóriájához szorítja (256 MB-os
     * lépésre lefelé kerekítve, min. 512 MB), és ha kellett, el is menti a
     * beállítást, hogy a JVM ne próbáljon a gépénél többet allokálni.
     * Visszaadja a ténylegesen használt értéket MB-ban.
     */
    private fun clampRamToDevice(): Int {
        val total = NativeBridge.deviceTotalRamMb(this)
        var maxMb = maxOf(512, 512 + ((total - 512) / 256) * 256)
        // 32 bites ABI-n (pl. armeabi-v7a) a JVM címtere nem bír el többet a
        // 768 MB-nál: fölötte a JVM el sem indul ("Could not reserve enough
        // space for ... object heap"), így a játék azonnal bezáródna.
        if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) maxMb = minOf(maxMb, RAM_MAX_32BIT)
        val obj = NativeBridge.getSettings().optJSONObject("settings")
        val current = obj?.optInt("ramMb", 4096) ?: 4096
        val clamped = current.coerceIn(512, maxMb)
        if (obj != null && clamped != current) {
            obj.put("ramMb", clamped)
            NativeBridge.saveSettings(obj.toString())
        }
        return clamped
    }

    /**
     * Az `assets/lwjgl3/lwjgl-glfw-classes.jar` kimásolása a
     * `filesDir/runtime/lwjgl3/` alá. Ha már ott van és ugyanakkorák, nem írja
     * újra. Siker esetén az új jar útvonalát adja vissza, különben `null`-t.
     */
    private fun copyLwjglAssets(): File? {
        val target = File(filesDir, "runtime/$LWJGL_ASSET")
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            target.parentFile?.mkdirs()
            // Az asset tömörítve van az APK-ban, ezért nem `openFd`-vel, hanem
            // streamként másoljuk egy ideiglenes fájlba.
            assets.open(LWJGL_ASSET).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            if (target.isFile && target.length() == tmp.length()) {
                tmp.delete()
                return target
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    Log.w(TAG, "az LWJGL jar átnevezése nem sikerült")
                    return null
                }
            }
            Log.i(TAG, "LWJGL jar kimásolva: ${target.absolutePath} (${target.length()} B)")
            target
        } catch (t: Throwable) {
            tmp.delete()
            Log.w(TAG, "LWJGL jar másolási hiba: ${t.message}")
            null
        }
    }

    private fun showOverlay() {
        hideSoftKeyboard()
        if (::editorView.isInitialized && editorView.visibility == View.VISIBLE) exitControlEditor()
        if (isDrawerOpen()) closeDrawer()
        resumeButton.visibility = if (gameRunning) View.VISIBLE else View.GONE
        overlay.visibility = View.VISIBLE
        controlsView.setActive(false)
        resetFreePointers()
        updateControlsActive()
        updateVmCursorView()
    }

    private fun hideOverlay() {
        overlay.visibility = View.GONE
        resetFreePointers()
        updateControlsActive()
        updateVmCursorView()
    }

    private fun setStatus(message: String, error: Boolean) {
        statusView.text = message
        statusView.setTextColor(if (error) COLOR_ERROR else COLOR_SUCCESS)
    }

    private fun pollOnce() {
        syncGrabState()
        syncSoftKeyboardState()
        if (statusFile.isFile) {
            val text = try {
                statusFile.readText()
            } catch (_: Throwable) {
                ""
            }
            if (text.isNotEmpty() && text != lastStatusSig) {
                lastStatusSig = text
                try {
                    val o = JSONObject(text)
                    val state = o.optString("state")
                    val msg = o.optString("message")
                    if (msg.isNotEmpty()) setStatus(msg, state == "failed")
                    when (state) {
                        "running" -> {
                            if (!gameRunning) {
                                gameRunning = true
                                hideOverlay()
                                updateGyroListener()
                            }
                        }
                        "failed", "exited" -> {
                            if (gameRunning) {
                                gameRunning = false
                                updateGyroListener()
                                showOverlay()
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }

        if (logFile.isFile) {
            val len = logFile.length()
            if (len < readOffset) {
                readOffset = 0
                logBuffer.setLength(0)
            }
            if (len > readOffset) {
                try {
                    RandomAccessFile(logFile, "r").use { raf ->
                        raf.seek(readOffset)
                        val toRead = minOf(len - readOffset, 65_536L).toInt()
                        val buf = ByteArray(toRead)
                        val n = raf.read(buf)
                        if (n > 0) {
                            readOffset += n
                            val text = String(buf, 0, n, Charsets.UTF_8)
                            logBuffer.append(text)
                            if (logBuffer.length > MAX_LOG_CHARS) {
                                logBuffer.delete(0, logBuffer.length - MAX_LOG_CHARS)
                            }
                            logView.text = logBuffer.toString()
                            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                            for (line in text.split('\n')) {
                                val l = line.trimEnd()
                                if (l.isNotEmpty()) Log.i(TAG, l)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }
}
