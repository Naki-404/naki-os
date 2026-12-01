package dev.naki.link;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.os.Build;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

/**
 * Keeps the Matter bridge alive: copies the bundled bridge out of the APK, starts Node once, listens on
 * 127.0.0.1 for the bridge's commands (token-checked, one client) and carries them out with {@link Actions}.
 * Holds a multicast lock (mDNS) and a partial wake lock so the Station still reaches the TV when the screen
 * is off.
 */
public final class LinkService extends Service {
    private static final String TAG = "NakiLink";
    private static final String CHANNEL = "link";

    /** Last pairing info from the bridge, for the screen. */
    static volatile JSONObject pairing;
    static volatile String status = "Запускается…";
    static volatile Runnable listener;

    /** The devices the bridge serves (id, name, kind), for the screen's checklist. */
    static volatile JSONArray devices = new JSONArray();
    /**
     * Rename mode: a command from «Дом с Алисой» does nothing on the TV; the screen shows which outlet it was,
     * so the user can name it right. Ids found in this mode, in order, and the last one.
     */
    static volatile boolean renameMode;
    static final java.util.Set<String> identified = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    static volatile String lastIdentified;

    /** Every command from Alice with what the TV did, newest last; shown on screen and in `dumpsys`. */
    static final java.util.ArrayDeque<String> journal = new java.util.ArrayDeque<>();

