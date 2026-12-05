// Turns what the user said to the «Наки» skill into one TV command.
// Input: Alice request (request.command, request.nlu.tokens, request.nlu.entities, request.nlu.intents).
// Output: { cmd, ...args } or null. Grammar intents from the skill console win; the rest is a keyword
// parser good enough for everyday phrases ("пауза", "перемотай на минуту вперёд", "найди Дюну в кинопоиске").

import { APPS, PICTURE_MODES, SOUND_MODES, toCommand } from "./commands.mjs";

export { APPS, PICTURE_MODES, SOUND_MODES };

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
    const ents = (req?.nlu?.entities ?? []).filter(e => e.type === "YANDEX.NUMBER").map(e => Number(e.value)).filter(Number.isFinite);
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

// Spoken pairing codes: "123 456", "1 2 3 4 5 6", "сто двадцать три четыреста пятьдесят шесть", "семь два пять …".
const CODE_WORDS = {
    "ноль": 0, "нуль": 0, "один": 1, "одна": 1, "два": 2, "две": 2, "три": 3, "четыре": 4, "пять": 5, "шесть": 6, "семь": 7,
    "восемь": 8, "девять": 9, "десять": 10, "одиннадцать": 11, "двенадцать": 12, "тринадцать": 13, "четырнадцать": 14,
    "пятнадцать": 15, "шестнадцать": 16, "семнадцать": 17, "восемнадцать": 18, "девятнадцать": 19, "двадцать": 20,
    "тридцать": 30, "сорок": 40, "пятьдесят": 50, "шестьдесят": 60, "семьдесят": 70, "восемьдесят": 80, "девяносто": 90,
    "сто": 100, "двести": 200, "триста": 300, "четыреста": 400, "пятьсот": 500, "шестьсот": 600, "семьсот": 700,
    "восемьсот": 800, "девятьсот": 900,
};
const CODE_FILLER = /^(и|-|тире|дефис|пробел)$/;

/**
 * The digits of a phrase made only of numbers, in the order said; null if any word is not a number.
 * Number words group the way they are spoken: "сто двадцать три" is 123, "двадцать" then "пять" is 25,
 * a lone "семь" or "ноль" is one digit.
 */
export function spokenDigits(t) {
    let out = "", group = null;
    const flush = () => { if (group) out += String(group.v); group = null; };
    for (const w of t.split(" ").filter(Boolean)) {
        if (/^\d+$/.test(w)) { flush(); out += w; continue; }
        if (CODE_FILLER.test(w)) continue;
        const v = CODE_WORDS[w];
        if (v === undefined) return null;
        const rank = v >= 100 ? 3 : v >= 20 ? 2 : 1;
        // "сто" + "двадцать" + "три"; "двадцать" + "пять"; but "двадцать" + "пятнадцать" are two numbers
        const joins = group && v !== 0 && rank < group.rank && !(group.rank === 2 && v >= 10);
        if (joins) { group.v += v; group.rank = rank; }
        else { flush(); group = { v, rank }; }
        if (group.rank === 1 || v === 0) flush();
    }
    flush();
    return out;
}

/** A pairing code said to the skill: "код 123 456" (any length, so a misheard code is a wrong try), or six digits alone. */
function pairCodeOf(t, req) {
    const said = t.match(/^(?:(?:мой|вот|это|наш)\s+)?код(?:\s+(?:подключения|привязки|с экрана|с телевизора|такой))?(?:\s+(.*))?$/);
    const rest = said ? (said[1] ?? "") : t;
    let digits = spokenDigits(rest);
    if (said && !digits) {
        const ents = (req?.request?.nlu?.entities ?? []).filter(e => e.type === "YANDEX.NUMBER" && Number.isInteger(e.value) && e.value >= 0);
        digits = ents.map(e => String(e.value)).join("") || null;
    }
    if (!digits) return null;
    if (said) return digits.slice(0, 12);
    return digits.length === 6 ? digits : null;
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
    const m = t.match(/(?:^|\s)(?:найди|найти|поищи|ищи|искать|поиск|покажи)\s+(.+)$/);
    if (!m) return null;
    let q = " " + m[1] + " ";
    for (const a of APPS) for (const w of a.words) q = q.replace(new RegExp(`\\s(?:в|на|во)\\s+${w}\\S*\\s`, "g"), " ").replace(new RegExp(`\\s${w}\\S*\\s`, "g"), " ");
    q = q.replace(/\s(везде|в гугле|в google|по всему телевизору|на телевизоре)\s/g, " ");
    q = q.replace(/\s(фильм|сериал|видео|ролик|мультфильм)\s/g, " ").replace(/\s(пожалуйста|мне)\s/g, " ").trim();
    return q.length ? q.slice(0, 100) : null;
}

