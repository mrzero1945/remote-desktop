package com.remotedesktop.server;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Shared, thread-safe status/log state between the service and activity. */
public final class ServerState {
    private static final int MAX_LOGS = 300;
    private static final ArrayDeque<String> LOGS = new ArrayDeque<>();
    private static final Object LOG_LOCK = new Object();
    private static final SimpleDateFormat TIME_FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    public static volatile boolean running;
    public static volatile String status = "STOPPED";
    public static volatile String info = "Root: checking...";
    public static volatile int port = Proto.DEFAULT_PORT;
    public static volatile int fps = 30;
    public static volatile int bitrateKbps = 4000;
    public static volatile int clients = 0;
    public static volatile int width = 0;
    public static volatile int height = 0;
    public static volatile double actualFps = 0.0;
    public static volatile double actualMbps = 0.0;
    public static volatile long framesEncoded = 0;
    public static volatile long keyframesEncoded = 0;
    public static volatile long fragmentsSent = 0;
    public static volatile long bytesSent = 0;
    public static volatile boolean audioEnabled = true;
    public static volatile boolean audioActive = false;
    public static volatile long audioFrames = 0;
    public static volatile String rootStatus = "checking...";
    public static volatile String accessibilityStatus = "OFF";
    public static volatile String inputMode = "checking...";
    public static volatile boolean rootMode = false;

    private ServerState() {}

    public static void log(String tag, String message) {
        String line = TIME_FMT.format(new Date()) + " [" + tag + "] " + message;
        synchronized (LOG_LOCK) {
            LOGS.addLast(line);
            while (LOGS.size() > MAX_LOGS) LOGS.removeFirst();
        }
    }

    public static String getLogText() {
        synchronized (LOG_LOCK) {
            StringBuilder sb = new StringBuilder();
            for (String line : LOGS) sb.append(line).append('\n');
            return sb.toString();
        }
    }

    public static void clearLogs() {
        synchronized (LOG_LOCK) {
            LOGS.clear();
        }
    }

    public static void resetRuntimeStats() {
        clients = 0;
        actualFps = 0.0;
        actualMbps = 0.0;
        framesEncoded = 0;
        keyframesEncoded = 0;
        fragmentsSent = 0;
        bytesSent = 0;
        audioActive = false;
        audioFrames = 0;
    }
}