    static void journal(String line) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date());
        synchronized (journal) {
            journal.addLast(t + "  " + line);
            while (journal.size() > 60) journal.removeFirst();
        }
        Log.i(TAG, line);
    }

    private static volatile boolean nodeStarted;
    private static volatile PrintWriter toBridge;

    private static final Map<String, String> appById = new java.util.concurrent.ConcurrentHashMap<>();
    /** The app in front, and which app outlets Alice currently sees as on. */
    private static volatile String foreground = "";
    private static final java.util.Set<String> appsOn = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    /** Windows that sit on top of an app without replacing it (keyboard, volume, system panels, us). */
    private static final java.util.Set<String> OVERLAYS = new java.util.HashSet<>(java.util.Arrays.asList(
            "com.android.systemui", "com.tcl.inputmethod.international", "com.google.android.inputmethod.latin",
            "com.tcl.suspension", "dev.naki.link", "android"));
    private WifiManager.MulticastLock multicast;
    private PowerManager.WakeLock cpu;
    private BroadcastReceiver screen;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, LinkService.class));
    }

    /** "Отвязать": the bridge erases its Matter identity and exits; the process restarts clean. */
    static void reset() {
        send(new JSONObjectBuilder().put("t", "reset").build());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Naki Link", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Naki Link")
                .setContentText("Управление Алисой включено")
                .setSmallIcon(R.drawable.icon)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(1, n);
        }

        multicast = getSystemService(WifiManager.class).createMulticastLock("naki-mdns");
        multicast.setReferenceCounted(false);
        multicast.acquire();
        cpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "naki:bridge");
        cpu.setReferenceCounted(false);
        cpu.acquire();

        screen = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                boolean on = Intent.ACTION_SCREEN_ON.equals(i.getAction());
                reportTv(on);
                if (!on) {
                    for (String id : appById.keySet()) if (appsOn.remove(id)) reportApp(id, false);
                    foreground = "";
                }
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        // Screen on/off are system broadcasts; nothing else may send to this receiver.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(screen, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screen, f);

        if (!nodeStarted) {
            nodeStarted = true;
            new Thread(null, this::runBridge, "naki-bridge", 8 * 1024 * 1024).start();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (screen != null) unregisterReceiver(screen);
        if (multicast != null) multicast.release();
        if (cpu != null) cpu.release();
        super.onDestroy();
    }

    /** What a button outlet does when switched on. */
    private String pressButton(String id) {
        String action = "";
        JSONArray d = devices;
        for (int i = 0; i < d.length(); i++) {
            JSONObject o = d.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) action = o.optString("action");
        }
        switch (action) {
            case "playpause": Actions.mediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); return "пауза/продолжить";
            case "volup": for (int i = 0; i < 3; i++) Actions.adjustVolume(this, android.media.AudioManager.ADJUST_RAISE); return "громче";
            case "voldown": for (int i = 0; i < 3; i++) Actions.adjustVolume(this, android.media.AudioManager.ADJUST_LOWER); return "тише";
            case "mute": Actions.adjustVolume(this, android.media.AudioManager.ADJUST_TOGGLE_MUTE); return "звук вкл/выкл";
            case "home": Actions.home(this); return "главный экран";
            case "back": Actions.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); return "назад";
            default: return "неизвестная кнопка";
        }
    }

    /** Commands from the native Matter types (test): video player playback/keys and the speaker's level. */
    private void nativeCommand(JSONObject msg) {
        String id = msg.optString("id"), action = msg.optString("action");
        String tag = "[" + id + " " + action + (msg.has("key") ? " " + msg.optString("key") : "")
                + (msg.has("level") ? " " + msg.optInt("level") : "") + "] ";
        switch (action) {
            case "play": Actions.mediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); journal(tag + "плей"); return;
            case "pause": Actions.pauseMedia(this); journal(tag + "пауза"); return;
            case "stop": Actions.mediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_STOP); journal(tag + "стоп"); return;
            case "level":
                Actions.setVolume(this, msg.optInt("level") / 254.0);
                journal(tag + "громкость " + Math.round(msg.optInt("level") / 2.54) + "%");
                return;
            case "key":
                String key = msg.optString("key");
                switch (key) {
                    case "VolumeUp": Actions.adjustVolume(this, android.media.AudioManager.ADJUST_RAISE); break;
                    case "VolumeDown": Actions.adjustVolume(this, android.media.AudioManager.ADJUST_LOWER); break;
                    case "Mute": Actions.adjustVolume(this, android.media.AudioManager.ADJUST_TOGGLE_MUTE); break;
                    case "Exit": case "Backward": Actions.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); break;
                    case "RootMenu": Actions.home(this); break;
                    case "Play": Actions.mediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); break;
                    case "Pause": Actions.pauseMedia(this); break;
                    default: break;
                }
                journal(tag + "кнопка " + key);
                return;
            default:
                journal(tag + "не знаю такую команду");
        }
    }

    /** `adb shell dumpsys activity service dev.naki.link` prints the journal, even after the screen slept. */
    @Override
    protected void dump(java.io.FileDescriptor fd, PrintWriter out, String[] args) {
        out.println("Naki Link: " + status + (renameMode ? " (rename mode)" : ""));
        synchronized (journal) {
            for (String l : journal) out.println(l);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- bridge process ---------------------------------------------------------------------------------

    private void runBridge() {
        try {
            File script = extractBridge();
            File storage = new File(getFilesDir(), "matter");
            storage.mkdirs();

            byte[] raw = new byte[24];
            new SecureRandom().nextBytes(raw);
            StringBuilder token = new StringBuilder();
            for (byte b : raw) token.append(String.format("%02x", b));

            ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            JSONArray devices = Devices.build(getPackageManager());
            LinkService.devices = devices;
            for (int i = 0; i < devices.length(); i++) {
                JSONObject d = devices.getJSONObject(i);
                if (d.has("pkg")) appById.put(d.getString("id"), d.getString("pkg"));
            }
            JSONObject cfg = new JSONObject()
                    .put("port", server.getLocalPort())
                    .put("token", token.toString())
                    .put("storage", storage.getAbsolutePath())
                    .put("devices", devices);
            String iface = wifiInterface();
            if (iface != null) cfg.put("iface", iface);
            cfg.put("ifaces", interfaces(iface));
            cfg.put("cloud", cloudConfig());
            cloudState = "connecting";
            String mac = wifiMac(iface);
            if (mac != null) cfg.put("mac", mac);
            else Log.w(TAG, "no Wi-Fi MAC: «Дом с Алисой» will refuse the devices (naki.py link install sets it)");

            new Thread(() -> serve(server, token.toString()), "naki-control").start();
            status = "Запускается Matter…";
            notifyScreen();
            // Small and quiet: a 64 MB old space, a 1 MB young generation (the bridge allocates little and
            // often), one V8 helper thread and two libuv workers instead of four each — it idles almost always.
            try {
                android.system.Os.setenv("UV_THREADPOOL_SIZE", "2", true);
            } catch (Exception e) {
                Log.w(TAG, "UV_THREADPOOL_SIZE", e);
            }
            int code = NodeRuntime.startNode(new String[]{
                    "node", "--max-old-space-size=64", "--max-semi-space-size=1", "--optimize-for-size",
                    "--v8-pool-size=1", script.getAbsolutePath(), cfg.toString()});
            Log.w(TAG, "bridge exited with " + code + "; restarting the app process");
        } catch (Throwable t) {
            Log.e(TAG, "bridge failed", t);
            status = "Ошибка: " + t.getMessage();
            notifyScreen();
        }
        // Node cannot start twice in one process: come back in a fresh one.
        AlarmManager am = getSystemService(AlarmManager.class);
        PendingIntent pi = PendingIntent.getForegroundService(this, 0, new Intent(this, LinkService.class),
                PendingIntent.FLAG_IMMUTABLE);
        am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 3000, pi);
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /** The bundled bridge, copied out of the APK when this version runs for the first time. */
    private File extractBridge() throws Exception {
        File dir = new File(getFilesDir(), "bridge");
        dir.mkdirs();
        File out = new File(dir, "main.mjs");
        File stamp = new File(dir, "version");
        long version = getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        long installed = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
        String want = version + ":" + installed;
        if (out.exists() && stamp.exists() && want.equals(read(stamp))) return out;
        try (InputStream in = getAssets().open("bridge/main.mjs"); OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        try (OutputStream os = new FileOutputStream(stamp)) {
            os.write(want.getBytes(StandardCharsets.UTF_8));
        }
        return out;
    }

    private static String read(File f) throws Exception {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f),
                StandardCharsets.UTF_8))) {
            String s = r.readLine();
            return s == null ? "" : s.trim();
        }
    }

    /**
     * The TV's Wi-Fi MAC, which Matter reports and Yandex checks. Android gives apps only zeros, so the
     * installer reads it over ADB into Settings.Global "naki_link_mac"; the interface is the fallback.
     */
    private String wifiMac(String iface) {
        String s = android.provider.Settings.Global.getString(getContentResolver(), "naki_link_mac");
        if (s != null && s.matches("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}") && !s.startsWith("00:00:00:00")) {
            return s.toLowerCase(java.util.Locale.ROOT);
        }
        try {
            java.net.NetworkInterface ni = iface == null ? null : java.net.NetworkInterface.getByName(iface);
            byte[] hw = ni == null ? null : ni.getHardwareAddress();
            if (hw != null && hw.length == 6 && (hw[0] | hw[1] | hw[2] | hw[3]) != 0
                    && !(hw[0] == 0x02 && hw[1] == 0 && hw[2] == 0)) {
                StringBuilder b = new StringBuilder();
                for (byte x : hw) b.append(b.length() == 0 ? "" : ":").append(String.format("%02x", x));
                return b.toString();
            }
        } catch (Exception ignored) {
            // no MAC from the interface either
        }
        return null;
    }

    /**
     * The active network's addresses in the shape of Node's os.networkInterfaces(). Apps that target Android 11+
     * cannot list interfaces over netlink, which is what Node does; Java still sees them through LinkProperties.
     */
    private JSONArray interfaces(String iface) {
        JSONArray out = new JSONArray();
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            Network n = cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp == null || iface == null) return out;
            java.net.NetworkInterface ni = java.net.NetworkInterface.getByName(iface);
            int index = ni == null ? 0 : ni.getIndex();
            for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                java.net.InetAddress a = la.getAddress();
                boolean v4 = a instanceof java.net.Inet4Address;
                String addr = a.getHostAddress();
                int pct = addr.indexOf('%');
                if (pct >= 0) addr = addr.substring(0, pct);
                JSONObject e = new JSONObject()
                        .put("name", iface)
                        .put("address", addr)
                        .put("netmask", netmask(la.getPrefixLength(), v4))
                        .put("family", v4 ? "IPv4" : "IPv6")
                        .put("mac", "00:00:00:00:00:00")
                        .put("internal", false)
                        .put("cidr", addr + "/" + la.getPrefixLength());
                if (!v4) e.put("scopeid", a.isLinkLocalAddress() ? index : 0);
                out.put(e);
            }
        } catch (Exception e) {
            Log.w(TAG, "interfaces", e);
        }
        return out;
    }

    private static String netmask(int prefix, boolean v4) {
        int bytes = v4 ? 4 : 16;
        byte[] m = new byte[bytes];
        for (int i = 0; i < bytes; i++) {
            int bits = Math.max(0, Math.min(8, prefix - i * 8));
            m[i] = (byte) (bits == 0 ? 0 : (0xFF << (8 - bits)) & 0xFF);
        }
        try {
            String s = java.net.InetAddress.getByAddress(m).getHostAddress();
            return v4 ? s : s.replaceAll("(^|:)0(:0)+(:|$)", "::").replaceFirst(":::", "::");
        } catch (Exception e) {
            return v4 ? "255.255.255.0" : "ffff:ffff:ffff:ffff::";
        }
    }

    private String wifiInterface() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network n = cm.getActiveNetwork();
        LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
        return lp == null ? null : lp.getInterfaceName();
    }

    // ---- control socket ---------------------------------------------------------------------------------

    private void serve(ServerSocket server, String token) {
        while (true) {
            try (Socket s = server.accept()) {
                if (!s.getInetAddress().isLoopbackAddress()) continue;
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                JSONObject hello = new JSONObject(in.readLine());
                if (!"hello".equals(hello.optString("t")) || !token.equals(hello.optString("token"))) {
                    Log.w(TAG, "control socket: wrong token, closing");
                    continue;
                }
                toBridge = new PrintWriter(new java.io.OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
                reportTv(Actions.isOn(this));
                String line;
                while ((line = in.readLine()) != null) handle(new JSONObject(line));
            } catch (Exception e) {
                Log.w(TAG, "control socket", e);
            } finally {
                toBridge = null;
            }
        }
    }

    private void handle(JSONObject msg) {
        switch (msg.optString("t")) {
            case "pairing":
                pairing = msg;
                JSONArray devs = msg.optJSONArray("devices");
                int total = devs == null ? 0 : devs.length(), done = 0;
                for (int i = 0; i < total; i++) if (devs.optJSONObject(i).optBoolean("commissioned")) done++;
                status = total == 1 ? (done == 1 ? "Подключено к Алисе" : "Ждёт подключения к Алисе")
                        : done == total ? "Всё подключено к Алисе" : "Подключено " + done + " из " + total;
                notifyScreen();
                break;
            case "cloud_status":
                cloudState = msg.optString("state");
                if (msg.has("linked")) cloudLinked = msg.optBoolean("linked");
                notifyScreen();
                break;
            case "cloud_code":
                cloudCode = msg.optString("code");
                cloudCodeUntil = System.currentTimeMillis() + msg.optLong("ttl", 600) * 1000;
                notifyScreen();
                break;
            case "cloud_linked":
                saveLink(msg.optString("user"), msg.optString("sig"));
                cloudLinked = true;
                cloudCode = null;
                journal("Наки: телевизор привязан к Алисе");
                notifyScreen();
                break;
            case "cloud_cmd": {
                final JSONObject m = msg;
                CLOUD.execute(() -> {
                    Object[] r = CloudCommands.run(this, m);
                    send(new JSONObjectBuilder().put("t", "cloud_reply").put("id", m.optInt("id"))
                            .put("ok", r[0]).put("say", r[1]).build());
                    journal("[naki " + m.optString("cmd") + "] " + r[1]);
                    notifyScreen();
                });
                break;
            }
            case "ready":
                if (pairing == null) status = "Matter работает";
                notifyScreen();
                break;
            case "cmd":
                if (msg.has("action")) {
                    nativeCommand(msg);
                    notifyScreen();
                    break;
                }
                String id = msg.optString("id");
                boolean on = msg.optBoolean("on");
                String what = "[" + id + (on ? " on" : " off") + "] «" + nameOf(id) + "» " + (on ? "вкл" : "выкл");
                if (renameMode) {
                    identified.add(id);
                    lastIdentified = id;
                    journal(what + " → режим переименования, ничего не делаю");
                    notifyScreen();
                    showScreen();
                    break;
                }
                if ("button".equals(msg.optString("kind"))) {
                    if (on) journal(what + " → " + pressButton(id));
                    break;
                }
                if ("speaker".equals(id)) {
                    Actions.adjustVolume(this, on ? android.media.AudioManager.ADJUST_UNMUTE : android.media.AudioManager.ADJUST_MUTE);
                    journal(what + " → " + (on ? "звук включён" : "звук выключен"));
                } else if ("tv".equals(id) || "player".equals(id)) {
                    boolean wasOn = Actions.isOn(this);
                    if (on) Actions.wake(this);
                    else Actions.sleep(this);
                    journal(what + " → " + (on ? (wasOn ? "уже включён" : "бужу телевизор") : "усыпляю телевизор"));
                } else if (appById.containsKey(id)) {
                    if (on) Actions.openApp(this, appById.get(id));
                    else Actions.home(this);
                    journal(what + " → " + (on ? "открываю " + appById.get(id) : "на главный экран"));
                } else {
                    journal(what + " → неизвестное устройство " + id);
                }
                notifyScreen();
                break;
            default:
                break;
        }
    }

    /** Brings the Naki Link screen forward (rename mode: the user is looking at the TV for the answer). */
    private void showScreen() {
        try {
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not show the screen", e);
        }
    }

    /** After rename mode: tell Alice the real state again (taps there changed nothing). */
    static void syncTv(Context c) {
        reportTv(Actions.isOn(c));
        appsOn.clear();
        for (String id : appById.keySet()) reportApp(id, false);
        onForeground(foreground);
    }

    static String foreground() {
        return foreground;
    }

    // ---- «Наки» skill (cloud) ----------------------------------------------------------------------
    static final String CLOUD_URL = "wss://naki-tv-link-2828e58e86a6.herokuapp.com/tv";
    static volatile String cloudState = "off";        // off / connecting / online / offline
    static volatile boolean cloudLinked;
    static volatile String cloudCode;
    static volatile long cloudCodeUntil;
    private static final java.util.concurrent.ExecutorService CLOUD = java.util.concurrent.Executors.newSingleThreadExecutor();

    static void requestPairCode() {
        send(new JSONObjectBuilder().put("t", "cloud_pair").build());
    }

    static void unlinkCloud(Context c) {
        c.getSharedPreferences("cloud", MODE_PRIVATE).edit().remove("links").apply();
        cloudLinked = false;
        cloudCode = null;
        send(new JSONObjectBuilder().put("t", "cloud_unlink").build());
        notifyScreen();
    }

    /** The TV's own secret (256 bit, made once, never leaves the TV except to naki-cloud) and its link passes. */
    private JSONObject cloudConfig() throws Exception {
        android.content.SharedPreferences sp = getSharedPreferences("cloud", MODE_PRIVATE);
        String key = sp.getString("key", null);
        if (key == null) {
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            StringBuilder b = new StringBuilder();
            for (byte x : raw) b.append(String.format("%02x", x));
            key = b.toString();
            sp.edit().putString("key", key).apply();
        }
        String url = android.provider.Settings.Global.getString(getContentResolver(), "naki_link_cloud");
        return new JSONObject().put("url", url != null && url.startsWith("wss://") ? url : CLOUD_URL).put("key", key)
                .put("links", new JSONArray(sp.getString("links", "[]")));
    }

    private void saveLink(String user, String sig) {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("cloud", MODE_PRIVATE);
            JSONArray old = new JSONArray(sp.getString("links", "[]")), out = new JSONArray();
            for (int i = 0; i < old.length(); i++) if (!user.equals(old.getJSONObject(i).optString("user"))) out.put(old.get(i));
            out.put(new JSONObject().put("user", user).put("sig", sig));
            sp.edit().putString("links", out.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "could not save the link", e);
        }
    }

    /** Called by the accessibility service: an app outlet is on exactly while its app is in front. */
    static void onForeground(String pkg) {
        if (pkg == null || OVERLAYS.contains(pkg)) return;
        foreground = pkg;
        if (renameMode) return;
        for (Map.Entry<String, String> e : appById.entrySet()) {
            boolean on = e.getValue().equals(pkg);
            if (on != appsOn.contains(e.getKey())) {
                if (on) appsOn.add(e.getKey());
                else appsOn.remove(e.getKey());
                reportApp(e.getKey(), on);
            }
        }
    }

    private static void reportApp(String id, boolean on) {
        Log.i(TAG, "state " + id + " -> " + (on ? "on" : "off"));
        send(new JSONObjectBuilder().put("t", "state").put("id", id).put("on", on).build());
    }

    static String nameOf(String id) {
        JSONArray d = devices;
        for (int i = 0; i < d.length(); i++) {
            JSONObject o = d.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) return o.optString("name");
        }
        return id;
    }

    private static void reportTv(boolean on) {
        send(new JSONObjectBuilder().put("t", "state").put("id", "tv").put("on", on).build());
    }

    /** Socket writes never run on the main thread (Android forbids network I/O there). */
    private static final java.util.concurrent.ExecutorService OUT =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private static void send(JSONObject msg) {
        String line = msg.toString();
        OUT.execute(() -> {
            PrintWriter w = toBridge;
            if (w != null) w.println(line);
        });
    }

    private static void notifyScreen() {
        Runnable r = listener;
        if (r != null) r.run();
    }

    /** JSONObject.put throws a checked exception; this keeps the call sites short. */
    private static final class JSONObjectBuilder {
        private final JSONObject o = new JSONObject();

        JSONObjectBuilder put(String k, Object v) {
            try {
                o.put(k, v);
            } catch (Exception ignored) {
                // keys are constants
            }
            return this;
        }

        JSONObject build() {
            return o;
        }
    }
}
