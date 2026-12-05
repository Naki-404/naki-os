package com.gathin.tvhome;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;

import java.util.List;
import java.util.regex.Pattern;

/** Handles market://launch?id=<package> (Android TV Remote "launch app" by package name), which the
 *  stock launcher normally serves: opens the app's TV launch intent, then the phone launch intent.
 *
 *  <p>Naki OS: the filter keeps BROWSABLE. The phone remote apps and the Google TV remote service send this as a
 *  browsable VIEW intent, and dropping the category could break «open app» from the phone on firmware we cannot
 *  test. Because any web page could then fire the link, what it may open is narrowed instead: a well-formed
 *  package name, an app the TV can actually launch (its leanback or launcher activity, never another component),
 *  and not one the theme hides with hidden_apps. Nothing else from the incoming intent is passed on. */
public class AppLaunchActivity extends Activity {
    /** Naki OS: a Java package name: dot-separated identifiers, at least two parts. */
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            Uri data = getIntent().getData();
            String pkg = data == null ? null : data.getQueryParameter("id");
            if (pkg != null) pkg = pkg.trim();
            // Naki OS: only well-formed names of apps the theme shows; the top bar's apps are taken out of the grid
            // but are still apps to open.
            Config cfg = isPackageName(pkg) ? Config.load(this) : null;
            if (cfg != null && allowed(pkg, cfg.hiddenApps, cfg.topBarApps)) {
                PackageManager pm = getPackageManager();
                Intent launch = pm.getLeanbackLaunchIntentForPackage(pkg);
                if (launch == null) launch = pm.getLaunchIntentForPackage(pkg);
                if (launch != null) startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException ignored) {
        } finally {
            finish();
        }
    }

    /** Naki OS: a syntactically valid package name (no path, query or wildcard tricks), at most 255 chars. */
    static boolean isPackageName(String pkg) {
        return pkg != null && pkg.length() <= 255 && PACKAGE.matcher(pkg).matches();
    }

    /** Naki OS: not hidden by the theme (hidden_apps), unless it is one of the top bar's apps (moved, not hidden). */
    static boolean allowed(String pkg, List<String> hidden, List<String> topBar) {
        if (!isPackageName(pkg)) return false;
        return !hidden.contains(pkg) || topBar.contains(pkg);
    }
}
