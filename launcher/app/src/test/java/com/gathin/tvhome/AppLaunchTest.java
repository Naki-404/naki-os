package com.gathin.tvhome;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Naki OS: market://launch?id= opens only well-formed packages the theme does not hide (AppLaunchActivity). */
public class AppLaunchTest {

    @Test
    public void packageNames() {
        assertTrue(AppLaunchActivity.isPackageName("ru.kinopoisk.tv"));
        assertTrue(AppLaunchActivity.isPackageName("com.google.android.youtube.tv"));
        assertFalse(AppLaunchActivity.isPackageName(null));
        assertFalse(AppLaunchActivity.isPackageName(""));
        assertFalse(AppLaunchActivity.isPackageName("youtube"));
        assertFalse(AppLaunchActivity.isPackageName("com.example/.Main"));
        assertFalse(AppLaunchActivity.isPackageName("com..example"));
        assertFalse(AppLaunchActivity.isPackageName("com.example.*"));
        assertFalse(AppLaunchActivity.isPackageName("1com.example"));
        char[] longName = new char[300];
        Arrays.fill(longName, 'a');
        longName[1] = '.';
        assertFalse(AppLaunchActivity.isPackageName(new String(longName)));
    }

    @Test
    public void hiddenAppsStayClosedButTopBarAppsOpen() {
        List<String> hidden = Arrays.asList("com.tcl.t_solo", "com.example.topbar");
        List<String> topBar = Collections.singletonList("com.example.topbar");
        assertFalse(AppLaunchActivity.allowed("com.tcl.t_solo", hidden, topBar));
        assertTrue(AppLaunchActivity.allowed("com.example.topbar", hidden, topBar));
        assertTrue(AppLaunchActivity.allowed("ru.kinopoisk.tv", hidden, topBar));
        assertFalse(AppLaunchActivity.allowed("not a package", hidden, topBar));
    }
}
