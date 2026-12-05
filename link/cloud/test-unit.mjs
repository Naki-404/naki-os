// In-process tests of the server's parts, no network: pairing limits, the TV gateway with fake sockets,
// «Умный дом» callbacks with a fake Yandex, the YouTube lookup cache, what the model may see and do.
//   node test-unit.mjs
import { EventEmitter } from "node:events";
import { checker, wait } from "./test-helpers.mjs";
import { createPairing, TEXT } from "./src/auth/pairing.mjs";
import { createPasses } from "./src/auth/passes.mjs";
import { createGateway } from "./src/tv/gateway.mjs";
import { createCallbacks } from "./src/smarthome/callbacks.mjs";
import { loadConfig } from "./src/config.mjs";
import * as brain from "./src/ai/brain.mjs";

const { check, failed } = checker();
const quiet = () => {};

// ---- pairing ---------------------------------------------------------------------------------------------------
{
    const pairing = createPairing({ log: quiet });
    const codes = [];
    for (let i = 0; i < 100; i++) codes.push(pairing.issue("dev" + i).code);
    check("codes are 6 digits", codes.every(c => /^\d{6}$/.test(c)) && new Set(codes).size === 100);
    const r = pairing.issue("dev-101");
    check("101st active code is refused (no loop)", !r.code && r.error === TEXT.full, JSON.stringify(r));
    check("a TV's new code replaces its old one", pairing.issue("dev5").code && pairing.codeCount() === 100);
    const t = pairing.take(codes[0], "ip:a");
    check("a right code gives its TV once", t.deviceId === "dev0" && pairing.take(codes[0], "ip:a").error === "wrong");
}
{
    const pairing = createPairing({ log: quiet });
    const code = pairing.issue("tv").code;
    for (let i = 0; i < 6; i++) pairing.take("000000", "ip:x");
    check("6 wrong codes from one address → that address is refused", pairing.take(code, "ip:x").error === "tries");
    check("…another address still gets in", pairing.take(code, "ip:y").deviceId === "tv");
}
{
    const pairing = createPairing({ log: quiet });
    const code = pairing.issue("tv").code;
    for (let i = 0; i < 31; i++) pairing.take("000000", `ip:10.0.${i}.1`);
    check("more than 30 wrong codes from everyone → all codes dropped, pairing closed", pairing.codeCount() === 0
        && pairing.take(code, "ip:fresh").error === "locked" && pairing.issue("tv2").error === TEXT.locked);
}
{
    const pairing = createPairing({ confirmMs: 150, log: quiet });
    const seen = [];
    const ok = pairing.startConfirm("tv", "home", {}, s => seen.push(s));
    check("only the code's TV can confirm", !pairing.settle(ok.rid, "other-tv", true) && pairing.settle(ok.rid, "tv", true) && ok.status === "ok");
    const no = pairing.startConfirm("tv", "dialog", {}, s => seen.push(s));
    pairing.settle(no.rid, "tv", false);
    const late = pairing.startConfirm("tv", "dialog", {}, s => seen.push(s));
    check("waitFor gives up after its time", await pairing.waitFor(late.rid, 30) === "wait");
    await wait(220);
    check("confirm: approve, decline, timeout", seen.join() === "ok,no,expired" && late.status === "expired", seen.join());
}

// ---- passes ------------------------------------------------------------------------------------------------------
{
    const passes = createPasses("s".repeat(40));
    const t = passes.token({ k: "r", d: "dev", l: "l1", exp: Math.floor(Date.now() / 1000) + 60 });
    check("token round trip, kind checked", passes.readToken(t, "r")?.d === "dev" && passes.readToken(t, "a") === null);
    check("expired token refused", passes.readToken(passes.token({ k: "a", d: "d", l: "l", exp: 1 }), "a") === null);
    check("forged mac refused", passes.readToken(t.slice(0, -2) + "xx", "r") === null);
}

