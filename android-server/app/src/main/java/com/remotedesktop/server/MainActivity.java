package com.remotedesktop.server;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MainActivity extends AppCompatActivity {
    private static final int REQ_PROJECTION = 1001;
    private static final int REQ_NOTIFICATIONS = 1002;
    private static final int REQ_RECORD_AUDIO = 1003;

    private TextView statusText;
    private TextView infoText;
    private TextView logText;
    private ScrollView logScroll;
    private EditText portInput;
    private EditText fpsInput;
    private EditText bitrateInput;
    private CheckBox audioCheck;
    private CheckBox rootCheck;
    private TextView a11yStatusText;
    private Button a11yBtn;
    private Button startBtn;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private String lastLogText = "";
    private int lastPort = Proto.DEFAULT_PORT;
    private int lastFps = 30;
    private int lastBitrate = 4000;
    private boolean lastAudio = true;
    private boolean lastRoot = false;

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            updateUi();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        infoText = findViewById(R.id.infoText);
        logText = findViewById(R.id.logText);
        logScroll = findViewById(R.id.logScroll);
        portInput = findViewById(R.id.portInput);
        fpsInput = findViewById(R.id.fpsInput);
        bitrateInput = findViewById(R.id.bitrateInput);
        audioCheck = findViewById(R.id.audioCheck);
        rootCheck = findViewById(R.id.rootCheck);
        a11yStatusText = findViewById(R.id.a11yStatusText);
        a11yBtn = findViewById(R.id.a11yBtn);
        startBtn = findViewById(R.id.startBtn);

        portInput.setText(String.valueOf(ServerState.port));
        fpsInput.setText(String.valueOf(ServerState.fps));
        bitrateInput.setText(String.valueOf(ServerState.bitrateKbps));
        audioCheck.setChecked(ServerState.audioEnabled);
        rootCheck.setChecked(ServerState.rootMode);

        startBtn.setOnClickListener(v -> {
            if (ServerState.running) onStopClicked();
            else onStartClicked();
        });
        a11yBtn.setOnClickListener(v -> openAccessibilitySettings());

        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[] { Manifest.permission.POST_NOTIFICATIONS },
                    REQ_NOTIFICATIONS);
        }
        updateUi();
        handler.post(updater);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(updater);
        super.onDestroy();
    }

    private void onStartClicked() {
        if (ServerState.running) {
            Toast.makeText(this, "Server already running", Toast.LENGTH_SHORT).show();
            return;
        }
        int port = parseInt(portInput.getText().toString(), Proto.DEFAULT_PORT);
        int fps = parseInt(fpsInput.getText().toString(), 30);
        int bitrate = parseInt(bitrateInput.getText().toString(), 4000);
        port = clamp(port, 1, 65535);
        fps = clamp(fps, 5, 60);
        bitrate = clamp(bitrate, 300, 20000);
        portInput.setText(String.valueOf(port));
        fpsInput.setText(String.valueOf(fps));
        bitrateInput.setText(String.valueOf(bitrate));
        lastPort = port;
        lastFps = fps;
        lastBitrate = bitrate;
        lastAudio = audioCheck.isChecked();
        lastRoot = rootCheck.isChecked();
        ServerState.rootMode = lastRoot;
        if (!lastRoot && !RemoteAccessibilityService.isEnabled(this)) {
            Toast.makeText(this,
                    "Non-root input: enable Tela Server accessibility service for control",
                    Toast.LENGTH_LONG).show();
        }

        if (lastAudio && Build.VERSION.SDK_INT >= 29
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[] { Manifest.permission.RECORD_AUDIO },
                    REQ_RECORD_AUDIO);
            return;
        }
        launchProjection();
    }

    private void launchProjection() {
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "MediaProjection unavailable", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent captureIntent;
        if (Build.VERSION.SDK_INT >= 34) {
            // Ask for the whole default display explicitly. Without this,
            // Android 15's consent dialog offers "single app" sharing, which
            // would only capture one app instead of the full screen.
            captureIntent = mpm.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            captureIntent = mpm.createScreenCaptureIntent();
        }
        startActivityForResult(captureIntent, REQ_PROJECTION);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_RECORD_AUDIO) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            Toast.makeText(this, "Audio permission denied - starting video only",
                    Toast.LENGTH_SHORT).show();
            lastAudio = false;
            audioCheck.setChecked(false);
        }
        launchProjection();
    }

    private void onStopClicked() {
        Intent svc = new Intent(this, ScreenCaptureService.class);
        svc.setAction(ScreenCaptureService.ACTION_STOP);
        startService(svc);
    }

    private boolean isRestrictedSettingsBlocked() {
        if (Build.VERSION.SDK_INT < 33) return false;
        try {
            AppOpsManager aom = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            int mode = aom.checkOpNoThrow("android:access_restricted_settings",
                    android.os.Process.myUid(), getPackageName());
            return mode != AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    private void openAccessibilitySettings() {
        try {
            if (isRestrictedSettingsBlocked()) {
                Toast.makeText(this,
                        "If the service stays off: App info > Tela Server > Allow restricted settings",
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this,
                        "Enable \"Tela Server input\" under Installed services",
                        Toast.LENGTH_LONG).show();
            }
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Unable to open accessibility settings",
                    Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode != Activity.RESULT_OK || data == null) {
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent svc = new Intent(this, ScreenCaptureService.class);
        svc.setAction(ScreenCaptureService.ACTION_START);
        svc.putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode);
        svc.putExtra(ScreenCaptureService.EXTRA_DATA, data);
        svc.putExtra(ScreenCaptureService.EXTRA_PORT, lastPort);
        svc.putExtra(ScreenCaptureService.EXTRA_FPS, lastFps);
        svc.putExtra(ScreenCaptureService.EXTRA_BITRATE, lastBitrate);
        svc.putExtra(ScreenCaptureService.EXTRA_AUDIO, lastAudio);
        svc.putExtra(ScreenCaptureService.EXTRA_ROOT, lastRoot);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    private void updateUi() {
        boolean running = ServerState.running;
        statusText.setText(ServerState.status);
        statusText.setTextColor(running ? 0xFF4CAF50 : 0xFFFF5252);
        startBtn.setText(running ? R.string.stop_server : R.string.start_server);
        portInput.setEnabled(!running);
        fpsInput.setEnabled(!running);
        bitrateInput.setEnabled(!running);
        audioCheck.setEnabled(!running && Build.VERSION.SDK_INT >= 29);
        rootCheck.setEnabled(!running);
        boolean a11yEnabled = RemoteAccessibilityService.isEnabled(this);
        boolean a11yConnected = RemoteAccessibilityService.getInstance() != null;
        boolean a11yBlocked = a11yEnabled && !a11yConnected && isRestrictedSettingsBlocked();
        if (a11yBlocked) {
            a11yStatusText.setText("Accessibility: blocked - allow restricted settings");
        } else {
            a11yStatusText.setText("Accessibility: " + (a11yEnabled ? "ON" : "OFF")
                    + (a11yEnabled && !a11yConnected ? " (connecting...)" : ""));
        }
        a11yStatusText.setTextColor(a11yEnabled && !a11yBlocked ? 0xFF4CAF50 : 0xFFFFB74D);
        a11yBtn.setText(a11yEnabled ? R.string.accessibility_settings
                : R.string.enable_accessibility);

        StringBuilder info = new StringBuilder();
        info.append("Root: ").append(ServerState.rootStatus).append('\n');
        info.append("Input: ").append(ServerState.inputMode)
                .append("  |  Accessibility: ").append(a11yEnabled ? "ON" : "OFF")
                .append('\n');
        info.append("UDP port: ").append(ServerState.port)
                .append("  |  ").append(ServerState.fps).append(" fps  ")
                .append(ServerState.bitrateKbps).append(" kbps\n");
        info.append("Capture: ").append(ServerState.width).append('x')
                .append(ServerState.height)
                .append("  |  Clients: ").append(ServerState.clients).append('\n');
        info.append(String.format(java.util.Locale.US,
                "Encoder: %.1f fps  %.2f Mbps  |  Frames: %d (IDR %d)\n",
                ServerState.actualFps, ServerState.actualMbps,
                ServerState.framesEncoded, ServerState.keyframesEncoded));
        if (!ServerState.audioEnabled) {
            info.append("Audio: OFF\n");
        } else if (Build.VERSION.SDK_INT < 29) {
            info.append("Audio: unsupported (Android 10+)\n");
        } else {
            info.append("Audio: ").append(ServerState.audioActive ? "ON" : "not active")
                    .append("  |  48kHz stereo  |  Frames: ")
                    .append(ServerState.audioFrames).append('\n');
        }
        info.append("Sent: ").append(ServerState.fragmentsSent).append(" fragments  ")
                .append(String.format(java.util.Locale.US, "%.2f MB\n",
                        ServerState.bytesSent / (1024.0 * 1024.0)));
        List<String> ips = localIpv4Addresses();
        info.append("Local IP: ").append(ips.isEmpty() ? "-" : String.join(", ", ips));
        infoText.setText(info.toString());

        String logs = ServerState.getLogText();
        if (!logs.equals(lastLogText)) {
            lastLogText = logs;
            logText.setText(logs);
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private static List<String> localIpv4Addresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !out.contains(ip)) out.add(ip);
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
