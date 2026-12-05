// The model side of the skill, with no network: a fake OpenAI-compatible model and a fake TV.
// Starts its own server (on a free port) pointed at the fake model, so it needs nothing running.
//   node test-ai.mjs
import http from "node:http";
import WebSocket from "ws";
import { checker, wait, startServer, portOf } from "./test-helpers.mjs";

const SECRET = "test-secret-1234567890";
const { check, failed: failedCount } = checker();

// ---- unit: provider chain (429 → next provider), no network ----------------------------------------------------
{
    process.env.GROQ_API_KEY = "unit-key";
    const realFetch = globalThis.fetch;
    const seen = [];
    globalThis.fetch = async (url, init) => {
        const model = JSON.parse(init.body).model;
        seen.push(model);
        if (seen.length === 1) return new Response("{}", { status: 429, headers: { "retry-after": "30" } });
        return new Response(JSON.stringify({ choices: [{ message: { content: '{"type":"unknown"}' } }] }), { status: 200 });
    };
    const ai = await import("./src/ai/providers.mjs");
    const r = await ai.complete({ system: "s", messages: [{ role: "user", content: "x" }], deadline: Date.now() + 3000 });
    check("429 from the first model → the second one answers", r?.provider === "groq-oss" && seen.length === 2, seen.join(" → "));
    const r2 = await ai.complete({ system: "s", messages: [{ role: "user", content: "x" }], deadline: Date.now() + 3000 });
    check("a model that said 429 rests (not asked again)", r2?.provider === "groq-oss" && seen.length === 3);
    check("key not sent anywhere but the header", !JSON.stringify(seen).includes("unit-key"));
    check("jsonOf reads fenced JSON", ai.jsonOf('```json\n{"a":1}\n```')?.a === 1);
    globalThis.fetch = realFetch;
    delete process.env.GROQ_API_KEY;
}

// ---- unit: hedged cascade — the first provider hangs, the second starts after hedgeAfter and wins ------------------
{
    const { createAi } = await import("./src/ai/providers.mjs");
    let hungSignal = null;
    const fakeFetch = (url, init) => {
        const model = JSON.parse(init.body).model;
        if (model === "hang") {
            hungSignal = init.signal;
            return new Promise((_, reject) => init.signal.addEventListener("abort", () => reject(init.signal.reason ?? new Error("aborted"))));
        }
        return wait(100).then(() => new Response(JSON.stringify({ choices: [{ message: { content: '{"type":"unknown"}' } }] }), { status: 200 }));
    };
    const ai = createAi({ env: { AI_API_KEY: "k", AI_BASE_URL: "http://fake/v1", AI_MODEL: "hang,fast", AI_HEDGE_MS: "300" }, fetch: fakeFetch });
    const t = Date.now();
    const r = await ai.complete({ system: "s", messages: [{ role: "user", content: "x" }], deadline: Date.now() + 5000 });
    const ms = Date.now() - t;
    check("hedged: provider 1 hangs → provider 2 answers within hedgeAfter + its own time", r?.provider === "custom:fast" && ms < 300 + 100 + 250, `${ms} ms`);
    check("hedged: the losing request is cancelled", hungSignal?.aborted === true);
    let calls = 0;
    const failFirst = (url, init) => {
        calls++;
        const model = JSON.parse(init.body).model;
        if (model === "a") return Promise.resolve(new Response("{}", { status: 503 }));
        return Promise.resolve(new Response(JSON.stringify({ choices: [{ message: { content: '{"type":"unknown"}' } }] }), { status: 200 }));
    };
    const ai2 = createAi({ env: { AI_API_KEY: "k", AI_BASE_URL: "http://fake/v1", AI_MODEL: "a,b", AI_HEDGE_MS: "5000" }, fetch: failFirst });
    const t2 = Date.now();
    const r2 = await ai2.complete({ system: "s", messages: [{ role: "user", content: "x" }], deadline: Date.now() + 5000 });
    check("hedged: a 5xx starts the next provider at once (no waiting for hedgeAfter)", r2?.provider === "custom:b" && Date.now() - t2 < 1000 && calls === 2);
}

// ---- a fake model: answers by what the user said ------------------------------------------------------------
const prompts = [];
const reply = (res, obj, delay = 0) => setTimeout(() => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ choices: [{ message: { content: typeof obj === "string" ? obj : JSON.stringify(obj) } }] }));
}, delay);
const RECS = { type: "recommend", intro: "Вот фантастика на вечер.", items: [
    { title: "Дюна", original: "Dune", year: 2021, note: "пустыня и большая политика" },
    { title: "Интерстеллар", original: "Interstellar", year: 2014, note: "космос и время" },
    { title: "Прибытие", original: "Arrival", year: 2016, note: "язык пришельцев" }] };
