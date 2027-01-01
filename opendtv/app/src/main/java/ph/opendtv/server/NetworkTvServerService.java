package ph.opendtv.server;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Base64;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import ph.opendtv.source.SignalStatus;
import ph.opendtv.source.TsSource;
import ph.opendtv.source.UsbTunerSource;
import ph.opendtv.ts.EpgEvent;
import ph.opendtv.ts.PacketSink;
import ph.opendtv.ts.ServiceFilter;
import ph.opendtv.ts.ServiceInfo;
import ph.opendtv.ts.TsDemux;
import ph.opendtv.ts.TsPipe;

/**
 * Small LAN TV server: M3U channel list, XMLTV EPG, and MPEG-TS over HTTP.
 * Each live stream reserves one USB tuner. The service deliberately stays up with no tuner attached,
 * so its status page can explain the problem and USB attach can recover an interrupted stream.
 */
public final class NetworkTvServerService extends Service {
    private static final String TAG = "OpenDTV-Server";
    public static final String ACTION_USB_PERMISSION = "ph.opendtv.server.USB_PERMISSION";
    public static final String ACTION_STATUS = "ph.opendtv.server.STATUS";
    public static final int PORT = 9981;
    private static final int NOTIFICATION_ID = 28;
    private static final String CHANNEL_ID = "network_tv_server";
    private static final String PREFS = "opendtv_prefs";
    private static final String PREF_CHANNELS = "saved_channels";
    private static final String PREF_EPG = "saved_epg";
    private static final String PREF_SCAN_SCHEDULE_ENABLED = "network_scan_schedule_enabled";
    private static final String PREF_SCAN_SCHEDULE_TIME = "network_scan_schedule_time";
    private static final String PREF_SCAN_SCHEDULE_FREQUENCY = "network_scan_schedule_frequency";
    private static final String PREF_SCAN_SCHEDULE_WEEKDAY = "network_scan_schedule_weekday";
    private static final String PREF_SCAN_SCHEDULE_MONTHDAY = "network_scan_schedule_monthday";
    private static final String PREF_SCAN_LAST_RUN_DATE = "network_scan_last_run_date";
    private static final int MAX_SAVED_EPG_EVENTS = 1000;

    private final Object tunerLock = new Object();
    private final Object scanLock = new Object();
    private final Map<String, TunerNode> tuners = new HashMap<>();
    private final Set<String> permissionPending = new HashSet<>();
    private final Set<String> permissionDenied = new HashSet<>();
    private final Set<Socket> clients = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<StreamSession> sessions = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final ExecutorService clientWorkers = Executors.newFixedThreadPool(32);
    private final ExecutorService tunerWorkers = Executors.newCachedThreadPool();
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean stopping;
    private volatile boolean serverListening;
    private volatile boolean scanRunning;
    private volatile boolean scanCancelRequested;
    private volatile ServerSocket serverSocket;
    private volatile String lastStatus = "Waiting for tuner.";
    private volatile String scanStatus = "No scan has run yet.";
    private volatile long lastScheduleCheckAt;
    private UsbManager usbManager;
    private BroadcastReceiver usbReceiver;
    private BroadcastReceiver permissionReceiver;

    private static final class Channel {
        final int frequencyKhz;
        final int serviceId;
        final String name;
        final String provider;
        final String virtualNumber;

        Channel(int frequencyKhz, int serviceId, String name, String provider, String virtualNumber) {
            this.frequencyKhz = frequencyKhz;
            this.serviceId = serviceId;
            this.name = name;
            this.provider = provider;
            this.virtualNumber = virtualNumber;
        }

        String key() {
            return serviceId + "-" + frequencyKhz;
        }
    }

    private static final class TunerNode {
        final UsbDevice device;
        final UsbTunerSource source;
        final Object operationLock = new Object();
        volatile TsDemux demux = new TsDemux();
        volatile boolean initializing = true;
        volatile boolean ready;
        volatile boolean scanning;
        volatile boolean streamSetup;
        volatile int frequencyKhz = -1;
        volatile String error = "";
        volatile MultiplexPacketRouter router;
        final Set<StreamSession> streams = new HashSet<>();

        TunerNode(UsbDevice device, UsbTunerSource source) {
            this.device = device;
            this.source = source;
        }
    }

    private static final class StreamSession {
        final Channel channel;
        volatile TunerNode tuner;
        volatile TsPipe pipe = new TsPipe(2 * 1024 * 1024);
        volatile String status = "Waiting for tuner.";
        volatile boolean closed;

        StreamSession(Channel channel) {
            this.channel = channel;
        }

        void tunerLost(TunerNode lost) {
            if (tuner == lost) {
                tuner = null;
                status = "Tuner disconnected; waiting to reconnect.";
                pipe.close();
            }
        }

    }

    @Override
    public void onCreate() {
        super.onCreate();
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        registerUsbReceivers();
        createNotificationChannel();
        startHttpServer();
        monitor.scheduleWithFixedDelay(() -> {
            try {
                discoverTuners();
                checkScheduledScan();
            } catch (RuntimeException e) {
                lastStatus = "Server monitor failed: " + e.getMessage();
                Log.e(TAG, lastStatus, e);
                publishStatus();
            }
        }, 0, 2, TimeUnit.SECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION_ID, buildNotification());
        publishStatus();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        scanCancelRequested = true;
        serverListening = false;
        lastStatus = "Server is stopped.";
        publishStatus();
        if (usbReceiver != null) unregisterReceiver(usbReceiver);
        if (permissionReceiver != null) unregisterReceiver(permissionReceiver);
        ServerSocket server = serverSocket;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        for (Socket client : clients) {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
        for (StreamSession session : sessions) closeSession(session);
        List<TunerNode> active;
        synchronized (tunerLock) {
            active = new ArrayList<>(tuners.values());
            tuners.clear();
        }
        for (TunerNode node : active) {
            synchronized (node.operationLock) {
                node.source.stop();
            }
        }
        monitor.shutdownNow();
        tunerWorkers.shutdownNow();
        clientWorkers.shutdownNow();
        super.onDestroy();
    }

    private void registerUsbReceivers() {
        usbReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                discoverTuners();
            }
        };
        IntentFilter usbFilter = new IntentFilter();
        usbFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        usbFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        ContextCompat.registerReceiver(this, usbReceiver, usbFilter, ContextCompat.RECEIVER_EXPORTED);

        permissionReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                UsbDevice device = usbDeviceExtra(intent);
                if (device == null) return;
                synchronized (tunerLock) {
                    permissionPending.remove(device.getDeviceName());
                }
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        && usbManager.hasPermission(device)) {
                    synchronized (tunerLock) {
                        permissionDenied.remove(device.getDeviceName());
                    }
                    startTuner(device);
                } else {
                    synchronized (tunerLock) {
                        permissionDenied.add(device.getDeviceName());
                    }
                    lastStatus = "USB permission was not granted for the GMA Now tuner.";
                }
            }
        };
        ContextCompat.registerReceiver(this, permissionReceiver,
                new IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private static UsbDevice usbDeviceExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        //noinspection deprecation
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private void discoverTuners() {
        if (stopping || usbManager == null) return;
        Map<String, UsbDevice> connected = new HashMap<>();
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            if (device.getVendorId() == UsbTunerSource.VID && device.getProductId() == UsbTunerSource.PID) {
                connected.put(device.getDeviceName(), device);
            }
        }

        List<TunerNode> detached = new ArrayList<>();
        synchronized (tunerLock) {
            for (String name : new ArrayList<>(permissionPending)) {
                if (!connected.containsKey(name)) permissionPending.remove(name);
            }
            for (String name : new ArrayList<>(permissionDenied)) {
                if (!connected.containsKey(name)) permissionDenied.remove(name);
            }
            for (String name : new ArrayList<>(tuners.keySet())) {
                TunerNode node = tuners.get(name);
                if (!connected.containsKey(name) || (!node.initializing && !node.source.isReady())) {
                    tuners.remove(name);
                    detached.add(node);
                }
            }
        }
        for (TunerNode node : detached) removeTuner(node);

        for (UsbDevice device : connected.values()) {
            synchronized (tunerLock) {
                if (tuners.containsKey(device.getDeviceName())
                        || permissionPending.contains(device.getDeviceName())
                        || permissionDenied.contains(device.getDeviceName())) continue;
                if (!usbManager.hasPermission(device)) {
                    if (!permissionPending.isEmpty()) continue;
                    permissionPending.add(device.getDeviceName());
                    requestUsbPermission(device);
                    continue;
                }
            }
            startTuner(device);
        }
        updateIdleStatus(connected.size());
    }

    private void requestUsbPermission(UsbDevice device) {
        int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
        PendingIntent pending = PendingIntent.getBroadcast(this, device.getDeviceName().hashCode(),
                intent, flags);
        usbManager.requestPermission(device, pending);
    }

    private void startTuner(UsbDevice device) {
        synchronized (tunerLock) {
            if (stopping || tuners.containsKey(device.getDeviceName()) || !usbManager.hasPermission(device)) return;
            UsbTunerSource source = new UsbTunerSource(usbManager, device);
            source.initialFrequencyKhz = initialFrequency();
            TunerNode node = new TunerNode(device, source);
            tuners.put(device.getDeviceName(), node);
            lastStatus = "Starting tuner " + device.getDeviceName() + ".";
            tunerWorkers.execute(() -> {
                try {
                    synchronized (node.operationLock) {
                        source.start(new TsSource.Listener() {
                            @Override
                            public void onData(byte[] buf, int off, int len) {
                                node.demux.feed(buf, off, len);
                            }

                            @Override
                            public void onError(String message) {
                                node.error = message;
                                Log.i(TAG, "tuner " + device.getDeviceName() + ": " + message);
                            }

                            @Override
                            public void onEnd() {
                                node.ready = false;
                            }
                        });
                        node.ready = source.isReady();
                    }
                } catch (RuntimeException e) {
                    node.error = "Unable to initialize USB tuner: " + e.getMessage();
                    Log.e(TAG, node.error, e);
                } finally {
                    node.initializing = false;
                }
                synchronized (tunerLock) {
                    if (tuners.get(device.getDeviceName()) != node) node.ready = false;
                }
                if (!node.ready) {
                    synchronized (node.operationLock) {
                        source.stop();
                    }
                    synchronized (tunerLock) {
                        if (tuners.get(device.getDeviceName()) == node) tuners.remove(device.getDeviceName());
                    }
                    lastStatus = node.error.isEmpty() ? "Unable to initialize USB tuner." : node.error;
                    return;
                }
                node.frequencyKhz = source.initialFrequencyKhz;
                lastStatus = "Tuner available; scan channels in OpenDTV if the playlist is empty.";
            });
        }
    }

    private void removeTuner(TunerNode node) {
        node.ready = false;
        node.demux.setPacketSink(null);
        List<StreamSession> disconnected;
        synchronized (tunerLock) {
            disconnected = new ArrayList<>(node.streams);
            node.streams.clear();
            node.router = null;
            node.streamSetup = false;
            node.frequencyKhz = -1;
        }
        for (StreamSession session : disconnected) session.tunerLost(node);
        tunerWorkers.execute(() -> {
            synchronized (node.operationLock) {
                node.source.stop();
            }
        });
        lastStatus = "Tuner disconnected; waiting to reconnect.";
    }

    private void updateIdleStatus(int connectedCount) {
        boolean pendingPermission;
        boolean available = false;
        synchronized (tunerLock) {
            for (TunerNode node : tuners.values()) {
                if (node.ready) available = true;
            }
            pendingPermission = !permissionPending.isEmpty();
        }
        if (!available) {
            if (connectedCount == 0) lastStatus = "No tuner available. Connect a GMA Now USB dongle.";
            else if (pendingPermission) lastStatus = "Allow USB access for the tuner in the Android permission prompt.";
            else if (lastStatus.startsWith("No tuner") || lastStatus.startsWith("Tuner disconnected")) {
                lastStatus = "Waiting for USB permission or tuner initialization.";
            }
        } else if (lastStatus.startsWith("No tuner") || lastStatus.startsWith("Tuner disconnected")
                || lastStatus.startsWith("Waiting for USB")) {
            lastStatus = "Tuner available.";
        }
        publishStatus();
    }

    private void publishStatus() {
        int ready = 0;
        synchronized (tunerLock) {
            for (TunerNode node : tuners.values()) if (node.ready) ready++;
        }
        Intent status = new Intent(ACTION_STATUS).setPackage(getPackageName())
                .putExtra("listening", serverListening)
                .putExtra("message", lastStatus)
                .putExtra("readyTuners", ready);
        sendBroadcast(status);
    }

    private int initialFrequency() {
        List<Channel> channels = channels();
        return channels.isEmpty() ? 473143 : channels.get(0).frequencyKhz;
    }

    private void startHttpServer() {
        Thread serverThread = new Thread(() -> {
            try (ServerSocket listener = new ServerSocket(PORT, 32)) {
                listener.setReuseAddress(true);
                serverSocket = listener;
                serverListening = true;
                publishStatus();
                while (!stopping) {
                    Socket client = listener.accept();
                    clients.add(client);
                    try {
                        clientWorkers.execute(() -> handleClient(client));
                    } catch (RuntimeException e) {
                        clients.remove(client);
                        writeResponse(client, 503, "text/plain; charset=utf-8", "Server busy\n");
                        closeQuietly(client);
                    }
                }
            } catch (IOException e) {
                if (!stopping) {
                    lastStatus = "Server could not listen on port " + PORT + ": " + e.getMessage();
                    serverListening = false;
                    publishStatus();
                    Log.e(TAG, lastStatus, e);
                }
            }
        }, "OpenDTVHttpServer");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void handleClient(Socket client) {
        StreamSession session = null;
        try {
            client.setSoTimeout(15000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(),
                    StandardCharsets.UTF_8));
            String request = reader.readLine();
            if (request == null || request.length() > 8192) {
                writeResponse(client, 400, "text/plain; charset=utf-8", "Bad request\n");
                return;
            }
            String[] parts = request.split(" ", 3);
            if (parts.length < 2) {
                writeResponse(client, 400, "text/plain; charset=utf-8", "Bad request\n");
                return;
            }
            String method = parts[0];
            int contentLength = 0;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.length() > 8192) throw new IOException("HTTP header too large");
                if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                    try {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    } catch (NumberFormatException e) {
                        writeResponse(client, 400, "text/plain; charset=utf-8", "Bad content length\n");
                        return;
                    }
                }
            }
            if (contentLength < 0 || contentLength > 4096) {
                writeResponse(client, 400, "text/plain; charset=utf-8", "Request body too large\n");
                return;
            }
            String path = parts[1].split("\\?", 2)[0];
            if ("POST".equals(method)) {
                char[] body = new char[contentLength];
                int received = 0;
                while (received < contentLength) {
                    int count = reader.read(body, received, contentLength - received);
                    if (count < 0) throw new IOException("Incomplete request body");
                    received += count;
                }
                Map<String, String> form;
                try {
                    form = parseForm(new String(body));
                } catch (IOException e) {
                    writeResponse(client, 400, "text/plain; charset=utf-8", "Malformed form data\n");
                    return;
                }
                if ("/scan".equals(path)) {
                    if (startChannelScan(false)) {
                        writeResponse(client, 202, "text/plain; charset=utf-8", "Full channel scan started.\n");
                    } else {
                        writeResponse(client, 409, "text/plain; charset=utf-8", scanStatus + "\n");
                    }
                } else if ("/schedule".equals(path)) {
                    String time = form.get("time");
                    String frequency = form.get("frequency");
                    int weekday = parseInteger(form.get("weekday"));
                    int monthday = parseInteger(form.get("monthday"));
                    if (!validScanTime(time) || !("weekly".equals(frequency) || "monthly".equals(frequency))
                            || weekday < 1 || weekday > 7 || monthday < 1 || monthday > 31) {
                        writeResponse(client, 400, "text/plain; charset=utf-8",
                                "Choose a valid weekly or monthly scan schedule.\n");
                    } else {
                        boolean enabled = "1".equals(form.get("enabled")) || "on".equals(form.get("enabled"));
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                .putBoolean(PREF_SCAN_SCHEDULE_ENABLED, enabled)
                                .putString(PREF_SCAN_SCHEDULE_TIME, time)
                                .putString(PREF_SCAN_SCHEDULE_FREQUENCY, frequency)
                                .putInt(PREF_SCAN_SCHEDULE_WEEKDAY, weekday)
                                .putInt(PREF_SCAN_SCHEDULE_MONTHDAY, monthday)
                                .apply();
                        scanStatus = enabled ? "Scan scheduled: "
                                + scheduleDescription(frequency, time, weekday, monthday) + "."
                                : "Recurring scan schedule disabled.";
                        publishStatus();
                        writeResponse(client, 200, "text/plain; charset=utf-8", scanStatus + "\n");
                    }
                } else {
                    writeResponse(client, 404, "text/plain; charset=utf-8", "Not found\n");
                }
            } else if (!"GET".equals(method)) {
                writeResponse(client, 405, "text/plain; charset=utf-8", "GET only\n");
            } else if ("/".equals(path) || "/status".equals(path)) {
                writeResponse(client, 200, "text/html; charset=utf-8", statusPage());
            } else if ("/status.json".equals(path)) {
                writeResponse(client, 200, "application/json; charset=utf-8", statusJson());
            } else if ("/playlist.m3u".equals(path)) {
                writeResponse(client, 200, "audio/x-mpegurl; charset=utf-8",
                        playlist(client.getLocalAddress().getHostAddress()));
            } else if ("/epg.xml".equals(path)) {
                writeResponse(client, 200, "application/xml; charset=utf-8", xmltv());
            } else if (path.startsWith("/stream/") && path.endsWith(".ts")) {
                Channel channel = channelFromPath(path);
                if (channel == null) {
                    writeResponse(client, 404, "text/plain; charset=utf-8", "Unknown channel\n");
                    return;
                }
                session = new StreamSession(channel);
                sessions.add(session);
                if (!attachSession(session)) {
                    String message = session.status;
                    writeResponse(client, 503, "text/html; charset=utf-8", errorPage(message));
                    return;
                }
                stream(client, session);
            } else {
                writeResponse(client, 404, "text/plain; charset=utf-8", "Not found\n");
            }
        } catch (SocketException ignored) {
        } catch (IOException e) {
            Log.i(TAG, "HTTP client ended: " + e.getMessage());
        } finally {
            if (session != null) {
                sessions.remove(session);
                closeSession(session);
            }
            clients.remove(client);
            closeQuietly(client);
        }
    }

    private static Map<String, String> parseForm(String body) throws IOException {
        Map<String, String> values = new HashMap<>();
        if (body.isEmpty()) return values;
        try {
            for (String pair : body.split("&")) {
                String[] parts = pair.split("=", 2);
                String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8.name());
                String value = parts.length == 2
                        ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8.name()) : "";
                values.put(key, value);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed form data", e);
        }
        return values;
    }

    private static boolean validScanTime(String value) {
        if (value == null || !value.matches("[0-9]{2}:[0-9]{2}")) return false;
        int hour = Integer.parseInt(value.substring(0, 2));
        int minute = Integer.parseInt(value.substring(3, 5));
        return hour < 24 && minute < 60;
    }

    private static int parseInteger(String value) {
        if (value == null) return -1;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String scheduleDescription(String frequency, String time, int weekday, int monthday) {
        if ("monthly".equals(frequency)) {
            return "monthly on day " + monthday + " at " + time;
        }
        String[] weekdays = {"", "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"};
        return "weekly on " + weekdays[weekday] + " at " + time;
    }

    private void checkScheduledScan() {
        long now = System.currentTimeMillis();
        if (now - lastScheduleCheckAt < 30_000) return;
        lastScheduleCheckAt = now;
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean(PREF_SCAN_SCHEDULE_ENABLED, false)) return;
        String time = prefs.getString(PREF_SCAN_SCHEDULE_TIME, "03:00");
        if (!validScanTime(time)) return;
        String frequency = prefs.getString(PREF_SCAN_SCHEDULE_FREQUENCY, "weekly");
        int weekday = prefs.getInt(PREF_SCAN_SCHEDULE_WEEKDAY, 1);
        int monthday = prefs.getInt(PREF_SCAN_SCHEDULE_MONTHDAY, 1);
        if (!"weekly".equals(frequency) && !"monthly".equals(frequency)) frequency = "weekly";
        Calendar scheduled = Calendar.getInstance();
        String lastRunDate = prefs.getString(PREF_SCAN_LAST_RUN_DATE, "");
        if (!ScanSchedule.isDue(scheduled, frequency, time, weekday, monthday, lastRunDate)) return;
        if (startChannelScan(true)) {
            prefs.edit().putString(PREF_SCAN_LAST_RUN_DATE, ScanSchedule.dateKey(scheduled)).apply();
        }
    }

    private boolean startChannelScan(boolean scheduled) {
        TunerNode selected = null;
        synchronized (scanLock) {
            if (scanRunning) {
                scanStatus = "A channel scan is already running.";
                return false;
            }
            synchronized (tunerLock) {
                for (TunerNode node : tuners.values()) {
                    if (node.ready && node.source.isReady() && node.streams.isEmpty()
                            && !node.streamSetup && !node.scanning) {
                        selected = node;
                        node.scanning = true;
                        break;
                    }
                }
            }
            if (selected == null) {
                scanStatus = noTunerMessage();
                publishStatus();
                return false;
            }
            scanRunning = true;
            scanCancelRequested = false;
            scanStatus = scheduled ? "Scheduled full channel scan starting."
                    : "Full channel scan starting.";
        }
        TunerNode tuner = selected;
        try {
            tunerWorkers.execute(() -> runChannelScan(tuner));
        } catch (RuntimeException e) {
            tuner.scanning = false;
            scanRunning = false;
            scanStatus = "Could not start channel scan: " + e.getMessage();
            Log.e(TAG, scanStatus, e);
            publishStatus();
            return false;
        }
        publishStatus();
        return true;
    }

    private void runChannelScan(TunerNode node) {
        List<Channel> found = new ArrayList<>();
        List<String> epgRows = new ArrayList<>();
        Set<String> channelKeys = new HashSet<>();
        Set<String> eventKeys = new HashSet<>();
        boolean completed = false;
        try {
            node.demux.setPacketSink(null);
            int total = ((695143 - 473143) / 6000) + 1;
            for (int index = 0, frequency = 473143;
                 index < total && !stopping && !scanCancelRequested && node.ready && node.source.isReady();
                 index++, frequency += 6000) {
                TsDemux demux = new TsDemux();
                node.demux = demux;
                scanStatus = "Scanning UHF " + (14 + index) + " ("
                        + String.format(Locale.US, "%.3f", frequency / 1000.0)
                        + " MHz); found " + found.size() + " channel(s).";
                boolean locked;
                synchronized (node.operationLock) {
                    locked = node.ready && node.source.isReady() && node.source.scanTune(frequency);
                }
                node.frequencyKhz = frequency;
                if (!locked) continue;

                long deadline = System.currentTimeMillis() + 10_000;
                long firstServiceAt = 0;
                List<ServiceInfo> services = Collections.emptyList();
                while (!stopping && !scanCancelRequested && node.ready && node.source.isReady()
                        && System.currentTimeMillis() < deadline) {
                    services = scanServices(demux);
                    long currentTime = System.currentTimeMillis();
                    if (!services.isEmpty() && firstServiceAt == 0) firstServiceAt = currentTime;
                    if (firstServiceAt != 0 && allScanServicesNamed(services)
                            && currentTime - firstServiceAt >= 1500) break;
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        scanCancelRequested = true;
                        break;
                    }
                }
                services = scanServices(demux);
                for (ServiceInfo service : services) {
                    String channelKey = frequency + "|" + service.serviceId;
                    if (channelKeys.add(channelKey)) {
                        found.add(new Channel(frequency, service.serviceId,
                                safeChannelField(service.name), safeChannelField(service.provider),
                                safeChannelField(service.virtualNumber)));
                    }
                    for (EpgEvent event : demux.getEvents(service.serviceId)) {
                        if (epgRows.size() >= MAX_SAVED_EPG_EVENTS) break;
                        String eventKey = channelKey + "|" + event.eventId + "|" + event.startMs;
                        if (!eventKeys.add(eventKey)) continue;
                        String name = Base64.encodeToString(trim(event.name, 256)
                                .getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                        String text = Base64.encodeToString(trim(event.text, 512)
                                .getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                        epgRows.add(frequency + "|" + service.serviceId + "|" + event.eventId + "|"
                                + event.startMs + "|" + event.durationSec + "|" + event.runningStatus
                                + "|" + name + "|" + text);
                    }
                }
            }
            completed = !stopping && !scanCancelRequested && node.ready && node.source.isReady();
            if (completed && !found.isEmpty()) {
                StringBuilder channelsData = new StringBuilder();
                for (Channel channel : found) {
                    channelsData.append(channel.frequencyKhz).append('|').append(channel.serviceId).append('|')
                            .append(channel.name).append('|').append(channel.provider).append('|')
                            .append(channel.virtualNumber).append('\n');
                }
                StringBuilder epgData = new StringBuilder();
                for (String row : epgRows) epgData.append(row).append('\n');
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(PREF_CHANNELS, channelsData.toString())
                        .putString(PREF_EPG, epgData.toString())
                        .apply();
            }
            String result = scanCancelRequested ? "Scan stopped. "
                    : !node.ready ? "Scan interrupted: tuner disconnected. "
                    : completed ? "Scan finished. " : "Scan interrupted. ";
            scanStatus = result
                    + "Found " + found.size() + " channel(s)"
                    + (completed && !found.isEmpty() ? "." : "; existing channel list was kept.")
                    + (!completed && !found.isEmpty() ? " Partial results were not saved." : "");
        } catch (RuntimeException e) {
            scanStatus = "Channel scan failed: " + e.getMessage();
            Log.e(TAG, scanStatus, e);
        } finally {
            node.scanning = false;
            synchronized (scanLock) {
                scanRunning = false;
            }
            publishStatus();
        }
    }

    private static List<ServiceInfo> scanServices(TsDemux demux) {
        List<ServiceInfo> services = new ArrayList<>();
        for (ServiceInfo service : demux.getServices()) {
            if (service.pmtSeen && !service.streams.isEmpty() && service.hasVideo()) services.add(service);
        }
        return services;
    }

    private static boolean allScanServicesNamed(List<ServiceInfo> services) {
        if (services.isEmpty()) return false;
        for (ServiceInfo service : services) {
            if (service.name.isEmpty() || "--".equals(service.virtualNumber)) return false;
        }
        return true;
    }

    private static String safeChannelField(String value) {
        if (value == null) return "";
        return value.replace("|", " ").replace("\r", " ").replace("\n", " ");
    }

    private static String trim(String value, int maxLength) {
        if (value == null) return "";
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private synchronized boolean attachSession(StreamSession session) {
        TsPipe oldPipe = session.pipe;
        TsPipe pipe = new TsPipe(2 * 1024 * 1024);
        session.pipe = pipe;
        oldPipe.close();

        TunerNode node = null;
        MultiplexPacketRouter sharedRouter = null;
        ServiceInfo sharedService = null;
        synchronized (tunerLock) {
            for (TunerNode candidate : tuners.values()) {
                if (!candidate.ready || !candidate.source.isReady() || candidate.scanning
                        || candidate.streamSetup || candidate.frequencyKhz != session.channel.frequencyKhz
                        || candidate.router == null || candidate.streams.isEmpty()) continue;
                sharedService = findService(candidate.demux, session.channel.serviceId);
                if (sharedService == null) continue;
                node = candidate;
                sharedRouter = candidate.router;
                candidate.streams.add(session);
                session.tuner = candidate;
                sharedRouter.add(session,
                        new ServiceFilter(pipe, candidate.demux.getTsId(), sharedService));
                break;
            }
            if (node == null) {
                for (TunerNode candidate : tuners.values()) {
                    if (candidate.ready && candidate.source.isReady() && candidate.streams.isEmpty()
                            && !candidate.streamSetup && !candidate.scanning) {
                        node = candidate;
                        candidate.streamSetup = true;
                        candidate.streams.add(session);
                        session.tuner = candidate;
                        break;
                    }
                }
            }
        }
        if (node == null) {
            session.status = noTunerMessage();
            return false;
        }
        if (sharedRouter != null) {
            session.status = "Streaming " + safeName(session.channel.name) + " through "
                    + node.device.getDeviceName() + " (shared multiplex).";
            lastStatus = session.status;
            publishStatus();
            return true;
        }

        TunerNode assigned = node;
        TsDemux demux = new TsDemux();
        MultiplexPacketRouter router = new MultiplexPacketRouter();
        assigned.demux.setPacketSink(null);
        assigned.demux = demux;
        boolean locked;
        synchronized (assigned.operationLock) {
            if (!assigned.ready || !assigned.source.isReady()) {
                session.status = "Tuner disconnected; waiting to reconnect.";
                releaseNode(session, assigned);
                return false;
            }
            SignalStatus currentSignal = assigned.source.getSignalStatus();
            locked = assigned.frequencyKhz == session.channel.frequencyKhz
                    && currentSignal != null && currentSignal.locked;
            if (!locked) locked = assigned.source.tune(session.channel.frequencyKhz);
        }
        if (!locked) {
            session.status = "Weak or no signal on " + safeName(session.channel.name) + ".";
            releaseNode(session, assigned);
            lastStatus = session.status;
            return false;
        }

        ServiceInfo service = waitForService(demux, session.channel.serviceId);
        if (service == null || !assigned.ready || session.tuner != assigned) {
            session.status = "Weak or no signal, or channel data was not received for "
                    + safeName(session.channel.name) + ".";
            releaseNode(session, assigned);
            lastStatus = session.status;
            return false;
        }
        router.add(session, new ServiceFilter(pipe, demux.getTsId(), service));
        synchronized (tunerLock) {
            if (!assigned.ready || session.tuner != assigned
                    || !assigned.streams.contains(session)) {
                router.remove(session);
                session.status = "Tuner disconnected; waiting to reconnect.";
                releaseNode(session, assigned);
                return false;
            }
            assigned.frequencyKhz = session.channel.frequencyKhz;
            assigned.router = router;
            assigned.streamSetup = false;
            demux.setPacketSink(router);
        }
        session.status = "Streaming " + safeName(session.channel.name) + " through "
                + assigned.device.getDeviceName() + ".";
        lastStatus = session.status;
        publishStatus();
        return true;
    }

    private static ServiceInfo findService(TsDemux demux, int serviceId) {
        for (ServiceInfo service : demux.getServices()) {
            if (service.serviceId == serviceId && service.pmtSeen && !service.streams.isEmpty()) return service;
        }
        return null;
    }

    private ServiceInfo waitForService(TsDemux demux, int serviceId) {
        long deadline = System.currentTimeMillis() + 8000;
        while (!stopping && System.currentTimeMillis() < deadline) {
            for (ServiceInfo service : demux.getServices()) {
                if (service.serviceId == serviceId && service.pmtSeen && !service.streams.isEmpty()) return service;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private void stream(Socket client, StreamSession session) throws IOException {
        OutputStream out = client.getOutputStream();
        out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: video/mp2t\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        client.setSoTimeout(100);
        InputStream input = client.getInputStream();
        byte[] buffer = new byte[32 * 1024];
        long retryAt = 0;
        while (!stopping && !session.closed && !client.isClosed()) {
            try {
                if (input.read() < 0) return;
            } catch (SocketTimeoutException ignored) {
            }
            TsPipe pipe = session.pipe;
            int n;
            try {
                n = pipe.read(buffer, 0, buffer.length, 900);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (n > 0) {
                out.write(buffer, 0, n);
                out.flush();
            } else if (session.tuner == null && System.currentTimeMillis() >= retryAt) {
                retryAt = System.currentTimeMillis() + 1500;
                attachSession(session);
            }
        }
    }

    private void releaseNode(StreamSession session, TunerNode node) {
        boolean idle;
        synchronized (tunerLock) {
            MultiplexPacketRouter router = node.router;
            if (router != null) router.remove(session);
            node.streams.remove(session);
            idle = node.streams.isEmpty();
            if (idle) {
                node.demux.setPacketSink(null);
                node.router = null;
            }
            node.streamSetup = false;
        }
        if (session.tuner == node) session.tuner = null;
        if (idle && lastStatus.startsWith("Streaming ")) lastStatus = "Tuner available.";
        publishStatus();
    }

    private void closeSession(StreamSession session) {
        session.closed = true;
        TunerNode node = session.tuner;
        if (node != null) releaseNode(session, node);
        session.pipe.close();
    }

    private String noTunerMessage() {
        boolean present = false;
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            if (device.getVendorId() == UsbTunerSource.VID && device.getProductId() == UsbTunerSource.PID) {
                present = true;
                break;
            }
        }
        if (!present) return "No tuner available. Connect a GMA Now USB dongle.";
        synchronized (tunerLock) {
            int ready = 0;
            int busy = 0;
            int scanning = 0;
            for (TunerNode node : tuners.values()) {
                if (!node.ready) continue;
                ready++;
                if (!node.streams.isEmpty() || node.streamSetup) busy++;
                if (node.scanning) scanning++;
            }
            if (ready > 0 && busy == ready && scanning == 0)
                return "All connected tuners are busy. Try again when a stream ends.";
            if (ready > 0 && busy + scanning == ready) return "All connected tuners are busy with streams or a scan.";
            if (!permissionPending.isEmpty()) return "Allow USB access for the tuner in the Android permission prompt.";
        }
        return "No tuner available. Check USB permission and reconnect the dongle.";
    }

    private Channel channelFromPath(String path) {
        String[] parts = path.split("/");
        if (parts.length != 4) return null;
        try {
            int serviceId = Integer.parseInt(parts[2]);
            String frequencyText = parts[3].substring(0, parts[3].length() - 3);
            int frequency = Integer.parseInt(frequencyText);
            for (Channel channel : channels()) {
                if (channel.serviceId == serviceId && channel.frequencyKhz == frequency) return channel;
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private List<Channel> channels() {
        String raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_CHANNELS, "");
        List<Channel> result = new ArrayList<>();
        for (String line : raw.split("\n")) {
            String[] fields = line.split("\\|", -1);
            if (fields.length < 5) continue;
            try {
                int frequency = Integer.parseInt(fields[0]);
                int serviceId = Integer.parseInt(fields[1]);
                result.add(new Channel(frequency, serviceId, fields[2], fields[3], fields[4]));
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }

    private String playlist(String host) {
        StringBuilder out = new StringBuilder("#EXTM3U\n");
        String address = host.contains(":") ? "[" + host + "]" : host;
        for (Channel channel : channels()) {
            out.append("#EXTINF:-1 tvg-id=\"").append(channel.serviceId).append('-')
                    .append(channel.frequencyKhz).append("\" tvg-name=\"")
                    .append(m3uAttribute(channel.name)).append("\"");
            if (!channel.virtualNumber.isEmpty() && !"--".equals(channel.virtualNumber)) {
                out.append(" tvg-chno=\"").append(m3uAttribute(channel.virtualNumber)).append("\"");
            }
            out.append(',').append(m3uText(channel.name)).append('\n')
                    .append("http://").append(address).append(':').append(PORT)
                    .append("/stream/").append(channel.serviceId).append('/')
                    .append(channel.frequencyKhz).append(".ts\n");
        }
        return out.toString();
    }

    private String xmltv() {
        List<Channel> channels = channels();
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n");
        for (Channel channel : channels) {
            String id = channel.key();
            out.append("  <channel id=\"").append(xml(id)).append("\"><display-name>")
                    .append(xml(channel.name)).append("</display-name></channel>\n");
        }
        Set<String> emitted = new HashSet<>();
        String cached = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_EPG, "");
        for (String line : cached.split("\n")) {
            String[] fields = line.split("\\|", -1);
            if (fields.length < 8) continue;
            try {
                int frequency = Integer.parseInt(fields[0]);
                int serviceId = Integer.parseInt(fields[1]);
                Channel channel = null;
                for (Channel candidate : channels) {
                    if (candidate.frequencyKhz == frequency && candidate.serviceId == serviceId) {
                        channel = candidate;
                        break;
                    }
                }
                if (channel == null) continue;
                EpgEvent event = new EpgEvent();
                event.serviceId = serviceId;
                event.eventId = Integer.parseInt(fields[2]);
                event.startMs = Long.parseLong(fields[3]);
                event.durationSec = Integer.parseInt(fields[4]);
                event.runningStatus = Integer.parseInt(fields[5]);
                event.name = new String(Base64.decode(fields[6], Base64.DEFAULT), StandardCharsets.UTF_8);
                event.text = new String(Base64.decode(fields[7], Base64.DEFAULT), StandardCharsets.UTF_8);
                appendProgramme(out, channel, event, emitted);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Skipping malformed saved EPG row", e);
            }
        }
        synchronized (tunerLock) {
            for (TunerNode node : tuners.values()) {
                if (!node.ready) continue;
                for (Channel channel : channels) {
                    if (channel.frequencyKhz != node.frequencyKhz) continue;
                    for (EpgEvent event : node.demux.getEvents(channel.serviceId))
                        appendProgramme(out, channel, event, emitted);
                }
            }
        }
        return out.append("</tv>\n").toString();
    }

    private static void appendProgramme(StringBuilder out, Channel channel, EpgEvent event,
                                        Set<String> emitted) {
        if (event.startMs < 0) return;
        String unique = channel.key() + ":" + event.eventId + ":" + event.startMs;
        if (!emitted.add(unique)) return;
        out.append("  <programme start=\"").append(xmltvDate(event.startMs))
                .append("\" stop=\"").append(xmltvDate(event.endMs()))
                .append("\" channel=\"").append(xml(channel.key())).append("\">\n")
                .append("    <title>").append(xml(event.name)).append("</title>\n");
        if (!event.text.isEmpty()) out.append("    <desc>").append(xml(event.text)).append("</desc>\n");
        out.append("  </programme>\n");
    }

    private String statusJson() {
        int readyTuners = 0;
        synchronized (tunerLock) {
            for (TunerNode node : tuners.values()) if (node.ready) readyTuners++;
        }
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean scheduleEnabled = prefs.getBoolean(PREF_SCAN_SCHEDULE_ENABLED, false);
        String scheduleTime = prefs.getString(PREF_SCAN_SCHEDULE_TIME, "03:00");
        String scheduleFrequency = prefs.getString(PREF_SCAN_SCHEDULE_FREQUENCY, "weekly");
        int scheduleWeekday = prefs.getInt(PREF_SCAN_SCHEDULE_WEEKDAY, 1);
        int scheduleMonthday = prefs.getInt(PREF_SCAN_SCHEDULE_MONTHDAY, 1);
        if (!"monthly".equals(scheduleFrequency)) scheduleFrequency = "weekly";
        if (scheduleWeekday < 1 || scheduleWeekday > 7) scheduleWeekday = 1;
        if (scheduleMonthday < 1 || scheduleMonthday > 31) scheduleMonthday = 1;
        StringBuilder out = new StringBuilder("{\"port\":").append(PORT)
                .append(",\"message\":\"").append(json(lastStatus))
                .append("\",\"readyTuners\":").append(readyTuners)
                .append(",\"channelCount\":").append(channels().size())
                .append(",\"activeStreams\":").append(sessions.size())
                .append(",\"scanRunning\":").append(scanRunning)
                .append(",\"scanStatus\":\"").append(json(scanStatus))
                .append("\",\"scanScheduleEnabled\":").append(scheduleEnabled)
                .append(",\"scanScheduleTime\":\"").append(json(scheduleTime))
                .append("\",\"scanScheduleFrequency\":\"").append(json(scheduleFrequency))
                .append("\",\"scanScheduleWeekday\":").append(scheduleWeekday)
                .append(",\"scanScheduleMonthday\":").append(scheduleMonthday)
                .append(",\"scanLastRunDate\":\"")
                .append(json(prefs.getString(PREF_SCAN_LAST_RUN_DATE, "")))
                .append("\",\"tuners\":[");
        boolean first = true;
        synchronized (tunerLock) {
            for (TunerNode node : tuners.values()) {
                if (!first) out.append(',');
                first = false;
                SignalStatus signal = node.source.getSignalStatus();
                out.append("{\"device\":\"").append(json(node.device.getDeviceName()))
                        .append("\",\"ready\":").append(node.ready)
                        .append(",\"locked\":").append(signal != null && signal.locked)
                        .append(",\"busy\":").append(!node.streams.isEmpty() || node.streamSetup)
                        .append(",\"streamCount\":").append(node.streams.size())
                        .append(",\"scanning\":").append(node.scanning)
                        .append(",\"frequencyKhz\":").append(node.frequencyKhz).append('}');
            }
        }
        return out.append("]}").toString();
    }

    private String statusPage() {
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean scheduleEnabled = prefs.getBoolean(PREF_SCAN_SCHEDULE_ENABLED, false);
        String scheduleTime = prefs.getString(PREF_SCAN_SCHEDULE_TIME, "03:00");
        String scheduleFrequency = prefs.getString(PREF_SCAN_SCHEDULE_FREQUENCY, "weekly");
        if (!"monthly".equals(scheduleFrequency)) scheduleFrequency = "weekly";
        int scheduleWeekday = prefs.getInt(PREF_SCAN_SCHEDULE_WEEKDAY, 1);
        int scheduleMonthday = prefs.getInt(PREF_SCAN_SCHEDULE_MONTHDAY, 1);
        if (scheduleWeekday < 1 || scheduleWeekday > 7) scheduleWeekday = 1;
        if (scheduleMonthday < 1 || scheduleMonthday > 31) scheduleMonthday = 1;
        StringBuilder out = new StringBuilder("<!doctype html><html><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>OpenDTV TV server</title><style>")
                .append("body{font:16px sans-serif;max-width:900px;margin:2em auto;padding:0 1em;color:#202124;background:#f7f9fc}")
                .append("a{color:#1769aa}li{margin:.65em 0}.status,.card{padding:1em;background:#fff;border:1px solid #d9e0e8;border-radius:8px}")
                .append(".stats,.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:.7em;margin:1em 0}")
                .append(".stat strong{font-size:1.4em;display:block}.scanbox{padding:1em;background:#fff;border:1px solid #ccd3da;border-radius:8px;margin:1em 0}")
                .append("button,input,select{font:inherit;padding:.45em;margin:.3em 0}button{cursor:pointer}")
                .append(".muted{color:#5f6368}.channel-list{padding-left:1.3em}")
                .append("</style></head><body><h1>OpenDTV TV server</h1><p class=\"status\" id=\"status\">")
                .append(html(lastStatus)).append("</p><div class=\"stats\">")
                .append("<div class=\"card stat\"><strong id=\"ready-count\">0</strong>tuners ready</div>")
                .append("<div class=\"card stat\"><strong id=\"stream-count\">0</strong>active streams</div>")
                .append("<div class=\"card stat\"><strong id=\"channel-count\">")
                .append(channels().size()).append("</strong>channels saved</div></div>")
                .append("<h2>Server links</h2><ul>")
                .append("<li><a href=\"/playlist.m3u\">Channel playlist (M3U)</a></li>")
                .append("<li><a href=\"/epg.xml\">Program guide (XMLTV)</a></li>")
                .append("<li><a href=\"/status.json\">Server status (JSON)</a></li></ul>")
                .append("<h2>Channel scanning</h2><div class=\"scanbox\"><p id=\"scan-status\">")
                .append(html(scanStatus)).append("</p><form id=\"scan-form\">")
                .append("<button id=\"scan-button\" type=\"submit\"")
                .append(scanRunning ? " disabled" : "").append(">Scan channels now</button></form>")
                .append("<form id=\"schedule-form\"><label><input type=\"checkbox\" name=\"enabled\" value=\"1\"")
                .append(scheduleEnabled ? " checked" : "").append("> Enable recurring full scan</label><br>")
                .append("<label>Repeat: <select name=\"frequency\" id=\"scan-frequency\">")
                .append("<option value=\"weekly\"").append("weekly".equals(scheduleFrequency) ? " selected" : "")
                .append(">Weekly</option><option value=\"monthly\"")
                .append("monthly".equals(scheduleFrequency) ? " selected" : "").append(">Monthly</option></select></label> ")
                .append("<label id=\"weekday-field\">Day: <select name=\"weekday\">");
        String[] weekdayNames = {"", "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"};
        for (int day = 1; day <= 7; day++) {
            out.append("<option value=\"").append(day).append('"')
                    .append(day == scheduleWeekday ? " selected" : "").append('>')
                    .append(weekdayNames[day]).append("</option>");
        }
        out.append("</select></label> <label id=\"monthday-field\">Day of month: <select name=\"monthday\">");
        for (int day = 1; day <= 31; day++) {
            out.append("<option value=\"").append(day).append('"')
                    .append(day == scheduleMonthday ? " selected" : "").append('>')
                    .append(day).append("</option>");
        }
        out.append("</select></label><br><label>Local scan time: <input type=\"time\" name=\"time\" value=\"")
                .append(html(validScanTime(scheduleTime) ? scheduleTime : "03:00"))
                .append("\" required></label><br><button type=\"submit\">Save scan schedule</button></form>")
                .append("<p id=\"schedule-status\">")
                .append(scheduleEnabled ? "Next scans: " + html(scheduleDescription(scheduleFrequency,
                        scheduleTime, scheduleWeekday, scheduleMonthday)) + "."
                        : "Recurring scan is disabled.")
                .append(" Scheduled scans require the server to stay running and an idle tuner.</p>")
                .append("<p class=\"muted\">A monthly day beyond the end of a month runs on that month's last day. A full-band scan takes several minutes and uses one idle tuner; active streams on other tuners continue.</p>")
                .append("<p id=\"scan-feedback\" role=\"status\"></p></div><h2>Tuners</h2>")
                .append("<ul id=\"tuner-list\" class=\"grid\"></ul><h2>Channels</h2>")
                .append("<label>Filter channels: <input id=\"channel-filter\" type=\"search\" placeholder=\"Search name or number\"></label>")
                .append("<ul id=\"channel-list\" class=\"channel-list\">");
        List<Channel> channels = channels();
        if (channels.isEmpty()) out.append("<li id=\"empty-channels\">No scanned channels. Scan channels in OpenDTV first.</li>");
        for (Channel channel : channels) {
            out.append("<li><a href=\"/stream/").append(channel.serviceId).append('/')
                    .append(channel.frequencyKhz).append(".ts\">")
                    .append(html(channel.virtualNumber)).append(' ')
                    .append(html(channel.name)).append("</a> <span class=\"muted\">— ")
                    .append(channel.frequencyKhz).append(" kHz multiplex</span></li>");
        }
        return out.append("</ul><script>")
                .append("let wasScanning=").append(scanRunning).append(";")
                .append("const scanForm=document.getElementById('scan-form');")
                .append("scanForm.addEventListener('submit',async e=>{e.preventDefault();")
                .append("const f=document.getElementById('scan-feedback');f.textContent='Starting scan...';try{")
                .append("const r=await fetch('/scan',{method:'POST'});f.textContent=await r.text();refreshStatus();")
                .append("}catch(error){f.textContent='Scan request failed: '+error;}});")
                .append("document.getElementById('schedule-form').addEventListener('submit',async e=>{e.preventDefault();")
                .append("const f=document.getElementById('scan-feedback');const body=new URLSearchParams(new FormData(e.target));try{")
                .append("const r=await fetch('/schedule',{method:'POST',body});f.textContent=await r.text();refreshStatus();")
                .append("}catch(error){f.textContent='Schedule request failed: '+error;}});")
                .append("const frequency=document.getElementById('scan-frequency');")
                .append("function updateScheduleFields(){const monthly=frequency.value==='monthly';")
                .append("document.getElementById('weekday-field').hidden=monthly;")
                .append("document.getElementById('monthday-field').hidden=!monthly;}")
                .append("frequency.addEventListener('change',updateScheduleFields);updateScheduleFields();")
                .append("document.getElementById('channel-filter').addEventListener('input',e=>{")
                .append("const q=e.target.value.toLowerCase();document.querySelectorAll('#channel-list li').forEach(li=>{")
                .append("li.hidden=!li.textContent.toLowerCase().includes(q);});});")
                .append("async function refreshStatus(){try{const s=await fetch('/status.json').then(r=>r.json());")
                .append("if(wasScanning&&!s.scanRunning){location.reload();return;}wasScanning=s.scanRunning;")
                .append("document.getElementById('status').textContent=s.message+' Ready tuners: '+s.readyTuners;")
                .append("document.getElementById('ready-count').textContent=s.readyTuners;")
                .append("document.getElementById('stream-count').textContent=s.activeStreams;")
                .append("document.getElementById('channel-count').textContent=s.channelCount;")
                .append("document.getElementById('scan-status').textContent=s.scanStatus;")
                .append("document.getElementById('scan-button').disabled=s.scanRunning;")
                .append("const list=document.getElementById('tuner-list');list.replaceChildren();")
                .append("if(!s.tuners.length){const li=document.createElement('li');li.className='card';li.textContent='No tuner detected. Connect a USB tuner and grant USB access.';list.append(li);}")
                .append("s.tuners.forEach(t=>{const li=document.createElement('li');li.className='card';")
                .append("const state=!t.ready?'Unavailable':t.scanning?'Scanning':t.busy?'Streaming':'Idle';")
                .append("li.textContent=t.device+' — '+state+(t.ready?(t.locked?' · signal locked':' · no signal lock'):'')+")
                .append("(t.streamCount?' · '+t.streamCount+' stream(s)':'')+(t.frequencyKhz>0?' · '+t.frequencyKhz+' kHz':'');list.append(li);});")
                .append("document.getElementById('schedule-status').textContent=s.scanScheduleEnabled?")
                .append("'Next scans: '+(s.scanScheduleFrequency==='monthly'?'monthly on day '+s.scanScheduleMonthday:'weekly on '+['','Sunday','Monday','Tuesday','Wednesday','Thursday','Friday','Saturday'][s.scanScheduleWeekday])+' at '+s.scanScheduleTime+'. Last started: '+(s.scanLastRunDate||'never')+'. Keep the server running and leave an idle tuner available.'")
                .append(":'Recurring scan is disabled. Scheduled scans require the server to stay running and an idle tuner.';")
                .append("}catch(e){document.getElementById('status').textContent='Status refresh failed';}}")
                .append("refreshStatus();setInterval(refreshStatus,3000);")
                .append("</script></body></html>").toString();
    }

    private static String errorPage(String message) {
        return "<!doctype html><html><head><meta charset=\"utf-8\"><title>OpenDTV stream status</title>"
                + "</head><body><h1>" + html(message) + "</h1><p>Check the tuner connection and signal, "
                + "then try again.</p><p><a href=\"/\">Open server status</a></p></body></html>";
    }

    private void writeResponse(Socket socket, int code, String contentType, String body) {
        try {
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            OutputStream out = socket.getOutputStream();
            String reason = code == 200 ? "OK" : code == 202 ? "Accepted" : code == 400 ? "Bad Request"
                    : code == 404 ? "Not Found" : code == 405 ? "Method Not Allowed"
                    : code == 409 ? "Conflict" : code == 503 ? "Service Unavailable" : "Error";
            out.write(("HTTP/1.1 " + code + " " + reason + "\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(data);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static String xmltvDate(long millis) {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US);
        format.setTimeZone(TimeZone.getDefault());
        return format.format(new Date(millis));
    }

    private static String m3uAttribute(String value) {
        return m3uText(value).replace("\"", "'");
    }

    private static String m3uText(String value) {
        return value.replace("\r", " ").replace("\n", " ");
    }

    private static String xml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String html(String value) {
        return xml(value);
    }

    private static String json(String value) {
        StringBuilder escaped = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '"') escaped.append('\\').append(c);
            else if (c == '\r') escaped.append("\\r");
            else if (c == '\n') escaped.append("\\n");
            else if (c < 0x20) escaped.append(String.format(Locale.US, "\\u%04x", (int) c));
            else escaped.append(c);
        }
        return escaped.toString();
    }

    private static String safeName(String value) {
        return value == null || value.isEmpty() ? "channel" : value;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "OpenDTV network server", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Keeps network TV streaming available.");
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("OpenDTV network server")
                .setContentText("M3U, XMLTV and live streams on port " + PORT)
                .setOngoing(true)
                .build();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