const ORDINALS = { перв: 1, втор: 2, трет: 3, четверт: 4, пят: 5, шест: 6, седьм: 7, восьм: 8, девят: 9, десят: 10 };

/** "второе", "третий", "5-е", "номер 4" → 4; null if there is no ordinal. */
function ordinal(t) {
    const m = t.match(/(?:^|\s)(перв|втор|трет|четверт|пят|шест|седьм|восьм|девят|десят)\S*/);
    if (m) return ORDINALS[m[1]];
    const d = t.match(/(?:^|\s)(?:номер\s+)?(\d{1,2})(?:-?(?:е|й|ое|ый|ой))?(?:\s|$)/);
    return d ? Number(d[1]) : null;
}

const ORD_TENS = { двадцат: 20, тридцат: 30, сороков: 40, пятидесят: 50 };

/** One word as a count: "3", "3-ю", "третью", "двадцатой", "пять"; null if it is not one. */
function countWord(w) {
    const d = w.match(/^(\d{1,3})(?:-?[а-я]{1,3})?$/);
    if (d) return Number(d[1]);
    const o = w.match(/^(одиннадцат|двенадцат|перв|втор|трет|четверт|пят|шест|седьм|восьм|девят|десят|двадцат|тридцат|сороков|пятидесят)(?:ый|ий|ой|ая|ую|ое|ого|его|ому|ей|ом|ые|ых|ь|ья|ью|ье|ьего|ьей|ьем|ьи)$/);
    if (o) return ORD_TENS[o[1]] ?? ({ одиннадцат: 11, двенадцат: 12 }[o[1]] ?? ORDINALS[o[1]]);
    return w in NUM_WORDS && !/^(пару|пара|полчаса|полминуты|ноль)$/.test(w) ? NUM_WORDS[w] : null;
}

const EP_WORD = /^(серия|серию|серии|серией|серий|эпизод|эпизода|эпизоде)$/;
const SEASON_WORD = /^(сезон|сезона|сезоне|сезоны|сезонов)$/;
const EP_FILLER = /^(включи|включите|поставь|запусти|открой|давай|покажи|смотреть|смотрим|хочу|мне|пожалуйста|номер|с|со|из|в|во|на|сериал|сериала|сериале|и|а|теперь|тогда|ну|ка)$/;

/**
 * "включи третью серию второго сезона", "сезон 2 серия 5", "друзья 3 сезон 5 серия", "вторую серию":
 * {cmd: "episode", title?, season?, episode?}. A number goes to the word right before it ("сезон 2"), else to
 * the next word ("второго сезона"); what is left of the phrase is the series. "Следующий/предыдущий сезон" is
 * a step from the season playing; "включи сериал Друзья" — the series from where it stopped.
 */
function episodeOf(t) {
    const words = t.split(" ");
    const hasEp = words.some(w => EP_WORD.test(w)), hasSeason = words.some(w => SEASON_WORD.test(w));
    if (!hasEp && !hasSeason) {
        const named = t.match(/^(?:включи|запусти|открой|давай|поставь|покажи)\s+сериал\s+(.{2,80})$/);
        if (named && !/^(?:следующ|предыдущ|друг|этот|это|его|первый|второй|третий|новый|какой)/.test(named[1])) {
            return { cmd: "episode", title: named[1].trim() };
        }
        return null;
    }
    if (hasSeason && /(?:^|\s)(следующ\S*|предыдущ\S*|прошл\S*)\s+сезон/.test(t)) {
        return { cmd: "episode", step: /следующ/.test(t) ? 1 : -1 };
    }
    if (has(t, "следующ", "предыдущ")) return null;   // "следующая серия": the player's next / previous
    let season = 0, episode = 0, pending = null, waiting = null;
    const rest = [];
    for (let i = 0; i < words.length; i++) {
        const w = words[i];
        const isEp = EP_WORD.test(w), isSeason = SEASON_WORD.test(w);
        if (isEp || isSeason) {
            const v = pending ?? 0;
            if (isEp && !episode) episode = v; else if (isSeason && !season) season = v;
            waiting = v ? null : (isEp ? "ep" : "season");
            pending = null;
            continue;
        }
        let n = countWord(w);
        if (n !== null) {
            // "двадцать пятую": tens, then the units
            if (pending !== null && pending >= 20 && pending % 10 === 0 && n < 10) { pending += n; continue; }
            if (waiting === "ep" && !episode) { episode = n; waiting = null; continue; }
            if (waiting === "season" && !season) { season = n; waiting = null; continue; }
            pending = n;
            continue;
        }
        if (waiting && words[i - 1] && !EP_FILLER.test(w)) waiting = null;
        if (!EP_FILLER.test(w)) rest.push(w);
    }
    if (!season && !episode) return null;   // "сериалы про космос", "какой сезон": not a request for an episode
    const title = rest.join(" ").trim();
    if (title.split(" ").length > 6) return null;
    return { cmd: "episode", ...(title.length >= 2 ? { title: title.slice(0, 80) } : {}),
        ...(season ? { season: Math.min(season, 60) } : {}), ...(episode ? { episode: Math.min(episode, 400) } : {}) };
}

