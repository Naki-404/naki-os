package com.gathin.tvhome;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Naki OS: the «Продолжить просмотр» row's data: merging Naki Link with Watch Next, the time left, progress. */
public class ContinueWatchingTest {

    private static ContinueWatching.Entry link(String title) {
        return new ContinueWatching.Entry(title, title, "ru.kinopoisk.tv", 40, 1, 0, null, null);
    }

    private static ContinueWatching.Entry system(String title) {
        return new ContinueWatching.Entry(null, title, "com.example.tv", 10, 2, 0, "intent:#Intent;end", null);
    }

    @Test
    public void linkFirstThenWatchNextWithoutRepeats() {
        List<ContinueWatching.Entry> out = ContinueWatching.merge(
                Arrays.asList(link("Дюна: Часть вторая"), link("Severance")),
                Arrays.asList(system("Дюна. Часть вторая"), system("Shogun"), system("SEVERANCE")), 4);
        assertEquals(3, out.size());
        assertEquals("Дюна: Часть вторая", out.get(0).label);
        assertEquals("Severance", out.get(1).label);
        assertEquals("Shogun", out.get(2).label);
        assertFalse(out.get(0).fromWatchNext());
        assertTrue(out.get(2).fromWatchNext());
    }

    @Test
    public void mergeStopsAtMax() {
        List<ContinueWatching.Entry> many = new ArrayList<>();
        for (int i = 0; i < 6; i++) many.add(system("Title " + i));
        assertEquals(ContinueWatching.MAX, ContinueWatching.merge(Collections.emptyList(), many,
                ContinueWatching.MAX).size());
    }

    @Test
    public void titleKeyIgnoresCasePunctuationAndYo() {
        assertEquals(ContinueWatching.titleKey("Ёлки 3!"), ContinueWatching.titleKey("елки-3"));
        assertEquals("", ContinueWatching.titleKey(null));
    }

    @Test
    public void remainingRoundsUpToTheMinute() {
        assertNull(ContinueWatching.remaining(0));
        assertNull(ContinueWatching.remaining(-5));
        assertArrayEquals(new int[]{0, 1}, ContinueWatching.remaining(1));
        assertArrayEquals(new int[]{0, 34}, ContinueWatching.remaining(34 * 60_000L));
        assertArrayEquals(new int[]{1, 0}, ContinueWatching.remaining(60 * 60_000L));
        assertArrayEquals(new int[]{2, 5}, ContinueWatching.remaining(125 * 60_000L - 30_000));
    }

    @Test
    public void percentIsClampedAndUnknownWithoutDuration() {
        assertEquals(-1, ContinueWatching.percent(10, 0));
        assertEquals(-1, ContinueWatching.percent(0, 100));
        assertEquals(25, ContinueWatching.percent(25, 100));
        assertEquals(100, ContinueWatching.percent(150, 100));
    }
}
