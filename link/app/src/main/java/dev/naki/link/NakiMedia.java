package dev.naki.link;

import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;

import java.util.List;

/**
 * Exists only so Android lets Naki Link see the players' media sessions (granted once over ADB with
 * `cmd notification allow_listener`). Through them: pause, play, exact seeking, next episode, what's playing.
 * Notifications themselves are never read.
 */
public final class NakiMedia extends NotificationListenerService {

    /** The session to control: the playing one, else the one of the app in front, else the most recent. */
    static MediaController current(Context c, String foregroundPkg) {
        try {
            MediaSessionManager m = c.getSystemService(MediaSessionManager.class);
            List<MediaController> all = m.getActiveSessions(new ComponentName(c, NakiMedia.class));
            MediaController front = null, any = null;
            for (MediaController mc : all) {
                PlaybackState s = mc.getPlaybackState();
                if (s != null && s.getState() == PlaybackState.STATE_PLAYING) return mc;
                if (front == null && mc.getPackageName().equals(foregroundPkg)) front = mc;
                if (any == null && s != null && s.getState() != PlaybackState.STATE_ERROR) any = mc;
            }
            return front != null ? front : any;
        } catch (SecurityException e) {
            return null;   // access to notifications not granted yet
        }
    }

    /** `dumpsys activity service dev.naki.link/.LinkService meta`: every session's metadata, for debugging. */
    static void describe(Context c, java.io.PrintWriter out) {
        try {
            MediaSessionManager m = c.getSystemService(MediaSessionManager.class);
            for (MediaController mc : m.getActiveSessions(new ComponentName(c, NakiMedia.class))) {
                MediaMetadata md = mc.getMetadata();
                out.println("session " + mc.getPackageName() + (md == null ? ": no metadata" : ":"));
                if (md == null) continue;
                for (String k : md.keySet()) {
                    android.graphics.Bitmap b = md.getBitmap(k);
                    if (b != null) {
                        out.println("  " + k + " = bitmap " + b.getWidth() + "x" + b.getHeight());
                        continue;
                    }
                    CharSequence t = md.getText(k);
                    String v = t != null ? t.toString() : String.valueOf(md.getLong(k));
                    out.println("  " + k + " = " + (v.length() > 160 ? v.substring(0, 160) + "…" : v));
                }
            }
        } catch (SecurityException e) {
            out.println("no access to sessions");
        }
    }

    /** The position right now, from the last reported position, its time and the playback speed. */
    static long position(MediaController mc) {
        PlaybackState s = mc.getPlaybackState();
        if (s == null) return 0;
        long pos = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING) {
            pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
        }
        return Math.max(0, pos);
    }

    static long duration(MediaController mc) {
        MediaMetadata md = mc.getMetadata();
        return md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
    }

    static boolean can(MediaController mc, long action) {
        PlaybackState s = mc.getPlaybackState();
        return s != null && (s.getActions() & action) != 0;
    }

    static String title(MediaController mc) {
        MediaMetadata md = mc.getMetadata();
        if (md == null) return null;
        String t = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        if (t == null || t.isEmpty()) t = md.getString(MediaMetadata.METADATA_KEY_TITLE);
        String a = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        if (a == null || a.isEmpty()) a = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
        if (t == null || t.isEmpty()) return null;
        return a == null || a.isEmpty() ? t : t + " — " + a;
    }

    static String clock(long ms) {
        long s = ms / 1000, h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, sec)
                : String.format(java.util.Locale.ROOT, "%d:%02d", m, sec);
    }
}
