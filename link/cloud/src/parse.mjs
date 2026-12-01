// Turns what the user said to the «Наки» skill into one TV command.
// Input: Alice request (request.command, request.nlu.tokens, request.nlu.entities, request.nlu.intents).
// Output: { cmd, ...args } or null. Grammar intents from the skill console win; the rest is a keyword
// parser good enough for everyday phrases ("пауза", "перемотай на минуту вперёд", "найди Дюну в кинопоиске").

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
];

const NUM_WORDS = {
    "ноль": 0, "один": 1, "одну": 1, "одна": 1, "два": 2, "две": 2, "три": 3, "четыре": 4, "пять": 5, "шесть": 6,
    "семь": 7, "восемь": 8, "девять": 9, "десять": 10, "одиннадцать": 11, "двенадцать": 12, "пятнадцать": 15,
    "двадцать": 20, "тридцать": 30, "сорок": 40, "пятьдесят": 50, "шестьдесят": 60, "семьдесят": 70,
    "восемьдесят": 80, "девяносто": 90, "сто": 100, "полчаса": 30, "полминуты": 30, "пару": 2, "пара": 2,
};

const norm = s => (s ?? "").toLowerCase().replace(/ё/g, "е").replace(/[^\p{L}\p{N}:\s-]/gu, " ").replace(/\s+/g, " ").trim();
const has = (t, ...words) => words.some(w => t.includes(w));

/** All numbers in the phrase: Yandex's own NUMBER entities first, then digits and number words. */
function numbers(req, t) {
    const ents = (req?.nlu?.entities ?? []).filter(e => e.type === "YANDEX.NUMBER").map(e => e.value);
    if (ents.length) return ents;
    const out = [];
    let acc = null;
    for (const w of t.split(" ")) {
        if (/^\d+$/.test(w)) { out.push(Number(w)); acc = null; continue; }
        if (w in NUM_WORDS) {
            const v = NUM_WORDS[w];
            if (acc !== null && acc % 10 === 0 && v < 10 && acc >= 20) { out[out.length - 1] = acc + v; acc = null; }
            else { out.push(v); acc = v; }
        } else acc = null;
    }
    return out;
}

/** "1 час 20 минут", "минуту", "30 секунд", "полчаса" → milliseconds; null if no time unit. */
export function duration(t, req) {
    // JS \b does not treat Cyrillic as word characters, so word edges are spelled out as spaces.
    const re = /(?:^|\s)(?:(\d+|[а-я]+)\s+)?(часов|часа|час|минуту|минуты|минут|мин|секунду|секунды|секунд|сек)(?=\s|$)/g;
    let ms = 0, found = false, m;
    const numOf = w => (w == null || !(/^\d+$/.test(w) || w in NUM_WORDS) ? 1 : /^\d+$/.test(w) ? Number(w) : NUM_WORDS[w]);
    t = t.replace(/(\d+)(час|мин|сек)/g, "$1 $2");
    while ((m = re.exec(t))) {
        found = true;
        re.lastIndex--;   // let the next unit reuse the space this match consumed
        const n = numOf(m[1]);
        const u = m[2];
        ms += n * (u.startsWith("час") ? 3600000 : u.startsWith("мин") ? 60000 : 1000);
    }
    if (/полчаса/.test(t)) { ms += 1800000; found = true; }
    if (/полминуты/.test(t)) { ms += 30000; found = true; }
    const clock = t.match(/(?:^|\s)(\d{1,2}):(\d{2})(?::(\d{2}))?(?=\s|$)/);
    if (clock) {
        found = true;
        ms = clock[3] ? (+clock[1] * 3600 + +clock[2] * 60 + +clock[3]) * 1000 : (+clock[1] * 60 + +clock[2]) * 1000;
    }
    return found ? ms : null;
}

function appIn(t) {
    // longest match first, so "ютуб музыку" wins over "ютуб"
    const hits = [];
    for (const a of APPS) for (const w of a.words) if (t.includes(w)) hits.push({ a, len: w.length });
    hits.sort((x, y) => y.len - x.len);
    return hits[0]?.a ?? null;
}

/** What follows "найди / поищи / ищи / покажи", without the app name and filler. */
function searchQuery(t) {
    const m = t.match(/(?:^|\s)(?:найди|найти|поищи|ищи|искать|поиск|покажи|включи фильм|включи сериал)\s+(.+)$/);
    if (!m) return null;
    let q = " " + m[1] + " ";
    for (const a of APPS) for (const w of a.words) q = q.replace(new RegExp(`\\s(?:в|на|во)\\s+${w}\\S*\\s`, "g"), " ").replace(new RegExp(`\\s${w}\\S*\\s`, "g"), " ");
    q = q.replace(/\s(фильм|сериал|видео|ролик|мультфильм)\s/g, " ").replace(/\s(пожалуйста|мне)\s/g, " ").trim();
    return q.length ? q.slice(0, 100) : null;
}

