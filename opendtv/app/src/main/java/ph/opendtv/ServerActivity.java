package ph.opendtv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Enumeration;

import ph.opendtv.server.NetworkTvServerService;

/** Simple control screen for the network TV server. */
public final class ServerActivity extends AppCompatActivity {
    private static final String PREFS = "opendtv_prefs";
    private static final String PREF_SERVER_AUTOSTART = "network_server_auto_start";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView statusText;
    private TextView addressText;
    private Switch autoStartSwitch;
    private Button powerButton;
    private volatile boolean serverRunning;
    private volatile long lastStatusAt;
    private boolean restartAfterScan;
    private boolean statusReceiverRegistered;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            serverRunning = intent.getBooleanExtra("listening", false);
            lastStatusAt = System.currentTimeMillis();
            int readyTuners = intent.getIntExtra("readyTuners", 0);
            String message = intent.getStringExtra("message");
            statusText.setText(message + "\nReady tuners: " + readyTuners);
            powerButton.setText(serverRunning ? "Stop server" : "Start server");
        }
    };

    private final Runnable refreshStatus = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            if (serverRunning && System.currentTimeMillis() - lastStatusAt > 6000) {
                serverRunning = false;
                statusText.setText("Server is not responding.");
                powerButton.setText("Start server");
            } else if (!serverRunning && !autoStartEnabled()
                    && System.currentTimeMillis() - lastStatusAt > 6000) {
                statusText.setText("Server is stopped.");
                powerButton.setText("Start server");
            }
            ui.postDelayed(this, 2500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("OpenDTV TV server");
        setContentView(createContent());
        autoStartSwitch.setChecked(autoStartEnabled());
        autoStartSwitch.setOnCheckedChangeListener((button, checked) -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(PREF_SERVER_AUTOSTART, checked).apply();
            if (checked) startServer();
            else stopServer();
        });
        updateAddress();
        if (autoStartEnabled()) startServer();
        else statusText.setText("Server is stopped.");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!statusReceiverRegistered) {
            ContextCompat.registerReceiver(this, statusReceiver,
                    new IntentFilter(NetworkTvServerService.ACTION_STATUS), ContextCompat.RECEIVER_NOT_EXPORTED);
            statusReceiverRegistered = true;
        }
        lastStatusAt = System.currentTimeMillis();
        if (autoStartEnabled()) statusText.setText("Starting server…");
        else if (!restartAfterScan) statusText.setText("Checking server status…");
        if (restartAfterScan || autoStartEnabled()) {
            restartAfterScan = false;
            startServer();
        }
        ui.removeCallbacks(refreshStatus);
        ui.post(refreshStatus);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refreshStatus);
        if (statusReceiverRegistered) {
            unregisterReceiver(statusReceiver);
            statusReceiverRegistered = false;
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
    }

    private LinearLayout createContent() {
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("OpenDTV network TV server");
        title.setTextSize(24);
        content.addView(title);

        statusText = new TextView(this);
        statusText.setText("Starting server status…");
        statusText.setTextSize(18);
        statusText.setPadding(0, pad, 0, pad);
        content.addView(statusText);

        addressText = new TextView(this);
        addressText.setTextSize(16);
        content.addView(addressText);

        autoStartSwitch = new Switch(this);
        autoStartSwitch.setText("Start server automatically when OpenDTV opens");
        LinearLayout.LayoutParams switchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        switchParams.topMargin = pad;
        content.addView(autoStartSwitch, switchParams);

        powerButton = new Button(this);
        powerButton.setText("Start server");
        powerButton.setOnClickListener(v -> {
            if (serverRunning) stopServer();
            else startServer();
        });
        content.addView(powerButton);

        Button openStatus = new Button(this);
        openStatus.setText("Open server status page");
        openStatus.setOnClickListener(v ->
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:"
                        + NetworkTvServerService.PORT + "/"))));
        content.addView(openStatus);

        Button scan = new Button(this);
        scan.setText("Scan channels");
        scan.setOnClickListener(v -> openChannelScanner());
        content.addView(scan);

        TextView help = new TextView(this);
        help.setText("Scan channels once before connecting a TV client. Each live stream uses one GMA Now tuner. "
                + "Use the status page to get the M3U playlist, XMLTV guide, and signal messages. "
                + "The server is available only on your local network and has no password.");
        help.setPadding(0, pad, 0, 0);
        content.addView(help);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        return wrap(scroll);
    }

    private LinearLayout wrap(ScrollView scroll) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    private boolean autoStartEnabled() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_SERVER_AUTOSTART, false);
    }

    private void startServer() {
        serverRunning = true;
        lastStatusAt = System.currentTimeMillis();
        try {
            Intent service = new Intent(this, NetworkTvServerService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
            else startService(service);
            statusText.setText("Starting server…");
        } catch (RuntimeException e) {
            serverRunning = false;
            statusText.setText("Could not start the server: " + e.getMessage());
        }
    }

    private void stopServer() {
        stopService(new Intent(this, NetworkTvServerService.class));
        serverRunning = false;
        if (powerButton != null) powerButton.setText("Start server");
        if (statusText != null) statusText.setText("Server is stopped.");
    }

    private void openChannelScanner() {
        restartAfterScan = serverRunning || autoStartEnabled();
        stopService(new Intent(this, NetworkTvServerService.class));
        Intent scan = new Intent(this, MainActivity.class);
        scan.putExtra(MainActivity.EXTRA_SCAN_ONLY, true);
        startActivity(scan);
    }

    private void updateAddress() {
        String ip = localIpv4Address();
        addressText.setText(ip.isEmpty()
                ? "Server address: connect this device to Wi-Fi."
                : "Server address: http://" + ip + ":" + NetworkTvServerService.PORT + "/");
    }

    private static String localIpv4Address() {
        String fallback = "";
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface networkInterface : Collections.list(interfaces)) {
                if (!networkInterface.isUp()) continue;
                for (java.net.InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()
                            && !address.isLinkLocalAddress()) {
                        String host = address.getHostAddress();
                        String name = networkInterface.getName().toLowerCase(java.util.Locale.ROOT);
                        if (name.startsWith("wlan") || name.startsWith("wifi")
                                || name.startsWith("eth") || name.startsWith("en")) return host;
                        if (fallback.isEmpty()) fallback = host;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }
}