const model = http.createServer((req, res) => {
    let body = "";
    req.on("data", d => (body += d));
    req.on("end", () => {
        if (req.method !== "POST") { res.writeHead(404); return res.end(); }
        const b = JSON.parse(body);
        prompts.push(b);
        const said = b.messages.at(-1).content;
        if (said.includes("медленно")) return reply(res, RECS, 4200);
        if (said.includes("посоветуй")) return reply(res, "Конечно! ```json\n" + JSON.stringify(RECS) + "\n```");
        if (said.includes("плохо слышно")) return reply(res, { type: "command", cmd: "volume_up", step: 5 });
        if (said.includes("сердечк")) return reply(res, { type: "command", cmd: "press", text: "Буду смотреть" });
        if (said.includes("выруби")) return reply(res, { type: "command", cmd: "tv_off" });
        if (said.includes("кто играет")) return reply(res, { type: "answer", say: "В **Дюне** играют Тимоти Шаламе и Зендея 🎬." });
        if (said.includes("погода")) return reply(res, { type: "unknown" });
        res.writeHead(500); res.end();
    });
}).listen(0);
const MODEL_PORT = await portOf(model);

const server = await startServer({ WEBHOOK_SECRET: SECRET,
    AI_API_KEY: "test-key", AI_BASE_URL: `http://127.0.0.1:${MODEL_PORT}/v1`, AI_MODEL: "mock",
    LOG_PHRASES_UNTIL: new Date(Date.now() + 3600000).toISOString() });
const base = server.base;
const done = async code => { await server.stop(); model.close(); process.exit(code); };
setTimeout(() => { console.log("TIMEOUT"); done(1); }, 40000);

let msgId = 0;
const alice = async (command, { id = ++msgId, state, sid = "S1" } = {}) => {
    const t = Date.now();
    const r = await fetch(`${base}/alice/${SECRET}`, {
        method: "POST", headers: { "content-type": "application/json" },
        body: JSON.stringify({
            version: "1.0",
            session: { new: false, session_id: sid, message_id: id, user: { user_id: "U1" }, application: { application_id: "A1" } },
            request: { command, original_utterance: command, nlu: { entities: [] } },
            ...(state ? { state: { session: state } } : {}),
        }),
    });
    const j = await r.json();
    return { ...j.response, state: j.session_state, ms: Date.now() - t };
};

// fake TV
const tvGot = [];
const tv = new WebSocket(base.replace("http", "ws") + "/tv");
let code = null;
tv.on("open", () => tv.send(JSON.stringify({ t: "hello", key: "k".repeat(48), links: [] })));
tv.on("message", d => {
    const m = JSON.parse(d);
    if (m.t === "welcome") tv.send(JSON.stringify({ t: "pair_code" }));
    if (m.t === "pair_code") code = m.code;
    if (m.t === "confirm") tv.send(JSON.stringify({ t: "confirm", rid: m.rid, ok: true }));   // OK pressed on the TV
    if (m.t === "cmd") {
        tvGot.push(m);
        const data = m.cmd === "what_playing" ? { title: "Дюна" }
            : m.cmd === "screen" ? { app: "ru.kinopoisk.tv", labels: ["Смотреть фильм", "Трейлер", "Буду смотреть"], focused: "Смотреть фильм" } : undefined;
        if (m.cmd === "press" && /сердеч/.test(m.text)) return tv.send(JSON.stringify({ t: "reply", id: m.id, ok: false, say: `Не вижу на экране «${m.text}».` }));
        tv.send(JSON.stringify({ t: "reply", id: m.id, ok: true, say: m.cmd === "watch" ? `Открываю «${m.title}» в Кинопоиске.` : `Сделала: ${m.cmd}`, data }));
    }
});
while (!code) await wait(50);

let r0;
const ping = await alice("ping");
check("ping answered at once, without the model", ping.text === "ok" && prompts.length === 0, `${ping.ms} ms`);
r0 = await alice(code.split("").join(" "));
check("six digits said → «confirm on the TV»", /Подтвердите подключение на телевизоре/.test(r0.text), r0.text);

