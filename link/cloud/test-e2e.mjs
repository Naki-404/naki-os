// «Наки ТВ» end to end: a server of its own, fake TVs that speak the Naki Link protocol, a fake YouTube.
// Pairing by voice with OK on the TV (approve, decline, timeout), commands and their replies, a foreign TV trying to
// answer for another, yt_video, "bye", the state cache, limits per address, reconnect with passes, shutdown.
//   node test-e2e.mjs
import http from "node:http";
import WebSocket from "ws";
import { checker, wait, startServer, fakeTv, portOf } from "./test-helpers.mjs";

const { check, failed } = checker();

// a fake YouTube: one channel, one long video
const youtube = http.createServer((req, res) => {
    if (req.url.startsWith("/results?") && decodeURIComponent(req.url).includes("тестканал")) {
        return res.end('<html>"channelRenderer":{"channelId":"UC' + "b".repeat(22) + '","title":{"simpleText":"Тест Канал"}</html>');
    }
    if (req.url.startsWith("/results?")) return res.end("<html></html>");
    if (req.url.startsWith("/feeds/videos.xml")) return res.end("<feed><entry><yt:videoId>abcdefghijk</yt:videoId><title>Новый выпуск</title></entry></feed>");
    res.writeHead(404);
    res.end();
}).listen(0);
const server = await startServer({ YT_BASE: `http://127.0.0.1:${await portOf(youtube)}`, PAIR_CONFIRM_MS: "2500" });
const { base } = server;
setTimeout(() => { console.log("TIMEOUT"); console.log(server.log()); process.exit(1); }, 60000).unref();

let msgId = 0;
const alice = async (command, { user = "U1", sid = "S-" + user, isNew = false } = {}) => {
    const t = Date.now();
    const r = await fetch(`${base}/alice/test-secret-1234567890`, {
        method: "POST", headers: { "content-type": "application/json" },
        body: JSON.stringify({
            version: "1.0",
            session: { new: isNew, session_id: sid, message_id: ++msgId, user: { user_id: user }, application: { application_id: "A-" + user } },
            request: { command, original_utterance: command, nlu: { entities: [] } },
        }),
    });
    const j = await r.json();
    return { ...j.response, state: j.session_state, ms: Date.now() - t };
};

// TV A: confirms as `confirmMode` says, answers commands as `replyMode` says
let confirmMode = null, replyMode = "ok", foreign = null;
const replyA = (m, tv) => {
    if (m.cmd === "yt_video") return { ok: true, say: `Включаю «${m.title}».` };
    if (replyMode === "silent") return null;
    if (replyMode === "foreign") {
        foreign?.send({ t: "reply", id: m.id, ok: true, say: "ПОДДЕЛКА" });   // another TV answers first
        setTimeout(() => tv.send({ t: "reply", id: m.id, ok: true, say: "Пауза от своего ТВ.", ms: 3 }), 150);
        return null;
    }
    return { ok: true, say: `Сделала: ${m.cmd}` };
};
const A = await fakeTv(base, { key: "a".repeat(48), confirm: () => confirmMode, reply: replyA });

check("not linked → how to link", /назовите мне шесть цифр/.test((await alice("открой ютуб")).text));
check("wrong code", /Такого кода нет/.test((await alice("000000")).text));

// approve
const code = await A.pairCode();
check("TV gets a 6-digit code", /^\d{6}$/.test(code ?? ""), code);
let r = await alice(`${code.slice(0, 3)} ${code.slice(3)}`);
check("right code → «confirm on the TV», the TV is asked", /Подтвердите подключение на телевизоре/.test(r.text)
    && A.confirms.length === 1 && A.confirms[0].via === "dialog" && /^[0-9a-f-]{36}$/.test(A.confirms[0].rid), JSON.stringify(A.confirms));
check("…not linked before OK", A.passes.length === 0);
r = await alice("готово");
check("«готово» before OK → still waiting", /Жду подтверждения/.test(r.text), r.text);
A.send({ t: "confirm", rid: A.confirms[0].rid, ok: true });
await wait(100);
check("OK on the TV → linked (the TV gets its pass)", A.passes.length === 1 && A.passes[0].user === "U1");
r = await alice("готово");
check("next turn: «Готово, телевизор подключён»", /Готово, телевизор подключён/.test(r.text), r.text);

r = await alice("пауза");
const sent = A.got.at(-1);
check("command reaches the TV with a random string id", sent?.cmd === "pause" && sent.t === "cmd" && /^[0-9a-f-]{36}$/.test(sent.id) && r.text === "Сделала: pause", JSON.stringify(sent));

// a reply from another TV for A's command is ignored
foreign = await fakeTv(base, { key: "b".repeat(48) });
replyMode = "foreign";
r = await alice("пауза");
check("a reply from another TV's socket is ignored", r.text === "Пауза от своего ТВ.", r.text);
replyMode = "ok";

// yt_video: the TV's real answer comes back (the video id no longer overwrites the message id)
r = await alice("включи последнее видео тестканал");
const yt = A.got.at(-1);
check("yt_video: {video, title, channel}, no id clash", yt?.cmd === "yt_video" && yt.video === "abcdefghijk" && yt.title === "Новый выпуск"
    && yt.channel === "Тест Канал" && /^[0-9a-f-]{36}$/.test(yt.id), JSON.stringify(yt));
check("yt_video: Alice says the TV's answer, not «Отправила»", r.text === "Включаю «Новый выпуск».", r.text);

// decline
confirmMode = false;
const code2 = await A.pairCode();
r = await alice(code2, { user: "U2" });
await wait(100);
r = await alice("готово", { user: "U2" });
check("declined on the TV → says so, not linked", /не подтвердил/.test(r.text) && !A.passes.some(p => p.user === "U2"), r.text);
check("…the code is burned", /Такого кода нет/.test((await alice(code2, { user: "U2" })).text));