const LANGS = { рус: "ru", англ: "en", украин: "uk", казах: "kk", узбек: "uz", немец: "de", француз: "fr", испан: "es",
    итальян: "it", япон: "ja", корей: "ko", китай: "zh" };
const langOf = t => Object.entries(LANGS).find(([k]) => new RegExp(`(?:^|\\s)${k}`).test(t))?.[1] ?? null;

const modeOf = (map, s) => Object.entries(map).find(([k]) => new RegExp(`(?:^|\\s)${k}`).test(s))?.[1] ?? null;

/** "двух серий", "трёх": how many. */
const HOW_MANY = { одной: 1, одну: 1, двух: 2, две: 2, пары: 2, трех: 3, три: 3, четырех: 4, четыре: 4, пяти: 5, пять: 5 };

/**
 * What goes beyond one press: subtitles and dubbing, «выключи после этой серии», the viewing limit, the night
 * volume, reminders on the screen, what was watched, picture and sound, a channel's newest video. null if none.
 */
function extrasOf(t, req) {
    // «что он сказал?»: the last ten seconds again
    if (/^(?:а\s+)?(что|чего)\s+(он|она|они|там)\s+(сказал\S*|говорит|говорил\S*|сказать)|не расслышал|не услышал|повтори последн/.test(t))
        return { cmd: "seek_rel", ms: -10000 };

    // subtitles and dubbing (Kinopoisk's player)
    if (/субтитр/.test(t) && !/^(нажми|найди)/.test(t)) {
        if (/(выключи|отключи|убери|скрой|спрячь|без)\s+(\S+\s+)?субтитр|субтитры\s+(выключи|не нужн|убери)/.test(t)) return { cmd: "tracks", kind: "subs", want: "off" };
        const lang = langOf(t);
        if (!lang && /(друг|следующ|смени|переключ|поменяй)/.test(t)) return { cmd: "tracks", kind: "subs", want: "next" };
        return { cmd: "tracks", kind: "subs", want: lang ?? "on" };
    }
    if ((/(озвучк|дорожк|дубляж|перевод\S*\s+(?:фильм|сериал)|звуков\S*\s+дорожк)/.test(t) || /(?:^|\s)в оригинале|оригинальн\S*\s+(?:звук|голос|язык)/.test(t))
        && !/^(нажми|найди)/.test(t)) {
        const lang = langOf(t);
        const want = /оригинал/.test(t) ? "original" : lang ?? "next";
        return { cmd: "tracks", kind: "audio", want };
    }

    // «выключи после этой серии», «после двух серий выключи», «досмотрю серию и выключи»
    const after = t.match(/после\s+(?:(\S+)\s+)?(сери|фильм|кино|видео|мульт|эпизод|ролик|выпуск)\S*/);
    if ((after && /(выключ|усни|засни|спать)/.test(t)) || /(досмотр\S*|когда\s+(?:закончится|кончится))\s.*(выключ)/.test(t)) {
        const w = after?.[1] ?? "";
        const n = HOW_MANY[w] ?? (/^\d+$/.test(w) ? Number(w) : 1);
        return { cmd: "sleep_after", n: Math.max(1, Math.min(5, n)) };
    }

    // «обнови Наки Линк», «есть обновления для наки линк?»: a new Naki Link from a GitHub release
    if (/обнов/.test(t) && /(наки|naki|линк|link)/.test(t)) {
        return /(есть|проверь|какая|нет ли|вышл|вышло)/.test(t) ? { cmd: "update_check" } : { cmd: "update_link" };
    }

    // the TV's memory: «очисти память», «освободи оперативку», «сколько свободной памяти» (Memory.java on the TV)
    if (/(памят|оперативк|озу|zram)/.test(t) && !/(флешк|накопител|хранилищ)/.test(t)) {
        if (/(очист|почист|освобод|разгруз|чист)/.test(t)) return { cmd: "memory", clean: true };
        if (/(сколько|свободн|занят|забит|как там|состояни)/.test(t)) return { cmd: "memory", clean: false };
    }

    // viewing limit: «мультики не больше часа», «лимит 30 минут», «сколько ещё можно смотреть», «сними ограничение»
    if (/(отмени|сними|убери|выключи|отключи)\s+(лимит|ограничени)/.test(t)) return { cmd: "limit", ms: 0 };
    if (/сколько\s+(?:еще\s+|ещё\s+)?(?:можно\s+смотреть|осталось\s+(?:смотреть|лимит|времени))|(?:лимит|ограничени)\S*\s+сколько/.test(t)) return { cmd: "limit_left" };
    if (/(лимит|ограничь|ограничени|не больше|не дольше|не более)/.test(t) && !/(громк|звук|ярк)/.test(t)) {
        const ms = duration(t, req);
        if (ms) return { cmd: "limit", ms: Math.min(ms, 12 * 3600000) };
    }

    // evening picture and sound: «включи вечерний режим», «вечерний режим с 21 до 8 яркость 50», «выключи вечерний режим»
    if (/вечерн\S*\s+режим|режим\S*\s+вечер/.test(t)) {
        if (/(выключи|отключи|отмени|убери|без)\s/.test(t)) return { cmd: "evening", on: false };
        const level = t.match(/(?:яркост\S*)\s+(?:на\s+)?(\d{1,3})/)?.[1];
        const from = t.match(/(?:^|\s)с\s+(\d{1,2})(?:\s|$)/)?.[1], to = t.match(/(?:^|\s)до\s+(\d{1,2})(?:\s|$)/)?.[1];
        return { cmd: "evening", on: true, ...(level ? { level: Math.max(5, Math.min(100, Number(level))) } : {}),
            ...(from ? { from: Number(from) % 24 } : {}), ...(to ? { to: Number(to) % 24 } : {}) };
    }

    // night volume: «включи ночной режим», «ночной режим громкость 10 с 22 до 8», «выключи ночной режим»
    if (/ночн\S*\s+(режим|громкост|звук)|режим\S*\s+ночн/.test(t)) {
        if (/(выключи|отключи|отмени|убери|без)\s/.test(t)) return { cmd: "night", on: false };
        const cap = t.match(/(?:громкост\S*|не выше|не громче|максимум)\s+(?:на\s+)?(\d{1,3})/)?.[1];
        const from = t.match(/(?:^|\s)с\s+(\d{1,2})(?:\s|$)/)?.[1], to = t.match(/(?:^|\s)до\s+(\d{1,2})(?:\s|$)/)?.[1];
        return { cmd: "night", on: true, ...(cap ? { cap: Math.max(1, Math.min(100, Number(cap))) } : {}),
            ...(from ? { from: Number(from) % 24 } : {}), ...(to ? { to: Number(to) % 24 } : {}) };
    }

    // a message on the screen now, or later: «покажи на экране …», «напомни через 20 минут вынуть пиццу»
    if (/(отмени|удали|убери)\s+(все\s+)?напоминани/.test(t)) return { cmd: "remind", cancel: true };
    const shown = t.match(/^(?:покажи|напиши|выведи)\s+на\s+(?:экран\S*|телевизор\S*)\s+(.{1,120})$/);
    if (shown) return { cmd: "remind", text: shown[1], ms: 0 };
    if (/(?:^|\s)напомни/.test(t)) {
        let rest = " " + t + " ";
        const pause = /(с паузой|и поставь на паузу|и поставь паузу|и пауза|и останови|на паузу)/.test(rest);
        rest = rest.replace(/\s(с паузой|и поставь на паузу|и поставь паузу|и пауза|и останови|на паузу)\s/g, " ");
        let at = null;
        const clock = rest.match(/\sв\s+(\d{1,2})(?::|\s)(\d{2})\s/) ?? rest.match(/\sв\s+(\d{1,2})\s+час\S*\s/);
        if (clock) {
            at = `${Number(clock[1]) % 24}:${clock[2] && /^\d{2}$/.test(clock[2]) ? clock[2] : "00"}`;
            rest = rest.replace(clock[0], " ");
        }
        const when = rest.match(/\sчерез\s+(.+?)(?=\s(?:что|чтобы|о|про|напомни|мне|нам|$))/) ?? rest.match(/\sчерез\s+((?:\S+\s+)?(?:час\S*|минут\S*|мин|секунд\S*|полчаса))\s/);
        const ms = when ? duration(when[1], req) : null;
        if (when && ms) rest = rest.replace(/\sчерез\s+(?:\S+\s+)?(?:\S+\s+)?(?:час\S*|минут\S*|мин|секунд\S*|полчаса)(?:\s+\d+\s+минут\S*)?\s/, " ");
        const text = rest.replace(/\s(?:напомни|напомнить)\s/g, " ").replace(/^\s*(?:мне|нам|пожалуйста)\s/, " ")
            .replace(/^\s*(?:что|чтобы|о том что|о том чтобы|про|о|об)\s/, " ").replace(/\s+/g, " ").trim();
        if ((ms || at) && text.length >= 2) return { cmd: "remind", text: text.slice(0, 120), ...(at ? { at } : { ms: Math.min(ms, 24 * 3600000) }), ...(pause ? { pause: true } : {}) };
        if (ms || at) return { cmd: "remind", text: "Напоминание", ...(at ? { at } : { ms }), ...(pause ? { pause: true } : {}) };
    }

    // what was watched: «что я смотрел вчера», «на какой я серии Лунтика», «продолжи то, что смотрел», «досмотрим Дюну»
    if (/^(?:а\s+)?что\s+(?:я|мы|ты)?\s*(?:смотрел\S*|смотрели)(?:\s+(сегодня|вчера))?(?:\s+на\s+телевизоре)?$|истори\S*\s+просмотр/.test(t)) {
        const day = /сегодня/.test(t) ? "today" : /вчера/.test(t) ? "yesterday" : "";
        return { cmd: "history", ...(day ? { day } : {}) };
    }
    const which = t.match(/^(?:на\s+)?как(?:ой|ую|ая)\s+(?:я\s+|мы\s+)?(?:сери\S*|сезон\S*)\s+(?:я\s+|мы\s+)?(?:смотрел\S*\s+|остановил\S*\s+|сейчас\s+)?(?:в\s+|у\s+)?(.{2,60})$/)
        ?? t.match(/^где\s+(?:я|мы)\s+остановил\S*\s+(?:в\s+|на\s+)?(.{2,60})$/);
    if (which) return { cmd: "history", title: which[1].replace(/^(я|мы)\s+/, "").trim() };
    if (/(?:продолж\S*|включи|давай|досмотр\S*)\s+(?:\S+\s+)?то\s*,?\s*что\s+(?:я\s+|мы\s+)?смотрел/.test(t) || /^(?:продолжи|включи)\s+последн\S*\s+(?:просмотр|фильм|сериал)\S*$/.test(t))
        return { cmd: "resume_last" };
    const goOn = t.match(/^(?:продолжи|продолжим|давай продолжим|досмотрим|досмотри|давай досмотрим)\s+(?:смотреть\s+|просмотр\s+)?(.{2,60})$/);
    if (goOn && !/^(смотреть|просмотр|воспроизведение|видео|фильм|играть|пожалуйста|дальше|с того места|сериал|серию|его|ее|это)$/.test(goOn[1]))
        return { cmd: "resume_last", title: goOn[1].replace(/^(сериал|фильм|мультик)\s+/, "") };

    // scenes: «режим кино» (picture and sound «Кино», Kinopoisk), sport, game, «обычный режим» puts back what was
    const picWord = /(изображени|картинк)/.test(t), sndWord = /(?:^|\s)(звук|звуков)/.test(t);
    if (!picWord && !sndWord) {
        if (/(?:^|\s)(режим\S*\s+кино|кинорежим|кино\s*режим|киношн\S*\s+режим)(?:\s|$)/.test(t)) return { cmd: "scene", name: "cinema" };
        if (/(спортивн\S*\s+режим|режим\S*\s+спорт)/.test(t)) return { cmd: "scene", name: "sport" };
        if (/(игров\S*\s+режим|режим\S*\s+игр)/.test(t)) return { cmd: "scene", name: "game" };
        if (/(обычн\S*|прежн\S*|дневн\S*)\s+режим|верни\s+(?:все\s+)?как\s+было|режим\S*\s+как\s+был/.test(t)) return { cmd: "scene", name: "normal" };
    }
    if (picWord && /(режим|постав|включи|сделай|переключи|на\s)/.test(t) || /^(картинк\S*|изображени\S*)\s+\S+$/.test(t)) {
        const mode = modeOf(PICTURE_MODES, t.replace(/(изображени\S*|картинк\S*)/, " "));
        if (mode) return { cmd: "picture", mode };
        if (/(верни|обычн)/.test(t)) return { cmd: "scene", name: "normal" };
    }
    if (sndWord && !/(?:^|\s)(громк|тише|без\s+звука|выключи\s+звук|включи\s+звук|верни\s+звук|отключи\s+звук|убери\s+звук)/.test(t)) {
        const mode = modeOf(SOUND_MODES, t.replace(/(?:^|\s)(звуков\S*|звук\S*)/, " "));
        if (mode && /(режим|постав|включи|сделай|переключи|звук\S*\s+\S+$)/.test(t)) return { cmd: "sound_mode", mode };
    }
    // brightness: «сделай ярче», «темнее на 20», «яркость 50», «яркость на максимум»
    const level = t.match(/яркост\S*\s+(?:экрана\s+)?(?:на\s+)?(\d{1,3}|максимум|максимальн\S*|минимум|минимальн\S*|половин\S*)/);
    if (level) {
        const v = /^\d/.test(level[1]) ? Number(level[1]) : /^макс/.test(level[1]) ? 100 : /^мин/.test(level[1]) ? 0 : 50;
        return { cmd: "picture", brightness: Math.max(0, Math.min(100, v)) };
    }
    if (/(?:^|\s)(ярче|поярче|светлее|посветлее|темнее|потемнее|тусклее)(?:\s|$)/.test(t) && !/(громч|тише)/.test(t)) {
        const n = t.match(/на\s+(\d{1,3})/)?.[1];
        const sign = /(ярче|светлее)/.test(t) ? 1 : -1;
        return { cmd: "picture", delta: sign * Math.max(1, Math.min(100, n ? Number(n) : 15)) };
    }

    // YouTube: «включи последнее видео вДудя», «новый выпуск Редакции», «что нового на канале Поперечного»
    const latest = t.match(/(?:последн\S*|нов\S*|свеж\S*)\s+(?:видео|ролик\S*|выпуск\S*|стрим\S*)\s+(?:с\s+канала\s+|канала\s+|на\s+канале\s+|у\s+|от\s+)?(.{2,60})$/)
        ?? t.match(/что\s+нового\s+(?:у|на\s+канале)\s+(.{2,60})$/);
    if (latest) {
        const channel = latest[1].replace(/\s+(?:на\s+)?(?:ютуб\S*|youtube)$/, "").replace(/^(?:на\s+)?(?:ютуб\S*|youtube)\s+/, "").trim();
        if (channel.length >= 2) return { cmd: "yt_latest", channel: channel.slice(0, 60) };
    }
    if (/(поставь|ставь|жми|нажми)\s+(лайк|дизлайк)|лайкни|(?:^|\s)лайк$/.test(t)) return { cmd: "nolike" };
    return null;
}

