package com.remotedesktop.server;

import android.os.Build;
import android.util.Base64;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Injects remote PC mouse/keyboard events into Android.
 *
 * Two backends are supported:
 *  - Non-root (default): touch gestures are dispatched by
 *    {@link RemoteAccessibilityService} (AccessibilityService.dispatchGesture)
 *    and keyboard editing uses the focused accessibility node / global
 *    actions. The user must enable the service in Android's Accessibility
 *    settings. The foreground notification service keeps the process alive
 *    while streaming.
 *  - Root (optional, enabled with the "Root input" checkbox): raw evdev MT
 *    protocol-B events are written to the real touchscreen through a
 *    persistent root `cat` process, and keys/text use Android's `input`
 *    command via root. Requires Magisk/su; falls back to accessibility if
 *    root is denied.
 */
public class InputInjector {
    private static final String TAG = "Input";

    private static final int EV_SYN = 0;
    private static final int SYN_REPORT = 0;
    private static final int EV_KEY = 1;
    private static final int BTN_TOUCH = 330;
    private static final int EV_ABS = 3;
    private static final int ABS_MT_SLOT = 47;
    private static final int ABS_MT_TOUCH_MAJOR = 48;
    private static final int ABS_MT_POSITION_X = 53;
    private static final int ABS_MT_POSITION_Y = 54;
    private static final int ABS_MT_TRACKING_ID = 57;

    private final Object displayLock = new Object();
    private int displayWidth = 1;
    private int displayHeight = 1;
    private int displayRotation = 0;

    private volatile boolean running = true;
    private volatile boolean rootMode = false;
    private volatile boolean rootReady = false;
    private volatile boolean touchReady = false;
    private volatile boolean warnedNotReady = false;

    private int rawMaxX = 1;
    private int rawMaxY = 1;
    private Process touchProc;
    private OutputStream touchOut;
    private Thread touchDrainThread;

    private boolean touchActive = false;
    private int trackingId = 100;
    private int lastX = 0;
    private int lastY = 0;
    private final Set<Integer> heldModifiers = new HashSet<>();

    private final ExecutorService touchExecutor =
            Executors.newSingleThreadExecutor(daemonFactory("InputTouch"));
    private final ExecutorService keyExecutor =
            Executors.newSingleThreadExecutor(daemonFactory("InputKeys"));