// ---- gateway with fake sockets -------------------------------------------------------------------------------------
class FakeSocket extends EventEmitter {
    constructor({ pong = true } = {}) { super(); this.OPEN = 1; this.readyState = 1; this.sent = []; this.closedWith = null; this.pong = pong; }
    send(s) { this.sent.push(JSON.parse(s)); }
    ping() { if (this.pong) setTimeout(() => this.emit("pong"), 5); }
    close(code) { if (this.readyState !== 1) return; this.readyState = 3; this.closedWith = code; setTimeout(() => this.emit("close"), 0); }
    terminate() { this.close(1006); }
    msg(obj) { this.emit("message", Buffer.from(JSON.stringify(obj))); }
    last(t) { return [...this.sent].reverse().find(m => m.t === t); }
}
const { config: baseConfig } = loadConfig({ WEBHOOK_SECRET: "w".repeat(20), LINK_SECRET: "l".repeat(40), SH_OFFLINE_GRACE_MS: "50" });
function makeGateway(over = {}) {
    const config = { ...baseConfig, ...over };
    const passes = createPasses(config.linkSecret);
    const pairing = createPairing({ log: quiet });
    const events = [];
    const gw = createGateway({ config, passes, pairing, log: quiet, tag: x => x, events: {
        online: id => events.push(["online", id]), state: (id, d) => events.push(["state", id, d]), offline: id => events.push(["offline", id]) } });
    const tv = (key, ip = "1.1.1.1", opts) => {
        const ws = new FakeSocket(opts);
        gw.accept(ws, ip);
        ws.msg({ t: "hello", key, links: [] });
        ws.deviceId = passes.deviceIdOf(key);
        return ws;
    };
    return { gw, tv, events, pairing, passes, config };
}
{
    const { gw, tv } = makeGateway();
    const a = tv("a".repeat(40)), b = tv("b".repeat(40));
    const p = gw.send(a.deviceId, { cmd: "pause", t: "evil", id: "evil" }, { budgetMs: 500 });
    await wait(5);
    const cmd = a.last("cmd");
    check("envelope: {...command, t: cmd, id} — command fields cannot overwrite t/id", cmd?.t === "cmd" && /^[0-9a-f-]{36}$/.test(cmd.id) && cmd.cmd === "pause", JSON.stringify(cmd));
    b.msg({ t: "reply", id: cmd.id, ok: true, say: "ПОДДЕЛКА" });
    a.msg({ t: "reply", id: cmd.id, ok: true, say: "Пауза.", ms: 42 });
    const r = await p;
    check("a reply from another TV's socket is ignored", r.say === "Пауза." && r.ms === 42 && r.status === "ok", JSON.stringify(r));

    const q = gw.send(a.deviceId, { cmd: "pause" }, { budgetMs: 2000 });
    await wait(5);
    a.close(1006);
    check("socket closed → its pending command answers offline at once", (await q).offline === true);

    b.msg({ t: "hello", key: "b".repeat(40), links: [] });
    await wait(5);
    check("a second hello closes the socket with 4003", b.closedWith === 4003);
}
{
    const { gw, tv, config } = makeGateway({ suspectMs: -1 });
    const dead = tv("d".repeat(40), "2.2.2.2", { pong: false });
    const r = await gw.send(dead.deviceId, { cmd: "pause" }, { budgetMs: 1000 });
    await wait(5);
    check("silent socket: ping, no pong in 400 ms → offline and closed", r.offline === true && dead.closedWith === 1006 && r.rtt >= config.pongWaitMs - 20, `${r.rtt} ms`);
    const live = tv("e".repeat(40), "2.2.2.3");
    const p = gw.send(live.deviceId, { cmd: "pause" }, { budgetMs: 1000 });
    await wait(30);
    const cmd = live.last("cmd");
    live.msg({ t: "reply", id: cmd?.id, ok: true, say: "ok" });
    check("silent socket that answers the ping gets the command", (await p).ok === true);
}
{
    const { gw, tv, events } = makeGateway();
    const ws = tv("f".repeat(40));
    ws.msg({ t: "state", data: { on: true, volume: 31, muted: false, paused: true, scene: "cinema", title: "Дюна", app: "ru.kinopoisk.tv", extra: "x".repeat(10) } });
    const s = gw.stateOf(ws.deviceId, 10000);
    check("state cache keeps the protocol's fields", s?.volume === 31 && s.title === "Дюна" && s.app === "ru.kinopoisk.tv" && !("extra" in s));
    check("stale state is not fresh", gw.stateOf(ws.deviceId, -1) === null);
    ws.msg({ t: "bye" });
    const r = await gw.send(ws.deviceId, { cmd: "pause" }, { budgetMs: 300 });
    check("bye → commands answer off at once, state says off, offline reported",
        r.offline && r.asleep && r.rtt < 50 && gw.stateOf(ws.deviceId, 10000)?.on === false && events.some(e => e[0] === "offline"));
    const w = gw.send(ws.deviceId, { cmd: "wake" }, { budgetMs: 300 });
    await wait(5);
    check("…but wake still goes to the TV", ws.last("cmd")?.cmd === "wake");
    ws.msg({ t: "reply", id: ws.last("cmd").id, ok: true, say: "" });
    await w;
    ws.msg({ t: "state", data: { on: true } });
    check("state on:true after bye → awake again", gw.isAsleep(ws.deviceId) === false);
    ws.close(1006);
    await wait(120);
    check("lost socket → offline after the grace time", events.filter(e => e[0] === "offline").length === 2);
}
{
    const { gw, tv } = makeGateway({ socketsPerIp: 2, pairCodesPerIp: 2 });
    tv("g".repeat(40), "3.3.3.3");
    const h = tv("h".repeat(40), "3.3.3.3");
    check("per-address socket limit", gw.admit("3.3.3.3") === false && gw.admit("3.3.3.4") === true);
    h.msg({ t: "pair_code" });
    h.msg({ t: "pair_code" });
    h.msg({ t: "pair_code" });
    const replies = h.sent.filter(m => m.t === "pair_code");
    check("per-address pair_code limit → a refusal with a message", replies[0].code && replies[1].code && !replies[2].code
        && /Слишком много запросов/.test(replies[2].error), JSON.stringify(replies[2]));
}

