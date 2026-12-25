package me.gabix.mvplauncher

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

/**
 * A Rust mag (`libandroid_bridge.so`) vékony Kotlin burkolója.
 *
 * Minden natív hívás egy JSON karakterláncot ad vissza; a natív oldal
 * `catch_unwind`-del védett, így a Rust-pánik nem tud átjutni a JVM-be.
 * A JNI-szintű hiba `RuntimeException`-t dob, amelyet itt elkapunk, és
 * `{ "ok": false, "error": ... }` alakú JSON-ként adjuk vissza.
 *
 * A csomagnév (`me.gabix.mvplauncher`) miatt a JNI szimbólumok
 * `Java_me_gabix_mvplauncher_NativeBridge_*` néven exportálódnak a Rust oldalon.
 */
object NativeBridge {
    const val LIBRARY_NAME = "android_bridge"

    init {
        System.loadLibrary(LIBRARY_NAME)
    }

    @JvmStatic
    private external fun nativeInit(filesDir: String, abi: String, runtimeJson: String): String

    @JvmStatic
    private external fun nativeGetSettings(): String

    @JvmStatic
    private external fun nativeSaveSettings(json: String): String

    /** A Microsoft OAuth `code` tokenre cserélése és a profil mentése (blokkoló hálózat). */
    @JvmStatic
    private external fun nativeMicrosoftLogin(code: String): String

    @JvmStatic
    private external fun nativeCheckVersion(version: String): String

    @JvmStatic
    private external fun nativeInstall(version: String): String

    @JvmStatic
    private external fun nativeCancel(): String

    @JvmStatic
    private external fun nativePoll(): String

    @JvmStatic
    private external fun nativeListMods(version: String): String

    @JvmStatic
    private external fun nativeToggleMod(version: String, file: String): String

    @JvmStatic
    private external fun nativeDeleteMod(version: String, file: String): String

    @JvmStatic
    private external fun nativeSearchModrinth(query: String, version: String): String

    @JvmStatic
    private external fun nativeInstallMod(projectId: String, version: String): String

    @JvmStatic
    private external fun nativePrepareLaunch(version: String): String

    /** A JVM létrehozása és a játék főosztályának futtatása (csak a `:game` folyamatban!). */
    @JvmStatic
    private external fun nativeLaunchGame(version: String): String

    /**
     * Az Android-futtatókörnyezet a Pojav-féle renderelő réteghez: a natív
     * könyvtár (a `.so`-k helye), a képernyő mérete, az Android verzió, az
     * időzóna és a nyelv.
     */
    @JvmStatic
    fun runtimeInfo(context: Context): JSONObject {
        val dm = context.resources.displayMetrics
        // A készülék legmagasabb OpenGL ES verziója (pl. 0x30000 → 3, 0x20000 → 2).
        // GLES 2.0-only készüléken (pl. régi emulátor) a Pojav GL4ES-t GLES2
        // kontextussal kell indítani, különben az eglCreateContext elbukik.
        val glEsMajor = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val req = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
            val major = req shr 16
            if (major >= 2) major else 3
        } catch (_: Throwable) {
            3
        }
        return JSONObject()
            .put("nativeLibDir", context.applicationInfo.nativeLibraryDir ?: "")
            .put("osVersion", Build.VERSION.RELEASE ?: "")
            .put("timezone", TimeZone.getDefault().id ?: "UTC")
            .put("language", Locale.getDefault().language ?: "en")
            .put("width", dm.widthPixels)
            .put("height", dm.heightPixels)
            .put("glEsVersion", glEsMajor)
    }

    /**
     * Az eszköz teljes fizikai memóriája MB-ban (`ActivityManager.MemoryInfo.totalMem`).
     * Ez a felső korlátja a Minecraft JVM-nek allokálható RAM-nak.
     */
    @JvmStatic
    fun deviceTotalRamMb(context: Context): Int {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            (mi.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(512)
        } catch (_: Throwable) {
            4096
        }
    }

    @JvmStatic
    fun init(filesDir: String, abi: String, runtime: JSONObject): JSONObject =
        call { nativeInit(filesDir, abi, runtime.toString()) }

    @JvmStatic
    fun getSettings(): JSONObject = call { nativeGetSettings() }

    @JvmStatic
    fun saveSettings(json: String): JSONObject = call { nativeSaveSettings(json) }

    /**
     * A WebView-ból kapott Microsoft bejelentkezési kód bevcélése és a profil
     * elmentése. Blokkoló (hálózati) hívás, ezért háttérszálon kell hívni.
     */
    @JvmStatic
    fun microsoftLogin(code: String): JSONObject = call { nativeMicrosoftLogin(code) }

    @JvmStatic
    fun checkVersion(version: String): JSONObject = call { nativeCheckVersion(version) }

    @JvmStatic
    fun install(version: String): JSONObject = call { nativeInstall(version) }

    @JvmStatic
    fun cancel(): JSONObject = call { nativeCancel() }

    @JvmStatic
    fun poll(): JSONObject = call { nativePoll() }

    @JvmStatic
    fun listMods(version: String): JSONObject = call { nativeListMods(version) }

    @JvmStatic
    fun toggleMod(version: String, file: String): JSONObject = call { nativeToggleMod(version, file) }

    @JvmStatic
    fun deleteMod(version: String, file: String): JSONObject = call { nativeDeleteMod(version, file) }

    @JvmStatic
    fun searchModrinth(query: String, version: String): JSONObject =
        call { nativeSearchModrinth(query, version) }

    @JvmStatic
    fun installMod(projectId: String, version: String): JSONObject =
        call { nativeInstallMod(projectId, version) }

    @JvmStatic
    fun prepareLaunch(version: String): JSONObject = call { nativePrepareLaunch(version) }

    /**
     * A Minecraft elindítása: a JVM létrehozása és a Fabric/Minecraft főosztály
     * futtatása. Blokkol a játék folyamat végéig, ezért csak a `:game` folyamat
     * (`GameActivity`) hívhatja, háttérszálon.
     */
    @JvmStatic
    fun launchGame(version: String): JSONObject = call { nativeLaunchGame(version) }

    /** A natív hívást lefuttatja, és minden hibát egységes JSON-ná alakít. */
    private inline fun call(block: () -> String): JSONObject {
        return try {
            JSONObject(block())
        } catch (e: Throwable) {
            JSONObject()
                .put("ok", false)
                .put("error", "A natív réteg nem válaszolt: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