    private static ThreadFactory daemonFactory(final String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    public void setDisplay(int width, int height, int rotation) {
        synchronized (displayLock) {
            if (width > 0) displayWidth = width;
            if (height > 0) displayHeight = height;
            displayRotation = rotation & 3;
        }
    }

    /**
     * Must be called on a background thread: it may wait for the user to
     * approve the Magisk root prompt on first launch.
     */
    public void init() {
        init(false);
    }

    public void init(boolean useRoot) {
        rootMode = useRoot;
        if (!rootMode) {
            rootReady = false;
            touchReady = false;
            ServerState.rootStatus = "OFF (accessibility mode)";
            ServerState.log(TAG, "accessibility input mode (root disabled)");
            initAccessibilityInput();
            return;
        }
        String id = runSuCapture("id");
        if (id != null && id.contains("uid=0")) {
            rootReady = true;
            ServerState.rootStatus = "OK (uid 0)";
            ServerState.log(TAG, "root granted");
        } else {
            rootReady = false;
            ServerState.rootStatus = "NOT GRANTED";
            ServerState.log(TAG, "root unavailable: " + (id == null ? "no su" : id.trim())
                    + "; falling back to accessibility");
            initAccessibilityInput();
            return;
        }

        String devices = runSuCapture("getevent -pl");
        String devicePath = null;
        int maxX = -1, maxY = -1;
        String curPath = null;
        int curMaxX = -1, curMaxY = -1;
        Pattern maxPattern = Pattern.compile("max\\s+(-?\\d+)");
        if (devices != null) {
            for (String line : devices.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("add device")) {
                    if (curPath != null && curMaxX > 0 && curMaxY > 0) {
                        devicePath = curPath;
                        maxX = curMaxX;
                        maxY = curMaxY;
                        break;
                    }
                    int idx = line.indexOf("/dev/input/");
                    curPath = idx >= 0 ? line.substring(idx).trim() : null;
                    curMaxX = -1;
                    curMaxY = -1;
                } else if (curPath != null) {
                    if (trimmed.contains("ABS_MT_POSITION_X")) {
                        Matcher m = maxPattern.matcher(trimmed);
                        if (m.find()) curMaxX = Integer.parseInt(m.group(1));
                    } else if (trimmed.contains("ABS_MT_POSITION_Y")) {
                        Matcher m = maxPattern.matcher(trimmed);
                        if (m.find()) curMaxY = Integer.parseInt(m.group(1));
                    }
                }
            }
            if (devicePath == null && curPath != null && curMaxX > 0 && curMaxY > 0) {
                devicePath = curPath;
                maxX = curMaxX;
                maxY = curMaxY;
            }
        }

        if (devicePath == null) {
            ServerState.log(TAG, "touchscreen device not found");
            initAccessibilityInput();
            return;
        }
        rawMaxX = maxX;
        rawMaxY = maxY;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c",
                    "exec cat > " + devicePath);
            pb.redirectErrorStream(true);
            touchProc = pb.start();
            touchOut = touchProc.getOutputStream();
            touchDrainThread = new Thread(() -> drainTouchOutput(touchProc),
                    "InputTouchDrain");
            touchDrainThread.setDaemon(true);
            touchDrainThread.start();
            touchReady = true;
            ServerState.inputMode = "root (evdev)";
            ServerState.log(TAG, "touch injection ready: " + devicePath
                    + " range " + rawMaxX + "x" + rawMaxY);
        } catch (Exception e) {
            ServerState.log(TAG, "touch init failed: " + e);
            touchReady = false;
            initAccessibilityInput();
        }
    }

    /** Check whether the accessibility fallback can handle input right now. */
    private void initAccessibilityInput() {
        RemoteAccessibilityService a11y = RemoteAccessibilityService.getInstance();
        if (a11y != null) {
            if (rootReady) {
                ServerState.inputMode = "root keys + accessibility touch";
                ServerState.log(TAG, "accessibility touch ready (non-root fallback)");
            } else {
                ServerState.inputMode = "accessibility (non-root)";
                ServerState.log(TAG, "non-root input ready: accessibility service");
            }
            warnedNotReady = false;
        } else if (rootReady) {
            ServerState.inputMode = "root keys only";
            ServerState.log(TAG, "accessibility service not enabled; touch input disabled");
        } else {
            ServerState.inputMode = "disabled";
            ServerState.log(TAG, "input disabled: enable accessibility service or grant root");
        }
    }

    private RemoteAccessibilityService a11yForTouch() {
        if (touchReady) return null;
        return RemoteAccessibilityService.getInstance();
    }

    private RemoteAccessibilityService a11yForKeys() {
        if (rootReady && rootMode) return null;
        return RemoteAccessibilityService.getInstance();
    }

    private void drainTouchOutput(Process p) {
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            int count = 0;
            while ((line = r.readLine()) != null) {
                if (count++ < 5 && !line.isEmpty()) {
                    ServerState.log(TAG, "touch helper: " + line);
                }
            }
        } catch (Exception ignored) {}
        if (running) {
            touchReady = false;
            ServerState.log(TAG, "touch helper exited");
        }
    }

    public void onMouseMove(int x, int y) {
        touchExecutor.execute(() -> {
            synchronized (displayLock) {
                lastX = clamp(x, 0, displayWidth - 1);
                lastY = clamp(y, 0, displayHeight - 1);
            }
            if (!touchActive) return;
            if (touchReady) {
                touchMove(x, y);
            } else {
                RemoteAccessibilityService a11y = a11yForTouch();
                if (a11y != null) a11y.continueDrag(x, y);
            }
        });
    }

    public void onMouseButton(int x, int y, int button, boolean pressed) {
        touchExecutor.execute(() -> {
            synchronized (displayLock) {
                lastX = clamp(x, 0, displayWidth - 1);
                lastY = clamp(y, 0, displayHeight - 1);
            }
            if (button == Proto.BTN_LEFT) {
                if (pressed) {
                    if (touchActive) releaseTouch(lastX, lastY);
                    startTouch(x, y);
                } else {
                    if (touchActive) releaseTouch(x, y);
                    else if (!touchReady && a11yForTouch() == null) warnNotReady();
                }
            } else if (pressed) {
                // Android has no native right/middle click for most apps:
                // right = Back, middle = Home (same convention as scrcpy).
                if (button == Proto.BTN_RIGHT) {
                    navBack();
                } else if (button == Proto.BTN_MIDDLE) {
                    navHome();
                }
            }
        });
    }

    private void startTouch(int x, int y) {
        if (touchReady) {
            touchDown(x, y);
            return;
        }
        RemoteAccessibilityService a11y = a11yForTouch();
        if (a11y != null) {
            a11y.startDrag(x, y);
            touchActive = true;
        } else {
            warnNotReady();
        }
    }

    private void releaseTouch(int x, int y) {
        if (touchReady) {
            touchUp();
            return;
        }
        RemoteAccessibilityService a11y = a11yForTouch();
        if (a11y != null) a11y.endDrag(x, y);
        touchActive = false;
    }

    private void navBack() {
        RemoteAccessibilityService a11y = a11yForKeys();
        if (a11y == null && rootReady && rootMode) {
            runKeyCommand("KEYCODE_BACK");
        } else if (a11y != null) {
            a11y.globalBack();
        } else {
            warnNotReady();
        }
    }

    private void navHome() {
        RemoteAccessibilityService a11y = a11yForKeys();
        if (a11y == null && rootReady && rootMode) {
            runKeyCommand("KEYCODE_HOME");
        } else if (a11y != null) {
            a11y.globalHome();
        } else {
            warnNotReady();
        }
    }

    public void onMouseScroll(int x, int y, int deltaX, int deltaY) {
        touchExecutor.execute(() -> {
            if (deltaX == 0 && deltaY == 0) return;
            if (touchActive) return; // don't fight an active drag
            synchronized (displayLock) {
                lastX = clamp(x, 0, displayWidth - 1);
                lastY = clamp(y, 0, displayHeight - 1);
            }
            RemoteAccessibilityService a11y = touchReady ? null : a11yForTouch();
            if (!touchReady && a11y == null) {
                warnNotReady();
                return;
            }
            int steps = Math.max(Math.abs(deltaY), Math.abs(deltaX));
            steps = clamp(steps, 1, 8);
            // Mouse wheel up (deltaY > 0) scrolls toward the top: the finger
            // has to move down. Wheel right (deltaX > 0): finger moves left.
            int totalDy = Integer.signum(deltaY) * 110 * steps;
            int totalDx = -Integer.signum(deltaX) * 110 * steps;
            int w, h;
            synchronized (displayLock) {
                w = displayWidth;
                h = displayHeight;
            }
            int startX = clamp(x, 0, w - 1);
            int startY = clamp(y, 0, h - 1);
            int endX = clamp(startX + totalDx, 0, w - 1);
            int endY = clamp(startY + totalDy, 0, h - 1);
            if (endX == startX && totalDx != 0) {
                if (totalDx > 0) {
                    startX = 0;
                    endX = Math.min(w - 1, totalDx);
                } else {
                    startX = w - 1;
                    endX = Math.max(0, w - 1 + totalDx);
                }
            }
            if (endY == startY && totalDy != 0) {
                if (totalDy > 0) {
                    startY = 0;
                    endY = Math.min(h - 1, totalDy);
                } else {
                    startY = h - 1;
                    endY = Math.max(0, h - 1 + totalDy);
                }
            }
            if (!touchReady) {
                a11y.swipe(startX, startY, endX, endY,
                        Math.max(80, Math.min(800, steps * 70)));
                return;
            }
            touchDown(startX, startY);
            for (int i = 1; i <= steps; i++) {
                try { Thread.sleep(14); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                int mx = startX + (endX - startX) * i / steps;
                int my = startY + (endY - startY) * i / steps;
                touchMove(mx, my);
            }
            try { Thread.sleep(10); } catch (InterruptedException ignored) {}
            touchUp();
        });
    }

    public void onKeyboard(int keysym, boolean pressed) {
        if (keysym == 0) return;
        keyExecutor.execute(() -> handleKeyEvent(keysym, pressed));
    }

    private void handleKeyEvent(int keysym, boolean pressed) {
        // Modifier keys only change the state applied to the next key. This
        // matches the Android viewer, which sends Shift+<key> for uppercase
        // letters and shifted punctuation, and lets Ctrl/Alt combos work.
        if (isModifier(keysym)) {
            if (pressed) {
                heldModifiers.add(keysym);
            } else {
                heldModifiers.remove(keysym);
            }
            return;
        }
        if (!pressed) return;
        // Home key on the Android viewer is sent as X11 Super_L.
        if (keysym == 0xFFEB || keysym == 0xFFEC) {
            navHome();
            return;
        }
        boolean shift = isShiftHeld();
        boolean ctrl = isCtrlHeld();
        boolean alt = isAltHeld();
        RemoteAccessibilityService a11y = a11yForKeys();
        if (a11y == null && !(rootReady && rootMode)) {
            warnNotReady();
            return;
        }
        if (a11y != null) {
            handleAccessibilityKey(a11y, keysym, shift, ctrl, alt);
            return;
        }
        if ((ctrl || alt) && Build.VERSION.SDK_INT >= 31) {
            String keyCode = keysymToAndroidKeycode(keysym);
            if (keyCode != null) {
                StringBuilder cmd = new StringBuilder("input keycombination");
                if (ctrl) cmd.append(" KEYCODE_CTRL_LEFT");
                if (alt) cmd.append(" KEYCODE_ALT_LEFT");
                if (shift) cmd.append(" KEYCODE_SHIFT_LEFT");
                cmd.append(' ').append(keyCode);
                runSuCommand(cmd.toString());
                return;
            }
        }
        if (keysym >= 0x20 && keysym <= 0x7E) {
            char c = (char) keysym;
            if (shift) c = applyShift(c);
            if (c == ' ') {
                runKeyCommand("KEYCODE_SPACE");
            } else {
                typeText(String.valueOf(c));
            }
            return;
        }
        String keyName = specialKeyName(keysym);
        if (keyName != null) {
            if (shift && Build.VERSION.SDK_INT >= 31) {
                runSuCommand("input keycombination KEYCODE_SHIFT_LEFT " + keyName);
            } else {
                runKeyCommand(keyName);
            }
            return;
        }
        ServerState.log(TAG, "unmapped keysym 0x" + Integer.toHexString(keysym));
    }

    private void handleAccessibilityKey(RemoteAccessibilityService a11y, int keysym,
                                        boolean shift, boolean ctrl, boolean alt) {
        if (ctrl || alt) {
            if (a11y.combo(ctrl, alt, shift, keysym)) return;
            ServerState.log(TAG, "combo not supported in accessibility mode: 0x"
                    + Integer.toHexString(keysym));
            return;
        }
        if (keysym >= 0x20 && keysym <= 0x7E) {
            char c = (char) keysym;
            if (shift) c = applyShift(c);
            a11y.inputText(String.valueOf(c));
            return;
        }
        switch (keysym) {
            case 0xFF08: a11y.backspace(); return;       // BackSpace
            case 0xFF09: a11y.focusNext(); return;       // Tab
            case 0xFF0D: a11y.sendEnter(); return;       // Return
            case 0xFF1B: a11y.globalBack(); return;      // Escape
            case 0xFFFF: a11y.deleteForward(); return;   // Delete
            case 0xFF50: // Home
            case 0xFF51: // Left
            case 0xFF52: // Up
            case 0xFF53: // Right
            case 0xFF54: // Down
            case 0xFF57: // End
                a11y.moveCursor(keysym);
                return;
            case 0xFF55: // Page Up
            case 0xFF56: { // Page Down
                int w, h;
                synchronized (displayLock) {
                    w = displayWidth;
                    h = displayHeight;
                }
                int cx = w / 2;
                int cy = h / 2;
                int dy = keysym == 0xFF55 ? 500 : -500;
                a11y.swipe(cx, cy, cx, clamp(cy + dy, 0, h - 1), 250);
                return;
            }
            default:
                ServerState.log(TAG, "unmapped keysym 0x" + Integer.toHexString(keysym));
        }
    }

    private static boolean isModifier(int keysym) {
        switch (keysym) {
            case 0xFFE1: // Shift_L
            case 0xFFE2: // Shift_R
            case 0xFFE3: // Control_L
            case 0xFFE4: // Control_R
            case 0xFFE7: // Meta_L
            case 0xFFE8: // Meta_R
            case 0xFFE9: // Alt_L
            case 0xFFEA: // Alt_R
                return true;
            default:
                return false;
        }
    }

    private boolean isShiftHeld() {
        return heldModifiers.contains(0xFFE1) || heldModifiers.contains(0xFFE2);
    }

    private boolean isCtrlHeld() {
        return heldModifiers.contains(0xFFE3) || heldModifiers.contains(0xFFE4);
    }

    private boolean isAltHeld() {
        return heldModifiers.contains(0xFFE7) || heldModifiers.contains(0xFFE8)
                || heldModifiers.contains(0xFFE9) || heldModifiers.contains(0xFFEA);
    }

    /** Apply a US-layout Shift to a printable X11 keysym. */
    private static char applyShift(char c) {
        switch (c) {
            case '1': return '!';
            case '2': return '@';
            case '3': return '#';
            case '4': return '$';
            case '5': return '%';
            case '6': return '^';
            case '7': return '&';
            case '8': return '*';
            case '9': return '(';
            case '0': return ')';
            case '-': return '_';
            case '=': return '+';
            case '[': return '{';
            case ']': return '}';
            case '\\': return '|';
            case ';': return ':';
            case '\'': return '"';
            case ',': return '<';
            case '.': return '>';
            case '/': return '?';
            case '`': return '~';
            default:
                if (c >= 'a' && c <= 'z') return (char) (c - 'a' + 'A');
                return c;
        }
    }

    private static String specialKeyName(int keysym) {
        switch (keysym) {
            case 0xFF08: return "KEYCODE_DEL";           // BackSpace
            case 0xFF09: return "KEYCODE_TAB";
            case 0xFF0D: return "KEYCODE_ENTER";         // Return
            case 0xFF1B: return "KEYCODE_BACK";          // Escape
            case 0xFFFF: return "KEYCODE_FORWARD_DEL";   // Delete
            case 0xFF50: return "KEYCODE_MOVE_HOME";
            case 0xFF51: return "KEYCODE_DPAD_LEFT";
            case 0xFF52: return "KEYCODE_DPAD_UP";
            case 0xFF53: return "KEYCODE_DPAD_RIGHT";
            case 0xFF54: return "KEYCODE_DPAD_DOWN";
            case 0xFF55: return "KEYCODE_PAGE_UP";
            case 0xFF56: return "KEYCODE_PAGE_DOWN";
            case 0xFF57: return "KEYCODE_MOVE_END";
            case 0xFF63: return "KEYCODE_INSERT";
            default: return null;
        }
    }

    /** Map a printable/special X11 keysym to an Android KeyEvent code name. */
    private static String keysymToAndroidKeycode(int keysym) {
        String special = specialKeyName(keysym);
        if (special != null) return special;
        if (keysym >= 'a' && keysym <= 'z') {
            return "KEYCODE_" + (char) (keysym - 'a' + 'A');
        }
        if (keysym >= 'A' && keysym <= 'Z') {
            return "KEYCODE_" + (char) keysym;
        }
        if (keysym >= '0' && keysym <= '9') {
            return "KEYCODE_" + (char) keysym;
        }
        switch (keysym) {
            case 0x20: return "KEYCODE_SPACE";
            case '-': return "KEYCODE_MINUS";
            case '=': return "KEYCODE_EQUALS";
            case '[': return "KEYCODE_LEFT_BRACKET";
            case ']': return "KEYCODE_RIGHT_BRACKET";
            case '\\': return "KEYCODE_BACKSLASH";
            case ';': return "KEYCODE_SEMICOLON";
            case '\'': return "KEYCODE_APOSTROPHE";
            case ',': return "KEYCODE_COMMA";
            case '.': return "KEYCODE_PERIOD";
            case '/': return "KEYCODE_SLASH";
            case '`': return "KEYCODE_GRAVE";
            default: return null;
        }
    }

    private void typeText(String text) {
        String b64 = Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP);
        String cmd = "input text \"$(printf '%s' '" + b64 + "' | base64 -d)\"";
        runSuCommand(cmd);
    }

    private void runKeyCommand(String keyName) {
        runSuCommand("input keyevent " + keyName);
    }

    private void runSuCommand(String cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            try { p.getOutputStream().close(); } catch (Exception ignored) {}
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (out.length() < 300) out.append(line).append(' ');
                }
            }
            boolean done = p.waitFor(1500, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroy();
                ServerState.log(TAG, "input command timeout: " + cmd);
            } else if (p.exitValue() != 0) {
                ServerState.log(TAG, "input command failed (" + p.exitValue()
                        + "): " + out);
            }
        } catch (Exception e) {
            ServerState.log(TAG, "input command error: " + e);
        } finally {
            if (p != null) p.destroy();
        }
    }

    private String runSuCapture(String cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            try { p.getOutputStream().close(); } catch (Exception ignored) {}
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private void warnNotReady() {
        if (!warnedNotReady) {
            warnedNotReady = true;
            ServerState.log(TAG, "input ignored: enable accessibility service or grant root");
        }
    }

    private void touchDown(int x, int y) {
        if (touchActive) touchUp();
        int[] raw = mapToRaw(x, y);
        int tid = nextTrackingId();
        ByteArrayOutputStream b = new ByteArrayOutputStream(24 * 8);
        addEvent(b, EV_ABS, ABS_MT_SLOT, 0);
        addEvent(b, EV_ABS, ABS_MT_TRACKING_ID, tid);
        addEvent(b, EV_ABS, ABS_MT_POSITION_X, raw[0]);
        addEvent(b, EV_ABS, ABS_MT_POSITION_Y, raw[1]);
        addEvent(b, EV_ABS, ABS_MT_TOUCH_MAJOR, 20);
        addEvent(b, EV_KEY, BTN_TOUCH, 1);
        addEvent(b, EV_SYN, SYN_REPORT, 0);
        writeTouch(b);
        touchActive = true;
    }

    private void touchMove(int x, int y) {
        if (!touchActive) return;
        int[] raw = mapToRaw(x, y);
        ByteArrayOutputStream b = new ByteArrayOutputStream(24 * 4);
        addEvent(b, EV_ABS, ABS_MT_SLOT, 0);
        addEvent(b, EV_ABS, ABS_MT_POSITION_X, raw[0]);
        addEvent(b, EV_ABS, ABS_MT_POSITION_Y, raw[1]);
        addEvent(b, EV_SYN, SYN_REPORT, 0);
        writeTouch(b);
    }

    private void touchUp() {
        if (!touchActive) return;
        ByteArrayOutputStream b = new ByteArrayOutputStream(24 * 4);
        addEvent(b, EV_ABS, ABS_MT_SLOT, 0);
        addEvent(b, EV_ABS, ABS_MT_TRACKING_ID, -1);
        addEvent(b, EV_KEY, BTN_TOUCH, 0);
        addEvent(b, EV_SYN, SYN_REPORT, 0);
        writeTouch(b);
        touchActive = false;
    }

    private int nextTrackingId() {
        trackingId++;
        if (trackingId > 60000 || trackingId <= 0) trackingId = 100;
        return trackingId;
    }

    private int[] mapToRaw(int x, int y) {
        int w, h, rot, maxX, maxY;
        synchronized (displayLock) {
            w = displayWidth;
            h = displayHeight;
            rot = displayRotation;
        }
        maxX = rawMaxX;
        maxY = rawMaxY;
        int lx = clamp(x, 0, Math.max(0, w - 1));
        int ly = clamp(y, 0, Math.max(0, h - 1));
        double nx = w > 1 ? (double) lx / (double) (w - 1) : 0.0;
        double ny = h > 1 ? (double) ly / (double) (h - 1) : 0.0;
        double rx, ry;
        switch (rot) {
            case 1: // ROTATION_90
                ry = nx * maxY;
                rx = (1.0 - ny) * maxX;
                break;
            case 2: // ROTATION_180
                rx = (1.0 - nx) * maxX;
                ry = (1.0 - ny) * maxY;
                break;
            case 3: // ROTATION_270
                ry = (1.0 - nx) * maxY;
                rx = ny * maxX;
                break;
            default:
                rx = nx * maxX;
                ry = ny * maxY;
                break;
        }
        return new int[] { (int) Math.round(rx), (int) Math.round(ry) };
    }

    private void addEvent(ByteArrayOutputStream out, int type, int code, int value) {
        ByteBuffer bb = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        bb.putLong(0L);
        bb.putLong(0L);
        bb.putShort((short) type);
        bb.putShort((short) code);
        bb.putInt(value);
        out.write(bb.array(), 0, 24);
    }

    private void writeTouch(ByteArrayOutputStream events) {
        OutputStream out = touchOut;
        if (out == null) return;
        try {
            synchronized (out) {
                out.write(events.toByteArray());
                out.flush();
            }
        } catch (Exception e) {
            touchReady = false;
            ServerState.log(TAG, "touch write failed: " + e);
        }
    }

    public void close() {
        running = false;
        touchExecutor.execute(() -> {
            if (touchActive) releaseTouch(lastX, lastY);
        });
        touchExecutor.shutdown();
        keyExecutor.shutdownNow();
        try { touchExecutor.awaitTermination(300, TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        if (touchOut != null) {
            try { touchOut.close(); } catch (Exception ignored) {}
        }
        if (touchProc != null) {
            try { touchProc.destroy(); } catch (Exception ignored) {}
        }
        touchReady = false;
    }

    private static int clamp(int v, int lo, int hi) {
        if (hi < lo) return lo;
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