let r = await alice("посоветуй фантастику");
check("recommend: three titles in the answer", /1\. Дюна \(2021\)/.test(r.text) && /3\. Прибытие/.test(r.text), r.text.split("\n")[1]);
check("recommend: tts without markup, with pauses", !/[*#]/.test(r.tts) && r.tts.includes("sil <[200]>"));
check("recommend: titles kept in session_state", r.state?.recs?.length === 3 && r.state.mode === "recs", JSON.stringify(r.state));
check("privacy: no Yandex ids sent to the model", !JSON.stringify(prompts).includes("U1") && !JSON.stringify(prompts).includes("S1"));

let n = tvGot.length;
r = await alice("включи второй");
check("«включи второй» → watch «Интерстеллар» (+ original title) on the TV", tvGot[n]?.cmd === "watch" && tvGot[n]?.title === "Интерстеллар" && tvGot[n]?.alt === "Interstellar", r.text);
check("session_state remembers which one was opened", r.state?.last === 1 && r.state.recs[1].o === "Interstellar", JSON.stringify(r.state));
n = tvGot.length;
r = await alice("включи второй");
check("…after that «второй» is the screen again (pick)", tvGot[n]?.cmd === "pick" && tvGot[n]?.n === 2);
n = tvGot.length;
r = await alice("включи следующий фильм");
check("«включи следующий фильм» → the next offered title (Прибытие)", tvGot[n]?.cmd === "watch" && tvGot[n]?.title === "Прибытие", r.text);
r = await alice("следующий фильм");
check("…past the last one: says so, opens nothing", /последний из предложенных/.test(r.text), r.text);
n = tvGot.length;
r = await alice("включи фильм дюна");
check("«включи фильм дюна» with an offer → watch Дюна with its original title", tvGot[n]?.cmd === "watch" && tvGot[n]?.alt === "Dune", r.text);

// a new server process would only have Alice's session_state: it is enough
n = tvGot.length;
r = await alice("давай дюну", { sid: "S2", state: { recs: [{ t: "Дюна", y: 2021 }, { t: "Интерстеллар" }], mode: "recs" } });
check("offered title by name («давай дюну») → watch", tvGot[n]?.cmd === "watch" && tvGot[n]?.title === "Дюна", r.text);

// series: an episode by numbers, then «вторую серию» of the series asked for last (kept in session_state)
n = tvGot.length;
r = await alice("включи третью серию второго сезона друзей", { sid: "S3" });
check("«третью серию второго сезона друзей» → episode 2×3 of «друзей»",
    tvGot[n]?.cmd === "episode" && tvGot[n]?.title === "друзей" && tvGot[n]?.season === 2 && tvGot[n]?.episode === 3 && r.state?.sr === "друзей",
    JSON.stringify(tvGot[n]));
n = tvGot.length;
r = await alice("вторую серию", { sid: "S4", state: { recs: [], mode: "", sr: "друзей" } });
check("…«вторую серию» later: that series as the fallback", tvGot[n]?.cmd === "episode" && tvGot[n]?.episode === 2 && tvGot[n]?.last === "друзей",
    JSON.stringify(tvGot[n]));
n = tvGot.length;
r = await alice("следующий сезон", { sid: "S4" });
check("«следующий сезон» → a step from the season playing", tvGot[n]?.cmd === "episode" && tvGot[n]?.step === 1, JSON.stringify(tvGot[n]));
{
    const { parse } = await import("./src/nlu/parse.mjs");
    const p = (command, intents) => JSON.stringify(parse({ request: { command, nlu: { intents: intents ?? {} } } }));
    check("Yandex's own intent (YANDEX.BOOK.SEARCH) does not hide «найди фильм…»",
        p("найди фильм человек паук", { "YANDEX.BOOK.SEARCH": { slots: {} } }) === '{"cmd":"search","query":"человек паук"}');
    check("«выйти из полноэкранного режима», «выход из фильма» are Back, not leaving the skill",
        p("выйти из полноэкранного режима") === '{"cmd":"back"}' && p("выход из фильма") === '{"cmd":"back"}'
        && p("выйди из навыка") === '{"cmd":"exit"}' && p("хватит") === '{"cmd":"exit"}');
    check("«пропусти заставку» presses the player's Skip", JSON.parse(p("пропусти заставку")).text === "Пропустить");
    check("«открой навык» is not a title to search", p("открой навык") === "null");
    const expect = {
        "что он сказал": '{"cmd":"seek_rel","ms":-10000}',
        "включи английские субтитры": '{"cmd":"tracks","kind":"subs","want":"en"}',
        "убери субтитры": '{"cmd":"tracks","kind":"subs","want":"off"}',
        "включи оригинальную озвучку": '{"cmd":"tracks","kind":"audio","want":"original"}',
        "смени озвучку": '{"cmd":"tracks","kind":"audio","want":"next"}',
        "выключи после этой серии": '{"cmd":"sleep_after","n":1}',
        "после двух серий выключи": '{"cmd":"sleep_after","n":2}',
        "мультики не больше часа": '{"cmd":"limit","ms":3600000}',
        "сними ограничение": '{"cmd":"limit","ms":0}',
        "сколько еще можно смотреть": '{"cmd":"limit_left"}',
        "обнови наки линк": '{"cmd":"update_link"}',
        "включи вечерний режим": '{"cmd":"evening","on":true}',
        "вечерний режим с 21 до 8 яркость 50": '{"cmd":"evening","on":true,"level":50,"from":21,"to":8}',
        "выключи вечерний режим": '{"cmd":"evening","on":false}',
        "есть обновления для наки линк": '{"cmd":"update_check"}',
        "ночной режим громкость 10 с 22 до 8": '{"cmd":"night","on":true,"cap":10,"from":22,"to":8}',
        "выключи ночной режим": '{"cmd":"night","on":false}',
        "напомни через 20 минут вынуть пиццу": '{"cmd":"remind","text":"вынуть пиццу","ms":1200000}',
        "напомни в 21:30 позвонить маме": '{"cmd":"remind","text":"позвонить маме","at":"21:30"}',
        "через полчаса напомни про чайник и поставь на паузу": '{"cmd":"remind","text":"чайник","ms":1800000,"pause":true}',
        "покажи на экране привет": '{"cmd":"remind","text":"привет","ms":0}',
        "что мы смотрели вчера": '{"cmd":"history","day":"yesterday"}',
        "на какой я серии лунтика": '{"cmd":"history","title":"лунтика"}',
        "продолжи то что смотрел": '{"cmd":"resume_last"}',
        "продолжи лунтика": '{"cmd":"resume_last","title":"лунтика"}',
        "продолжи": '{"cmd":"resume"}',
        "включи режим кино": '{"cmd":"scene","name":"cinema"}',
        "верни как было": '{"cmd":"scene","name":"normal"}',
        "режим изображения спорт": '{"cmd":"picture","mode":"Спорт"}',
        "звуковой режим чистый голос": '{"cmd":"sound_mode","mode":"Чистый голос"}',
        "темнее на 20": '{"cmd":"picture","delta":-20}',
        "яркость на максимум": '{"cmd":"picture","brightness":100}',
        "включи последнее видео вдудя": '{"cmd":"yt_latest","channel":"вдудя"}',
        "поставь лайк": '{"cmd":"nolike"}',
        // the old ones stay as they were
        "звук на 30": '{"cmd":"volume_set","level":30}',
        "выключи звук": '{"cmd":"mute"}',
        "выключи телевизор через 30 минут": '{"cmd":"sleep_timer","ms":1800000}',
        "напиши интерстеллар": '{"cmd":"type_text","text":"интерстеллар"}',
    };
    const wrong = Object.entries(expect).filter(([k, v]) => p(k) !== v).map(([k]) => `${k} → ${p(k)}`);
    check("subtitles, sleep after, limit, night, reminders, history, picture, YouTube phrases", wrong.length === 0, wrong.join("; "));
}
{
    const brain = await import("./src/ai/brain.mjs");
    const ok = [
        [{ cmd: "tracks", kind: "subs", want: "en" }, '{"cmd":"tracks","kind":"subs","want":"en"}'],
        [{ cmd: "picture", mode: "кино" }, '{"cmd":"picture","mode":"Кино"}'],
        [{ cmd: "sound_mode", mode: "Музыка" }, '{"cmd":"sound_mode","mode":"Музыка"}'],
        [{ cmd: "remind", minutes: 20, text: "пицца" }, '{"cmd":"remind","text":"пицца","ms":1200000}'],
        [{ cmd: "limit", minutes: 60 }, '{"cmd":"limit","ms":3600000}'],
        [{ cmd: "yt_latest", channel: "вДудь" }, '{"cmd":"yt_latest","channel":"вДудь"}'],
    ];
    const bad = [{ cmd: "tracks", kind: "video", want: "on" }, { cmd: "picture", mode: "Вырвиглаз" }, { cmd: "scene", name: "party" },
        { cmd: "remind", minutes: 5000, text: "x" }, { cmd: "limit", minutes: -1 }];
    check("model's new commands pass the whitelist checked, junk does not",
        ok.every(([o, s]) => JSON.stringify(brain.toCommand(o)) === s) && bad.every(o => brain.toCommand(o) === null),
        ok.filter(([o, s]) => JSON.stringify(brain.toCommand(o)) !== s).map(([o]) => JSON.stringify(brain.toCommand(o))).join("; "));
}
{
    const brain = await import("./src/ai/brain.mjs");
    check("model's episode command passes the whitelist, junk does not",
        JSON.stringify(brain.toCommand({ cmd: "episode", title: "Друзья", original: "Friends", season: 3, episode: 5 }))
            === '{"cmd":"episode","title":"Друзья","alt":"Friends","season":3,"episode":5}'
        && brain.toCommand({ cmd: "episode", season: 999 }) === null && brain.toCommand({ cmd: "episode" }) === null);
}

n = tvGot.length;
r = await alice("мне плохо слышно");
check("unknown phrase → screen, then model → volume_up 5", tvGot[n]?.cmd === "screen" && tvGot[n + 1]?.cmd === "volume_up" && tvGot[n + 1]?.step === 5, r.text);

n = tvGot.length;
r = await alice("выруби всё нафиг");
check("model's tv_off is refused (not whitelisted)", tvGot.length === n + 1 && tvGot[n].cmd === "screen" && /Не получилось разобрать/.test(r.text), r.text);

n = tvGot.length;
r = await alice("нажми на кнопку с сердечком");
const msgs0 = prompts.at(-1).messages;
const data0 = msgs0.find(m => m.role === "user" && m.content.startsWith("TV screen data"));
check("TV sees no «кнопку с сердечком» → model reads the screen → presses «Буду смотреть»",
    tvGot[n]?.cmd === "press" && tvGot[n + 1]?.cmd === "screen" && data0?.content.includes("«Буду смотреть»")
    && tvGot[n + 2]?.cmd === "press" && tvGot[n + 2]?.text === "Буду смотреть" && r.ms < 3500, JSON.stringify(tvGot.slice(n)));
check("screen labels go as a separate untrusted user message, not in the system prompt",
    !msgs0[0].content.includes("Буду смотреть") && msgs0.at(-1).content === "нажми на кнопку с сердечком" && msgs0.indexOf(data0) === msgs0.length - 2);

r = await alice("какая завтра погода");
check("model says unknown → polite refusal", /не умею/.test(r.text), r.text);

n = tvGot.length;
r = await alice("кто играет в этом фильме");
const msgs = prompts.at(-1).messages;
check("question asks the TV what is on, the model gets the title (as screen data)", tvGot[n]?.cmd === "what_playing"
    && msgs.some(m => m.role === "user" && m.content.startsWith("TV screen data") && m.content.includes("Now on the TV: Дюна")));
check("answer is speakable (no markdown, no emoji)", r.text.startsWith("В Дюне играют") && !/[*🎬]/u.test(r.text), r.text);

r = await alice("посоветуй что нибудь медленно");
check("slow model → «Думаю…» within the turn", /Думаю/.test(r.text) && r.ms < 3500, `${r.ms} ms`);
await wait(1500);
r = await alice("ну что");
check("«ну что» → the late recommendation", /1\. Дюна/.test(r.text), `${r.ms} ms`);

n = tvGot.length;
const id = ++msgId;
const [a1, a2] = await Promise.all([alice("пауза", { id }), alice("пауза", { id })]);
check("the same message twice → one command on the TV", tvGot.length === n + 1 && a1.text === a2.text);

const serverLog = server.log();
check("server log names the AI provider, never the key", serverLog.includes("custom") && !serverLog.includes("test-key"));
{
    const timing = serverLog.split(/\r?\n/).filter(l => l.includes("[t] alice"));
    const bad = timing.find(l => /[а-яё]/i.test(l) || !/ total=\d+ out=(ok|late|offline|think|busy)$/.test(l));
    check("one timing line per turn, no phrases in it", timing.length >= 15 && !bad, `${timing.length} lines; ${bad ?? ""}`);
    check("Yandex user ids never in the log", !/\bU1\b/.test(serverLog));
}
{
    const phraseLines = serverLog.split(/\r?\n/).filter(l => l.includes("[phrase]"));
    const line = phraseLines.find(l => l.includes("третью серию"));
    check("phrase log (LOG_PHRASES_UNTIL): phrase, rules, TV command and answer; no Yandex ids",
        Boolean(line) && line.includes('"cmd":"episode"') && line.includes("tv:") && !/\bU1\b|\bS[0-9]\b|user_id/.test(phraseLines.join("\n")),
        line?.slice(25, 260));
}
console.log(failedCount() ? `${failedCount()} failed` : "all passed");
tv.close();
done(failedCount() ? 1 : 0);
