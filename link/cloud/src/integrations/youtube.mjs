// «Включи последнее видео вДудя»: a channel's newest long video, without a YouTube API key.
// The channel comes from src/channels.json (names said often → channel id) or YouTube's own search (channels only),
// its newest uploads from the channel's public RSS feed of long videos (playlist UULF…, Shorts left out).
// Only the channel's name goes out, nothing about the user. Found channels are kept for a week, names that found
// nothing for 10 minutes; the same name asked twice at once is looked up once. The TV then opens the video by its id.
import fs from "node:fs";
import { warm as warmOrigin } from "./http-client.mjs";

const BASE = (process.env.YT_BASE || "https://www.youtube.com").replace(/\/+$/, "");   // tests point it at a fake
const WEEK = 7 * 86400000, MISS_MS = 10 * 60000;
const SECOND_TRY_MS = 700;   // the second search variant only if this much of the budget is left

const key = name => String(name ?? "").toLowerCase().replace(/ё/g, "е").replace(/\s+/g, " ").trim();

/** Spoken name → { id, title }: channels.json next to the sources, read once. */
const KNOWN = (() => {
    try {
        const raw = JSON.parse(fs.readFileSync(new URL("../channels.json", import.meta.url), "utf8"));
        const out = new Map();
        for (const [name, ch] of Object.entries(raw ?? {})) {
            if (/^UC[\w-]{22}$/.test(ch?.id ?? "") && typeof ch.title === "string") out.set(key(name), { id: ch.id, title: ch.title });
        }
        return out;
    } catch { return new Map(); }
})();

const channels = new Map();   // name → { id, title, at }
const misses = new Map();     // name → when the search found nothing
const inflight = new Map();   // name → the lookup running now
const HEADERS = {
    "Accept-Language": "ru,en;q=0.8",
    // an EU server gets YouTube's consent page without this (the «reject all» choice)
    Cookie: "SOCS=CAI",
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36",
};

/** GET within the deadline; with no time left the request is not started at all. */
async function get(url, deadline) {
    const ms = deadline - Date.now();
    if (ms < 150) throw new Error("no time left");
    const r = await fetch(url, { headers: HEADERS, signal: AbortSignal.timeout(ms) });
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    return r.text();
}

const unescape = s => s.replace(/&amp;/g, "&").replace(/&quot;/g, "\"").replace(/&#39;/g, "'").replace(/&lt;/g, "<").replace(/&gt;/g, ">")
    .replace(/\\u0026/g, "&").replace(/\\"/g, "\"");

async function searchChannel(name, k, deadline) {
    // YouTube's page differs between requests now and then: «вдудя» in the genitive may find nothing once, so a
    // second try goes with the word stems («поперечного» → «попереч»)
    const variants = [...new Set([name, name.split(/\s+/).map(w => w.length > 5 ? w.slice(0, -2) : w).join(" ")])];
    let m = null, tried = 0;
    for (const [i, q] of variants.entries()) {
        if (i > 0 && deadline - Date.now() < SECOND_TRY_MS) break;
        const html = await get(`${BASE}/results?search_query=${encodeURIComponent(q)}&sp=EgIQAg%253D%253D`, deadline);
        tried++;
        m = html.match(/"channelRenderer":\{"channelId":"(UC[\w-]{22})","title":\{"simpleText":"([^"]{1,100})"/)
            ?? html.match(/"channelRenderer":\{"channelId":"(UC[\w-]{22})"[\s\S]{0,300}?"(?:simpleText|text)":"([^"]{1,100})"/)
            ?? html.match(/"channelId":"(UC[\w-]{22})"[\s\S]{0,400}?"title":\{"simpleText":"([^"]{1,100})"/);
        if (m) break;
    }
    if (!m) {
        // every variant found nothing: remember that for a while; a search cut short by the deadline proves nothing
        if (tried === variants.length) misses.set(k, Date.now());
        if (misses.size > 300) misses.delete(misses.keys().next().value);
        return null;
    }
    const ch = { id: m[1], title: unescape(m[2]), at: Date.now() };
    channels.set(k, ch);
    if (channels.size > 300) channels.delete(channels.keys().next().value);
    return ch;
}

/** The channel for a spoken name: { id, title } or null. */
export async function findChannel(name, deadline) {
    const k = key(name);
    const known = KNOWN.get(k);
    if (known) return known;
    const hit = channels.get(k);
    if (hit && Date.now() - hit.at < WEEK) return hit;
    if (Date.now() - (misses.get(k) ?? -Infinity) < MISS_MS) return null;
    return searchChannel(name, k, deadline);
}

/** The newest entry of a YouTube feed: { video, title } or null. */
export function newestOf(xml) {
    const m = String(xml).match(/<entry>[\s\S]*?<yt:videoId>([\w-]{11})<\/yt:videoId>[\s\S]*?<title>([^<]*)<\/title>/);
    return m ? { video: m[1], title: unescape(m[2]).trim() } : null;
}

async function lookup(name, deadline) {
    const ch = await findChannel(name, deadline);
    if (!ch) return null;
    let xml;
    try {
        xml = await get(`${BASE}/feeds/videos.xml?playlist_id=UULF${ch.id.slice(2)}`, deadline);
    } catch (e) {
        if (/no time/.test(e?.message)) throw e;
        xml = await get(`${BASE}/feeds/videos.xml?channel_id=${ch.id}`, deadline);   // no long videos list
    }
    const v = newestOf(xml);
    return v ? { ...v, channel: ch.title } : null;
}

/**
 * { video, title, channel } of the channel's newest long video, or null (no such channel, YouTube did not answer).
 * The same name asked again while a lookup runs waits for that lookup.
 */
export function latestVideo(name, deadline) {
    const k = key(name);
    const running = inflight.get(k);
    if (running) return running;
    const p = lookup(name, deadline).finally(() => inflight.delete(k));
    inflight.set(k, p);
    return p;
}

/** Opens the connection to YouTube ahead of time. */
export function warm() { warmOrigin(BASE); }