// timeout
confirmMode = null;
const code3 = await A.pairCode();
await alice(code3, { user: "U3" });
await wait(2600);
r = await alice("готово", { user: "U3" });
check("no answer on the TV for the confirmation time → not linked", /не подтвердил/.test(r.text) && !A.passes.some(p => p.user === "U3"), r.text);
check("…and U3 is still not linked", /назовите мне шесть цифр/.test((await alice("пауза", { user: "U3" })).text));

// the state the TV pushed answers «что идёт» without asking the TV
A.send({ t: "state", data: { on: true, volume: 20, muted: false, paused: false, scene: "", title: "Дюна", app: "ru.kinopoisk.tv" } });
await wait(50);
let n = A.got.length;
r = await alice("что сейчас идет");
check("«что идёт» from the pushed state", r.text === "Сейчас идёт: Дюна." && A.got.length === n, r.text);

// bye: off at once, then awake again
A.send({ t: "bye" });
await wait(50);
n = A.got.length;
r = await alice("пауза");
check("bye → «Телевизор выключен» at once, nothing sent", r.text === "Телевизор выключен." && A.got.length === n && r.ms < 500, `${r.text} ${r.ms} ms`);
A.send({ t: "state", data: { on: true, volume: 20, muted: false, paused: false, scene: "", title: null, app: null } });
await wait(50);
check("state on:true → commands work again", (await alice("пауза")).text === "Сделала: pause");

// a TV that does not answer: «Отправила» in time, session_state kept
replyMode = "silent";
r = await alice("пауза");
check("silent TV → «Отправила на телевизор» within the turn, session_state kept", r.text === "Отправила на телевизор." && r.ms < 2500 && r.state?.recs, `${r.ms} ms`);
replyMode = "ok";

// reconnect with the passes (as after a server restart), a forged pass
await A.close();
await wait(100);
const A2 = await fakeTv(base, { key: "a".repeat(48), links: A.passes, reply: replyA });
check("reconnect with the pass → linked", A2.welcome.dialog === 1, JSON.stringify(A2.welcome));
check("…and commands reach it", (await alice("пауза")).text === "Сделала: pause");
const forged = await fakeTv(base, { key: "c".repeat(48), links: [{ user: "U1", sig: "00".repeat(32) }] });
check("forged pass not accepted", forged.welcome.linked === false);
await forged.close();

// one hello per socket
{
    const ws = new WebSocket(base.replace("http", "ws") + "/tv");
    const closed = new Promise(res => ws.on("close", code => res(code)));
    await new Promise(res => ws.on("open", res));
    ws.send(JSON.stringify({ t: "hello", key: "d".repeat(48), links: [] }));
    ws.send(JSON.stringify({ t: "hello", key: "e".repeat(48), links: [] }));
    check("second hello on a socket → closed with 4003", await closed === 4003);
}

// at most 5 /tv sockets from one address (the X-Forwarded-For entry Heroku appends)
{
    const ip = { "x-forwarded-for": "198.51.100.7" };
    const spoof = i => ({ "x-forwarded-for": `203.0.113.${i}, 198.51.100.7` });
    const open = [];
    for (let i = 0; i < 5; i++) open.push(await fakeTv(base, { key: String(i).repeat(40), headers: i % 2 ? spoof(i) : ip }));
    const sixth = await fakeTv(base, { key: "z".repeat(40), headers: spoof(99) }).then(() => "open", e => e.message);
    check("6th socket from one address refused (a spoofed first X-Forwarded-For entry does not help)", sixth === "HTTP 429", sixth);
    const other = await fakeTv(base, { key: "y".repeat(40), headers: { "x-forwarded-for": "198.51.100.8" } }).then(t => t, () => null);
    check("…another address still connects", Boolean(other));
    for (const t of [...open, other]) await t?.close();
}

// pair_code: at most 20 per 10 minutes from one address, then a refusal the TV can show
{
    let refusal = null;
    for (let i = 0; i < 25 && !refusal; i++) { await A2.pairCode(); refusal = A2.codeError; }
    check("too many pair_code requests → {t: pair_code, error}", /Слишком много запросов кода/.test(refusal ?? ""), refusal);
}

check("bad webhook secret → 404", (await fetch(`${base}/alice/wrong`, { method: "POST", body: "{}" })).status === 404);

// shutdown: the TVs are told to reconnect at once
await server.stop();
await wait(100);
// (Windows has no SIGTERM for a child: kill() ends it at once, so this is checked on Linux and macOS only)
if (process.platform !== "win32") check("SIGTERM → TV sockets closed with 1012", A2.closedWith === 1012 && foreign.closedWith === 1012, `${A2.closedWith} ${foreign.closedWith}`);
else console.log("skip SIGTERM check on Windows");

const log = server.log();
check("log: links tagged by a hash, never the Yandex id", /linked dialog [0-9a-f]{8} → /.test(log) && !/\bU[123]\b/.test(log));
check("log: one timing line per turn with the TV's own time", /\[t\] alice rule=pause tv=\d+ tvexec=7 ai=- yt=- total=\d+ out=ok/.test(log)
    && /\[t\] alice rule=yt_latest tv=\d+ tvexec=7 ai=- yt=\d+ total=\d+ out=ok/.test(log) && /\[t\] alice rule=pause .* out=offline/.test(log)
    && /\[t\] alice rule=pause .* out=late/.test(log));
check("log: no phrases (LOG_PHRASES_UNTIL is off)", !log.includes("[phrase]") && !log.includes("тестканал"));

youtube.close();
console.log(failed() ? `${failed()} failed` : "all passed");
process.exit(failed() ? 1 : 0);
