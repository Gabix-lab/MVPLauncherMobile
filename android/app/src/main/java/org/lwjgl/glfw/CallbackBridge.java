package org.lwjgl.glfw;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

/**
 * A {@code libpojavexec.so} Dalvik oldali hídja.
 *
 * A {@code JNI_OnLoad} a saját folyamatban lévő osztályra regisztrálja a
 * lenti natív metódusokat ({@code RegisterNatives}), és a
 * {@code accessAndroidClipboard} / {@code onGrabStateChanged} statikus
 * metódusokat hívja vissza. A JVM oldalon ugyanilyen nevű osztály van a
 * classpath-on lévő {@code lwjgl-glfw-classes.jar}-ban; ez az osztály csak a
 * Dalvik oldali (app) példány.
 *
 * Az input eseményeket a natív réteg egy gyűrűbe teszi, amit a JVM
 * render-szálán futó {@code glfwPollEvents} (pojavStartPumping /
 * pojavPumpEvents / pojavStopPumping) dolgoz fel. Ezért az eseményeket
 * mindig itt, a Dalvik oldalon kell beadni (soha nem közvetlenül a JVM
 * callbackjeit hívva).
 */
public final class CallbackBridge {
    public static final int CLIPBOARD_COPY = 2000;
    public static final int CLIPBOARD_PASTE = 2001;
    public static final int CLIPBOARD_OPEN = 2002;

    // GLFW mouse button azonosítók
    public static final int GLFW_MOUSE_BUTTON_LEFT = 0;
    public static final int GLFW_MOUSE_BUTTON_RIGHT = 1;
    public static final int GLFW_MOUSE_BUTTON_MIDDLE = 2;

    // GLFW key action értékek
    public static final int GLFW_RELEASE = 0;
    public static final int GLFW_PRESS = 1;
    public static final int GLFW_REPEAT = 2;

    // Néhány gyakran használt GLFW billentyűkód
    public static final int GLFW_KEY_ESCAPE = 256;
    public static final int GLFW_KEY_ENTER = 257;
    public static final int GLFW_KEY_TAB = 258;
    public static final int GLFW_KEY_BACKSPACE = 259;
    public static final int GLFW_KEY_LEFT_SHIFT = 340;
    public static final int GLFW_KEY_LEFT_CONTROL = 341;
    public static final int GLFW_KEY_LEFT_ALT = 342;

    // GLFW modifier bitek
    public static final int GLFW_MOD_SHIFT = 0x0001;
    public static final int GLFW_MOD_CONTROL = 0x0002;
    public static final int GLFW_MOD_ALT = 0x0004;

    public static volatile int windowWidth = 0;
    public static volatile int windowHeight = 0;
    public static volatile int physicalWidth = 0;
    public static volatile int physicalHeight = 0;
    public static float mouseX = 0f;
    public static float mouseY = 0f;
    public static volatile boolean isGrabbing = false;

    private static volatile Context appContext = null;

    private CallbackBridge() {
    }

    public static void setApplicationContext(Context context) {
        appContext = context == null ? null : context.getApplicationContext();
    }

    public static void setWindowSize(int width, int height) {
        windowWidth = width;
        windowHeight = height;
    }

    public static void setPhysicalSize(int width, int height) {
        physicalWidth = width;
        physicalHeight = height;
    }

    /** Cursor position update (window coordinates, pixels). */
    public static void sendCursorPos(float x, float y) {
        mouseX = x;
        mouseY = y;
        nativeSendCursorPos(x, y);
    }

    /** Egérgomb lenyomása/felengedése (GLFW button azonosító, pl. 0 = bal). */
    public static void sendMouseButton(int button, boolean down) {
        nativeSendMouseButton(button, down ? GLFW_PRESS : GLFW_RELEASE, 0);
    }

    /** Billentyű lenyomása/felengedése GLFW key action nel (RELEASE/PRESS/REPEAT). */
    public static void sendKey(int key, int action, int mods) {
        nativeSendKey(key, 0, action, mods);
    }

    public static void sendKey(int key, int action) {
        sendKey(key, action, 0);
    }

    public static void sendKeyPress(int key) {
        sendKey(key, GLFW_PRESS);
        sendKey(key, GLFW_RELEASE);
    }

    /** Karakter elküldése (szövegbevitelhez), nyomvatartott módosítókkal. */
    public static void sendChar(char codepoint, int mods) {
        nativeSendCharMods(codepoint, mods);
        nativeSendChar(codepoint);
    }

    public static void sendChar(char codepoint) {
        sendChar(codepoint, 0);
    }

    public static void sendScroll(double xoffset, double yoffset) {
        nativeSendScroll(xoffset, yoffset);
    }

    public static void sendUpdateWindowSize(int width, int height) {
        nativeSendScreenSize(width, height);
    }

    /** A JVM oldali {@code CallbackBridge.nativeClipboard} hívja. */
    @SuppressWarnings("unused")
    public static String accessAndroidClipboard(int type, String copy) {
        Context ctx = appContext;
        if (ctx == null) return null;
        if (type == CLIPBOARD_OPEN) return null;
        ClipboardManager clipboard =
                (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return null;
        try {
            if (type == CLIPBOARD_COPY) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Copy", copy == null ? "" : copy));
                return null;
            }
            if (type == CLIPBOARD_PASTE) {
                if (clipboard.hasPrimaryClip()) {
                    ClipData clip = clipboard.getPrimaryClip();
                    if (clip != null && clip.getItemCount() > 0) {
                        CharSequence text = clip.getItemAt(0).getText();
                        return text == null ? "" : text.toString();
                    }
                }
                return "";
            }
        } catch (Throwable ignored) {
            // A vágólap hiba nem állíthatja meg a játékot.
        }
        return null;
    }

    /** A JVM oldali {@code CallbackBridge.nativeSetGrabbing} hívja. */
    @SuppressWarnings("unused")
    public static void onGrabStateChanged(boolean grabbing) {
        isGrabbing = grabbing;
    }

    // Ezeket a libpojavexec.so JNI_OnLoad-ja RegisterNatives-szel köti be
    // (nem @CriticalNative, hogy a noncritical változat működjön).
    public static native void nativeSetUseInputStackQueue(boolean useInputStackQueue);

    public static native boolean nativeSendChar(char codepoint);

    public static native boolean nativeSendCharMods(char codepoint, int mods);

    public static native void nativeSendKey(int key, int scancode, int action, int mods);

    public static native void nativeSendCursorPos(float x, float y);

    public static native void nativeSendMouseButton(int button, int action, int mods);

    public static native void nativeSendScroll(double xoffset, double yoffset);

    public static native void nativeSendScreenSize(int width, int height);

    public static native void nativeSetWindowAttrib(int attrib, int value);
}