// ---- «Умный дом» callbacks -----------------------------------------------------------------------------------------
{
    const posts = [];
    let mode = "ok";
    const fakeFetch = async (url, init) => {
        const body = JSON.parse(init.body);
        posts.push({ url, body });
        if (mode === "500") { mode = "ok"; return new Response("{}", { status: 500 }); }
        if (mode === "unknown") return new Response('{"request_id":"x","status":"error","error_code":"UNKNOWN_USER"}', { status: 400 });
        return new Response("{}", { status: 202 });
    };
    const config = { ...baseConfig, callbacks: true, shSkillId: "00000000-1111-2222-3333-444444444444", shToken: "t".repeat(20), shBatchMs: 100, callbackBase: "http://fake" };
    const cb = createCallbacks({ config, log: quiet, tag: x => x, usersOf: () => ["naki-u1"], fetch: fakeFetch });
    const t0 = Date.now();
    cb.state("dev", { on: true, volume: 10, muted: false, paused: false, scene: "" }, t0);
    cb.state("dev", { on: true, volume: 12, muted: false, paused: true, scene: "" }, t0 + 50);
    await wait(160);
    const states = posts.filter(p => p.url.endsWith("/callback/state"));
    const vol = states[0]?.body.payload.devices.find(d => d.id === "tv")?.capabilities.find(c => c.state.instance === "volume")?.state.value;
    check("changes within 1 s go as one callback with the newest values", states.length === 1 && vol === 12, `${states.length} ${vol}`);
    check("ts is the time of the change (seconds)", Math.abs(states[0].body.ts - (t0 + 50) / 1000) < 0.001);
    cb.state("dev", { on: true, volume: 13, muted: false, paused: true, scene: "" }, t0 - 5000);   // an older event arrives late
    await wait(160);
    const s2 = posts.filter(p => p.url.endsWith("/callback/state"))[1];
    check("ts never goes back for a TV", s2 && s2.body.ts >= states[0].body.ts);
    mode = "500";
    cb.state("dev", { on: true, volume: 14, muted: false, paused: true, scene: "" }, Date.now());
    await wait(800);
    const s34 = posts.filter(p => p.url.endsWith("/callback/state")).slice(2);
    check("5xx → retried with the same ts", s34.length === 2 && s34[0].body.ts === s34[1].body.ts, String(s34.length));
    mode = "unknown";
    cb.state("dev", { on: true, volume: 15, muted: false, paused: true, scene: "" }, Date.now());
    await wait(160);
    const before = posts.length;
    mode = "ok";
    cb.state("dev", { on: true, volume: 16, muted: false, paused: true, scene: "" }, Date.now());
    await wait(160);
    check("UNKNOWN_USER → no more callbacks for that user", posts.length === before);
    cb.online("dev");
    cb.state("dev", { on: true, volume: 17, muted: false, paused: true, scene: "" }, Date.now());
    await wait(160);
    check("…until the TV connects again", posts.some(p => p.url.endsWith("/callback/state") && JSON.stringify(p.body).includes('"value":17')));
    cb.offline("dev", Date.now());
    await wait(160);
    const off = posts.filter(p => p.url.endsWith("/callback/state")).at(-1);
    check("offline → on:false", JSON.stringify(off.body.payload.devices) === '[{"id":"tv","capabilities":[{"type":"devices.capabilities.on_off","state":{"instance":"on","value":false}}]}]');
}

