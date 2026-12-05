// The TV commands anything other than the rules parser may ask for: the model (brain.mjs) and the grammar intents
// of the skill console (parse.mjs). toCommand() takes a loose object { cmd, ...arguments } and returns exactly what
// parse.mjs would produce, with every argument checked and in range, or null.
// Not on the model's list on purpose: tv_off (a misheard phrase must not switch the TV off), pairing, unlinking and
// updating Naki Link. Grammar intents are written by the skill's owner, so they may also switch the TV off.

export const APPS = [
    { key: "kinopoisk", pkg: "ru.kinopoisk.tv", say: "Кинопоиск", words: ["кинопоиск", "кино поиск", "кинопоиске", "кинопоиска"] },
    { key: "youtube", pkg: "com.google.android.youtube.tv", say: "Ютуб", words: ["ютуб", "ютубе", "ютуба", "youtube", "ютюб"] },
    { key: "ytmusic", pkg: "com.google.android.youtube.tvmusic", say: "Ютуб Музыку", words: ["ютуб музык", "youtube music", "музыку ютуб"] },
    { key: "appletv", pkg: "com.apple.atve.androidtv.appletv", say: "Эпл ТВ", words: ["эпл тв", "apple tv", "эппл тв", "эпл"] },
    { key: "play", pkg: "com.android.vending", say: "Плей Маркет", words: ["плей маркет", "google play", "плеймаркет", "магазин приложений"] },
    { key: "ivi", pkg: "ru.ivi.client", say: "Иви", words: ["иви", "ivi"] },
    { key: "okko", pkg: "ru.more.play", say: "Окко", words: ["окко", "okko"] },
    { key: "wink", pkg: "ru.rt.video.app.tv", say: "Винк", words: ["винк", "wink"] },
    { key: "vk", pkg: "com.vk.tv", say: "ВК Видео", words: ["вк видео", "вконтакте видео", "vk видео"] },
    { key: "anixart", pkg: "com.swiftsoft.anixartd", say: "Аниксарт", words: ["аниксарт", "аникс арт", "anixart", "аниксар"] },
];

/** TCL's picture and sound modes by how they are said. */
export const PICTURE_MODES = { кино: "Кино", спорт: "Спорт", стандарт: "Стандарт", динамич: "Динамический", интеллект: "Интеллектуальный",
    умн: "Интеллектуальный", режисс: "FILMMAKER MODE", филммейкер: "FILMMAKER MODE", filmmaker: "FILMMAKER MODE" };
export const SOUND_MODES = { кино: "Кино", музык: "Музыка", голос: "Чистый голос", диалог: "Чистый голос", речь: "Чистый голос",
    игр: "Игра", спорт: "Спорт", стандарт: "Стандарт" };

const appOf = key => APPS.find(a => a.key === key);

const int = (v, lo, hi) => {
    if (v === null || v === undefined || v === "" || typeof v === "boolean") return null;
    const n = Math.round(Number(v));
    return Number.isFinite(n) && n >= lo && n <= hi ? n : null;
};
const str = (v, max) => {
    if (typeof v !== "string") return null;
    const s = v.replace(/[\u0000-\u001f]/g, " ").replace(/\s+/g, " ").trim();
    return s.length && s.length <= max ? s : null;
};

const SIMPLE = ["pause", "resume", "next", "prev", "back", "home", "mute", "unmute", "quick_menu", "what_playing", "play_first", "limit_left"];
/** Written by the skill's owner in the console, never by the model. */
const GRAMMAR_ONLY = ["tv_off", "stop", "update_check", "update_link"];

/**
 * A loose command → what parse.mjs would produce, or null if anything is off the whitelist.
 * grammar: the object comes from a grammar intent of the skill console (a few more plain commands are allowed).
 */
