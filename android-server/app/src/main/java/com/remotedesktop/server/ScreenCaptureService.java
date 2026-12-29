package com.remotedesktop.server;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

import java.util.concurrent.atomic.AtomicBoolean;

/** Foreground service: screen capture + H.264 encoder + UDP server + input. */
public class ScreenCaptureService extends Service {
    private static final String TAG = "Service";
    public static final String ACTION_START = "com.remotedesktop.server.action.START";
    public static final String ACTION_STOP = "com.remotedesktop.server.action.STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_DATA = "result_data";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_FPS = "fps";
    public static final String EXTRA_BITRATE = "bitrate";
    public static final String EXTRA_AUDIO = "audio_enabled";
    public static final String EXTRA_ROOT = "root_mode";

    private static final String CHANNEL_ID = "rd_server_fg";
    private static final String LEGACY_CHANNEL_ID = "rd_server";
    private static final int NOTIF_ID = 1;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cleaningUp = new AtomicBoolean(false);

    private MediaProjectionManager projectionManager;
    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private ScreenEncoder encoder;
    private UdpServer udpServer;
    private AudioCapture audioCapture;
    private InputInjector inputInjector;
    private Thread inputInitThread;
    private Thread statsThread;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean serviceRunning = false;

    private int port = Proto.DEFAULT_PORT;
    private int fps = 30;
    private int bitrateKbps = 4000;
    private boolean audioEnabled = true;
    private boolean rootMode = false;
    private int currentWidth = 1;
    private int currentHeight = 1;
    private int currentDensity = 480;
    private int currentRotation = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            ServerState.log(TAG, "stop requested");
            stopEverything();
            return START_NOT_STICKY;
        }
        if (serviceRunning) {
            ServerState.log(TAG, "already running");
            return START_NOT_STICKY;
        }
        startForegroundCompat();

        if (intent == null) {
            stopEverything();
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent resultData;
        if (Build.VERSION.SDK_INT >= 33) {
            resultData = intent.getParcelableExtra(EXTRA_DATA, Intent.class);
        } else {
            @SuppressWarnings("deprecation")
            Intent tmp = intent.getParcelableExtra(EXTRA_DATA);
            resultData = tmp;
        }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            ServerState.log(TAG, "screen capture permission not granted");
            stopEverything();
            return START_NOT_STICKY;
        }

        port = clamp(intent.getIntExtra(EXTRA_PORT, Proto.DEFAULT_PORT), 1, 65535);
        fps = clamp(intent.getIntExtra(EXTRA_FPS, 30), 5, 60);
        bitrateKbps = clamp(intent.getIntExtra(EXTRA_BITRATE, 4000), 300, 20000);
        audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO, true);
        rootMode = intent.getBooleanExtra(EXTRA_ROOT, false);
        ServerState.port = port;
        ServerState.fps = fps;
        ServerState.bitrateKbps = bitrateKbps;
        ServerState.audioEnabled = audioEnabled;
        ServerState.rootMode = rootMode;
        ServerState.rootStatus = "checking...";
        ServerState.inputMode = "starting...";
        ServerState.running = true;
        ServerState.status = "STARTING...";
        ServerState.resetRuntimeStats();
        ServerState.clearLogs();
        ServerState.log(TAG, "starting server on UDP " + port + " @" + fps
                + "fps " + bitrateKbps + "kbps");

        try {
            acquireWakeLock();
            cleaningUp.set(false);
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData);
            if (mediaProjection == null) {
                ServerState.log(TAG, "getMediaProjection returned null");
                stopEverything();
                return START_NOT_STICKY;
            }
            mediaProjection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    ServerState.log(TAG, "MediaProjection stopped");
                    mainHandler.post(() -> stopEverything());
                }
            }, mainHandler);

            readDisplayInfo();
            currentRotation = getDisplayRotation();

            inputInjector = new InputInjector();
            inputInjector.setDisplay(currentWidth, currentHeight, currentRotation);
            inputInitThread = new Thread(() -> {
                InputInjector inj = inputInjector;
                if (inj != null) inj.init(rootMode);
            }, "InputInit");
            inputInitThread.setDaemon(true);
            inputInitThread.start();

            udpServer = new UdpServer(port);
            udpServer.setKeyframeRequester(() -> {
                ScreenEncoder enc = encoder;
                if (enc != null) enc.requestKeyframe();
            });
            udpServer.setInputSink(new UdpServer.InputSink() {
                @Override
                public void onMouseMove(int x, int y) {
                    InputInjector inj = inputInjector;
                    if (inj != null) inj.onMouseMove(x, y);
                }

                @Override
                public void onMouseButton(int x, int y, int button, boolean pressed) {
                    InputInjector inj = inputInjector;
                    if (inj != null) inj.onMouseButton(x, y, button, pressed);
                }

                @Override
                public void onMouseScroll(int x, int y, int dx, int dy) {
                    InputInjector inj = inputInjector;
                    if (inj != null) inj.onMouseScroll(x, y, dx, dy);
                }

                @Override
                public void onKeyboard(int keysym, boolean pressed) {
                    InputInjector inj = inputInjector;
                    if (inj != null) inj.onKeyboard(keysym, pressed);
                }
            });

            encoder = new ScreenEncoder(currentWidth, currentHeight, currentDensity,
                    fps, bitrateKbps, (data, keyframe, frameId) -> {
                        UdpServer s = udpServer;
                        if (s != null) s.broadcastFrame(data, keyframe, frameId);
                    });
            encoder.start();
            Surface inputSurface = encoder.getInputSurface();
            if (inputSurface == null) {
                throw new IllegalStateException("encoder input surface is null");
            }
            virtualDisplay = mediaProjection.createVirtualDisplay("Tela-Server",
                    currentWidth, currentHeight, currentDensity,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface, null, null);
            if (virtualDisplay == null) {
                throw new IllegalStateException("createVirtualDisplay failed");
            }

            udpServer.start();
            encoder.requestKeyframe();

            if (audioEnabled) {
                if (Build.VERSION.SDK_INT < 29) {
                    ServerState.log(TAG, "audio relay requires Android 10+; video only");
                } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    ServerState.log(TAG, "audio relay enabled but RECORD_AUDIO permission missing");
                } else {
                    AudioCapture ac = new AudioCapture(mediaProjection, (pcm, len) -> {
                        UdpServer s = udpServer;
                        if (s != null) s.broadcastAudio(pcm, len);
                    });
                    if (ac.start()) {
                        audioCapture = ac;
                    } else {
                        ac.stop();
                    }
                }
            } else {
                ServerState.log(TAG, "audio relay disabled");
            }
            ServerState.audioActive = audioCapture != null;

            serviceRunning = true;
            ServerState.running = true;
            ServerState.status = "LISTENING";
            ServerState.width = currentWidth;
            ServerState.height = currentHeight;
            ServerState.log(TAG, "capture " + currentWidth + "x" + currentHeight
                    + " rotation=" + currentRotation + " dpi=" + currentDensity);

            displayListener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {}
                @Override public void onDisplayRemoved(int displayId) {}
                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        mainHandler.removeCallbacks(displayCheck);
                        mainHandler.postDelayed(displayCheck, 120);
                    }
                }
            };
            displayManager.registerDisplayListener(displayListener, mainHandler);
            startStatsThread();
            updateNotification();
        } catch (Exception e) {
            ServerState.log(TAG, "start failed: " + e);
            stopEverything();
        }
        return START_NOT_STICKY;
    }

    private final Runnable displayCheck = new Runnable() {
        @Override
        public void run() {
            checkDisplayChange();
        }
    };

    private void readDisplayInfo() {
        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        currentWidth = makeEven(dm.widthPixels);
        currentHeight = makeEven(dm.heightPixels);
        currentDensity = dm.densityDpi;
        currentRotation = display.getRotation();
    }

    private int getDisplayRotation() {
        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        return display != null ? display.getRotation() : 0;
    }

    private void checkDisplayChange() {
        if (!serviceRunning || cleaningUp.get()) return;
        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return;
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        int w = makeEven(dm.widthPixels);
        int h = makeEven(dm.heightPixels);
        int rot = display.getRotation();
        int dpi = dm.densityDpi;
        if (w == currentWidth && h == currentHeight && rot == currentRotation) return;

        ServerState.log(TAG, "display change " + currentWidth + "x" + currentHeight
                + " rot " + currentRotation + " -> " + w + "x" + h + " rot " + rot);
        currentWidth = w;
        currentHeight = h;
        currentRotation = rot;
        currentDensity = dpi;
        InputInjector inj = inputInjector;
        if (inj != null) inj.setDisplay(w, h, rot);
        try {
            if (virtualDisplay != null) virtualDisplay.setSurface(null);
            Surface newSurface = encoder != null ? encoder.restart(w, h, dpi) : null;
            if (virtualDisplay != null) {
                virtualDisplay.resize(w, h, dpi);
                if (newSurface != null) virtualDisplay.setSurface(newSurface);
            }
            if (encoder != null) encoder.requestKeyframe();
            ServerState.width = w;
            ServerState.height = h;
        } catch (Exception e) {
            ServerState.log(TAG, "display restart failed: " + e);
        }
    }

    private void startStatsThread() {
        statsThread = new Thread(() -> {
            long lastFrames = 0;
            long lastBytes = 0;
            long startedNanos = System.nanoTime();
            long lastNanos = startedNanos;
            while (serviceRunning) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
                if (!serviceRunning) break;
                long now = System.nanoTime();
                double dt = (now - lastNanos) / 1_000_000_000.0;
                ScreenEncoder enc = encoder;
                UdpServer srv = udpServer;
                long frames = enc != null ? enc.getFramesEncoded() : 0;
                long bytes = srv != null ? srv.getBytesSent() : 0;
                if (now - startedNanos >= 2_000_000_000L && dt > 0) {
                    ServerState.actualFps = (frames - lastFrames) / dt;
                    ServerState.actualMbps = (bytes - lastBytes) * 8.0 / dt / 1_000_000.0;
                }
                lastFrames = frames;
                lastBytes = bytes;
                lastNanos = now;
                ServerState.framesEncoded = frames;
                ServerState.keyframesEncoded = enc != null ? enc.getKeyframesEncoded() : 0;
                ServerState.fragmentsSent = srv != null ? srv.getFragmentsSent() : 0;
                ServerState.bytesSent = bytes;
                ServerState.clients = srv != null ? srv.getClientCount() : 0;
                ServerState.audioActive = audioCapture != null && audioCapture.isActive();
                ServerState.audioFrames = srv != null ? srv.getAudioFramesSent() : 0;
                ServerState.width = currentWidth;
                ServerState.height = currentHeight;
                ServerState.status = ServerState.clients > 0 ? "STREAMING" : "LISTENING";
            }
        }, "ServerStats");
        statsThread.setDaemon(true);
        statsThread.start();
    }

    private void stopEverything() {
        if (!cleaningUp.compareAndSet(false, true)) return;
        boolean wasRunning = serviceRunning;
        serviceRunning = false;
        ServerState.running = false;
        ServerState.status = "STOPPED";
        if (displayListener != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Exception ignored) {}
            displayListener = null;
        }
        mainHandler.removeCallbacks(displayCheck);
        if (audioCapture != null) {
            try { audioCapture.stop(); } catch (Exception ignored) {}
            audioCapture = null;
        }
        ServerState.audioActive = false;
        Thread st = statsThread;
        statsThread = null;
        if (st != null) {
            st.interrupt();
            try { st.join(500); } catch (InterruptedException ignored) {}
        }
        if (virtualDisplay != null) {
            try { virtualDisplay.setSurface(null); } catch (Exception ignored) {}
            try { virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) {}
            encoder = null;
        }
        if (udpServer != null) {
            try { udpServer.stop(); } catch (Exception ignored) {}
            udpServer = null;
        }
        if (inputInjector != null) {
            try { inputInjector.close(); } catch (Exception ignored) {}
            inputInjector = null;
        }
        if (mediaProjection != null) {
            try { mediaProjection.stop(); } catch (Exception ignored) {}
            mediaProjection = null;
        }
        releaseWakeLock();
        ServerState.clients = 0;
        ServerState.actualFps = 0.0;
        ServerState.actualMbps = 0.0;
        ServerState.audioFrames = 0;
        if (wasRunning) ServerState.log(TAG, "server stopped");
        try { stopForeground(true); } catch (Exception ignored) {}
        stopSelf();
    }

    private void acquireWakeLock() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Tela:server");
            wakeLock.setReferenceCounted(false);
        }
        wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null) {
            try { if (wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Tela Server",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("Tela screen streaming server (foreground service)");
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
            // Older builds used a silent (IMPORTANCE_LOW) channel which placed
            // the persistent foreground notification in the collapsed "Silent"
            // section. Remove it so the service notification is visible.
            nm.deleteNotificationChannel(LEGACY_CHANNEL_ID);
        }
    }

    private Notification buildNotification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            @SuppressWarnings("deprecation")
            Notification.Builder tmp = new Notification.Builder(this);
            b = tmp;
        }
        b.setSmallIcon(android.R.drawable.stat_sys_upload);
        b.setContentTitle("Tela Server");
        b.setContentText("Streaming " + (audioEnabled ? "screen + audio" : "screen")
                + " on UDP " + port);
        b.setOngoing(true);
        b.setOnlyAlertOnce(true);
        b.setCategory(Notification.CATEGORY_SERVICE);
        b.setVisibility(Notification.VISIBILITY_PUBLIC);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        b.setContentIntent(PendingIntent.getActivity(this, 0, openIntent, piFlags));
        Intent stopIntent = new Intent(this, ScreenCaptureService.class);
        stopIntent.setAction(ACTION_STOP);
        b.addAction(android.R.drawable.ic_media_pause, "STOP",
                PendingIntent.getService(this, 1, stopIntent, piFlags));
        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    private void startForegroundCompat() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    @Override
    public void onDestroy() {
        ServerState.log(TAG, "service destroyed");
        stopEverything();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static int makeEven(int v) {
        return (v & ~1) > 0 ? (v & ~1) : 2;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
