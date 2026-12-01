package dev.naki.link;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/** A blank, see-through activity whose only job is to turn the screen on, then get out of the way. */
public final class WakeActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        new Handler(Looper.getMainLooper()).postDelayed(this::finish, 1200);
    }
}
