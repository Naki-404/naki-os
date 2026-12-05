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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
    /**
     * The only hosts `settings put global naki_link_cloud wss://…/tv` may point the TV at (anyone with ADB could
     * otherwise hand the TV, its key and its links to a server of theirs). An entry starting with a dot allows that
     * domain's subdomains too — add the owner's own domain here as ".example.com" once it exists.
     */
    static final String[] ALLOWED_HOSTS = {"naki-tv-link-2828e58e86a6.herokuapp.com"};

    // ---- state for the screen ----------------------------------------------------------------------
    static volatile Runnable listener;
    static volatile String cloudState = "off";        // off / connecting / online / offline
    static volatile boolean homeLinked, dialogLinked;  // «Умный дом», «Наки»
    static volatile String cloudCode;
    static volatile long cloudCodeUntil;
    /** Why the cloud gave no code (too many tries, all codes taken), shown instead of the code until the next try. */
    static volatile String pairError;

    /**
     * A new account asks to control the TV («Дом с Алисой» or the «Наки ТВ» skill, after the code was said): the
     * screen asks before the cloud lets it in. Answered with {t:"confirm", rid, ok} within CONFIRM_MS.
     */
    static final long CONFIRM_MS = 120_000;
    static volatile String confirmRid, confirmVia;
    static volatile long confirmUntil;

    /** State last sent to the cloud (null after a reconnect: sent again), and when; see reportState. */
    private static String lastReport, pendingReport;
    private static long lastReportAt;
    private static boolean reportQueued;
    /** {t:"bye"} went out for this screen-off: one is enough. */
    private static volatile boolean byeSent;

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
    /** Commands that do something, one after another (a new one cancels the background work of the last). */
    private static final ExecutorService COMMANDS = Executors.newSingleThreadExecutor(r -> new Thread(r, "naki-commands"));
    /** Looks at the state or the screen never wait behind a long command (a Kinopoisk search takes seconds). */
    private static final ExecutorService POLLS = Executors.newFixedThreadPool(2, r -> new Thread(r, "naki-polls"));
    private static final java.util.Set<String> POLL_COMMANDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "sh_state", "sh_devices", "screen", "what_playing", "catalog", "history", "limit_left", "update_check"));
    /** Small messages to the cloud (state, bye, answers to the screen's questions): off the main thread, in order. */
    private static final ScheduledExecutorService OUT = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "naki-out"));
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
                .setSmallIcon(R.drawable.ic_notify)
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
                if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                    foreground = "";
                    bye();   // the TV may sleep in a moment and take the line with it: tell the cloud first
                } else {
                    byeSent = false;
                    if (cloud != null) cloud.reconnectNow();
                    Watcher.reportSoon(300);
                }
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        // Screen on/off are system broadcasts; nothing else may send to this receiver.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(screen, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screen, f);

        cloud = new CloudSocket(cloudUrl(), new CloudSocket.Listener() {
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
        Watcher.start(this);
        // Left over from Naki Link 1.1 (Matter bridge on Node): its storage and the unpacked script.
        new Thread(() -> {
            deleteTree(new java.io.File(getFilesDir(), "matter"));
            deleteTree(new java.io.File(getFilesDir(), "bridge"));
            deleteTree(new java.io.File(getFilesDir(), "vosk-ru"));   // the voice model of a 1.3 test build
        }, "naki-cleanup").start();
    }

    /** The cloud's address: the `naki_link_cloud` setting if it names an allowed host (ALLOWED_HOSTS), else CLOUD_URL. */
    private String cloudUrl() {
        String override = android.provider.Settings.Global.getString(getContentResolver(), "naki_link_cloud");
        if (override == null || override.trim().isEmpty()) return CLOUD_URL;
        override = override.trim();
        String host = null;
        try {
            java.net.URI u = java.net.URI.create(override);
            if ("wss".equalsIgnoreCase(u.getScheme()) && u.getUserInfo() == null) host = u.getHost();
        } catch (IllegalArgumentException ignored) {
            // not an address at all
        }
        if (host != null && hostAllowed(host)) return override;
        journal("Адрес облака из настроек (naki_link_cloud) не из списка разрешённых — подключаюсь к обычному");
        return CLOUD_URL;
    }

    /** host is one of ALLOWED_HOSTS, or a subdomain of an entry that starts with a dot. */
    static boolean hostAllowed(String host) {
        String h = host.toLowerCase(java.util.Locale.ROOT);
        for (String a : ALLOWED_HOSTS) {
            String w = a.toLowerCase(java.util.Locale.ROOT);
            if (w.startsWith(".") ? h.endsWith(w) && h.length() > w.length() : h.equals(w)) return true;
        }
        return false;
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
        // `dumpsys activity service dev.naki.link/.LinkService screen`: what the voice commands can see now
        LinkAccessibility a = LinkAccessibility.instance;
        if (args != null && args.length > 0 && "screen".equals(args[0]) && a != null) a.describe(out);
        // `… meta`: what each player's session tells about its title (keys, cover bitmaps and links)
        if (args != null && args.length > 0 && "meta".equals(args[0])) NakiMedia.describe(this, out);
        // `… thumbs`: the recent titles and their covers (file, size, picture size)
        if (args != null && args.length > 0 && "thumbs".equals(args[0])) {
            for (JSONObject e : Watcher.recent(8, 30L * 24 * 3600_000)) {
                java.io.File f = Watcher.thumbFile(this, Watcher.thumbId(e.optString("k")));
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                if (f.isFile()) android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
                out.println("  " + e.optString("t") + " · " + e.optString("app") + " · "
                        + (f.isFile() ? f.getName() + " " + f.length() + " B " + o.outWidth + "×" + o.outHeight : "no cover"));
            }
        }
        // `… kp Интерстеллар`: what Kinopoisk's catalogue answers
        if (args != null && args.length > 1 && "kp".equals(args[0]))
            Kinopoisk.describe(this, String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length)), out);
        // `… cmd {"cmd":"watch","title":"Дюна"}`: run a cloud command from adb (dumpsys needs the shell's DUMP right)
        if (args != null && args.length > 1 && "cmd".equals(args[0])) {
            try {
                Object[] r = CloudCommands.run(this, new JSONObject(String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length))));
                out.println("cmd → " + r[0] + " · " + r[1] + (r.length > 2 ? " · " + r[2] : ""));
            } catch (Exception e) {
                out.println("cmd failed: " + e);
            }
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
                synchronized (LinkService.class) {
                    lastReport = null;   // a new connection (or a restarted server) knows nothing yet
                }
                byeSent = false;
                setState("online");
                Watcher.reportSoon(0);
                break;
            case "pair_code": {
                String error = m.optString("error", "");
                if (!error.isEmpty()) {
                    cloudCode = null;
                    pairError = error.length() > 200 ? error.substring(0, 200) : error;
                    journal("Код не выдан: " + pairError);
                } else {
                    pairError = null;
                    cloudCode = m.optString("code");
                    cloudCodeUntil = System.currentTimeMillis() + m.optLong("ttl", 600) * 1000;
                }
                notifyScreen();
                break;
            }
            case "confirm":
                askConfirm(m.optString("rid"), m.optString("via"));
                break;
            case "linked": {
                String user = m.optString("user");
                saveLink(user, m.optString("sig"));
                cloudCode = null;
                confirmRid = null;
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
                (POLL_COMMANDS.contains(m.optString("cmd")) ? POLLS : COMMANDS).execute(() -> run(m));
                break;
            default:
                break;
        }
    }

    private void run(JSONObject m) {
        String cmd = m.optString("cmd");
        long started = android.os.SystemClock.elapsedRealtime();
        Object[] r = CloudCommands.run(this, m);
        long ms = android.os.SystemClock.elapsedRealtime() - started;
        try {
            // the id is the server's (a uuid string; a number from an older server) and goes back exactly as it came
            JSONObject reply = new JSONObject().put("t", "reply").put("id", m.opt("id")).put("ok", r[0]).put("say", r[1])
                    .put("ms", ms);
            if (r.length > 2 && r[2] != null) reply.put("data", r[2]);
            if (cloud != null) cloud.send(reply.toString());
        } catch (Exception e) {
            Log.w(TAG, "reply", e);
        }
        if (POLL_COMMANDS.contains(cmd)) {
            if (cmd.startsWith("sh_")) return;   // «Дом с Алисой» polling state: not a command
        } else {
            Watcher.reportSoon(800);   // volume, pause, title: the cloud's copy follows the command
        }
        journal(("home".equals(m.optString("via")) ? "[alice " : "[naki ") + cmd + "] " + r[1]);
        notifyScreen();
    }

    /**
     * Watcher (every tick, and soon after each command): the TV's state goes to the cloud when it changed and any
     * link exists, at most once a second. The cloud answers «Дом с Алисой» and «что идёт» from this copy.
     */
    static void reportState(JSONObject state) {
        if (!homeLinked && !dialogLinked) return;
        String now = state.toString();
        synchronized (LinkService.class) {
            if (now.equals(lastReport) && pendingReport == null) return;
            pendingReport = now;
            if (reportQueued) return;   // the queued send takes the newest
            reportQueued = true;
            long wait = Math.max(0, lastReportAt + 1000 - System.currentTimeMillis());
            OUT.schedule(LinkService::flushState, wait, TimeUnit.MILLISECONDS);
        }
    }

    private static void flushState() {
        String s;
        synchronized (LinkService.class) {
            reportQueued = false;
            s = pendingReport;
            pendingReport = null;
            if (s == null || s.equals(lastReport)) return;
        }
        LinkService svc = running;
        if (svc == null || svc.cloud == null) return;
        // down: not marked as sent, so it goes again with the next change or after the reconnect's welcome
        if (svc.cloud.send("{\"t\":\"state\",\"data\":" + s + "}")) {
            synchronized (LinkService.class) {
                lastReport = s;
                lastReportAt = System.currentTimeMillis();
            }
        }
    }

    /**
     * The screen goes off (or Naki Link is about to put the TV to sleep): {t:"bye"}, so the cloud stops counting on
     * this TV at once instead of finding out from a missed ping. Best effort: the line may already be dying.
     */
    static void bye() {
        LinkService s = running;
        if (s == null || s.cloud == null || byeSent || (!homeLinked && !dialogLinked)) return;
        byeSent = true;
        OUT.execute(() -> s.cloud.send("{\"t\":\"bye\"}"));
    }

    static void requestPairCode() {
        LinkService s = running;
        if (s == null || s.cloud == null) return;
        pairError = null;
        notifyScreen();
        OUT.execute(() -> s.cloud.send("{\"t\":\"pair_code\"}"));
    }

    // ---- confirming a new link on the screen ----------------------------------------------------------------

    /** The cloud asks: an account said the code — let it in? The screen comes to the front and asks. */
    private void askConfirm(String rid, String via) {
        if (rid.isEmpty() || rid.length() > 100) return;
        confirmVia = via;
        confirmUntil = System.currentTimeMillis() + CONFIRM_MS;
        confirmRid = rid;
        journal("Алиса просит подключить " + viaName(via) + " — ответьте на экране");
        notifyScreen();
        if (MainActivity.visible) return;
        // The user is at the TV (they just read the code out): bring the screen up. Starting from the background is
        // allowed to apps with an accessibility service or the overlay permission; if it still does not show, a note.
        try {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (RuntimeException e) {
            Log.w(TAG, "confirm screen", e);
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (!MainActivity.visible && rid.equals(confirmRid))
                Watcher.show("Алиса просит подключить телевизор. Откройте Naki Link, чтобы подтвердить.", 15000);
        }, 2000);
    }

    /** «Дом с Алисой» / «навык Наки ТВ», for the question on the screen. */
    static String viaName(String via) {
        return "home".equals(via) ? "«Дом с Алисой»" : "навык «Наки ТВ»";
    }

    /** The answer from the screen; nothing is sent once the question has run out (the cloud gave up by then). */
    static void answerConfirm(String rid, boolean ok) {
        if (rid == null || !rid.equals(confirmRid)) return;
        confirmRid = null;
        boolean late = System.currentTimeMillis() > confirmUntil;
        notifyScreen();
        if (late) return;
        journal(ok ? "Подключение подтверждено на экране" : "Подключение отклонено на экране");
        LinkService s = running;
        if (s == null || s.cloud == null) return;
        OUT.execute(() -> {
            try {
                s.cloud.send(new JSONObject().put("t", "confirm").put("rid", rid).put("ok", ok).toString());
            } catch (org.json.JSONException e) {
                Log.w(TAG, "confirm", e);
            }
        });
    }

    /** «Отвязать»: the passes go, so every link (and every «Умный дом» token) ends. */
    static void unlinkAll(Context c) {
        c.getSharedPreferences("cloud", MODE_PRIVATE).edit().remove("links").apply();
        cloudCode = null;
        LinkService s = running;
        if (s != null && s.cloud != null) OUT.execute(() -> s.cloud.send("{\"t\":\"unlink\"}"));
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