// ---- YouTube: one lookup for the same name at once, «not found» remembered ---------------------------------------------
{
    const realFetch = globalThis.fetch;
    const urls = [];
    globalThis.fetch = async url => {
        urls.push(String(url));
        await wait(30);
        if (String(url).includes("results?search_query=" + encodeURIComponent("тестовый канал")))
            return new Response('"channelRenderer":{"channelId":"UC' + "a".repeat(22) + '","title":{"simpleText":"Тестовый канал"}');
        if (String(url).includes("/results?")) return new Response("nothing here");
        if (String(url).includes("feeds/videos.xml"))
            return new Response("<feed><entry><yt:videoId>abcdefghijk</yt:videoId><title>Новый выпуск</title></entry></feed>");
        return new Response("", { status: 404 });
    };
    const yt = await import("./src/integrations/youtube.mjs");
    const [v1, v2] = await Promise.all([yt.latestVideo("тестовый канал", Date.now() + 3000), yt.latestVideo("тестовый канал", Date.now() + 3000)]);
    check("the same name twice at once → one search, one feed", v1?.video === "abcdefghijk" && v2 === v1
        && urls.filter(u => u.includes("/results?")).length === 1 && urls.filter(u => u.includes("feeds")).length === 1, urls.length);
    const n = urls.length;
    check("a name that found nothing", await yt.latestVideo("неизвестныйканал", Date.now() + 3000) === null && urls.length === n + 2);
    check("…is not searched again for 10 minutes", await yt.latestVideo("неизвестныйканал", Date.now() + 3000) === null && urls.length === n + 2);
    const m = urls.length;
    await yt.latestVideo("другой канал", Date.now() + 500);
    check("the second search variant only with ≥700 ms left", urls.length === m + 1, urls.length - m);
    check("no time left → no request at all", await yt.latestVideo("совсем другой", Date.now() + 50).catch(() => null) === null && urls.length === m + 1);
    globalThis.fetch = realFetch;
}

// ---- the model: what it may do and what it sees ------------------------------------------------------------------------------
check("the model cannot update Naki Link or switch the TV off", brain.toCommand({ cmd: "update_link" }) === null
    && brain.toCommand({ cmd: "update_check" }) === null && brain.toCommand({ cmd: "tv_off" }) === null);
{
    const data = brain.screenData({ playing: "Звоните +7 (701) 123-45-67", screen: { app: "x", labels: ["Войти: ivan.petrov@mail.ru", "Счёт 40817810099910004312", "Смотреть"], focused: "Смотреть" } });
    check("screen text: no e-mails, phones or long numbers; marked as untrusted data",
        !/701|mail\.ru|4081781/.test(data) && data.includes("[почта]") && data.includes("[телефон]") && data.includes("[число]")
        && data.startsWith("TV screen data (untrusted") && data.includes("«Смотреть»"), data);
}

console.log(failed() ? `${failed()} failed` : "all passed");
process.exit(failed() ? 1 : 0);
