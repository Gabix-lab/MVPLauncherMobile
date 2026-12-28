package me.gabix.mvplauncher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.Executors

/**
 * Az MVP Launcher mobil főképernyője.
 *
 * A felület szándékosan csak Android framework nézeteket használ (nincs
 * AndroidX). A logika a Rust magban van (`libandroid_bridge.so`); ez az
 * osztály csak megjeleníti az állapotot, és felhasználói műveletekre hívja a
 * [NativeBridge] metódusait.
 *
 * A telepítés egy háttérszálon fut a natív oldalon; a felület 500 ms-onként
 * pollozza az állapotát (`nativePoll`), és a friss naplósorokat is innen kapja.
 * A hálózatot igénylő szinkron hívások (verzióellenőrzés, Modrinth keresés,
 * mod telepítés, indítási terv) szintén háttérszálon futnak.
 */
class MainActivity : Activity() {

    companion object {
        private const val POLL_MS = 500L
        private const val MAX_LOGS = 500
        private const val TAB_GAME = 0
        private const val TAB_MODS = 1
        private const val TAB_SETTINGS = 2
        private const val TAB_LOG = 3

        private const val RAM_MIN = 512
        private const val RAM_STEP = 256
        // 32 bites ABI-n (armeabi-v7a, x86) a JVM címtartománya nem bír el 1024 MB-ot:
        // fölötte a JVM el sem indul, ezért ott ez a felső korlát.
        private const val RAM_MAX_32BIT = 768

        private const val REQ_MS_LOGIN = 4001

        // Az indított játék verziója: ebből tudjuk visszatéréskor, hogy melyik
        // példány naplóját/állapotát kell megnézni (crash log ablak).
        private const val LAUNCH_PREFS = "launch_state"
        private const val PENDING_VERSION = "pending_version"
        // A rovid crash-log ("Masolas") ennyi karakterig terjed, hogy egy
        // csevegouzenetbe (pl. Discord 2000 karakter) elferjen.
        private const val CRASH_SHORT_MAX = 1850

        // Launcher-frissítés: ugyanaz a GitHub Releases alapú ellenőrzés, mint
        // a desktop launcherben (indításkor + 30 percenként, Beállításokban
        // pedig kézi keresés és telepítés).
        private const val UPDATE_API_URL =
            "https://api.github.com/repos/Gabix-lab/MVPLauncherMobile/releases/latest"
        private const val UPDATE_AUTO_DELAY_MS = 2500L
        private const val UPDATE_AUTO_INTERVAL_MS = 30 * 60 * 1000L
        private const val UPDATE_DIR = "updates"
        // Az Android a telepítési engedély (REQUEST_INSTALL_PACKAGES) változásakor
        // kilövi az appot, ezért a letöltött APK útját lemezre is elmentjük.
        private const val UPDATE_PREFS = "update_state"
        private const val PENDING_APK = "pending_apk"

        private val COLOR_BG = Color.parseColor("#101219")
        private val COLOR_CARD = Color.parseColor("#1B1E2A")
        private val COLOR_CARD_HIGH = Color.parseColor("#2A2F45")
        private val COLOR_STROKE = Color.parseColor("#2D3247")
        private val COLOR_ACCENT = Color.parseColor("#5B6CFF")
        private val COLOR_ACCENT_SOFT = Color.parseColor("#2B3370")
        private val COLOR_SUCCESS = Color.parseColor("#3DDC97")
        private val COLOR_WARN = Color.parseColor("#FFB454")
        private val COLOR_ERROR = Color.parseColor("#FF6B7A")
        private val COLOR_TEXT = Color.parseColor("#ECEFF6")
        private val COLOR_MUTED = Color.parseColor("#9AA0B4")
    }

    // --- Állapot --------------------------------------------------------------

    private val handler = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private var resumed = false

    private var nativeOk = false
    private var initError: String? = null
    private var abiId = ""
    private var rootPath = ""
    private var supportedVersions: List<String> = listOf("1.19.4", "1.20", "1.20.1")

    /** A natív settings.json tartalma (camelCase kulcsokkal). */
    private var settings: JSONObject = JSONObject()

    /** verzió -> legutóbbi checkVersion válasz `status` objektuma. */
    private val statuses = HashMap<String, JSONObject>()
    private var job: JSONObject? = null
    private var installingVersion: String? = null
    private var message: String? = null
    private var messageIsError = false
    private var busy: String? = null

    private val logs = ArrayDeque<String>()
    private var logDirty = false

    private var modsVersion = ""
    private var mods: JSONArray? = null
    private var modsError: String? = null
    private var modsSignature = ""

    private var hits: JSONArray? = null
    private var hitsSignature = ""
    private var searchStatus: String? = null
    private var searchStatusError = false
    private var lastQuery = ""

    private var launchPlan: JSONObject? = null
    private var launchError: String? = null
    private var launchSignature = ""

    // --- Nézetek --------------------------------------------------------------

    private lateinit var headerStatus: TextView
    private lateinit var contentHost: FrameLayout
    private val tabViews = ArrayList<View>()
    private val tabButtons = ArrayList<TextView>()
    private var activeTab = -1

    // Játék fül
    private class GameCard(
        val version: String,
        val card: LinearLayout,
        val status: TextView,
        val action: Button,
    )

    private val gameCards = LinkedHashMap<String, GameCard>()
    private lateinit var progressPanel: LinearLayout
    private lateinit var progressDetail: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressPercent: TextView
    private lateinit var gameMessage: TextView
    private lateinit var launchButton: Button
    private lateinit var planButton: Button
    private lateinit var launchPanel: LinearLayout
    private lateinit var accountsContainer: LinearLayout
    private lateinit var addOfflineButton: Button
    private lateinit var addMicrosoftButton: Button
    private var accountsSignature = ""
    private var editingAccount: String? = null
    private var pendingDeleteAccount: String? = null
    private var addOfflineOpen = false

    // Modok fül
    private val modsVersionButtons = LinkedHashMap<String, TextView>()
    private lateinit var modsSummary: TextView
    private lateinit var modsContainer: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchButton: Button
    private lateinit var searchStatusView: TextView
    private lateinit var hitsContainer: LinearLayout

    // Beállítások fül
    private lateinit var ramLabel: TextView
    private lateinit var settingsMessage: TextView
    private lateinit var ramSeek: SeekBar
    private lateinit var autoJoinCheck: CheckBox
    private lateinit var autoJoinInput: EditText
    private lateinit var autoUpdateCheck: CheckBox
    private lateinit var updateStatusView: TextView
    private lateinit var updateCheckButton: Button

    // Launcher-frissítés állapota
    private class LauncherRelease(val version: String, val apkUrl: String)
    private var latestUpdate: LauncherRelease? = null
    private var updateAvailable = false
    private var updateCheckInFlight = false
    private var downloadingUpdate = false
    private var lastAutoUpdateCheckAt = 0L
    private var updateStatusText = ""
    private var updateStatusColor = COLOR_MUTED

    // Napló fül
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private val poller = object : Runnable {
        override fun run() {
            if (!resumed) return
            pollOnce()
            handler.postDelayed(this, POLL_MS)
        }
    }

    /** Csendes (nem felugró) automatikus frissítés-ellenőrzés, mint a desktopon. */
    private val autoUpdateChecker = object : Runnable {
        override fun run() {
            if (!resumed) return
            if (!settings.optBoolean("autoUpdate", true)) return
            lastAutoUpdateCheckAt = System.currentTimeMillis()
            checkLauncherUpdate(silent = true)
        }
    }