export function toCommand(o, { grammar = false } = {}) {
    if (!o || typeof o !== "object") return null;
    if (SIMPLE.includes(o.cmd) || (grammar && GRAMMAR_ONLY.includes(o.cmd))) return { cmd: o.cmd };
    switch (o.cmd) {
        case "volume_up": case "volume_down": return { cmd: o.cmd, step: int(o.step ?? 3, 1, 20) ?? 3 };
        case "volume_set": { const level = int(o.level, 0, 100); return level === null ? null : { cmd: "volume_set", level }; }
        case "seek_rel": { const s = int(o.seconds, -3600, 3600); return s ? { cmd: "seek_rel", ms: s * 1000 } : null; }
        case "seek_abs": { const s = int(o.seconds, 0, 21600); return s === null ? null : { cmd: "seek_abs", ms: s * 1000 }; }
        case "nav": {
            if (!["up", "down", "left", "right", "center"].includes(o.dir)) return null;
            return { cmd: "nav", dir: o.dir, n: int(o.n ?? 1, 1, 10) ?? 1 };
        }
        case "open_app": { const a = appOf(o.app); return a ? { cmd: "open_app", pkg: a.pkg, app: a.say } : null; }
        case "search": case "watch": {
            const text = str(o.cmd === "search" ? o.query : o.title, 100);
            if (!text) return null;
            const a = ["kinopoisk", "youtube"].includes(o.app) ? appOf(o.app) : null;
            if (o.cmd === "search") return { cmd: "search", query: text, pkg: a?.pkg, app: a?.say };
            const alt = str(o.original, 100);
            return { cmd: "watch", title: text, ...(alt ? { alt } : {}), ...(a ? { pkg: a.pkg } : {}) };
        }
        case "episode": {
            const step = o.step === 1 || o.step === -1 ? o.step : 0;
            if (step) return { cmd: "episode", step };
            const title = str(o.title, 80), alt = str(o.original, 100);
            const season = int(o.season ?? 0, 0, 60), episode = int(o.episode ?? 0, 0, 400);
            if (season === null || episode === null) return null;
            if (!title && !season && !episode) return null;
            return { cmd: "episode", ...(title ? { title } : {}), ...(alt ? { alt } : {}),
                ...(season ? { season } : {}), ...(episode ? { episode } : {}) };
        }
        case "pick": { const n = int(o.n, 1, 20); return n === null ? null : n === 1 ? { cmd: "play_first" } : { cmd: "pick", n }; }
        case "press": { const text = str(o.text, 60); return text ? { cmd: "press", text, apps: false, title: false } : null; }
        case "type_text": { const text = str(o.text, 100); return text ? { cmd: "type_text", text } : null; }
        case "input": {
            if (o.n !== undefined) { const n = int(o.n, 1, 4); return n === null ? null : { cmd: "input", n }; }
            const name = str(o.name, 30);
            return name ? { cmd: "input", name: name.toLowerCase() } : null;
        }
        case "settings": return ["main", "wifi", "sound", "display", "bluetooth"].includes(o.page) ? { cmd: "settings", page: o.page } : null;
        case "sleep_timer": { const m = int(o.minutes, 0, 720); return m === null ? null : { cmd: "sleep_timer", ms: m * 60000 }; }
        case "sleep_after": return { cmd: "sleep_after", n: int(o.n ?? 1, 1, 5) ?? 1 };
        case "tracks": {
            if (!["subs", "audio"].includes(o.kind)) return null;
            const want = ["on", "off", "next", "original"].includes(o.want) ? o.want : /^[a-z]{2}$/.test(o.want ?? "") ? o.want : null;
            return want ? { cmd: "tracks", kind: o.kind, want } : null;
        }
        case "history": {
            const title = str(o.title, 60);
            return { cmd: "history", ...(title ? { title } : {}), ...(["today", "yesterday"].includes(o.day) ? { day: o.day } : {}) };
        }
        case "resume_last": { const title = str(o.title, 60); return { cmd: "resume_last", ...(title ? { title } : {}) }; }
        case "picture": {
            if (o.mode !== undefined) {
                const mode = Object.values(PICTURE_MODES).find(m => m.toLowerCase() === String(o.mode).toLowerCase());
                return mode ? { cmd: "picture", mode } : null;
            }
            if (o.brightness !== undefined) { const b = int(o.brightness, 0, 100); return b === null ? null : { cmd: "picture", brightness: b }; }
            const d = int(o.delta, -50, 50);
            return d ? { cmd: "picture", delta: d } : null;
        }
        case "sound_mode": {
            const mode = Object.values(SOUND_MODES).find(m => m.toLowerCase() === String(o.mode ?? "").toLowerCase());
            return mode ? { cmd: "sound_mode", mode } : null;
        }
        case "scene": return ["cinema", "sport", "game", "normal"].includes(o.name) ? { cmd: "scene", name: o.name } : null;
        case "night": {
            if (o.on === false) return { cmd: "night", on: false };
            const cap = o.cap === undefined ? null : int(o.cap, 1, 100);
            return { cmd: "night", on: true, ...(cap ? { cap } : {}) };
        }
        case "evening": {
            if (o.on === false) return { cmd: "evening", on: false };
            const level = o.level === undefined ? null : int(o.level, 5, 100);
            return { cmd: "evening", on: true, ...(level ? { level } : {}) };
        }
        case "limit": { const m = int(o.minutes, 0, 720); return m === null ? null : { cmd: "limit", ms: m * 60000 }; }
        case "remind": {
            const m = int(o.minutes ?? 0, 0, 1440), text = str(o.text, 120);
            return m === null || !text ? null : { cmd: "remind", text, ms: m * 60000, ...(o.pause === true ? { pause: true } : {}) };
        }
        case "yt_latest": { const channel = str(o.channel, 60); return channel ? { cmd: "yt_latest", channel } : null; }
        default: return null;
    }
}
