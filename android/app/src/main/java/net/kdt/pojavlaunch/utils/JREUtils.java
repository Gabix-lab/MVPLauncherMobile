package net.kdt.pojavlaunch.utils;

import android.view.Surface;

/**
 * A Pojav-féle natív híd ({@code libpojavexec.so}) által exportált
 * {@code JREUtils} metódusok fogadó osztálya.
 *
 * A natív oldal a JNI szimbólumokat a csomagnév + osztálynév alapján keresi
 * ({@code Java_net_kdt_pojavlaunch_utils_JREUtils_*}); az osztály betöltésekor
 * a {@code libpojavexec.so} is betöltődik, ami a Dalvik oldali
 * {@code org.lwjgl.glfw.CallbackBridge} natív metódusait regisztrálja, majd a
 * JVM oldalon (a GLFW stub {@code System.loadLibrary("pojavexec")} hívásakor)
 * a JVM-specifikus hookokat telepíti.
 *
 * A Pojav Launcher LGPL-3.0 licencű natív könyvtárát használjuk újra; ez a
 * vékony osztály csak a JNI belépési pontokat adja.
 */
public final class JREUtils {
    static {
        System.loadLibrary("pojavexec");
    }

    private JREUtils() {
    }

    /** Beállítja a játék kirajzolási felületét ({@code ANativeWindow_fromSurface}). */
    public static native void setupBridgeWindow(Surface surface);

    /** Elengedi a korábban beállított felületet. */
    public static native void releaseBridgeWindow();

    public static native int chdir(String path);

    public static native boolean dlopen(String libPath);

    public static native void setLdLibraryPath(String ldLibraryPath);
}