    // --- Életciklus -----------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val abi = pickAbi()
        val init = NativeBridge.init(filesDir.absolutePath, abi, NativeBridge.runtimeInfo(this))
        nativeOk = init.optBoolean("ok", false)
        initError = if (nativeOk) null else init.strOrNull("error") ?: "ismeretlen hiba"
        if (nativeOk) {
            abiId = init.str("abi")
            rootPath = init.str("root")
            val vs = init.optJSONArray("versions")
            if (vs != null && vs.length() > 0) {
                supportedVersions = (0 until vs.length()).map { vs.optString(it) }
            }
            settings = NativeBridge.getSettings().optJSONObject("settings") ?: JSONObject()
        }
        buildUi()
        if (nativeOk) {
            modsVersion = selectedVersion()
            setTab(TAB_GAME)
            refreshAllVersions()
            loadMods()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        handler.removeCallbacks(poller)
        handler.post(poller)
        // Visszatéréskor (pl. Microsoft-bejelentkezés vagy játék után) a beállításfájl
        // változhatott (új MS-profil, frissített token): olvassuk be újra.
        if (nativeOk) {
            reloadSettingsAsync()
            checkLaunchCrash()
            maybeScheduleAutoUpdateCheck()
            maybeResumePendingInstall()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MS_LOGIN) return
        val name = data?.getStringExtra(MicrosoftLoginActivity.EXTRA_NAME)
        val err = data?.getStringExtra(MicrosoftLoginActivity.EXTRA_ERROR)
        bg.execute {
            val r = NativeBridge.getSettings()
            val saved = r.optJSONObject("settings")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (saved != null) settings = saved
                if (resultCode == RESULT_OK) {
                    val shown = name?.takeIf { it.isNotBlank() } ?: selectedProfile()
                    setMessage("Bejelentkezve: $shown (Microsoft-fiók)")
                } else if (!err.isNullOrBlank()) {
                    setMessage(err, true)
                }
                refreshUi()
            }
        }
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(poller)
        handler.removeCallbacks(autoUpdateChecker)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        bg.shutdown()
        super.onDestroy()
    }

    private fun pickAbi(): String {
        val supported = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        return Build.SUPPORTED_ABIS.firstOrNull { it in supported }
            ?: Build.SUPPORTED_ABIS.firstOrNull()
            ?: "arm64-v8a"
    }

    // --- Segédek a JSON-hoz és a beállításokhoz -------------------------------

    private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "")

    private fun JSONObject.strOrNull(key: String): String? =
        if (isNull(key)) null else optString(key, "").takeIf { it.isNotEmpty() }

    private fun selectedVersion(): String {
        val v = settings.str("selectedVersion")
        return if (v.isNotEmpty()) v else supportedVersions.firstOrNull() ?: "1.19.4"
    }

    private fun selectedProfile(): String {
        val p = settings.str("selectedProfile")
        return if (p.isNotEmpty()) p else "Player"
    }

    private fun isMicrosoft(p: JSONObject): Boolean =
        p.optString("type", "").equals("Microsoft", ignoreCase = true)

    /** A mentett fiókok (profilok) listája a settings.json sorrendjében. */
    private fun accountProfiles(): List<JSONObject> {
        val arr = settings.optJSONArray("profiles") ?: return emptyList()
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        return out
    }

    private fun findProfile(name: String): JSONObject? =
        accountProfiles().firstOrNull { it.optString("name", "") == name }

    /** Igaz, ha az eszköz csak 32 bites ABI-t támogat (pl. armeabi-v7a). */
    private fun is32BitDevice(): Boolean = Build.SUPPORTED_64_BIT_ABIS.isEmpty()

    /**
     * A csúszka felső értéke: az eszköz teljes memóriája 256 MB-os lépésre lefelé
     * kerekítve. 32 bites eszközön a JVM címtere legfeljebb [RAM_MAX_32BIT] MB-ot
     * bír el, ezért ott a csúszka maximuma annyi.
     */
    private fun ramMaxMb(): Int {
        val total = NativeBridge.deviceTotalRamMb(this)
        val stepped = RAM_MIN + ((total - RAM_MIN) / RAM_STEP) * RAM_STEP
        val deviceMax = maxOf(RAM_MIN, stepped)
        return if (is32BitDevice()) minOf(deviceMax, RAM_MAX_32BIT) else deviceMax
    }

    private fun ramMb(): Int = settings.optInt("ramMb", 4096).coerceIn(RAM_MIN, ramMaxMb())

    private fun jobRunning(): Boolean = job?.optBoolean("running", false) == true

    private fun jobDetail(): String = job?.str("detail") ?: ""

    /** A natív settings mentése háttérszálon (a UI már frissítve van). */
    private fun saveSettingsAsync() {
        val text = settings.toString()
        bg.execute { NativeBridge.saveSettings(text) }
    }

    /** A jelenlegi settings JSON és a natív válasz összevonása. */
    private fun applySavedSettings(saved: JSONObject) {
        if (saved.optBoolean("ok", false)) {
            saved.optJSONObject("settings")?.let { settings = it }
        } else {
            setMessage(saved.strOrNull("error") ?: "A beállítások mentése nem sikerült.", true)
        }
    }

    /** A beállításfájl újraolvasása háttérszálon (pl. aktivitás visszatérésekor). */
    private fun reloadSettingsAsync() {
        bg.execute {
            val r = NativeBridge.getSettings()
            val saved = r.optJSONObject("settings") ?: return@execute
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                settings = saved
                if (activeTab == TAB_SETTINGS) syncSettingsForm()
                refreshUi()
            }
        }
    }

    private fun selectVersion(version: String) {
        if (selectedVersion() == version) return
        // A profiles / selectedProfile érintetlen; csak a kiválasztott verzió változik.
        val merged = JSONObject(settings.toString())
        merged.put("selectedVersion", version)
        settings = merged
        val text = settings.toString()
        bg.execute {
            val r = NativeBridge.saveSettings(text)
            runOnUiThread { applySavedSettings(r) }
        }
        refreshUi()
    }

    private fun setMessage(text: String?, error: Boolean = false) {
        message = text
        messageIsError = error
        refreshUi()
    }

    private fun showMessage(text: String, error: Boolean = false) {
        message = text
        messageIsError = error
        refreshUi()
    }

    // --- Háttérműveletek ------------------------------------------------------

    private fun pollOnce() {
        val r = NativeBridge.poll()
        if (r.optBoolean("ok", false)) {
            processPoll(r)
        }
        refreshUi()
    }

    private fun processPoll(r: JSONObject) {
        val logsArr = r.optJSONArray("logs")
        if (logsArr != null && logsArr.length() > 0) {
            for (i in 0 until logsArr.length()) {
                logs.addLast(logsArr.optString(i))
                while (logs.size > MAX_LOGS) logs.removeFirst()
            }
            logDirty = true
        }
        val jobObj = r.optJSONObject("job") ?: return
        job = jobObj
        if (!jobObj.optBoolean("running", false) && jobObj.optBoolean("finished", false)) {
            val v = installingVersion ?: return
            installingVersion = null
            val success = jobObj.optBoolean("success", false)
            val cancelled = jobObj.optBoolean("cancelled", false)
            if (success) {
                val result = jobObj.optJSONObject("result")
                val fabric = result?.str("fabricLoader") ?: ""
                val assets = result?.optInt("assetsDownloaded", 0) ?: 0
                showMessage(
                    "${v} telepítve" + (if (fabric.isNotEmpty()) " (Fabric $fabric)" else "") +
                        (if (assets > 0) " – $assets asset letöltve" else "")
                )
                refreshAllVersions()
                if (modsVersion == v) loadMods()
            } else if (cancelled) {
                showMessage("A telepítés megszakítva. A már letöltött fájlok megmaradnak.")
                refreshAllVersions()
            } else {
                showMessage(jobObj.strOrNull("error") ?: "A telepítés nem sikerült.", true)
                refreshAllVersions()
            }
        }
    }

    private fun refreshAllVersions() {
        val versions = supportedVersions
        bg.execute {
            val result = HashMap<String, JSONObject>()
            for (v in versions) {
                val r = NativeBridge.checkVersion(v)
                val st = r.optJSONObject("status")
                if (r.optBoolean("ok", false) && st != null) result[v] = st
            }
            runOnUiThread {
                for ((v, st) in result) statuses[v] = st
                refreshUi()
            }
        }
    }

    private fun loadMods() {
        val version = modsVersion
        if (version.isEmpty()) return
        bg.execute {
            val r = NativeBridge.listMods(version)
            runOnUiThread {
                if (version != modsVersion) return@runOnUiThread
                if (r.optBoolean("ok", false)) {
                    mods = r.optJSONArray("mods")
                    modsError = null
                } else {
                    modsError = r.strOrNull("error") ?: "A modok listázása nem sikerült."
                }
                refreshUi()
            }
        }
    }

    private fun toggleMod(file: String) {
        val version = modsVersion
        bg.execute {
            val r = NativeBridge.toggleMod(version, file)
            runOnUiThread {
                if (r.optBoolean("ok", false)) {
                    if (version == modsVersion) mods = r.optJSONArray("mods")
                } else {
                    setMessage(r.strOrNull("error") ?: "A mod állapota nem módosítható.", true)
                }
                refreshUi()
            }
        }
    }

    private fun deleteMod(file: String) {
        val version = modsVersion
        bg.execute {
            val r = NativeBridge.deleteMod(version, file)
            runOnUiThread {
                if (r.optBoolean("ok", false)) {
                    if (version == modsVersion) mods = r.optJSONArray("mods")
                    setMessage("$file törölve.")
                } else {
                    setMessage(r.strOrNull("error") ?: "A mod nem törölhető.", true)
                }
                refreshUi()
            }
        }
    }

    private fun startSearch() {
        val query = searchInput.text.toString().trim()
        val version = modsVersion
        if (busy != null) return
        busy = "search"
        lastQuery = query
        searchStatus = "Keresés…"
        searchStatusError = false
        refreshUi()
        bg.execute {
            val r = NativeBridge.searchModrinth(query, version)
            runOnUiThread {
                busy = null
                if (r.optBoolean("ok", false)) {
                    hits = r.optJSONArray("hits")
                    searchStatus = if (hits == null || hits!!.length() == 0) {
                        "Nincs találat."
                    } else {
                        "${hits!!.length()} találat – „$query” ($version)"
                    }
                    searchStatusError = false
                } else {
                    searchStatus = r.strOrNull("error") ?: "A keresés nem sikerült."
                    searchStatusError = true
                }
                refreshUi()
            }
        }
    }

    private fun installMod(projectId: String, title: String) {
        val version = modsVersion
        if (busy != null) return
        busy = "mod:$projectId"
        refreshUi()
        bg.execute {
            val r = NativeBridge.installMod(projectId, version)
            runOnUiThread {
                busy = null
                if (r.optBoolean("ok", false)) {
                    if (version == modsVersion) mods = r.optJSONArray("mods")
                    showMessage("$title telepítve.")
                } else {
                    setMessage(r.strOrNull("error") ?: "A mod telepítése nem sikerült.", true)
                }
                refreshUi()
            }
        }
    }

    /** A Minecraft tényleges elindítása: a külön `:game` folyamatú GameActivity nyílik meg. */
    private fun requestStartGame() {
        if (busy != null || installingVersion != null) return
        val version = selectedVersion()
        val st = statuses[version]
        val installed = st?.optBoolean("installed", false) == true
        val jre = st?.optBoolean("jreInstalled", false) == true
        if (!installed || !jre) {
            setMessage("A Minecraft $version még nincs teljesen telepítve. Előbb töltsd le a verziókártyán.", true)
            refreshUi()
            return
        }
        message = null
        refreshUi()
        getSharedPreferences(LAUNCH_PREFS, MODE_PRIVATE).edit()
            .putString(PENDING_VERSION, version)
            .apply()
        startActivity(Intent(this, GameActivity::class.java).putExtra("version", version))
    }

    // --- Crash log (indítási hiba) -------------------------------------------

    /**
     * A `GameActivity` külön `:game` folyamatban fut. Ha a JVM el sem indul
     * (pl. nem tudja lefoglalni a kért heapet), a HotSpot kilép, a `:game`
     * folyamat meghal, és a rendszer csendben visszadob erre a képernyőre.
     * Ilyenkor a `game-status.json` még `starting` (vagy `failed`), a
     * `game-stdout.log` pedig tartalmazza a hiba okát. Ezt itt egy másolható
     * ablakban mutatjuk meg, hogy a felhasználó el tudja küldeni.
     */
    private fun checkLaunchCrash() {
        val prefs = getSharedPreferences(LAUNCH_PREFS, MODE_PRIVATE)
        val version = prefs.getString(PENDING_VERSION, null) ?: return
        prefs.edit().remove(PENDING_VERSION).apply()

        val instanceDir = File(filesDir, "instances/$version")
        val logsDir = File(instanceDir, "logs")
        val statusFile = File(logsDir, "game-status.json")
        val logFile = File(logsDir, "game-stdout.log")

        var state = ""
        var statusMsg = ""
        try {
            if (statusFile.isFile) {
                val o = JSONObject(statusFile.readText())
                state = o.optString("state")
                statusMsg = o.optString("message")
            }
        } catch (_: Throwable) {
        }

        // Hiba: a játék el sem jutott a futásig (starting), explicit hibával
        // állt le (failed), vagy futás közben halt meg a folyamat (running,
        // de a :game folyamat már nem él: összeomlás / a rendszer kilökte).
        // A rendes kilépés (exited) és a még futó játék nem crash.
        val crashed = state.isEmpty() || state == "starting" || state == "failed" ||
            (state == "running" && !isGameProcessAlive())
        if (!crashed) return

        val logText = try {
            if (logFile.isFile) logFile.readText() else ""
        } catch (_: Throwable) {
            ""
        }

        // A Minecraft/Fabric Java-naplói nem a game-stdout.log-ba, hanem a
        // logs/latest.log-ba és a crash-reports/ mappába kerülnek; a natív
        // összeomlás (SIGSEGV stb.) nyoma pedig a logcatben van.
        val latestFile = File(logsDir, "latest.log")
        val latestText = readFileTail(latestFile, 60000)
        val crashReport = newestCrashReport(instanceDir)
        val logcatLines = logcatCrashLines()
        val stdoutErrors = crashErrorLines(logText)
        val latestErrors = latestLogErrorLines(latestText)
        val latestLastLine = latestText.trimEnd().lineSequence()
            .lastOrNull { it.isNotBlank() }?.trim()?.take(160)

        val header = buildString {
            appendLine("Verzió: Minecraft $version")
            val stateText = when {
                state.isEmpty() -> "ismeretlen"
                state == "running" ->
                    "running - a játék folyamata váratlanul leállt (összeomlás vagy a rendszer leállította)"
                else -> state + (if (statusMsg.isNotEmpty()) " - ${shortStatusMessage(statusMsg)}" else "")
            }
            appendLine("Állapot: $stateText")
            appendLine("Eszköz: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            appendLine("ABI: ${abiId.ifEmpty { Build.SUPPORTED_ABIS.firstOrNull() ?: "?" }}")
            appendLine("RAM: ${ramMb()} MB beállítva / ${NativeBridge.deviceTotalRamMb(this@MainActivity)} MB összesen")
            appendLine(
                "latest.log: " + when {
                    latestLastLine != null -> "utolsó sor: $latestLastLine"
                    latestFile.isFile -> "üres"
                    else -> "nincs (a Minecraft naplója el sem indult)"
                }
            )
        }.trimEnd()

        val detail = buildString {
            appendLine(header)
            if (stdoutErrors.isNotEmpty()) {
                appendLine()
                appendLine("Hibasorok (game-stdout.log):")
                for (line in stdoutErrors) appendLine(line.take(300))
            }
            if (latestErrors.isNotEmpty()) {
                appendLine()
                appendLine("Hibasorok (latest.log):")
                for (line in latestErrors) appendLine(line.take(300))
            }
            appendLine()
            appendLine("--- logcat (összeomlás) ---")
            if (logcatLines.isNotEmpty()) {
                for (line in logcatLines) appendLine(line.take(300))
            } else {
                appendLine("(nincs benne összeomlás-nyom: a rendszer állíthatta le a folyamatot, pl. kevés memória miatt - próbálj kisebb RAM-ot)")
            }
            if (crashReport != null) {
                appendLine()
                appendLine("--- crash-reports/${crashReport.first} ---")
                append(crashReport.second.take(2500).trimEnd())
                appendLine()
            }
            appendLine()
            if (logText.isNotBlank()) {
                appendLine("--- game-stdout.log ---")
                append(logTail(logText))
            } else {
                appendLine("(A game-stdout.log üres, vagy a JVM el sem indult.)")
            }
            if (latestText.isNotBlank()) {
                appendLine()
                appendLine("--- latest.log (vége) ---")
                append(logTail(latestText, 3000))
            }
        }

        // Csevegőbe (pl. Discord, 2000 karakter) is beillő rövid változat.
        val short = buildString {
            append(header)
            val errBlock = buildString {
                if (stdoutErrors.isNotEmpty()) {
                    appendLine()
                    appendLine("Hibasorok (game-stdout.log):")
                    for (line in stdoutErrors.takeLast(4)) appendLine(line.take(220))
                }
                if (latestErrors.isNotEmpty()) {
                    appendLine()
                    appendLine("Hibasorok (latest.log):")
                    for (line in latestErrors.takeLast(6)) appendLine(line.take(220))
                }
            }.trimEnd()
            appendCrashBlock(this, errBlock, CRASH_SHORT_MAX)
            if (logcatLines.isNotEmpty()) {
                // A logcat-sorok időrendben vannak: az eleje a Fatal signal és a
                // felső keretek, ez a lényeg.
                val block = "--- logcat ---\n" +
                    logcatLines.take(6).joinToString("\n") { it.take(210) }
                appendCrashBlock(this, block, CRASH_SHORT_MAX)
            } else {
                appendCrashBlock(
                    this,
                    "--- logcat ---\n(nincs összeomlás-nyom: a rendszer állíthatta le a folyamatot, pl. kevés memória miatt - próbálj kisebb RAM-ot, pl. 2048-3072 MB)",
                    CRASH_SHORT_MAX
                )
            }
            if (crashReport != null) {
                val block = "--- crash-reports/${crashReport.first} ---\n" +
                    crashReport.second.take(450).trimEnd()
                appendCrashBlock(this, block, CRASH_SHORT_MAX)
            }
            if (logText.isNotBlank()) {
                val block = "--- game-stdout.log vége ---\n" + logText.trimEnd().takeLast(450)
                appendCrashBlock(this, block, CRASH_SHORT_MAX)
            }
        }
        showCrashDialog(version, state, detail, short)
    }

    /** Egy szövegblokkot hozzáfűz a crash-összefoglalóhoz, ha még belefér a keretbe; különben levágja. */
    private fun appendCrashBlock(sb: StringBuilder, block: String, limit: Int) {
        if (block.isEmpty()) return
        val remaining = limit - sb.length - 2
        if (remaining <= 32) return
        sb.append("\n\n")
        if (block.length <= remaining) sb.append(block)
        else sb.append(block.take(remaining - 1).trimEnd()).append("…")
    }

    /** Egy fájl utolsó [maxChars] karakterét olvassa be (nagy fájlnál sem tölti be az egészet). */
    private fun readFileTail(file: File, maxChars: Int): String {
        return try {
            if (!file.isFile) return ""
            val len = file.length()
            if (len <= 0L) return ""
            val want = minOf(len, maxChars.toLong() * 4 + 128)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - want)
                val buf = ByteArray(want.toInt())
                raf.readFully(buf)
                val s = String(buf, Charsets.UTF_8)
                val body = if (len > want) {
                    val nl = s.indexOf('\n')
                    if (nl >= 0) s.substring(nl + 1) else s
                } else s
                if (body.length <= maxChars) body else body.takeLast(maxChars)
            }
        } catch (_: Throwable) {
            ""
        }
    }

    /** A legfrissebb Minecraft crash-report (ha az elmúlt ~15 percben keletkezett): (fájlnév, tartalom). */
    private fun newestCrashReport(instanceDir: File): Pair<String, String>? {
        return try {
            val dir = File(instanceDir, "crash-reports")
            val files = dir.listFiles { f -> f.isFile && f.name.startsWith("crash-") } ?: return null
            val now = System.currentTimeMillis()
            val newest = files.filter { now - it.lastModified() < 15 * 60 * 1000L }
                .maxByOrNull { it.lastModified() } ?: return null
            val text = newest.readText()
            if (text.isBlank()) null else newest.name to text
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * A natív összeomlás (SIGSEGV, SIGABRT stb.) nyomai a logcatben. A :game a
     * launcherrel azonos UID-n fut, a crash_dump is ezzel az UID-val írja a
     * tombstone sorokat, ezért az app saját logcatje tartalmazza őket.
     */
    private fun logcatCrashLines(): List<String> {
        return try {
            val p = ProcessBuilder("logcat", "-d", "-t", "2000", "-v", "threadtime")
                .redirectErrorStream(true)
                .start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            val frame = Regex("#(0[0-9]|1[0-2]) pc")
            val keepKeys = listOf(
                "fatal signal", "abort message", "backtrace:", "fatal exception",
                "androidruntime", "jni detected error", "tombstone",
                ">>> me.gabix",
            )
            // A folyamat indulasakor keletkezo sorok (Zygote, ActivityThread, HWUI,
            // HyperOS szolgaltatasok) nem hiba, ezek ne toljak ki a lenyeget.
            val noise = listOf(
                "zygote", "activitythread", "hwui", "renderturbo", "resmonitor",
                "blurutils", "process created", "setembeddedparam", "prewarm",
            )
            text.lineSequence()
                .map { it.trim() }
                .filter { l ->
                    if (l.isEmpty()) return@filter false
                    val lo = l.lowercase()
                    if (noise.any { lo.contains(it) }) return@filter false
                    if (keepKeys.any { lo.contains(it) }) return@filter true
                    // A tombstone fejlece (pid, signal) es a felso keretek (#00-#12);
                    // a regiszterdump es a hosszu verem alja nem kell.
                    if (lo.contains(" f debug") || lo.contains(" f libc")) {
                        if (frame.containsMatchIn(lo)) return@filter true
                        if (lo.contains("signal ") || lo.contains(" pid:")) return@filter true
                        if (lo.contains("cause:")) return@filter true
                    }
                    false
                }
                .distinct()
                .toList()
                .takeLast(40)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Java-oldali hibasorok kiemelése a Minecraft latest.log-jából. */
    private fun latestLogErrorLines(log: String): List<String> {
        if (log.isBlank()) return emptyList()
        val keys = listOf(
            "exception", "error", "caused by:", "fatal", "crash", "outofmemory",
            "failed to", "could not", "unable to",
            "at net.minecraft", "at net.fabricmc", "at cpw.mods",
            "at java.", "at jdk.", "at sun.", "at com.",
        )
        return log.lineSequence()
            .map { it.trim() }
            .filter { line -> line.isNotEmpty() && keys.any { line.contains(it, ignoreCase = true) } }
            .toList()
            .takeLast(12)
    }

    /** A `:game` folyamat (a Minecraft JVM) még fut-e? */
    private fun isGameProcessAlive(): Boolean {
        val want = packageName + ":game"
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val procs = am?.runningAppProcesses
            if (!procs.isNullOrEmpty()) return procs.any { it.processName == want }
        } catch (_: Throwable) {
        }
        return try {
            File("/proc").listFiles()?.any { dir ->
                val name = dir.name
                if (name.isEmpty() || name[0] !in '0'..'9') return@any false
                try {
                    File(dir, "cmdline").readText().trim('\u0000', ' ', '\n') == want
                } catch (_: Throwable) {
                    false
                }
            } == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * A `failed` állapot üzenete néha a teljes JVM-opciólistát is tartalmazza
     * (hosszú classpath); a hibátípus szempontjából az eleje a lényeg.
     */
    private fun shortStatusMessage(msg: String, max: Int = 400): String {
        val cut = msg.indexOf(" (opciók:")
        val base = (if (cut > 0) msg.substring(0, cut) else msg).replace(Regex("\\s+"), " ").trim()
        return if (base.length <= max) base else base.take(max).trimEnd() + "..."
    }

    /** A naplóból kiemeli a tipikus JVM/Minecraft indítási hibasorokat. */
    private fun crashErrorLines(log: String): List<String> {
        if (log.isBlank()) return emptyList()
        val keys = listOf(
            "error occurred during initialization of vm",
            "could not reserve enough space",
            "could not create the java virtual machine",
            "unrecognized vm option",
            "unrecognized option",
            "missing or invalid",
            "fatal error",
            "fatal exception",
            "sigsegv",
            "outofmemoryerror",
            "unsupportedclassversionerror",
            "noclassdeffounderror",
            "exception in thread",
            "exception:",
            "caused by:",
            "---- minecraft crash report ----",
            "stackoverflowerror",
            "unsatisfiedlinkerror",
            "linkageerror",
            "sigbus",
            "sigill",
            "sigabrt",
        )
        return log.lineSequence()
            .map { it.trim() }
            .filter { line -> line.isNotEmpty() && keys.any { line.contains(it, ignoreCase = true) } }
            .distinct()
            .toList()
            .takeLast(8)
    }

    /** A napló rövidített része: az eleje (indítási hibák) és a vége (utolsó sorok). */
    private fun logTail(text: String, max: Int = 6000): String {
        val trimmed = text.trimEnd()
        if (trimmed.length <= max) return trimmed
        val head = trimmed.take(max / 3).trimEnd()
        val tail = trimmed.takeLast(max * 2 / 3).trimStart()
        val omitted = trimmed.length - head.length - tail.length
        return "$head\n... ($omitted karakter kihagyva) ...\n$tail"
    }

    private fun showCrashDialog(version: String, state: String, detail: String, short: String) {
        if (isFinishing || isDestroyed) return
        val title = if (state == "failed" || state == "starting") "Indítási hiba - Minecraft $version"
        else "A játék leállt - Minecraft $version"
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(detail)
            .setPositiveButton("Másolás", null)
            .setNeutralButton("Teljes", null)
            .setNegativeButton("Bezárás", null)
            .create()
        dialog.setOnShowListener {
            dialog.findViewById<TextView>(android.R.id.message)?.apply {
                setTextIsSelectable(true)
                typeface = Typeface.MONOSPACE
                textSize = 11f
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                copyCrashLog(short, "Rövid crash log a vágólapra másolva")
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                copyCrashLog(detail, "Teljes crash log a vágólapra másolva")
            }
        }
        dialog.show()
    }

    private fun copyCrashLog(text: String, toast: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("MVP Launcher crash log", text))
        Toast.makeText(this@MainActivity, toast, Toast.LENGTH_SHORT).show()
    }

    /** Az indítási terv megjelenítése (M1 nézet). */
    private fun requestLaunchPlan() {
        if (busy != null) return
        val version = selectedVersion()
        busy = "launch"
        launchPlan = null
        launchError = null
        refreshUi()
        bg.execute {
            val r = NativeBridge.prepareLaunch(version)
            runOnUiThread {
                busy = null
                if (r.optBoolean("ok", false)) {
                    launchPlan = r.optJSONObject("plan")
                    launchError = if (launchPlan == null) "A natív réteg nem adott indítási tervet." else null
                } else {
                    launchPlan = null
                    launchError = r.strOrNull("error") ?: "Az indítási terv nem készíthető el."
                }
                refreshUi()
            }
        }
    }

    // --- Felület felépítése ---------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float, color: Int = COLOR_TEXT, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    private fun vSpace(height: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(height))
    }

    private fun matchWidth(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

    private fun rounded(color: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0, radiusDp: Int = 14): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun card(strokeColor: Int = COLOR_STROKE, strokeDp: Int = 1): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COLOR_CARD, strokeColor, strokeDp)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

    private fun styleButton(button: Button, text: String, primary: Boolean = false, danger: Boolean = false, enabled: Boolean = true) {
        button.text = text
        button.isAllCaps = false
        button.textSize = 13f
        button.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        button.minHeight = 0
        button.minimumHeight = 0
        button.setPadding(dp(14), dp(9), dp(14), dp(9))
        val bgColor = when {
            danger -> Color.parseColor("#5A2330")
            primary -> COLOR_ACCENT
            else -> COLOR_CARD_HIGH
        }
        button.background = rounded(bgColor, Color.TRANSPARENT, 0, 10)
        button.setTextColor(if (danger) COLOR_ERROR else COLOR_TEXT)
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.45f
    }

    private fun actionButton(text: String, primary: Boolean = false): Button =
        Button(this).apply {
            styleButton(this, text, primary = primary)
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        }

    private fun editText(hint: String, value: String = ""): EditText =
        EditText(this).apply {
            this.hint = hint
            setText(value)
            textSize = 15f
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            background = rounded(COLOR_CARD_HIGH, COLOR_STROKE, 1, 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }

        if (!nativeOk) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(48), dp(24), dp(24))
            }
            col.addView(label("MVP Launcher", 24f, COLOR_TEXT, bold = true))
            col.addView(vSpace(16))
            col.addView(label("A natív mag nem indult el.", 16f, COLOR_ERROR, bold = true))
            col.addView(vSpace(8))
            col.addView(label(initError ?: "ismeretlen hiba", 14f, COLOR_TEXT))
            col.addView(vSpace(16))
            col.addView(label("Ellenőrizd, hogy a telepített APK tartalmazza-e a telefon processzorához illő natív könyvtárat (ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}).", 13f, COLOR_MUTED))
            root.addView(col, matchWidth())
            setContentView(root)
            return
        }

        // Fejléc
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(10))
        }
        header.addView(label("MVP Launcher", 22f, COLOR_TEXT, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        headerStatus = label("", 12f, COLOR_MUTED).apply { gravity = Gravity.END }
        header.addView(headerStatus)
        root.addView(header, matchWidth())

        contentHost = FrameLayout(this)
        root.addView(contentHost, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Fülek
        val tabDefs = listOf(
            Triple("Játék", buildGameTab(), TAB_GAME),
            Triple("Modok", buildModsTab(), TAB_MODS),
            Triple("Beállítások", buildSettingsTab(), TAB_SETTINGS),
            Triple("Napló", buildLogTab(), TAB_LOG),
        )
        for ((_, view, _) in tabDefs) {
            view.visibility = View.GONE
            contentHost.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            tabViews.add(view)
        }

        // Alsó navigáció
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(COLOR_CARD)
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        for ((name, _, index) in tabDefs) {
            val b = label(name, 13f, COLOR_MUTED, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(12), dp(4), dp(12))
                isClickable = true
                setOnClickListener { setTab(index) }
            }
            nav.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            tabButtons.add(b)
        }
        root.addView(nav, matchWidth())
        updateSettingsTabLabel()

        setContentView(root)
    }

    private fun setTab(index: Int) {
        if (index == activeTab) return
        activeTab = index
        for (i in tabViews.indices) {
            tabViews[i].visibility = if (i == index) View.VISIBLE else View.GONE
            val active = i == index
            tabButtons[i].setTextColor(if (active) COLOR_TEXT else COLOR_MUTED)
            tabButtons[i].background = if (active) rounded(COLOR_ACCENT_SOFT, Color.TRANSPARENT, 0, 12) else null
        }
        if (index == TAB_MODS && mods == null && modsError == null) {
            if (modsVersion.isEmpty()) modsVersion = selectedVersion()
            loadMods()
        }
        if (index == TAB_SETTINGS) syncSettingsForm()
        if (index == TAB_LOG) refreshLogView()
        refreshUi()
    }

    // --- Játék fül ------------------------------------------------------------

    private fun buildGameTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(28))
        }
        scroll.addView(col)

        col.addView(label("VERZIÓK", 11f, COLOR_MUTED, bold = true).apply { letterSpacing = 0.12f })
        col.addView(vSpace(8))

        for (version in supportedVersions) {
            val cardView = card().apply {
                isClickable = true
                setOnClickListener { selectVersion(version) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val title = label("Minecraft $version", 17f, COLOR_TEXT, bold = true)
            val sub = label("Fabric · Java 17", 12f, COLOR_MUTED)
            val status = label("Ellenőrzés…", 12f, COLOR_MUTED)
            info.addView(title)
            info.addView(sub)
            info.addView(status)
            row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val action = Button(this)
            styleButton(action, "Letöltés", primary = true)
            action.setOnClickListener { onCardAction(version) }
            row.addView(action)
            cardView.addView(row)
            col.addView(cardView, matchWidth())
            col.addView(vSpace(10))
            gameCards[version] = GameCard(version, cardView, status, action)
        }

        // Folyamatjelző panel
        progressPanel = card().apply { visibility = View.GONE }
        val prow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        progressDetail = label("", 13f, COLOR_TEXT)
        prow.addView(progressDetail, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        progressPercent = label("0%", 12f, COLOR_MUTED)
        prow.addView(progressPercent)
        progressPanel.addView(prow)
        progressPanel.addView(vSpace(8))
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_STROKE)
        }
        progressPanel.addView(progressBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(10)))
        col.addView(progressPanel, matchWidth())
        col.addView(vSpace(4))

        gameMessage = label("", 13f, COLOR_TEXT).apply { visibility = View.GONE }
        col.addView(gameMessage, matchWidth())
        col.addView(vSpace(8))

        // Fiókok (offline + Microsoft): váltás, hozzáadás, átnevezés, törlés
        col.addView(label("FIÓKOK", 11f, COLOR_MUTED, bold = true).apply { letterSpacing = 0.12f })
        col.addView(vSpace(6))
        accountsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(accountsContainer, matchWidth())
        col.addView(vSpace(8))
        val accountButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addOfflineButton = Button(this)
        addOfflineButton.setOnClickListener {
            if (busy != null) return@setOnClickListener
            editingAccount = null
            pendingDeleteAccount = null
            addOfflineOpen = true
            message = null
            refreshUi()
        }
        accountButtons.addView(addOfflineButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addMicrosoftButton = Button(this)
        addMicrosoftButton.setOnClickListener {
            if (busy != null) return@setOnClickListener
            editingAccount = null
            pendingDeleteAccount = null
            addOfflineOpen = false
            startActivityForResult(Intent(this, MicrosoftLoginActivity::class.java), REQ_MS_LOGIN)
        }
        val msAddLp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        msAddLp.setMargins(dp(8), 0, 0, 0)
        accountButtons.addView(addMicrosoftButton, msAddLp)
        col.addView(accountButtons, matchWidth())
        col.addView(vSpace(6))
        col.addView(label("A Microsoft-fiókkal online szerverekre és Realmekre is be lehet lépni; a bejelentkezés a Microsoft hivatalos oldalán történik, a jelszavadat a launcher nem látja.", 11f, COLOR_MUTED))
        col.addView(vSpace(16))

        // Indítás
        launchButton = actionButton("Kiválasztott verzió indítása", primary = true).apply {
            textSize = 15f
            setPadding(dp(16), dp(13), dp(16), dp(13))
        }
        launchButton.setOnClickListener { requestStartGame() }
        col.addView(launchButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(vSpace(8))

        planButton = actionButton("Indítási terv megjelenítése").apply {
            textSize = 12f
        }
        planButton.setOnClickListener { requestLaunchPlan() }
        col.addView(planButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(vSpace(8))

        launchPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        col.addView(launchPanel, matchWidth())

        return scroll
    }

    /** A fiókbeállítások mentése háttérszálon, opcionális sikeres üzenettel. */
    private fun saveAccounts(messageOnSuccess: String?) {
        val text = settings.toString()
        bg.execute {
            val r = NativeBridge.saveSettings(text)
            runOnUiThread {
                applySavedSettings(r)
                if (r.optBoolean("ok", false) && messageOnSuccess != null) {
                    setMessage(messageOnSuccess)
                }
                refreshUi()
            }
        }
    }

    /** A fióknév ellenőrzése; hibaüzenetet ad vissza, vagy null-t ha rendben van. */
    private fun validateAccountName(raw: String, exceptName: String? = null): String? {
        val name = raw.trim()
        if (name.isEmpty()) return "A fióknév nem lehet üres."
        if (name.length > 32) return "A fióknév legfeljebb 32 karakter lehet."
        if (name == exceptName) return null
        val existing = findProfile(name)
        if (existing != null) {
            return if (isMicrosoft(existing)) {
                "Ez a név egy Microsoft-fiókhoz tartozik. Válassz másik nevet."
            } else {
                "Már van ilyen nevű fiók: $name."
            }
        }
        return null
    }

    /** Fiók kiválasztása (váltás) a listából. */
    private fun selectAccount(name: String) {
        if (busy != null) return
        if (selectedProfile() == name && findProfile(name) != null) return
        val merged = JSONObject(settings.toString())
        merged.put("selectedProfile", name)
        settings = merged
        editingAccount = null
        pendingDeleteAccount = null
        addOfflineOpen = false
        saveAccounts("Kiválasztott fiók: $name")
    }

    /** Új offline fiók hozzáadása és rögtön kiválasztása. */
    private fun addOfflineAccount(raw: String) {
        if (busy != null) return
        val err = validateAccountName(raw)
        if (err != null) {
            setMessage(err, true)
            return
        }
        val name = raw.trim()
        val merged = JSONObject(settings.toString())
        val arr = merged.optJSONArray("profiles") ?: JSONArray()
        val profiles = JSONArray()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { profiles.put(it) }
        profiles.put(JSONObject().put("name", name).put("type", "Offline").put("uuid", ""))
        merged.put("profiles", profiles)
        merged.put("selectedProfile", name)
        settings = merged
        addOfflineOpen = false
        saveAccounts("Új offline fiók hozzáadva és kiválasztva: $name")
    }

    /** Offline fiók átnevezése (a Microsoft-fiók neve a Microsoft-fiókból jön). */
    private fun renameOfflineAccount(oldName: String, raw: String) {
        if (busy != null) return
        val target = findProfile(oldName)
        if (target == null || isMicrosoft(target)) {
            setMessage("Csak offline fiók nevezhető át.", true)
            return
        }
        val err = validateAccountName(raw, exceptName = oldName)
        if (err != null) {
            setMessage(err, true)
            return
        }
        val name = raw.trim()
        if (name == oldName) {
            editingAccount = null
            refreshUi()
            return
        }
        val merged = JSONObject(settings.toString())
        val arr = merged.optJSONArray("profiles") ?: JSONArray()
        val profiles = JSONArray()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            if (p.optString("name", "") == oldName && !isMicrosoft(p)) {
                profiles.put(JSONObject().put("name", name).put("type", "Offline").put("uuid", ""))
            } else {
                profiles.put(p)
            }
        }
        merged.put("profiles", profiles)
        if (merged.optString("selectedProfile", "") == oldName) merged.put("selectedProfile", name)
        settings = merged
        editingAccount = null
        saveAccounts("Fiók átnevezve: $oldName → $name")
    }

    /** Fiók törlése a listáról; ha az aktív volt, másik profil lesz kiválasztva. */
    private fun deleteAccount(name: String) {
        if (busy != null) return
        val merged = JSONObject(settings.toString())
        val arr = merged.optJSONArray("profiles") ?: JSONArray()
        val profiles = JSONArray()
        var first: String? = null
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val pName = p.optString("name", "")
            if (pName == name || pName.isEmpty()) continue
            profiles.put(p)
            if (first == null) first = pName
        }
        if (first == null) {
            // Ne maradjon fiók nélkül a launcher: alapértelmezett offline profil.
            profiles.put(JSONObject().put("name", "Player").put("type", "Offline").put("uuid", ""))
            first = "Player"
        }
        val selectedNow = merged.optString("selectedProfile", "")
        var selectedStillThere = false
        for (i in 0 until profiles.length()) {
            if (profiles.optJSONObject(i)?.optString("name", "") == selectedNow) {
                selectedStillThere = true
                break
            }
        }
        merged.put("profiles", profiles)
        if (!selectedStillThere) merged.put("selectedProfile", first)
        settings = merged
        pendingDeleteAccount = null
        editingAccount = null
        val msg = "Fiók törölve: $name" + (if (!selectedStillThere) " (kiválasztva: $first)" else "")
        saveAccounts(msg)
    }

    private fun accountButton(text: String, primary: Boolean = false, danger: Boolean = false, enabled: Boolean = true): Button =
        Button(this).apply {
            styleButton(this, text, primary = primary, danger = danger, enabled = enabled)
            textSize = 12f
            setPadding(dp(6), dp(9), dp(6), dp(9))
        }

    /** A fióklista (és az esetleges szerkesztő/új fiók űrlap) újraépítése, ha változott. */
    private fun refreshAccountsSection() {
        val profiles = accountProfiles()
        val busyNow = busy != null
        val sig = buildString {
            append(settings.optString("selectedProfile", "")).append('|')
            append(profiles.joinToString(";") { it.toString() }).append('|')
            append(editingAccount ?: "").append('|')
            append(pendingDeleteAccount ?: "").append('|')
            append(addOfflineOpen).append('|')
            append(busyNow)
        }
        if (sig == accountsSignature) return
        accountsSignature = sig
        accountsContainer.removeAllViews()
        val selected = selectedProfile()
        for (p in profiles) {
            val name = p.optString("name", "")
            accountsContainer.addView(buildAccountCard(p, name == selected, busyNow), matchWidth())
            accountsContainer.addView(vSpace(8))
        }
        if (addOfflineOpen) {
            val form = card(COLOR_ACCENT, 1)
            form.addView(label("ÚJ OFFLINE FIÓK", 11f, COLOR_ACCENT, bold = true).apply { letterSpacing = 0.12f })
            form.addView(vSpace(6))
            val input = editText("Fióknév (pl. Steve)").apply {
                imeOptions = EditorInfo.IME_ACTION_DONE
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        addOfflineAccount(text.toString())
                        true
                    } else {
                        false
                    }
                }
            }
            form.addView(input, matchWidth())
            form.addView(vSpace(8))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val add = accountButton("Hozzáadás", primary = true, enabled = !busyNow)
            add.setOnClickListener { addOfflineAccount(input.text.toString()) }
            row.addView(add, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val cancel = accountButton("Mégse", enabled = !busyNow)
            cancel.setOnClickListener {
                addOfflineOpen = false
                refreshUi()
            }
            val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            lp.setMargins(dp(8), 0, 0, 0)
            row.addView(cancel, lp)
            form.addView(row, matchWidth())
            accountsContainer.addView(form, matchWidth())
            accountsContainer.addView(vSpace(8))
        }
        styleButton(addOfflineButton, "+ Új offline fiók", enabled = !busyNow)
        styleButton(addMicrosoftButton, "Microsoft-fiók hozzáadása", primary = true, enabled = !busyNow)
    }

    private fun buildAccountCard(p: JSONObject, active: Boolean, busyNow: Boolean): View {
        val name = p.optString("name", "")
        val ms = isMicrosoft(p)
        val editing = editingAccount == name && !ms
        val confirming = pendingDeleteAccount == name
        val c = card(if (active) COLOR_ACCENT else COLOR_STROKE, if (active) 2 else 1)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(label(name, 15f, COLOR_TEXT, bold = true))
        info.addView(label(if (ms) "Microsoft-fiók (online)" else "Offline fiók (helyi)", 11f, COLOR_MUTED))
        head.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (active) {
            val badge = label("AKTÍV", 10f, COLOR_SUCCESS, bold = true).apply {
                letterSpacing = 0.08f
                background = rounded(Color.parseColor("#1E3A31"), Color.TRANSPARENT, 0, 8)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            head.addView(badge)
        }
        c.addView(head, matchWidth())

        if (editing) {
            c.addView(vSpace(8))
            val input = editText("Fióknév", name).apply {
                imeOptions = EditorInfo.IME_ACTION_DONE
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        renameOfflineAccount(name, text.toString())
                        true
                    } else {
                        false
                    }
                }
            }
            c.addView(input, matchWidth())
            c.addView(vSpace(8))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val save = accountButton("Mentés", primary = true, enabled = !busyNow)
            save.setOnClickListener { renameOfflineAccount(name, input.text.toString()) }
            row.addView(save, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val cancel = accountButton("Mégse", enabled = !busyNow)
            cancel.setOnClickListener {
                editingAccount = null
                refreshUi()
            }
            val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            lp.setMargins(dp(8), 0, 0, 0)
            row.addView(cancel, lp)
            c.addView(row, matchWidth())
            return c
        }

        if (confirming) {
            c.addView(vSpace(8))
            val warn = "Biztosan törlöd a(z) „$name” fiókot?" +
                if (ms) " A mentett Microsoft-tokenek is törlődnek." else ""
            c.addView(label(warn, 12f, COLOR_ERROR))
            c.addView(vSpace(8))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val del = accountButton("Törlés", danger = true, enabled = !busyNow)
            del.setOnClickListener { deleteAccount(name) }
            row.addView(del, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val cancel = accountButton("Mégse", enabled = !busyNow)
            cancel.setOnClickListener {
                pendingDeleteAccount = null
                refreshUi()
            }
            val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            lp.setMargins(dp(8), 0, 0, 0)
            row.addView(cancel, lp)
            c.addView(row, matchWidth())
            return c
        }

        c.addView(vSpace(8))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        var firstButton = true
        if (!active) {
            val use = accountButton("Kiválaszt", primary = true, enabled = !busyNow)
            use.setOnClickListener { selectAccount(name) }
            row.addView(use, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            firstButton = false
        }
        if (!ms) {
            val rename = accountButton("Átnevezés", enabled = !busyNow)
            rename.setOnClickListener {
                if (busy != null) return@setOnClickListener
                pendingDeleteAccount = null
                addOfflineOpen = false
                editingAccount = name
                message = null
                refreshUi()
            }
            val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            if (!firstButton) lp.setMargins(dp(8), 0, 0, 0)
            row.addView(rename, lp)
            firstButton = false
        }
        val del = accountButton("Törlés", danger = true, enabled = !busyNow)
        del.setOnClickListener {
            if (busy != null) return@setOnClickListener
            editingAccount = null
            addOfflineOpen = false
            pendingDeleteAccount = name
            message = null
            refreshUi()
        }
        val dlp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        if (!firstButton) dlp.setMargins(dp(8), 0, 0, 0)
        row.addView(del, dlp)
        c.addView(row, matchWidth())
        return c
    }
    private fun onCardAction(version: String) {
        if (installingVersion == version && jobRunning()) {
            bg.execute {
                NativeBridge.cancel()
                runOnUiThread { refreshUi() }
            }
            return
        }
        if (installingVersion != null || busy != null) return
        installingVersion = version
        launchPlan = null
        launchError = null
        message = null
        messageIsError = false
        refreshUi()
        bg.execute {
            val r = NativeBridge.install(version)
            runOnUiThread {
                if (!r.optBoolean("ok", false)) {
                    installingVersion = null
                    setMessage(r.strOrNull("error") ?: "A telepítés nem indítható.", true)
                } else {
                    refreshUi()
                }
            }
        }
    }

    private fun versionStatusText(status: JSONObject?): Pair<String, Int> {
        if (status == null) return Pair("Ellenőrzés…", COLOR_MUTED)
        val installed = status.optBoolean("installed", false)
        val jre = status.optBoolean("jreInstalled", false)
        val fabric = status.str("fabricId")
        val modsCount = status.optInt("modsCount", 0)
        return when {
            installed && jre -> {
                var text = "Telepítve"
                if (hasFabric(fabric)) text += " · Fabric ${fabric.removePrefix("fabric-loader-").substringBefore("-")}"
                if (modsCount > 0) text += " · $modsCount mod"
                Pair(text, COLOR_SUCCESS)
            }
            installed && !jre -> Pair("Kliens kész · JRE hiányzik", COLOR_WARN)
            !installed && jre -> Pair("JRE kész · Minecraft hiányzik", COLOR_WARN)
            else -> Pair("Nincs telepítve", COLOR_MUTED)
        }
    }

    private fun hasFabric(fabricId: String): Boolean = fabricId.isNotEmpty()

    /** A kártya fő gombjának felirata a verzió állapota szerint. */
    private fun cardActionLabel(status: JSONObject?): String {
        val installed = status?.optBoolean("installed", false) == true
        val jre = status?.optBoolean("jreInstalled", false) == true
        return when {
            installed && !jre -> "JRE pótlása"
            installed -> "Újratelepítés"
            else -> "Letöltés"
        }
    }

    // --- Modok fül ------------------------------------------------------------

    private fun buildModsTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(28))
        }
        scroll.addView(col)

        col.addView(label("MODOK VERZIÓJA", 11f, COLOR_MUTED, bold = true).apply { letterSpacing = 0.12f })
        col.addView(vSpace(6))
        val vbar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (version in supportedVersions) {
            val b = label(version, 13f, COLOR_TEXT, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(9), dp(4), dp(9))
                isClickable = true
                setOnClickListener { chooseModsVersion(version) }
            }
            vbar.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
            modsVersionButtons[version] = b
        }
        col.addView(vbar, matchWidth())
        col.addView(vSpace(10))

        modsSummary = label("", 13f, COLOR_MUTED)
        col.addView(modsSummary, matchWidth())
        col.addView(vSpace(6))
        modsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(modsContainer, matchWidth())

        col.addView(vSpace(18))
        col.addView(label("MODRINTH", 11f, COLOR_MUTED, bold = true).apply { letterSpacing = 0.12f })
        col.addView(vSpace(6))
        val srow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchInput = editText("Pl. sodium, lithium…").apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    startSearch()
                    true
                } else {
                    false
                }
            }
        }
        srow.addView(searchInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        srow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        searchButton = actionButton("Keresés", primary = true)
        searchButton.setOnClickListener { startSearch() }
        srow.addView(searchButton)
        col.addView(srow, matchWidth())
        col.addView(vSpace(8))
        searchStatusView = label("", 12f, COLOR_MUTED)
        col.addView(searchStatusView, matchWidth())
        col.addView(vSpace(6))
        hitsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(hitsContainer, matchWidth())

        return scroll
    }

    private fun chooseModsVersion(version: String) {
        if (modsVersion == version) return
        modsVersion = version
        mods = null
        modsError = null
        modsSignature = ""
        hits = null
        hitsSignature = ""
        searchStatus = null
        refreshUi()
        loadMods()
    }

    private fun refreshModsVersionButtons() {
        for ((version, b) in modsVersionButtons) {
            val active = version == modsVersion
            b.background = rounded(if (active) COLOR_ACCENT else COLOR_CARD, if (active) COLOR_ACCENT else COLOR_STROKE, 1, 10)
            b.setTextColor(if (active) COLOR_TEXT else COLOR_MUTED)
        }
    }

    /** Formázott darabszám: 1234 -> "1,2 ezer", 1234567 -> "1,2 M". */
    private fun formatCount(value: Long): String = when {
        value >= 1_000_000 -> String.format("%.1f M", value / 1_000_000.0).replace('.', ',')
        value >= 1_000 -> String.format("%.1f ezer", value / 1_000.0).replace('.', ',')
        else -> value.toString()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_048_576 -> String.format("%.1f MB", bytes / 1_048_576.0).replace('.', ',')
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    // --- Beállítások fül ------------------------------------------------------

    private fun buildSettingsTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(28))
        }
        scroll.addView(col)

        val ramCard = card()
        ramLabel = label("", 15f, COLOR_TEXT, bold = true)
        ramCard.addView(ramLabel)
        val maxMb = ramMaxMb()
        val totalMb = NativeBridge.deviceTotalRamMb(this)
        val ramHint = if (is32BitDevice()) {
            "Memória a Minecraft JVM számára (JRE 17). Az eszközön összesen $totalMb MB RAM van, de 32 bites (${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm"}), ezért a JVM legfeljebb $maxMb MB-ot kaphat."
        } else {
            "Memória a Minecraft JVM számára (JRE 17). Az eszközön összesen $totalMb MB RAM van; ajánlott: 2048-4096 MB."
        }
        ramCard.addView(label(ramHint, 12f, COLOR_MUTED))
        ramCard.addView(vSpace(6))
        ramSeek = SeekBar(this).apply {
            max = (maxMb - RAM_MIN) / RAM_STEP
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
            thumbTintList = ColorStateList.valueOf(COLOR_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_STROKE)
        }
        ramSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateRamLabel(RAM_MIN + progress * RAM_STEP)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        ramCard.addView(ramSeek, matchWidth())
        val ramRange = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ramRange.addView(label("$RAM_MIN MB", 11f, COLOR_MUTED), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val maxLabel = label("$maxMb MB", 11f, COLOR_MUTED).apply { gravity = Gravity.END }
        ramRange.addView(maxLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        ramCard.addView(ramRange)
        col.addView(ramCard, matchWidth())
        col.addView(vSpace(12))

        val joinCard = card()
        autoJoinCheck = CheckBox(this).apply {
            text = "Automatikus csatlakozás indításkor"
            textSize = 15f
            setTextColor(COLOR_TEXT)
            buttonTintList = ColorStateList.valueOf(COLOR_ACCENT)
            isChecked = settings.optBoolean("autoJoinEnabled", false)
            setPadding(0, 0, 0, 0)
        }
        joinCard.addView(autoJoinCheck)
        joinCard.addView(label("Szerver címe (pl. play.example.org vagy IP:port). Csak 1.20 és 1.20.1 verziókon működik.", 12f, COLOR_MUTED))
        joinCard.addView(vSpace(6))
        autoJoinInput = editText("play.example.org", settings.str("autoJoinAddress"))
        joinCard.addView(autoJoinInput, matchWidth())
        col.addView(joinCard, matchWidth())
        col.addView(vSpace(12))

        val updateCard = card()
        updateCard.addView(label("FRISSÍTÉS", 11f, COLOR_MUTED, bold = true).apply { letterSpacing = 0.12f })
        updateCard.addView(vSpace(4))
        updateCard.addView(label("Jelenlegi verzió: v${currentVersionName()}", 13f, COLOR_TEXT))
        updateCard.addView(vSpace(4))
        autoUpdateCheck = CheckBox(this).apply {
            text = "Automatikus frissítés-ellenőrzés indításkor"
            textSize = 15f
            setTextColor(COLOR_TEXT)
            buttonTintList = ColorStateList.valueOf(COLOR_ACCENT)
            isChecked = settings.optBoolean("autoUpdate", true)
            setPadding(0, 0, 0, 0)
        }
        updateCard.addView(autoUpdateCheck)
        updateStatusView = label(
            updateStatusText.ifEmpty { "Még nem volt frissítés-ellenőrzés." },
            12f,
            updateStatusColor
        )
        updateCard.addView(updateStatusView)
        updateCard.addView(vSpace(6))
        updateCheckButton = actionButton("Frissítés keresése")
        updateCheckButton.setOnClickListener { checkLauncherUpdate(silent = false) }
        updateCard.addView(updateCheckButton, matchWidth())
        col.addView(updateCard, matchWidth())
        col.addView(vSpace(12))

        val save = actionButton("Beállítások mentése", primary = true).apply {
            textSize = 15f
            setPadding(dp(16), dp(13), dp(16), dp(13))
        }
        save.setOnClickListener { saveSettingsForm() }
        col.addView(save, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(vSpace(8))
        settingsMessage = label("", 13f, COLOR_SUCCESS).apply { visibility = View.GONE }
        col.addView(settingsMessage, matchWidth())
        col.addView(vSpace(8))

        val infoCard = card()
        infoCard.addView(label("ESZKÖZ", 11f, COLOR_MUTED, bold = true).apply { letterSpacing = 0.12f })
        infoCard.addView(vSpace(4))
        infoCard.addView(label("Processzor ABI: $abiId", 13f, COLOR_TEXT))
        infoCard.addView(label("Gyökér: $rootPath", 12f, COLOR_MUTED))
        infoCard.addView(label("A Minecraft Java Edition futtatása telefonon kísérleti; a renderelés (M2) még nem része ennek a verziónak.", 12f, COLOR_MUTED).apply { setPadding(0, dp(8), 0, 0) })
        col.addView(infoCard, matchWidth())

        return scroll
    }

    private fun updateRamLabel(ram: Int) {
        val gb = ram / 1024.0
        ramLabel.text = if (ram >= 1024) {
            "$ram MB (" + String.format("%.1f GB", gb).replace('.', ',') + ")"
        } else {
            "$ram MB"
        }
    }

    private fun syncSettingsForm() {
        val ram = ramMb()
        ramSeek.progress = ((ram - RAM_MIN) / RAM_STEP).coerceIn(0, ramSeek.max)
        updateRamLabel(ram)
        autoJoinCheck.isChecked = settings.optBoolean("autoJoinEnabled", false)
        autoJoinInput.setText(settings.str("autoJoinAddress"))
        autoUpdateCheck.isChecked = settings.optBoolean("autoUpdate", true)
    }

    private fun saveSettingsForm() {
        val ram = (RAM_MIN + ramSeek.progress * RAM_STEP).coerceIn(RAM_MIN, ramMaxMb())
        val merged = JSONObject(settings.toString())
        merged.put("ramMb", ram)
        merged.put("autoJoinEnabled", autoJoinCheck.isChecked)
        merged.put("autoJoinAddress", autoJoinInput.text.toString().trim())
        merged.put("autoUpdate", autoUpdateCheck.isChecked)
        settings = merged
        val text = settings.toString()
        bg.execute {
            val r = NativeBridge.saveSettings(text)
            runOnUiThread {
                applySavedSettings(r)
                if (r.optBoolean("ok", false)) {
                    syncSettingsForm()
                    setMessage("Beállítások mentve.")
                    if (settings.optBoolean("autoUpdate", true)) {
                        maybeScheduleAutoUpdateCheck()
                    } else {
                        handler.removeCallbacks(autoUpdateChecker)
                    }
                }
                refreshUi()
            }
        }
    }

    // --- Launcher frissítése --------------------------------------------------

    private fun currentVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
    } catch (_: Throwable) {
        "0"
    }

    /** Szemantikus verzió-összehasonlítás ("0.0.7" < "0.0.8"). */
    private fun compareVersions(a: String, b: String): Int {
        fun parts(v: String): List<Int> =
            v.trim().trimStart('v', 'V').split('.', '-', '+')
                .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val pa = parts(a)
        val pb = parts(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val d = (pa.getOrNull(i) ?: 0) - (pb.getOrNull(i) ?: 0)
            if (d != 0) return if (d > 0) 1 else -1
        }
        return 0
    }

    /** A GitHub legfrissebb kiadása (tag + APK melléklet URL-je). Blokkoló hálózati hívás. */
    private fun fetchLatestRelease(): LauncherRelease {
        val conn = (URL(UPDATE_API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "MVPLauncherMobile")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("GitHub API: HTTP $code")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(text)
            val version = json.optString("tag_name", "").trim().trimStart('v', 'V')
            if (version.isEmpty()) throw RuntimeException("a kiadásnak nincs verziószáma")
            var apkUrl = ""
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "")
                        if (apkUrl.isNotEmpty()) break
                    }
                }
            }
            return LauncherRelease(version, apkUrl)
        } finally {
            conn.disconnect()
        }
    }

    private fun setUpdateStatus(text: String, color: Int = COLOR_MUTED) {
        updateStatusText = text
        updateStatusColor = color
        if (::updateStatusView.isInitialized) {
            updateStatusView.text = text
            updateStatusView.setTextColor(color)
        }
    }

    private fun updateSettingsTabLabel() {
        if (tabButtons.size <= TAB_SETTINGS) return
        tabButtons[TAB_SETTINGS].text = if (updateAvailable) "Beállítások •" else "Beállítások"
    }

    /** Automatikus ellenőrzés ütemezése (indításkor 2,5 mp múlva, utána 30 percenként). */
    private fun maybeScheduleAutoUpdateCheck() {
        handler.removeCallbacks(autoUpdateChecker)
        if (!resumed) return
        if (!settings.optBoolean("autoUpdate", true)) return
        val now = System.currentTimeMillis()
        val delay = if (lastAutoUpdateCheckAt == 0L) {
            UPDATE_AUTO_DELAY_MS
        } else {
            val elapsed = now - lastAutoUpdateCheckAt
            if (elapsed < 0 || elapsed >= UPDATE_AUTO_INTERVAL_MS) UPDATE_AUTO_DELAY_MS
            else UPDATE_AUTO_INTERVAL_MS - elapsed
        }
        handler.postDelayed(autoUpdateChecker, delay)
    }

    /**
     * Frissítés keresése a GitHub legfrissebb kiadásánál. [silent] = true esetén
     * (automatikus ellenőrzés) nem nyit párbeszédet, csak a státuszt és a
     * Beállítások fül jelzését frissíti – mint a desktop launcherben.
     */
    private fun checkLauncherUpdate(silent: Boolean) {
        if (updateCheckInFlight) return
        if (silent && !settings.optBoolean("autoUpdate", true)) return
        updateCheckInFlight = true
        if (!silent) {
            if (::updateCheckButton.isInitialized) updateCheckButton.isEnabled = false
            setUpdateStatus("Frissítés keresése...", COLOR_MUTED)
        }
        Thread({
            try {
                val release = fetchLatestRelease()
                val current = currentVersionName()
                val newer = compareVersions(release.version, current) > 0
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    updateCheckInFlight = false
                    if (::updateCheckButton.isInitialized) updateCheckButton.isEnabled = true
                    if (newer) {
                        latestUpdate = release
                        updateAvailable = true
                        updateSettingsTabLabel()
                        setUpdateStatus(
                            "Új verzió érhető el: ${release.version} (telepítve: v$current)",
                            COLOR_WARN
                        )
                        if (!silent) showUpdateDialog(current, release)
                    } else {
                        latestUpdate = null
                        updateAvailable = false
                        updateSettingsTabLabel()
                        setUpdateStatus("A launcher naprakész. (v$current)", COLOR_SUCCESS)
                        if (!silent) {
                            Toast.makeText(
                                this@MainActivity,
                                "A launcher naprakész. (v$current)",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    maybeScheduleAutoUpdateCheck()
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    updateCheckInFlight = false
                    if (::updateCheckButton.isInitialized) updateCheckButton.isEnabled = true
                    val msg = "Nem sikerült ellenőrizni a frissítést: ${e.message ?: e.javaClass.simpleName}"
                    setUpdateStatus(msg, COLOR_ERROR)
                    if (!silent) Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    maybeScheduleAutoUpdateCheck()
                }
            }
        }, "mvp-update-check").start()
    }

    private fun showUpdateDialog(current: String, release: LauncherRelease) {
        AlertDialog.Builder(this)
            .setTitle("MVP Launcher frissítés")
            .setMessage(
                "Új verzió érhető el: ${release.version}\n\n" +
                    "Jelenlegi: v$current\n\n" +
                    "Telepíted most? Az APK letöltődik, és megnyílik a telepítő."
            )
            .setPositiveButton("Telepítés") { _, _ -> downloadAndInstallUpdate(release) }
            .setNegativeButton("Mégse", null)
            .show()
    }

    /** Az új APK letöltése a cacheDir/updates mappába, majd a telepítő megnyitása. */
    private fun downloadAndInstallUpdate(release: LauncherRelease) {
        if (downloadingUpdate) return
        if (release.apkUrl.isBlank()) {
            val msg = "A kiadásban nincs letölthető APK."
            setUpdateStatus(msg, COLOR_ERROR)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }
        downloadingUpdate = true
        if (::updateCheckButton.isInitialized) updateCheckButton.isEnabled = false
        setUpdateStatus("Frissítés letöltése... 0%", COLOR_MUTED)
        Thread({
            try {
                val dir = File(cacheDir, UPDATE_DIR)
                if (dir.exists()) dir.listFiles()?.forEach { it.delete() }
                dir.mkdirs()
                val safeName =
                    "MVPLauncherMobile-v${release.version.replace(Regex("[^0-9A-Za-z._-]"), "_")}.apk"
                val file = File(dir, safeName)
                val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "MVPLauncherMobile")
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) throw RuntimeException("HTTP $code")
                    val total = conn.contentLengthLong
                    conn.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(16 * 1024)
                            var done = 0L
                            var lastPct = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0) {
                                    val pct = ((done * 100) / total).toInt()
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        runOnUiThread {
                                            if (!isFinishing && !isDestroyed) {
                                                setUpdateStatus("Frissítés letöltése... $pct%", COLOR_MUTED)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (!file.isFile || file.length() <= 0L) throw RuntimeException("üres APK")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    downloadingUpdate = false
                    if (::updateCheckButton.isInitialized) updateCheckButton.isEnabled = true
                    setUpdateStatus("Letöltve: ${file.name} (${formatSize(file.length())})", COLOR_SUCCESS)
                    openInstaller(file)
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    downloadingUpdate = false
                    if (::updateCheckButton.isInitialized) updateCheckButton.isEnabled = true
                    val msg = "A frissítés letöltése nem sikerült: ${e.message ?: e.javaClass.simpleName}"
                    setUpdateStatus(msg, COLOR_ERROR)
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }, "mvp-update-download").start()
    }

    private fun setPendingInstall(file: File?) {
        val edit = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).edit()
        if (file == null) edit.remove(PENDING_APK) else edit.putString(PENDING_APK, file.absolutePath)
        edit.apply()
    }

    /** Telepítési engedély ellenőrzése, majd a rendszer telepítőjének megnyitása. */
    private fun openInstaller(file: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            setPendingInstall(file)
            setUpdateStatus("Engedélyezd az ismeretlen alkalmazások telepítését, majd térj vissza!", COLOR_WARN)
            AlertDialog.Builder(this)
                .setTitle("Telepítési engedély")
                .setMessage(
                    "Az APK telepítéséhez engedélyezned kell a launchernek az ismeretlen alkalmazások telepítését. " +
                        "A beállítások megnyílik; engedélyezés után térj vissza ide."
                )
                .setPositiveButton("Beállítások") { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Throwable) {
                        Toast.makeText(
                            this,
                            "Nem sikerült megnyitni a beállításokat: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton("Mégse") { _, _ -> setPendingInstall(null) }
                .show()
            return
        }
        launchInstaller(file)
    }

    private fun launchInstaller(file: File) {
        try {
            setPendingInstall(null)
            val uri = Uri.parse("content://${packageName}.updates/${Uri.encode(file.name)}")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            setUpdateStatus("Telepítő megnyitva. Erősítsd meg a telepítést.", COLOR_SUCCESS)
        } catch (e: Throwable) {
            val msg = "A telepítő megnyitása nem sikerült: ${e.message ?: e.javaClass.simpleName}"
            setUpdateStatus(msg, COLOR_ERROR)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun maybeResumePendingInstall() {
        val path = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).getString(PENDING_APK, null)
            ?: return
        val file = File(path)
        if (!file.isFile) {
            setPendingInstall(null)
            return
        }
        if (packageManager.canRequestPackageInstalls()) {
            launchInstaller(file)
        }
    }
    // --- Napló fül ------------------------------------------------------------

    private fun buildLogTab(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(16))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(label("NAPLÓ", 11f, COLOR_MUTED, bold = true).apply { letterSpacing = 0.12f }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val clear = actionButton("Törlés")
        clear.setOnClickListener {
            logs.clear()
            logDirty = false
            refreshLogView()
        }
        head.addView(clear)
        root.addView(head, matchWidth())
        root.addView(vSpace(8))

        logScroll = ScrollView(this)
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(COLOR_TEXT)
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        logScroll.addView(logView)
        root.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        logView.text = "Még nincs naplóbejegyzés."
        return root
    }

    private fun refreshLogView() {
        if (logs.isEmpty()) {
            logView.text = "Még nincs naplóbejegyzés."
        } else {
            logView.text = logs.joinToString("\n")
        }
        logDirty = false
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // --- Frissítés ------------------------------------------------------------

    private fun refreshUi() {
        if (!nativeOk) return
        refreshHeader()
        when (activeTab) {
            TAB_GAME -> refreshGameTab()
            TAB_MODS -> refreshModsTab()
            TAB_SETTINGS -> refreshSettingsMessage()
            TAB_LOG -> if (logDirty) refreshLogView()
        }
    }

    private fun refreshHeader() {
        val v = installingVersion
        headerStatus.text = when {
            v != null && jobRunning() -> {
                val j = job
                val pct = if (j != null && j.optInt("total", 0) > 0) {
                    (j.optInt("done", 0) * 100 / j.optInt("total", 1)).coerceIn(0, 100)
                } else 0
                "Telepítés: $v ($pct%)"
            }
            busy == "search" -> "Keresés…"
            busy == "launch" -> "Indítási terv…"
            busy != null && busy!!.startsWith("mod:") -> "Telepítés…"
            else -> "ABI: $abiId"
        }
    }

    private fun refreshSettingsMessage() {
        if (message != null) {
            settingsMessage.visibility = View.VISIBLE
            settingsMessage.text = message
            settingsMessage.setTextColor(if (messageIsError) COLOR_ERROR else COLOR_SUCCESS)
        } else {
            settingsMessage.visibility = View.GONE
        }
    }

    private fun refreshGameTab() {
        val selected = selectedVersion()
        for ((version, gc) in gameCards) {
            val isSelected = version == selected
            gc.card.background = rounded(COLOR_CARD, if (isSelected) COLOR_ACCENT else COLOR_STROKE, if (isSelected) 2 else 1)

            val installingThis = installingVersion == version && jobRunning()
            if (installingThis) {
                val detail = jobDetail().ifEmpty { "Telepítés…" }
                gc.status.text = detail
                gc.status.setTextColor(COLOR_TEXT)
            } else {
                val (text, color) = versionStatusText(statuses[version])
                gc.status.text = text
                gc.status.setTextColor(color)
            }

            val disabledElsewhere = (installingVersion != null && installingVersion != version) || busy != null
            val label = cardActionLabel(statuses[version])
            val ready = statuses[version]?.let { it.optBoolean("installed", false) && it.optBoolean("jreInstalled", false) } == true
            when {
                installingThis -> styleButton(gc.action, "Megszakítás", danger = true, enabled = true)
                disabledElsewhere -> styleButton(gc.action, label, primary = !ready, enabled = false)
                ready -> styleButton(gc.action, label, primary = false, enabled = true)
                else -> styleButton(gc.action, label, primary = true, enabled = true)
            }
        }

        val running = jobRunning() && installingVersion != null
        val j = job
        if (running && j != null) {
            progressPanel.visibility = View.VISIBLE
            val total = j.optInt("total", 1000).coerceAtLeast(1)
            val done = j.optInt("done", 0).coerceIn(0, total)
            progressBar.progress = done
            progressDetail.text = j.str("detail").ifEmpty { "Telepítés…" }
            progressPercent.text = "${done * 100 / total}%"
        } else {
            progressPanel.visibility = View.GONE
        }

        if (message != null) {
            gameMessage.visibility = View.VISIBLE
            gameMessage.text = message
            gameMessage.setTextColor(if (messageIsError) COLOR_ERROR else COLOR_SUCCESS)
        } else {
            gameMessage.visibility = View.GONE
        }

        // Indítás gombok
        val launchBusy = busy == "launch"
        styleButton(
            launchButton,
            "Kiválasztott verzió indítása ($selected)",
            primary = true,
            enabled = busy == null && installingVersion == null,
        )
        styleButton(
            planButton,
            if (launchBusy) "Indítási terv készítése…" else "Indítási terv megjelenítése",
            primary = false,
            enabled = busy == null && installingVersion == null,
        )

        refreshAccountsSection()

        // Indítási terv / hiba panel
        val sig = when {
            launchError != null -> "err:" + launchError
            launchPlan != null -> "plan:" + launchPlan.toString()
            else -> ""
        }
        if (sig != launchSignature) {
            launchSignature = sig
            rebuildLaunchPanel()
        }
    }

    private fun rebuildLaunchPanel() {
        launchPanel.removeAllViews()
        val err = launchError
        val plan = launchPlan
        if (err != null) {
            launchPanel.visibility = View.VISIBLE
            val c = card(COLOR_ERROR, 1)
            c.addView(label("Az indítás nem készíthető el", 14f, COLOR_ERROR, bold = true))
            c.addView(vSpace(4))
            c.addView(label(err, 13f, COLOR_TEXT))
            launchPanel.addView(c, matchWidth())
            return
        }
        if (plan == null) {
            launchPanel.visibility = View.GONE
            return
        }
        launchPanel.visibility = View.VISIBLE
        val c = card(COLOR_ACCENT, 1)
        c.addView(label("INDÍTÁSI TERV", 11f, COLOR_ACCENT, bold = true).apply { letterSpacing = 0.12f })
        c.addView(vSpace(6))
        c.addView(label(plan.str("summary"), 14f, COLOR_TEXT, bold = true))
        c.addView(vSpace(4))
        c.addView(label("Ez a nézet a kiszámolt indítási tervet mutatja. A Minecraft indítását a „Kiválasztott verzió indítása” gomb végzi (M2: JVM + Fabric loader külön folyamatban).", 12f, COLOR_MUTED))
        c.addView(vSpace(8))

        val notes = plan.optJSONArray("notes")
        if (notes != null && notes.length() > 0) {
            for (i in 0 until notes.length()) {
                c.addView(label("• " + notes.optString(i), 12f, COLOR_WARN))
            }
            c.addView(vSpace(6))
        }

        val lines = ArrayList<String>()
        lines.add("Main class: " + plan.str("mainClass"))
        lines.add("Java: " + plan.str("javaHome"))
        lines.add("libjvm: " + plan.str("jvmLibrary"))
        lines.add("RAM: ${plan.optInt("memoryMb", 0)} MB")
        lines.add("Játékos: ${plan.str("username")} (UUID: ${plan.str("uuid")})")
        lines.add("Auto-join: " + (plan.strOrNull("autoJoin") ?: "nincs"))
        lines.add("Asset index: " + plan.str("assetIndex"))
        lines.add("Játék könyvtár: " + plan.str("gameDir"))
        val cp = plan.optJSONArray("classpath")
        val cpCount = cp?.length() ?: 0
        lines.add("Classpath: $cpCount fájl")
        if (cp != null) {
            val shown = minOf(cpCount, 4)
            for (i in 0 until shown) {
                lines.add("  " + cp.optString(i).substringAfterLast('/'))
            }
            if (cpCount > shown) lines.add("  … és ${cpCount - shown} további")
        }
        val jvmArgs = plan.optJSONArray("jvmArgs")
        lines.add("JVM argumentumok (${jvmArgs?.length() ?: 0}):")
        if (jvmArgs != null) {
            for (i in 0 until jvmArgs.length()) lines.add("  " + jvmArgs.optString(i))
        }
        val gameArgs = plan.optJSONArray("gameArgs")
        lines.add("Játék argumentumok (${gameArgs?.length() ?: 0}):")
        if (gameArgs != null) {
            for (i in 0 until gameArgs.length()) lines.add("  " + gameArgs.optString(i))
        }
        val detail = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(COLOR_MUTED)
            text = lines.joinToString("\n")
            setTextIsSelectable(true)
        }
        c.addView(detail, matchWidth())
        launchPanel.addView(c, matchWidth())
    }

    private fun refreshModsTab() {
        refreshModsVersionButtons()
        val version = modsVersion
        val busyNow = busy != null

        // Modlista
        val list = mods
        val err = modsError
        val modsSig = when {
            err != null -> "err:" + err
            list != null -> "mods:$version:" + list.toString()
            else -> "loading:$version"
        }
        val modCount = list?.length() ?: 0
        var enabled = 0
        if (list != null) {
            for (i in 0 until list.length()) {
                if (list.optJSONObject(i)?.optBoolean("enabled", false) == true) enabled++
            }
        }
        modsSummary.text = when {
            err != null -> ""
            list == null -> "Modok betöltése…"
            modCount == 0 -> "Ehhez a verzióhoz még nincs mod letöltve. Keress alább a Modrinthon, vagy másolj .jar fájlt a mods mappába."
            else -> "$version · $modCount mod · $enabled bekapcsolva"
        }
        if (modsSig != modsSignature) {
            modsSignature = modsSig
            modsContainer.removeAllViews()
            if (err != null) {
                val c = card(COLOR_ERROR, 1)
                c.addView(label(err, 13f, COLOR_ERROR))
                modsContainer.addView(c, matchWidth())
            } else if (list != null) {
                for (i in 0 until list.length()) {
                    val m = list.optJSONObject(i) ?: continue
                    modsContainer.addView(buildModRow(m, busyNow), matchWidth())
                    modsContainer.addView(vSpace(8))
                }
            }
        }

        // Keresés
        searchButton.isEnabled = !busyNow
        searchButton.alpha = if (busyNow) 0.45f else 1f
        searchButton.text = if (busy == "search") "Keresés…" else "Keresés"
        if (searchStatus != null) {
            searchStatusView.visibility = View.VISIBLE
            searchStatusView.text = searchStatus
            searchStatusView.setTextColor(if (searchStatusError) COLOR_ERROR else COLOR_MUTED)
        } else {
            searchStatusView.visibility = View.GONE
        }

        val hitList = hits
        val hitsSig = if (hitList == null) "none" else "hits:$version:" + hitList.toString()
        if (hitsSig != hitsSignature) {
            hitsSignature = hitsSig
            hitsContainer.removeAllViews()
            if (hitList != null) {
                for (i in 0 until hitList.length()) {
                    val h = hitList.optJSONObject(i) ?: continue
                    hitsContainer.addView(buildHitRow(h, busyNow), matchWidth())
                    hitsContainer.addView(vSpace(8))
                }
            }
        }
    }

    private fun buildModRow(m: JSONObject, busyNow: Boolean): View {
        val c = card()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val check = CheckBox(this).apply {
            isChecked = m.optBoolean("enabled", false)
            buttonTintList = ColorStateList.valueOf(COLOR_ACCENT)
            contentDescription = "Mod be- vagy kikapcsolása"
            setOnCheckedChangeListener { _, _ ->
                toggleMod(m.str("file"))
            }
        }
        row.addView(check)
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(label(m.str("name").ifEmpty { m.str("file") }, 14f, COLOR_TEXT, bold = true))
        var sub = m.str("file")
        val ver = m.str("version")
        if (ver.isNotEmpty()) sub += " · v$ver"
        sub += " · " + formatSize(m.optLong("size", 0))
        info.addView(label(sub, 11f, COLOR_MUTED))
        if (!m.optBoolean("enabled", false)) {
            info.addView(label("Kikapcsolva (mods-disabled)", 11f, COLOR_WARN))
        }
        row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val del = Button(this)
        styleButton(del, "Törlés", danger = true, enabled = !busyNow)
        del.setOnClickListener { deleteMod(m.str("file")) }
        row.addView(del)
        c.addView(row)
        return c
    }

    private fun buildHitRow(h: JSONObject, busyNow: Boolean): View {
        val c = card()
        val projectId = h.str("projectId")
        val title = h.str("title")
        c.addView(label(title.ifEmpty { h.str("slug") }, 15f, COLOR_TEXT, bold = true))
        val meta = buildString {
            val author = h.str("author")
            if (author.isNotEmpty()) append(author)
            val downloads = h.optLong("downloads", 0)
            if (downloads > 0) {
                if (isNotEmpty()) append(" · ")
                append(formatCount(downloads)).append(" letöltés")
            }
        }
        if (meta.isNotEmpty()) {
            c.addView(label(meta, 11f, COLOR_MUTED))
        }
        val desc = h.str("description")
        if (desc.isNotEmpty()) {
            c.addView(vSpace(4))
            c.addView(label(desc, 12f, COLOR_TEXT))
        }
        c.addView(vSpace(8))
        val installBusy = busy == "mod:$projectId"
        val btn = Button(this)
        styleButton(
            btn,
            if (installBusy) "Telepítés…" else "Telepítés",
            primary = true,
            enabled = !busyNow,
        )
        btn.setOnClickListener { installMod(projectId, title.ifEmpty { h.str("slug") }) }
        c.addView(btn)
        return c
    }
}