export function parse(req) {
    const raw = req?.request?.command ?? "";
    // "Алиса, влево" said inside the skill: the name is not part of the command
    const t = norm(raw).replace(/^(алиса|наки тв|наки)\s+/, "");
    if (!t) return { cmd: "hello" };

    // Grammar intents from the skill console (if configured) — same names as below. They pass the same whitelist
    // with argument checks as the model's commands: an intent with an unknown name or a bad slot is ignored and the
    // rules below decide.
    const intents = req?.request?.nlu?.intents ?? {};
    for (const name of Object.keys(intents)) {
        // Yandex adds its own intents (YANDEX.BOOK.SEARCH for «найди фильм…», YANDEX.CONFIRM…): not ours, the rules below decide
        if (!/^[a-z_]+$/.test(name)) continue;
        if (["help", "exit", "hello", "unlink_me"].includes(name)) return { cmd: name };
        const o = { cmd: name };
        for (const [k, slot] of Object.entries(intents[name]?.slots ?? {})) if (/^[a-z_]+$/.test(k)) o[k] = slot?.value;
        const c = toCommand(o, { grammar: true });
        if (c) return c;
    }

    // leaving the skill — but «выйди из фильма», «выход из полноэкранного режима» are about the TV (Back)
    if (/^(хватит|выход|выйти|закончи|закончить|отключись|стоп навык|все спасибо|спасибо все|спасибо хватит|хватит спасибо)$/.test(t)
        || /(выйди|выйти|выход|закрой|закончи|заверши|останови)\s+(из\s+)?(этого\s+)?навык/.test(t)) return { cmd: "exit" };
    if (/^(выйди|выйти|выход|закрой|сверни|свернуть|убери|выключи)(\s+(из|с))?\s*(полноэкранн\S*|полного экрана|весь экран|плеер\S*|фильм\S*|видео|ролик\S*|сери\S*|просмотр\S*|мультик\S*|сериал\S*)?(\s+режим\S*)?$/.test(t)
        && !/^(выключи|убери)$/.test(t) && !/^выключи\s/.test(t)) return { cmd: "back" };
    if (/^(верни|вернись|вернуться|верни меня)\s+(назад|обратно)$/.test(t)) return { cmd: "back" };
    // «пропусти заставку», «пропусти рекламу», «пропустить вступление»: the player's own Skip button
    if (/(^|\s)(пропусти|пропустить|пропускай|скипни|скип|промотай)\s*(заставк\S*|интро|вступлени\S*|титры|рекламу|начало|опенинг|это)?$/.test(t)
        && !/промотай\s*$/.test(t)) return { cmd: "press", text: "Пропустить", apps: false, title: false };
    if (has(t, "что ты умеешь", "помощь", "что умеешь", "какие команды")) return { cmd: "help" };
    if (/^(отвяжи|отвязать|отвяжись от|забудь)\s+(мой\s+)?(телевизор|тв|теле?к)/.test(t)) return { cmd: "unlink_me" };
    const code = pairCodeOf(t.replace(/-/g, " "), req);
    if (code) return { cmd: "pair", code };

    const extra = extrasOf(t, req);
    if (extra) return extra;

    // sleep timer: "выключи телевизор через 30 минут", "отмени таймер"
    if (has(t, "отмени таймер", "отмени выключение", "не выключай")) return { cmd: "sleep_timer", ms: 0 };
    if (/(выключи|выключись|усни|засни).*\sчерез\s/.test(t)) {
        const ms = duration(t, req);
        if (ms) return { cmd: "sleep_timer", ms: Math.min(ms, 12 * 3600000) };
    }

    // type into the search box / text field on screen: "напиши Интерстеллар"
    const typed = t.match(/^(?:напиши|введи|набери|напечатай|впиши)\s+(.+)$/);
    if (typed) return { cmd: "type_text", text: typed[1].slice(0, 100) };

    // search: "найди X [в app]", "запусти кинопоиск и найди X"
    const q = searchQuery(t);
    if (q) {
        const a = appIn(t);
        return { cmd: "search", query: q, pkg: a?.pkg, app: a?.say };
    }

    // inputs: "переключи на HDMI 2", "включи плейстейшн", "вход 3"
    const hdmi = t.match(/(?:hdmi|хдми|ашдиэмай|аш ди эм ай|эйчдиэмай|эйч ди эм ай|вход|источник)\s*(\d|один|два|три|четыре|первый|второй|третий|четвертый)?(?:\s|$)/);
    if (hdmi && hdmi[1]) {
        const n = { один: 1, первый: 1, два: 2, второй: 2, три: 3, третий: 3, четыре: 4, четвертый: 4 }[hdmi[1]] ?? Number(hdmi[1]);
        return { cmd: "input", n };
    }
    const device = t.match(/(плейстейшн|плэйстейшн|playstation|пс ?[2-5]|ps ?[2-5]|сони|приставк\S*|иксбокс|xbox|нинтендо|nintendo|компьютер|ноутбук)/);
    if (device && !has(t, "найди", "поищи")) return { cmd: "input", name: device[1] };
    if (/(?:^|\s)(?:hdmi|хдми)(?:\s|$)/.test(t)) return { cmd: "input" };

    // menus and settings
    if (has(t, "открой меню", "быстрые настройки", "быстрое меню", "панель управления")) return { cmd: "quick_menu" };
    if (has(t, "настройк", "параметр")) {
        const page = has(t, "wi fi", "wi-fi", "wifi", "вай фай", "вайфай", "сет", "интернет") ? "wifi"
            : has(t, "звук") ? "sound"
                : has(t, "экран", "изображени", "картинк") ? "display"
                    : has(t, "блютуз", "bluetooth", "пульт") ? "bluetooth" : "main";
        return { cmd: "settings", page };
    }
    // series: "включи третью серию второго сезона", "друзья 3 сезон 5 серия", "следующий сезон", "включи сериал Друзья"
    const ep = episodeOf(t);
    if (ep) return ep;

    // "выбери второе видео", "включи третий", "открой 4-е": the n-th item of a list (search results)
    const pick = /^(выбери|включи|открой|запусти|нажми на|давай)\s+/.test(t) || /(видео|фильм|ролик|результат|карточк|вариант)/.test(t);
    const nth = ordinal(t);
    if (pick && nth && !has(t, "громкост", "hdmi", "хдми", "вход", "перемот", "минут", "секунд", "серию", "сезон") && t.split(/\s+/).length <= 5) {
        return nth === 1 ? { cmd: "play_first" } : { cmd: "pick", n: Math.min(nth, 20) };
    }
    if (has(t, "включи первое", "включи первый", "включи его", "запусти первое", "открой первое", "первое видео", "первый результат")
        || /^(включи|запусти|смотреть|смотрим|давай смотреть|включи фильм|включи сериал|запусти фильм|открой фильм|выбери первое|выбери это|открой это|включи это)$/.test(t)) {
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
    // "на главную" inside an app is its own home tab (Kinopoisk's «Главная»); the TV's home screen if there is none
    if (/(?:^|\s)(?:на главную|главная|главную)$/.test(t) && !has(t, "экран")) return { cmd: "press", text: "главная", home: true };
    if (has(t, "домой", "главный экран")) return { cmd: "home" };
    if (/^назад$|вернись назад|^назад |шаг назад/.test(t)) return { cmd: "back" };

    // the remote's arrows and OK: "вниз", "два раза вправо", "вправо на 3", "ок"
    if (/^(ок|окей|ok|выбери|нажми|подтверди|жми|открой его|выбрать|нажми ок|нажми окей|нажми кнопку|клик|кликни|тыкни|ввод|энтер)$/.test(t)) return { cmd: "nav", dir: "center", n: 1 };
    // "скролл вниз", "прокрути вверх", "листай дальше": a few steps at once
    if (/(скролл|скрол|прокрути|пролистай|листай|полистай|мотай|крути)/.test(t)) {
        const dir = has(t, "вверх", "наверх", "назад") ? "up" : has(t, "вправо", "направо", "дальше вправо") ? "right"
            : has(t, "влево", "налево") ? "left" : "down";
        return { cmd: "nav", dir, n: Math.max(1, Math.min(10, numbers(req, t)[0] ?? 3)) };
    }
    const arrow = t.match(/(?:^|\s)(вниз|вверх|наверх|влево|налево|вправо|направо|ниже|выше|левее|правее)(?:\s|$)/);
    if (arrow && t.split(/\s+/).length <= 5) {
        const dir = { вниз: "down", ниже: "down", вверх: "up", наверх: "up", выше: "up", влево: "left", налево: "left", левее: "left",
            вправо: "right", направо: "right", правее: "right" }[arrow[1]];
        const words = { один: 1, два: 2, две: 2, три: 3, четыре: 4, пять: 5, шесть: 6, семь: 7, восемь: 8, девять: 9, десять: 10 };
        const w = t.split(/\s+/).find(x => words[x]);
        const n = numbers(req, t)[0] ?? (w ? words[w] : 1);
        return { cmd: "nav", dir, n: Math.max(1, Math.min(10, n)) };
    }

    // open app: "открой/запусти/включи <app>" (after search, so "запусти кинопоиск и найди…" is a search)
    const a = appIn(t);
    if (a && has(t, "открой", "запусти", "включи", "давай", "хочу")) return { cmd: "open_app", pkg: a.pkg, app: a.say };
    if (a) return { cmd: "open_app", pkg: a.pkg, app: a.say };
    if (/^(?:включи|поставь|открой|запусти)\s+музык\S*$/.test(t)) {
        const m = APPS.find(x => x.key === "ytmusic");
        return { cmd: "open_app", pkg: m.pkg, app: m.say };
    }

    // something on the screen by its name: "нажми поиск", "перейди в каталог", "выбери основной аккаунт",
    // "выбери Слабый герой", "включи фильм Дюна"; "открой Spotify" is an installed app by its name.
    // The TV looks at the screen first; then (apps) an installed app; then (title) searches the title in
    // Kinopoisk or YouTube and opens the first result.
    const press = t.match(/^(нажми|нажать|нажимай|выбери|выбрать|кликни|тыкни|жми|перейди|зайди|открой|включи|запусти|давай|поставь)\s+(?:на\s+|в\s+|во\s+)?(.{2,60})$/);
    if (press) {
        const verb = press[1];
        let what = press[2];
        const kind = /(?:^|\s)(фильм|сериал|мультфильм|мультик|кино|видео|ролик|передачу|шоу)(?:\s|$)/.test(" " + what + " ");
        const named = what.match(/^(фильм|сериал|мультфильм|мультик|кино|видео|ролик|передачу|шоу)\s+(.+)$/);
        // «включи фильм Дюна»: a title by name — the TV finds exactly it in Kinopoisk's catalogue (videos: YouTube)
        if (named && /^(включи|запусти|открой|давай|поставь|выбери)$/.test(verb)
            && !/^(?:следующ|предыдущ|друг|этот|это|его|первый|второй|третий|новый|какой)/.test(named[2])) {
            const video = /^(видео|ролик)$/.test(named[1]);
            return { cmd: "watch", title: named[2].trim().slice(0, 100), ...(video ? { pkg: APPS.find(x => x.key === "youtube").pkg } : {}) };
        }
        what = what.replace(/^(?:приложение|фильм|сериал|мультфильм|мультик|кино|видео|ролик|передачу|шоу)\s+/, "").trim();
        // «открой навык», «включи Алису»: words about the skill itself are not a button or a title
        if (/^(навык\S*|наки\S*|алис\S*|умный дом)(\s|$)/.test(what)) return null;
        if (what.length >= 2) {
            return { cmd: "press", text: what.slice(0, 60),
                apps: /^(открой|запусти|включи)$/.test(verb) && !kind,
                title: kind || /^(выбери|выбрать|включи|открой|запусти|давай|поставь)$/.test(verb) };
        }
    }

    return null;
}
