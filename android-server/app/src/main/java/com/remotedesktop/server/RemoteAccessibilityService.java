package com.remotedesktop.server;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Non-root input backend. Enabled by the user in Android's Accessibility
 * settings; gestures are injected with dispatchGesture(), text/key editing
 * uses the focused accessibility node, and navigation uses global actions.
 */
public class RemoteAccessibilityService extends AccessibilityService {
    private static final String TAG = "A11y";
    private static final long DRAG_STEP_MS = 16;
    private static final long DRAG_KEEPALIVE_MS = 500;
    private static volatile RemoteAccessibilityService instance;
    private Handler mainHandler;
    private long lastGestureErrorLogMs = 0;

    // Continuous drag state (main thread only).
    private GestureDescription.StrokeDescription dragStroke;
    private boolean dragActive;
    private boolean dragInFlight;
    private boolean dragReleasePending;
    private float dragCurrentX, dragCurrentY;
    private float dragTargetX, dragTargetY;
    private int dragSeq;
    private Path legacyDragPath;
    private int legacyDragPoints;
    private final Runnable dragKeepAlive = this::runDragKeepAlive;

    public static RemoteAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isEnabled(Context context) {
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            ComponentName cn = new ComponentName(context, RemoteAccessibilityService.class);
            String full = cn.flattenToString();
            String shortName = cn.flattenToShortString();
            for (String part : enabled.split(":")) {
                if (part.equalsIgnoreCase(full) || part.equalsIgnoreCase(shortName)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        mainHandler = new Handler(Looper.getMainLooper());
        resetDragInternal();
        instance = this;
        ServerState.accessibilityStatus = "ON";
        ServerState.log(TAG, "accessibility service connected");
        Log.i(TAG, "accessibility service connected");
        if (ServerState.running) {
            ServerState.inputMode = ServerState.rootStatus.startsWith("OK")
                    ? "root (evdev) + accessibility"
                    : "accessibility (non-root)";
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        resetDragInternal();
        ServerState.accessibilityStatus = "OFF";
        ServerState.log(TAG, "accessibility service disconnected");
        Log.i(TAG, "accessibility service disconnected");
        return true;
    }

    @Override
    public void onRebind(Intent intent) {
        super.onRebind(intent);
        mainHandler = new Handler(Looper.getMainLooper());
        resetDragInternal();
        instance = this;
        ServerState.accessibilityStatus = "ON";
        ServerState.log(TAG, "accessibility service reconnected");
        Log.i(TAG, "accessibility service reconnected");
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        resetDragInternal();
        ServerState.accessibilityStatus = "OFF";
        super.onDestroy();
    }

    private <T> T onMain(Callable<T> fn) {
        Handler h = mainHandler;
        if (h == null) return null;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try { return fn.call(); } catch (Exception e) { return null; }
        }
        final Object[] out = new Object[1];
        final CountDownLatch latch = new CountDownLatch(1);
        h.post(() -> {
            try { out[0] = fn.call(); } catch (Exception ignored) {}
            finally { latch.countDown(); }
        });
        try {
            latch.await(1200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        @SuppressWarnings("unchecked")
        T result = (T) out[0];
        return result;
    }

    private void logGestureError(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastGestureErrorLogMs > 1000) {
            lastGestureErrorLogMs = now;
            ServerState.log(TAG, msg);
        }
    }

    /** Dispatch a gesture stroke and wait for it to complete (caller is a background thread). */
    private boolean dispatchStroke(Path path, int durationMs) {
        Handler h = mainHandler;
        if (h == null) return false;
        final int dur = Math.max(20, Math.min(1000, durationMs));
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        Runnable task = () -> {
            try {
                GestureDescription.StrokeDescription stroke =
                        new GestureDescription.StrokeDescription(path, 0, dur);
                GestureDescription desc = new GestureDescription.Builder()
                        .addStroke(stroke).build();
                boolean dispatched = dispatchGesture(desc,
                        new GestureResultCallback() {
                            @Override
                            public void onCompleted(GestureDescription g) {
                                ok.set(true);
                                latch.countDown();
                            }

                            @Override
                            public void onCancelled(GestureDescription g) {
                                latch.countDown();
                            }
                        }, null);
                if (!dispatched) {
                    logGestureError("gesture rejected by system");
                    latch.countDown();
                }
            } catch (Exception e) {
                logGestureError("gesture error: " + e);
                latch.countDown();
            }
        };
        h.post(task);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return true; // never block the main thread
        }
        try {
            latch.await(dur + 500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ok.get();
    }

    public void tap(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        dispatchStroke(p, 50);
    }

    public void swipe(float x1, float y1, float x2, float y2, int durationMs) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        dispatchStroke(p, durationMs);
    }

    public void drag(Path path, int durationMs) {
        dispatchStroke(path, durationMs);
    }

    private void postMain(Runnable task) {
        Handler h = mainHandler;
        if (h == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) task.run();
        else h.post(task);
    }

    private void resetDragInternal() {
        dragSeq++;
        dragActive = false;
        dragInFlight = false;
        dragReleasePending = false;
        dragStroke = null;
        legacyDragPath = null;
        legacyDragPoints = 0;
        Handler h = mainHandler;
        if (h != null) h.removeCallbacks(dragKeepAlive);
    }

    /**
     * Begin a press-and-hold touch. On API 26+ the stroke is marked
     * willContinue so subsequent moves extend the same pointer without lifting.
     */
    public void startDrag(float x, float y) {
        postMain(() -> {
            if (Build.VERSION.SDK_INT < 26) {
                resetDragInternal();
                dragActive = true;
                dragCurrentX = dragTargetX = x;
                dragCurrentY = dragTargetY = y;
                legacyDragPath = new Path();
                legacyDragPath.moveTo(x, y);
                legacyDragPoints = 0;
                return;
            }
            resetDragInternal();
            dragActive = true;
            dragCurrentX = dragTargetX = x;
            dragCurrentY = dragTargetY = y;
            try {
                Path p = new Path();
                p.moveTo(x, y);
                GestureDescription.StrokeDescription stroke =
                        new GestureDescription.StrokeDescription(
                                p, 0, DRAG_STEP_MS, true);
                dispatchDragGesture(stroke, false);
            } catch (Exception e) {
                logGestureError("drag start error: " + e);
                resetDragInternal();
            }
        });
    }

    public void continueDrag(float x, float y) {
        postMain(() -> {
            if (!dragActive) return;
            dragTargetX = x;
            dragTargetY = y;
            if (Build.VERSION.SDK_INT < 26) {
                if (legacyDragPath != null) {
                    legacyDragPath.lineTo(x, y);
                    legacyDragPoints++;
                }
                dragCurrentX = x;
                dragCurrentY = y;
                return;
            }
            if (!dragInFlight && !dragReleasePending) {
                dispatchNextDragSegment();
            }
        });
    }

    public void endDrag(float x, float y) {
        postMain(() -> {
            if (!dragActive) return;
            dragTargetX = x;
            dragTargetY = y;
            if (Build.VERSION.SDK_INT < 26) {
                Path path = legacyDragPath;
                int points = legacyDragPoints;
                resetDragInternal();
                if (path != null) {
                    if (points > 0) path.lineTo(x, y);
                    dispatchStroke(path, Math.max(40, Math.min(800, points * 12 + 40)));
                }
                return;
            }
            dragReleasePending = true;
            Handler h = mainHandler;
            if (h != null) h.removeCallbacks(dragKeepAlive);
            if (!dragInFlight) dispatchFinalDragStroke();
        });
    }

    private void dispatchDragGesture(GestureDescription.StrokeDescription stroke,
                                     boolean finalStroke) {
        Handler h = mainHandler;
        if (h == null || !dragActive) return;
        final int token = ++dragSeq;
        dragInFlight = true;
        try {
            GestureDescription desc = new GestureDescription.Builder()
                    .addStroke(stroke).build();
            boolean ok = dispatchGesture(desc, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription g) {
                    if (token != dragSeq || !dragActive) return;
                    dragInFlight = false;
                    if (finalStroke) {
                        resetDragInternal();
                        return;
                    }
                    dragStroke = stroke;
                    if (dragReleasePending) {
                        dispatchFinalDragStroke();
                    } else if (dragTargetX != dragCurrentX || dragTargetY != dragCurrentY) {
                        dispatchNextDragSegment();
                    } else {
                        h.removeCallbacks(dragKeepAlive);
                        h.postDelayed(dragKeepAlive, DRAG_KEEPALIVE_MS);
                    }
                }

                @Override
                public void onCancelled(GestureDescription g) {
                    if (token != dragSeq) return;
                    resetDragInternal();
                    logGestureError("drag gesture cancelled");
                }
            }, null);
            if (!ok) {
                resetDragInternal();
                logGestureError("drag gesture rejected by system");
            }
        } catch (Exception e) {
            resetDragInternal();
            logGestureError("drag gesture error: " + e);
        }
    }

    private void dispatchNextDragSegment() {
        if (!dragActive || dragInFlight || dragReleasePending || dragStroke == null) return;
        if (dragTargetX == dragCurrentX && dragTargetY == dragCurrentY) {
            Handler h = mainHandler;
            if (h != null) {
                h.removeCallbacks(dragKeepAlive);
                h.postDelayed(dragKeepAlive, DRAG_KEEPALIVE_MS);
            }
            return;
        }
        try {
            Path p = new Path();
            p.moveTo(dragCurrentX, dragCurrentY);
            p.lineTo(dragTargetX, dragTargetY);
            dragCurrentX = dragTargetX;
            dragCurrentY = dragTargetY;
            GestureDescription.StrokeDescription next =
                    dragStroke.continueStroke(p, 0, DRAG_STEP_MS, true);
            dispatchDragGesture(next, false);
        } catch (Exception e) {
            logGestureError("drag move error: " + e);
            resetDragInternal();
        }
    }

    private void dispatchFinalDragStroke() {
        if (!dragActive || dragInFlight || dragStroke == null) return;
        Handler h = mainHandler;
        if (h != null) h.removeCallbacks(dragKeepAlive);
        try {
            boolean moved = dragTargetX != dragCurrentX || dragTargetY != dragCurrentY;
            Path p = new Path();
            p.moveTo(dragCurrentX, dragCurrentY);
            if (moved) p.lineTo(dragTargetX, dragTargetY);
            dragCurrentX = dragTargetX;
            dragCurrentY = dragTargetY;
            GestureDescription.StrokeDescription last = dragStroke.continueStroke(
                    p, 0, moved ? DRAG_STEP_MS : 1, false);
            dispatchDragGesture(last, true);
        } catch (Exception e) {
            logGestureError("drag end error: " + e);
            resetDragInternal();
        }
    }

    private void runDragKeepAlive() {
        if (!dragActive || dragInFlight || dragReleasePending || dragStroke == null) return;
        if (dragTargetX != dragCurrentX || dragTargetY != dragCurrentY) {
            dispatchNextDragSegment();
            return;
        }
        try {
            Path p = new Path();
            p.moveTo(dragCurrentX, dragCurrentY);
            GestureDescription.StrokeDescription next =
                    dragStroke.continueStroke(p, 0, DRAG_STEP_MS, true);
            dispatchDragGesture(next, false);
        } catch (Exception e) {
            logGestureError("drag keepalive error: " + e);
            resetDragInternal();
        }
    }

    public void globalBack() {
        onMain(() -> performGlobalAction(GLOBAL_ACTION_BACK));
    }

    public void globalHome() {
        onMain(() -> performGlobalAction(GLOBAL_ACTION_HOME));
    }

    public void globalRecents() {
        onMain(() -> performGlobalAction(GLOBAL_ACTION_RECENTS));
    }

    private AccessibilityNodeInfo focusedNode() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focus == null) {
            focus = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
        }
        if (focus != null) focus.refresh();
        return focus;
    }

    private AccessibilityNodeInfo focusedEditable() {
        AccessibilityNodeInfo node = focusedNode();
        AccessibilityNodeInfo cur = node;
        for (int i = 0; cur != null && i < 4; i++) {
            if (cur.isEditable()) {
                // The accessibility cache can lag behind ACTION_SET_TEXT /
                // ACTION_SET_SELECTION; refresh so rapid typing and cursor
                // moves read the current text and selection.
                cur.refresh();
                return cur;
            }
            cur = cur.getParent();
        }
        return null;
    }

    private static String textOf(AccessibilityNodeInfo node) {
        CharSequence cs = node.getText();
        String text = cs == null ? "" : cs.toString();
        if (Build.VERSION.SDK_INT >= 26 && node.isEditable()) {
            CharSequence hint = node.getHintText();
            if (hint != null && hint.length() > 0 && text.contentEquals(hint)) {
                // Some editable views expose the hint through getText() while
                // the field is still empty. Treat that as an empty value.
                int selStart = node.getTextSelectionStart();
                int selEnd = node.getTextSelectionEnd();
                if (selStart <= 0 && selEnd <= 0) return "";
            }
        }
        return text;
    }

    private static int[] selectionOf(AccessibilityNodeInfo node, int len) {
        int start = node.getTextSelectionStart();
        int end = node.getTextSelectionEnd();
        if (start < 0 || start > len) start = len;
        if (end < 0 || end > len) end = len;
        if (start > end) {
            int t = start;
            start = end;
            end = t;
        }
        return new int[] { start, end };
    }

    private boolean setTextAndSelection(AccessibilityNodeInfo node, String text, int cursor) {
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (ok) {
            node.refresh();
            setSelection(node, cursor, cursor);
        }
        return ok;
    }

    private boolean setSelection(AccessibilityNodeInfo node, int start, int end) {
        Bundle args = new Bundle();
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start);
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end);
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args);
    }

    public boolean inputText(String text) {
        Boolean r = onMain(() -> {
            AccessibilityNodeInfo node = focusedEditable();
            if (node == null) return false;
            String old = textOf(node);
            int[] sel = selectionOf(node, old.length());
            String newText = old.substring(0, sel[0]) + text + old.substring(sel[1]);
            boolean ok = setTextAndSelection(node, newText, sel[0] + text.length());
            if (!ok) {
                // Fallback: clipboard paste inserts at the current cursor.
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("RD", text));
                        ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                    }
                } catch (Exception ignored) {}
            }
            return ok;
        });
        return Boolean.TRUE.equals(r);
    }

    public boolean backspace() {
        Boolean r = onMain(() -> {
            AccessibilityNodeInfo node = focusedEditable();
            if (node == null) return false;
            String old = textOf(node);
            int[] sel = selectionOf(node, old.length());
            int start = sel[0], end = sel[1];
            if (start == end) {
                if (start == 0) return true;
                start--;
            }
            String newText = old.substring(0, start) + old.substring(end);
            return setTextAndSelection(node, newText, start);
        });
        return Boolean.TRUE.equals(r);
    }

    public boolean deleteForward() {
        Boolean r = onMain(() -> {
            AccessibilityNodeInfo node = focusedEditable();
            if (node == null) return false;
            String old = textOf(node);
            int[] sel = selectionOf(node, old.length());
            int start = sel[0], end = sel[1];
            if (start == end) {
                if (start >= old.length()) return true;
                end++;
            }
            String newText = old.substring(0, start) + old.substring(end);
            return setTextAndSelection(node, newText, start);
        });
        return Boolean.TRUE.equals(r);
    }

    public boolean sendEnter() {
        Boolean r = onMain(() -> {
            AccessibilityNodeInfo node = focusedNode();
            if (node == null) node = getRootInActiveWindow();
            if (node == null) return false;
            if (Build.VERSION.SDK_INT >= 30) {
                if (node.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
                    return true;
                }
            }
            return false;
        });
        return Boolean.TRUE.equals(r);
    }

    public boolean moveCursor(int keysym) {
        Boolean r = onMain(() -> {
            AccessibilityNodeInfo node = focusedEditable();
            if (node == null) return false;
            String old = textOf(node);
            int len = old.length();
            int[] sel = selectionOf(node, len);
            int start = sel[0], end = sel[1];
            switch (keysym) {
                case 0xFF51: // Left
                    if (start == end) start = Math.max(0, start - 1);
                    return setSelection(node, start, start);
                case 0xFF53: // Right
                    if (start == end) end = Math.min(len, end + 1);
                    return setSelection(node, end, end);
                case 0xFF50: // Home
                    return setSelection(node, 0, 0);
                case 0xFF57: // End
                    return setSelection(node, len, len);
                case 0xFF52: // Up
                case 0xFF54: { // Down
                    if (Build.VERSION.SDK_INT >= 21) {
                        Bundle args = new Bundle();
                        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT,
                                AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE);
                        args.putBoolean(AccessibilityNodeInfo.ACTION_ARGUMENT_EXTEND_SELECTION_BOOLEAN,
                                false);
                        int action = keysym == 0xFF52
                                ? AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY
                                : AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY;
                        return node.performAction(action, args);
                    }
                    return false;
                }
                default:
                    return false;
            }
        });
        return Boolean.TRUE.equals(r);
    }

    public boolean focusNext() {
        Boolean r = onMain(() -> {
            AccessibilityNodeInfo node = focusedNode();
            if (node == null) return false;
            AccessibilityNodeInfo next = node.focusSearch(View.FOCUS_FORWARD);
            return next != null && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        });
        return Boolean.TRUE.equals(r);
    }

    public boolean combo(boolean ctrl, boolean alt, boolean shift, int keysym) {
        if (alt && keysym == 0xFF09) { // Alt+Tab
            globalRecents();
            return true;
        }
        if (alt && keysym == 0xFF51) { // Alt+Left
            globalBack();
            return true;
        }
        if (!ctrl) return false;
        Boolean r = onMain(() -> {
            AccessibilityNodeInfo node = focusedEditable();
            if (node == null) node = focusedNode();
            if (node == null) return false;
            int lower = (keysym >= 'A' && keysym <= 'Z') ? keysym + 32 : keysym;
            switch (lower) {
                case 'a': {
                    String old = textOf(node);
                    return setSelection(node, 0, old.length());
                }
                case 'c':
                    return node.performAction(AccessibilityNodeInfo.ACTION_COPY);
                case 'x':
                    return node.performAction(AccessibilityNodeInfo.ACTION_CUT);
                case 'v':
                    return node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                default:
                    return false;
            }
        });
        return Boolean.TRUE.equals(r);
    }
}