export function parse(req) {
    const raw = req?.request?.command ?? "";
    const t = norm(raw);
    if (!t) return { cmd: "hello" };

    // Grammar intents from the skill console (if configured) — same names as below.
    const intents = req?.request?.nlu?.intents ?? {};
    for (const name of Object.keys(intents)) {
        const s = intents[name].slots ?? {};
        const v = k => s[k]?.value;
        switch (name) {
            case "open_app": { const a = APPS.find(x => x.key === v("app")); if (a) return { cmd: "open_app", pkg: a.pkg, app: a.say }; break; }
            case "search": return { cmd: "search", query: String(v("query") ?? ""), pkg: APPS.find(x => x.key === v("app"))?.pkg };
            case "volume_set": return { cmd: "volume_set", level: Number(v("level")) };
            default: return { cmd: name };
        }
    }

    if (has(t, "хватит", "выход", "выйти", "закончи", "закрой навык", "отключись")) return { cmd: "exit" };
    if (has(t, "что ты умеешь", "помощь", "что умеешь", "какие команды")) return { cmd: "help" };
    if (/^(код|код\s)/.test(t) || /^\d{4}$/.test(t.replace(/\s/g, ""))) {
        const digits = (t.match(/\d/g) ?? []).join("") || numbers(req, t).join("");
        if (digits.length >= 4) return { cmd: "pair", code: digits.slice(0, 4) };
    }

    // search: "найди X [в app]", "запусти кинопоиск и найди X"
    const q = searchQuery(t);
    if (q) {
        const a = appIn(t);
        return { cmd: "search", query: q, pkg: a?.pkg, app: a?.say };
    }
    if (has(t, "включи первое", "включи первый", "включи его", "запусти первое", "открой первое", "первое видео", "первый результат")
        || /^(включи|запусти|смотреть|смотрим|давай смотреть|включи фильм|включи сериал|запусти фильм|открой фильм|выбери первое)$/.test(t)) {
        return { cmd: "play_first" };
    }

    // playback
    if (has(t, "пауз", "останови", "приостанов", "замри")) return { cmd: "pause" };
    if (has(t, "продолж", "возобнов", "дальше смотр", "сними с паузы", "играй", "воспроизвед")) return { cmd: "resume" };
    if (has(t, "следующ")) return { cmd: "next" };
    if (has(t, "предыдущ")) return { cmd: "prev" };
    if (has(t, "перемот", "промот", "вперед на", "назад на", "отмотай", "в начало")) {
        if (has(t, "в начало", "с начала", "сначала")) return { cmd: "seek_abs", ms: 0 };
        const ms = duration(t, req) ?? 30000;
        const back = has(t, "назад", "отмотай");
        // "перемотай на 1 час 20 минут" / "на 1:20:00" = go to that time; "на минуту (вперёд)" = skip.
        const absolute = !back && !has(t, "вперед") && (has(t, "час") || /\d:\d\d/.test(t)) && /на\s/.test(t);
        if (absolute) return { cmd: "seek_abs", ms };
        return { cmd: "seek_rel", ms: back ? -ms : ms };
    }
    if (has(t, "что идет", "сейчас идет", "что играет", "сейчас играет", "что я смотрю", "что это за фильм", "что за фильм",
        "что за видео", "что за песня", "что за трек")) return { cmd: "what_playing" };

    // volume
    if (has(t, "без звука", "выключи звук", "отключи звук", "убери звук", "заглуши")) return { cmd: "mute" };
    if (has(t, "включи звук", "верни звук")) return { cmd: "unmute" };
    if (has(t, "громче", "погромче", "прибавь") || /(громкост|звук)\S*\s+(вверх|выше|наверх)/.test(t)) return { cmd: "volume_up", step: numbers(req, t)[0] ?? 3 };
    if (has(t, "тише", "потише", "убавь") || /(громкост|звук)\S*\s+(вниз|ниже)/.test(t)) return { cmd: "volume_down", step: numbers(req, t)[0] ?? 3 };
    if (has(t, "громкост", "звук на", "звук ")) {
        const n = numbers(req, t)[0];
        if (n !== undefined) return { cmd: "volume_set", level: Math.max(0, Math.min(100, n)) };
    }

    // navigation and power
    if (has(t, "выключи телевизор", "выключи тв", "усни", "спать", "выключись")) return { cmd: "tv_off" };
    if (has(t, "домой", "главный экран", "на главную")) return { cmd: "home" };
    if (/^назад$|вернись назад|^назад |шаг назад/.test(t)) return { cmd: "back" };

    // the remote's arrows and OK: "вниз", "два раза вправо", "вправо на 3", "ок"
    if (/^(ок|окей|ok|выбери|нажми|подтверди|жми|открой его|выбрать)$/.test(t)) return { cmd: "nav", dir: "center", n: 1 };
    const arrow = t.match(/(?:^|\s)(вниз|вверх|наверх|влево|налево|вправо|направо)(?:\s|$)/);
    if (arrow && t.split(/\s+/).length <= 5) {
        const dir = { вниз: "down", вверх: "up", наверх: "up", влево: "left", налево: "left", вправо: "right", направо: "right" }[arrow[1]];
        const words = { один: 1, два: 2, две: 2, три: 3, четыре: 4, пять: 5, шесть: 6, семь: 7, восемь: 8, девять: 9, десять: 10 };
        const w = t.split(/\s+/).find(x => words[x]);
        const n = numbers(req, t)[0] ?? (w ? words[w] : 1);
        return { cmd: "nav", dir, n: Math.max(1, Math.min(10, n)) };
    }

    // open app: "открой/запусти/включи <app>" (after search, so "запусти кинопоиск и найди…" is a search)
    const a = appIn(t);
    if (a && has(t, "открой", "запусти", "включи", "давай", "хочу")) return { cmd: "open_app", pkg: a.pkg, app: a.say };
    if (a) return { cmd: "open_app", pkg: a.pkg, app: a.say };

    return null;
}
