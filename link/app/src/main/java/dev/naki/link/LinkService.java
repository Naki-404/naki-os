package dev.naki.link;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.PrintWriter;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the TV on one outgoing connection to naki-cloud and carries out what Alice asks: through «Умный дом»
 * (a real «Телевизор» and app switches in «Дом с Алисой») and through the «Наки» skill (free speech). Nothing
 * listens for connections on the TV. A partial wake lock keeps the line up while the screen is off but the TV
 * is not asleep (music with the screen off).
 */
public final class LinkService extends Service {
    private static final String TAG = "NakiLink";
    private static final String CHANNEL = "link";
    static final String CLOUD_URL = "wss://naki-tv-link-2828e58e86a6.herokuapp.com/tv";

    // ---- state for the screen ----------------------------------------------------------------------
    static volatile Runnable listener;
    static volatile String cloudState = "off";        // off / connecting / online / offline
    static volatile boolean homeLinked, dialogLinked;  // «Умный дом», «Наки»
    static volatile String cloudCode;
    static volatile long cloudCodeUntil;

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

    /** The app in front (from the accessibility service); windows that sit on top of an app do not count. */
    private static volatile String foreground = "";
    private static final java.util.Set<String> OVERLAYS = new java.util.HashSet<>(java.util.Arrays.asList(
            "com.android.systemui", "com.tcl.inputmethod.international", "com.google.android.inputmethod.latin",
            "com.tcl.suspension", "dev.naki.link", "android"));

