package dev.naki.link;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/** The only things the bridge can make the TV do. Nothing here runs shell commands or arbitrary intents. */
final class Actions {
    private static final String TAG = "NakiLink";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Actions() {}

    static boolean isOn(Context c) {
        return c.getSystemService(PowerManager.class).isInteractive();
    }

    @SuppressWarnings("deprecation")
    static void wake(Context c) {
        PowerManager pm = c.getSystemService(PowerManager.class);
        if (pm.isInteractive()) return;
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "naki:wake");
            wl.acquire(5000);
        } catch (RuntimeException e) {
            Log.w(TAG, "wake lock refused", e);
        }
        // Some firmware ignores ACQUIRE_CAUSES_WAKEUP from apps; an activity with turnScreenOn does it there.
        MAIN.postDelayed(() -> {
            if (!pm.isInteractive()) {
                try {
                    c.startActivity(new Intent(c, WakeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (RuntimeException e) {
                    Log.w(TAG, "wake activity refused", e);
                }
            }
        }, 700);
    }

    static void sleep(Context c) {
        LinkService.bye();   // before the screen goes: the line may not outlive it
        LinkAccessibility a11y = LinkAccessibility.instance;
        if (a11y != null && a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)) return;
        Log.w(TAG, "sleep: accessibility service is not on (naki.py link install turns it on)");
    }

    static void openApp(Context c, String pkg) {
        boolean asleep = !isOn(c);
        if (asleep) wake(c);
        MAIN.postDelayed(() -> {
            PackageManager pm = c.getPackageManager();
            Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i == null) i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) {
                Log.w(TAG, "not installed: " + pkg);
                return;
            }
            try {
                c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
            } catch (RuntimeException e) {
                Log.w(TAG, "could not open " + pkg, e);
            }
        }, asleep ? 1800 : 0);
    }

    /**
     * "Алиса, выключи Кинопоиск": pause what is playing first (a video app keeps playing behind Home
     * otherwise), then go to the home screen.
     */
    static void home(Context c) {
        pauseMedia(c);
        MAIN.postDelayed(() -> {
            try {
                c.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) {
                Log.w(TAG, "home refused", e);
            }
        }, 400);
    }

    /** Sends media Pause to whichever app holds the media session, the same key a remote's Pause sends. */
    static void pauseMedia(Context c) {
        mediaKey(c, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE);
    }

    static void mediaKey(Context c, int key) {
        android.media.AudioManager am = c.getSystemService(android.media.AudioManager.class);
        if (am == null) return;
        long now = android.os.SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, key, 0));
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, key, 0));
    }

    /** Volume as a share of the TV's scale (0..1); shows the TV's own volume bar. */
    static void setVolume(Context c, double share) {
        android.media.AudioManager am = c.getSystemService(android.media.AudioManager.class);
        int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        int v = (int) Math.round(Math.max(0, Math.min(1, share)) * max);
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, v, android.media.AudioManager.FLAG_SHOW_UI);
    }

    static void adjustVolume(Context c, int direction) {
        android.media.AudioManager am = c.getSystemService(android.media.AudioManager.class);
        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, direction, android.media.AudioManager.FLAG_SHOW_UI);
    }

    static void globalAction(int action) {
        LinkAccessibility a11y = LinkAccessibility.instance;
        if (a11y != null) a11y.performGlobalAction(action);
    }
}