    private static volatile LinkService running;
    private static final ExecutorService COMMANDS = Executors.newSingleThreadExecutor();
    private CloudSocket cloud;
    private PowerManager.WakeLock cpu;
    private BroadcastReceiver screen;
    private ConnectivityManager.NetworkCallback network;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, LinkService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Naki Link", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Naki Link")
                .setContentText("Алиса управляет телевизором")
                .setSmallIcon(R.drawable.icon)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(1, n);
        }

        cpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "naki:cloud");
        cpu.setReferenceCounted(false);
        cpu.acquire();

        screen = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) foreground = "";
                else if (cloud != null) cloud.reconnectNow();
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        // Screen on/off are system broadcasts; nothing else may send to this receiver.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(screen, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screen, f);

        String override = android.provider.Settings.Global.getString(getContentResolver(), "naki_link_cloud");
        String url = override != null && override.startsWith("wss://") ? override : CLOUD_URL;
        cloud = new CloudSocket(url, new CloudSocket.Listener() {
            @Override
            public void onOpen(CloudSocket s) {
                setState("connecting");
                s.send(hello().toString());
            }

            @Override
            public void onText(String text) {
                try {
                    handle(new JSONObject(text));
                } catch (Exception e) {
                    Log.w(TAG, "bad message from the cloud", e);
                }
            }

            @Override
            public void onDown(String why) {
                Log.i(TAG, "cloud down: " + why);
                setState("offline");
            }
        });
        setState("connecting");
        cloud.start();

        network = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network net) {
                if (cloud != null) cloud.reconnectNow();
            }
        };
        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(network);
        recountLinks();
        keepAccess();
        // Left over from Naki Link 1.1 (Matter bridge on Node): its storage and the unpacked script.
        new Thread(() -> {
            deleteTree(new java.io.File(getFilesDir(), "matter"));
            deleteTree(new java.io.File(getFilesDir(), "bridge"));
            deleteTree(new java.io.File(getFilesDir(), "vosk-ru"));   // the voice model of a 1.3 test build
        }, "naki-cleanup").start();
    }

    /**
     * Android sometimes switches an app's accessibility service off when the app is updated; without it the
     * TV cannot sleep, see the app in front or type a search. With WRITE_SECURE_SETTINGS (granted once over
     * ADB) Naki Link puts its own two switches back: the accessibility service and the media-session access.
     */
    private void keepAccess() {
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        android.content.ContentResolver cr = getContentResolver();
        try {
            if (addTo(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    getPackageName() + "/" + LinkAccessibility.class.getName())) {
                android.provider.Settings.Secure.putInt(cr, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                journal("Служба спец. возможностей снова включена");
            }
            addTo(cr, "enabled_notification_listeners", getPackageName() + "/" + NakiMedia.class.getName());
        } catch (SecurityException e) {
            Log.w(TAG, "keepAccess", e);
        }
    }

    /** Adds a component to a ':'-separated secure setting if it is not there; true if it was added. */
    private boolean addTo(android.content.ContentResolver cr, String key, String component) {
        String cur = android.provider.Settings.Secure.getString(cr, key);
        if (cur != null && java.util.Arrays.asList(cur.split(":")).contains(component)) return false;
        android.provider.Settings.Secure.putString(cr, key, cur == null || cur.isEmpty() ? component : cur + ":" + component);
        return true;
    }

    private static void deleteTree(java.io.File f) {
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) deleteTree(k);
        if (f.exists() && !f.delete()) Log.w(TAG, "could not delete " + f);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = null;
        if (cloud != null) cloud.stop();
        if (network != null) getSystemService(ConnectivityManager.class).unregisterNetworkCallback(network);
        if (screen != null) unregisterReceiver(screen);
        if (cpu != null) cpu.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** `adb shell dumpsys activity service dev.naki.link` prints the state and the journal. */
    @Override
    protected void dump(java.io.FileDescriptor fd, PrintWriter out, String[] args) {
        out.println("Naki Link: cloud " + cloudState + ", Умный дом " + (homeLinked ? "привязан" : "нет")
                + ", Наки " + (dialogLinked ? "привязан" : "нет"));
        synchronized (journal) {
            for (String l : journal) out.println(l);
        }
    }

    // ---- protocol -----------------------------------------------------------------------------------

    private JSONObject hello() {
        try {
            return new JSONObject().put("t", "hello").put("key", key()).put("links", new JSONArray(prefs().getString("links", "[]")));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void handle(JSONObject m) {
        switch (m.optString("t")) {
            case "welcome":
                setState("online");
                break;
            case "pair_code":
                cloudCode = m.optString("code");
                cloudCodeUntil = System.currentTimeMillis() + m.optLong("ttl", 600) * 1000;
                notifyScreen();
                break;
            case "linked": {
                String user = m.optString("user");
                saveLink(user, m.optString("sig"));
                cloudCode = null;
                journal(user.startsWith("sh:") ? "Умный дом: телевизор добавлен в «Дом с Алисой»" : "Наки: телевизор привязан к Алисе");
                recountLinks();
                break;
            }
            case "unlinked":
                removeLink(m.optString("user"));
                journal("Умный дом: Алиса отвязала телевизор");
                recountLinks();
                break;
            case "cmd":
                COMMANDS.execute(() -> run(m));
                break;
            default:
                break;
        }
    }

    private void run(JSONObject m) {
        String cmd = m.optString("cmd");
        Object[] r = CloudCommands.run(this, m);
        try {
            JSONObject reply = new JSONObject().put("t", "reply").put("id", m.optInt("id")).put("ok", r[0]).put("say", r[1]);
            if (r.length > 2 && r[2] != null) reply.put("data", r[2]);
            if (cloud != null) cloud.send(reply.toString());
        } catch (Exception e) {
            Log.w(TAG, "reply", e);
        }
        if (cmd.startsWith("sh_")) return;   // «Дом с Алисой» polling state: not a command
        journal(("home".equals(m.optString("via")) ? "[alice " : "[naki ") + cmd + "] " + r[1]);
        notifyScreen();
    }

    static void requestPairCode() {
        LinkService s = running;
        if (s == null || s.cloud == null) return;
        COMMANDS.execute(() -> s.cloud.send("{\"t\":\"pair_code\"}"));
    }

    /** «Отвязать»: the passes go, so every link (and every «Умный дом» token) ends. */
    static void unlinkAll(Context c) {
        c.getSharedPreferences("cloud", MODE_PRIVATE).edit().remove("links").apply();
        cloudCode = null;
        LinkService s = running;
        if (s != null && s.cloud != null) COMMANDS.execute(() -> s.cloud.send("{\"t\":\"unlink\"}"));
        journal("Отвязано от Алисы");
        recount(c);
    }

    // ---- links (passes signed by the cloud; kept only here) -------------------------------------------

    private SharedPreferences prefs() {
        return getSharedPreferences("cloud", MODE_PRIVATE);
    }

    /** The TV's own secret: 256 bits, made once, never leaves the TV except to naki-cloud. */
    private String key() {
        String k = prefs().getString("key", null);
        if (k == null) {
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            StringBuilder b = new StringBuilder();
            for (byte x : raw) b.append(String.format("%02x", x));
            k = b.toString();
            prefs().edit().putString("key", k).apply();
        }
        return k;
    }

    private void saveLink(String user, String sig) {
        try {
            JSONArray old = new JSONArray(prefs().getString("links", "[]")), out = new JSONArray();
            for (int i = 0; i < old.length(); i++) if (!user.equals(old.getJSONObject(i).optString("user"))) out.put(old.get(i));
            out.put(new JSONObject().put("user", user).put("sig", sig));
            prefs().edit().putString("links", out.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "could not save the link", e);
        }
    }

    private void removeLink(String user) {
        try {
            JSONArray old = new JSONArray(prefs().getString("links", "[]")), out = new JSONArray();
            for (int i = 0; i < old.length(); i++) if (!user.equals(old.getJSONObject(i).optString("user"))) out.put(old.get(i));
            prefs().edit().putString("links", out.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "could not remove the link", e);
        }
    }

    private void recountLinks() {
        recount(this);
    }

    private static void recount(Context c) {
        boolean home = false, dialog = false;
        try {
            JSONArray l = new JSONArray(c.getSharedPreferences("cloud", MODE_PRIVATE).getString("links", "[]"));
            for (int i = 0; i < l.length(); i++) {
                if (l.getJSONObject(i).optString("user").startsWith("sh:")) home = true;
                else dialog = true;
            }
        } catch (Exception ignored) {
            // no links
        }
        homeLinked = home;
        dialogLinked = dialog;
        notifyScreen();
    }

    // ---- helpers ------------------------------------------------------------------------------------

    /** Called by the accessibility service with the package of each new window in front. */
    static void onForeground(String pkg) {
        if (pkg == null || OVERLAYS.contains(pkg)) return;
        foreground = pkg;
    }

    static String foreground() {
        return foreground;
    }

    private static void setState(String s) {
        cloudState = s;
        notifyScreen();
    }

    private static void notifyScreen() {
        Runnable r = listener;
        if (r != null) r.run();
    }
}
