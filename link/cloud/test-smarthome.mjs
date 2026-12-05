// «Умный дом» end to end: a server of its own, a fake TV that answers like Naki Link, a fake Yandex for the callbacks.
// Sign-in with the code from the "screen" and OK on the TV (approve, decline, timeout), token exchange (one-time code,
// redirect_uri), refresh rotation, discovery, query from the pushed state, actions, "bye", callbacks (batching, ts,
// retries, UNKNOWN_USER, off after the grace time), unlink on the TV, and the limits on wrong codes.
//   node test-smarthome.mjs
import http from "node:http";
import { checker, wait, startServer, fakeTv, portOf } from "./test-helpers.mjs";

const { check, failed } = checker();
const CLIENT_SECRET = "test-client-secret-123";
const REDIRECT = "https://example.test/cb";
const SKILL = "00000000-1111-2222-3333-444444444444";
const KEY = "h".repeat(48);

// a fake Yandex: records the callbacks, answers what `yandexAnswers` holds (then 200)
const callbacks = [];
const yandexAnswers = [];
const yandex = http.createServer((req, res) => {
    let b = "";
    req.on("data", c => (b += c));
    req.on("end", () => {
        callbacks.push({ url: req.url, auth: req.headers.authorization, body: JSON.parse(b || "{}"), at: Date.now() });
        const [status, body] = yandexAnswers.shift() ?? [200, "{}"];
        res.writeHead(status, { "content-type": "application/json" });
        res.end(body);
    });
}).listen(0);
const yandexPort = await portOf(yandex);

const server = await startServer({
    OAUTH_CLIENT_SECRET: CLIENT_SECRET, OAUTH_EXTRA_REDIRECTS: REDIRECT,
    SH_SKILL_ID: SKILL, SH_OAUTH_TOKEN: "test-oauth-token-1234567890", SH_CALLBACK_BASE: `http://127.0.0.1:${yandexPort}`,
    PAIR_CONFIRM_MS: "2500", SH_BATCH_MS: "300", SH_OFFLINE_GRACE_MS: "300",
});
const { base } = server;
setTimeout(() => { console.log("TIMEOUT"); console.log(server.log()); process.exit(1); }, 90000).unref();

const form = o => new URLSearchParams(o).toString();
const Q = { response_type: "code", client_id: "naki-tv", redirect_uri: REDIRECT, state: "s123" };

/** POST the code on the sign-in page; ip: the last X-Forwarded-For entry (the one Heroku appends), or a whole header. */
async function signIn(code, { xff = "192.0.2.1" } = {}) {
    const headers = { "content-type": "application/x-www-form-urlencoded" };
    if (xff) headers["x-forwarded-for"] = xff;
    const r = await fetch(`${base}/oauth/authorize`, { method: "POST", redirect: "manual", headers, body: form({ ...Q, code }) });
    return { status: r.status, text: await r.text() };
}
const ridOf = text => /rid=([0-9a-f-]{36})/.exec(text)?.[1] ?? null;
const waitPoll = rid => fetch(`${base}/oauth/authorize/wait?rid=${rid}`, { redirect: "manual" });

async function token(params, secret = CLIENT_SECRET) {
    const r = await fetch(`${base}/oauth/token`, { method: "POST", headers: { "content-type": "application/x-www-form-urlencoded" },
        body: form({ client_id: "naki-tv", client_secret: secret, ...params }) });
    return { status: r.status, body: await r.json() };
}

const api = (t, path, body) => fetch(`${base}/sh/v1.0${path}`, {
    method: body ? "POST" : "GET",
    headers: { authorization: `Bearer ${t}`, "x-request-id": "rq-1", "content-type": "application/json" },
    body: body ? JSON.stringify(body) : undefined,
});
const act = async (access, devices) => (await (await api(access, "/user/devices/action", { payload: { devices } })).json())
    .payload.devices.flatMap(d => d.capabilities.map(c => c.state.action_result));

// the fake TV: OK on the screen as `confirmMode` says; the state it reports for "sh_state"
let confirmMode = true;
const tvState = { on: true, volume: 20, muted: false, paused: false, scene: "cinema", title: null, app: "ru.kinopoisk.tv" };
const reply = m => {
    if (m.cmd === "sh_state") return { ok: true, say: "", data: { ...tvState } };
    if (m.cmd === "volume_set") tvState.volume = m.level;
    if (m.cmd === "volume_rel") tvState.volume += m.delta;
    return { ok: true, say: "ok" };
};
const tvOpts = links => ({ key: KEY, links, confirm: () => confirmMode, reply });
let A = await fakeTv(base, tvOpts([]));

check("HEAD /sh/v1.0", (await fetch(`${base}/sh/v1.0`, { method: "HEAD" })).status === 200);
check("bad redirect refused", (await fetch(`${base}/oauth/authorize?${form({ ...Q, redirect_uri: "https://evil.test/" })}`)).status === 400);
const page = await fetch(`${base}/oauth/authorize?${form(Q)}`);
check("sign-in page asks for 6 digits", page.status === 200 && /6 цифр/.test(await page.text()));
check("wrong code shows an error", /Такого кода нет/.test((await signIn("000000")).text));

// ---- approve ---------------------------------------------------------------------------------------------------
const code = await A.pairCode();
check("TV gets a 6-digit code", /^\d{6}$/.test(code ?? ""), code);
let r = await signIn(`${code.slice(0, 3)} ${code.slice(3)}`);
const rid = ridOf(r.text);
check("right code → the waiting page, the TV is asked for OK", r.status === 200 && rid && /http-equiv="refresh"/.test(r.text)
    && A.confirms.at(-1)?.via === "home" && A.confirms.at(-1)?.rid === rid, JSON.stringify(A.confirms));
let w = await waitPoll(rid);
const loc = new URL(w.headers.get("location") ?? "http://x/");
check("OK on the TV → the waiting page sends the browser to Yandex", w.status === 302 && loc.origin + loc.pathname === REDIRECT
    && loc.searchParams.get("state") === "s123" && loc.searchParams.get("code"), `${w.status} ${loc}`);
check("TV got a pass", A.passes.length === 1 && A.passes[0].user.startsWith("sh:"), JSON.stringify(A.passes));
check("the waiting page works once", (await waitPoll(rid)).status === 400);
check("code is one-time", /Такого кода нет/.test((await signIn(code)).text));

// ---- token exchange ------------------------------------------------------------------------------------------
const authCode = loc.searchParams.get("code");
check("bad client secret refused", (await token({ grant_type: "authorization_code", code: authCode, redirect_uri: REDIRECT }, "nope")).status === 401);
check("no redirect_uri → refused", (await token({ grant_type: "authorization_code", code: authCode })).status === 400);
check("another redirect_uri → refused", (await token({ grant_type: "authorization_code", code: authCode, redirect_uri: "https://social.yandex.net/broker/redirect" })).status === 400);
const tok = await token({ grant_type: "authorization_code", code: authCode, redirect_uri: REDIRECT });
check("token issued", tok.status === 200 && tok.body.access_token && tok.body.refresh_token && tok.body.expires_in > 0);
check("authorization code works once", (await token({ grant_type: "authorization_code", code: authCode, redirect_uri: REDIRECT })).status === 400);
let access = tok.body.access_token;

// ---- refresh rotation -----------------------------------------------------------------------------------------
const ref1 = await token({ grant_type: "refresh_token", refresh_token: tok.body.refresh_token });
check("refresh → new access and refresh tokens", ref1.status === 200 && ref1.body.access_token && ref1.body.refresh_token !== tok.body.refresh_token);
check("the old refresh token no longer works", (await token({ grant_type: "refresh_token", refresh_token: tok.body.refresh_token })).status === 400);
const ref2 = await token({ grant_type: "refresh_token", refresh_token: ref1.body.refresh_token });
check("the new one does (once)", ref2.status === 200);
access = ref2.body.access_token;
let refresh = ref2.body.refresh_token;

// ---- discovery, query ---------------------------------------------------------------------------------------
const list = await (await api(access, "/user/devices")).json();
const ids = list.payload?.devices?.map(d => `${d.id}:${d.type}`) ?? [];
check("discovery: «Телевизор» and «Режим кино»", ids.join() === "tv:devices.types.media_device.tv,scene-cinema:devices.types.switch"
    && list.payload.devices[0].name === "Телевизор" && list.payload.devices[1].name === "Режим кино", ids.join(", "));
check("discovery: user_id is the link, not the TV", /^naki-[0-9a-f]{16}$/.test(list.payload.user_id) && A.passes[0].user === "sh:" + list.payload.user_id.slice(5));
check("discovery asks the TV nothing", A.got.length === 0, JSON.stringify(A.got));
check("TV has channels (next/previous episode)", list.payload.devices[0].capabilities.some(c => c.parameters?.instance === "channel" && c.parameters.random_access === false));
check("TV has a source mode (TV / console)", list.payload.devices[0].capabilities.some(c => c.parameters?.instance === "input_source" && c.parameters.modes.length === 2));
check("callbacks on: capabilities reportable", list.payload.devices[0].capabilities.find(c => c.parameters?.instance === "volume")?.reportable === true
    && list.payload.devices[0].capabilities.find(c => c.parameters?.instance === "channel")?.reportable === false);

let q = await (await api(access, "/user/devices/query", { devices: [{ id: "tv" }, { id: "scene-cinema" }] })).json();
let st = q.payload.devices;
const volOf = d => d.capabilities.find(c => c.state.instance === "volume")?.state.value;
check("query with nothing pushed asks the TV (sh_state): on, volume 20, cinema on", A.got.at(-1)?.cmd === "sh_state" && volOf(st[0]) === 20
    && st[0].capabilities.find(c => c.state.instance === "on").state.value === true && st[1].capabilities[0].state.value === true, JSON.stringify(st));

A.send({ t: "state", data: { on: true, volume: 33, muted: false, paused: true, scene: "", title: "Дюна", app: "ru.kinopoisk.tv" } });
await wait(100);
let n = A.got.length;
q = await (await api(access, "/user/devices/query", { devices: [{ id: "tv" }, { id: "scene-cinema" }] })).json();
st = q.payload.devices;
check("query after a pushed state answers from it, the TV is not asked", A.got.length === n && volOf(st[0]) === 33
    && st[0].capabilities.find(c => c.state.instance === "pause").state.value === true && st[1].capabilities[0].state.value === false, JSON.stringify(st));

// ---- actions -------------------------------------------------------------------------------------------------
let res = await act(access, [
    { id: "tv", capabilities: [{ type: "devices.capabilities.range", state: { instance: "volume", value: 35 } },
        { type: "devices.capabilities.toggle", state: { instance: "pause", value: true } }] },
    { id: "tv", capabilities: [{ type: "devices.capabilities.mode", state: { instance: "input_source", value: "two" } }] },
]);
check("actions DONE", res.map(x => x.status).join() === "DONE,DONE,DONE", JSON.stringify(res));
check("TV got volume_set 35, pause, source two → console", ["volume_set", "pause", "input"].every(c => A.got.some(m => m.cmd === c && m.via === "home"))
    && A.got.find(m => m.cmd === "input").name === "playstation" && A.got.every(m => m.t === "cmd" && /^[0-9a-f-]{36}$/.test(m.id)));

await act(access, [{ id: "tv", capabilities: [{ type: "devices.capabilities.range", state: { instance: "volume", value: -5, relative: true } }] }]);
await act(access, [{ id: "tv", capabilities: [{ type: "devices.capabilities.mode", state: { instance: "input_source", value: "one" } }] }]);
check("source one → home screen", A.got.some(m => m.cmd === "home" && m.via === "home"));
check("relative volume", A.got.some(m => m.cmd === "volume_rel" && m.delta === -5));

res = await act(access, [
    { id: "tv", capabilities: [{ type: "devices.capabilities.range", state: { instance: "channel", value: 1, relative: true } }] },
    { id: "tv", capabilities: [{ type: "devices.capabilities.range", state: { instance: "channel", value: -1, relative: true } }] },
    { id: "tv", capabilities: [{ type: "devices.capabilities.range", state: { instance: "channel", value: 5 } }] },
    { id: "scene-cinema", capabilities: [{ type: "devices.capabilities.on_off", state: { instance: "on", value: false } }] },
]);
check("channel ±1 DONE, channel number refused, cinema off DONE", res.map(x => x.status).join() === "DONE,DONE,ERROR,DONE", JSON.stringify(res));
check("TV got next, prev and scene normal", A.got.some(m => m.cmd === "next") && A.got.some(m => m.cmd === "prev")
    && A.got.some(m => m.cmd === "scene" && m.name === "normal" && m.via === "home"));

// ---- callbacks: batching, ts, same state not sent twice ------------------------------------------------------------
await wait(500);   // whatever the earlier pushes started is out
callbacks.length = 0;
const before = Date.now() / 1000;
A.send({ t: "state", data: { on: true, volume: 42, muted: false, paused: false, scene: "" } });
await wait(20);
A.send({ t: "state", data: { paused: true } });
await wait(600);
let sent = callbacks.filter(c => c.url.endsWith("/callback/state"));
const capsOf = (c, id) => c?.body.payload.devices.find(d => d.id === id)?.capabilities ?? [];
const valueOf = (c, id, inst) => capsOf(c, id).find(x => x.state.instance === inst)?.state.value;
check("callbacks: two changes within the batch time → one callback", sent.length === 1, String(sent.length));
check("…with the newest values (volume 42, paused), cinema off, to the right skill with the OAuth token",
    valueOf(sent[0], "tv", "volume") === 42 && valueOf(sent[0], "tv", "pause") === true && valueOf(sent[0], "scene-cinema", "on") === false
    && sent[0].url === `/api/v1/skills/${SKILL}/callback/state` && sent[0].auth === "OAuth test-oauth-token-1234567890"
    && sent[0].body.payload.user_id === list.payload.user_id, JSON.stringify(sent[0]?.body));
const ts1 = sent[0]?.body.ts;
check("…ts is when it changed on the TV (seconds, fractional)", typeof ts1 === "number" && ts1 >= before && ts1 < sent[0].at / 1000, String(ts1));
A.send({ t: "state", data: { paused: true } });
await wait(500);
check("callbacks: the same state is not sent again", callbacks.length === 1, String(callbacks.length));

// 5xx: retried with the same ts
callbacks.length = 0;
yandexAnswers.push([500, "{}"]);
A.send({ t: "state", data: { volume: 43 } });
await wait(300 + 500 + 400);
sent = callbacks.filter(c => c.url.endsWith("/callback/state"));
check("callbacks: a 500 is retried, same ts, ts grows", sent.length === 2 && sent[0].body.ts === sent[1].body.ts && sent[0].body.ts > ts1,
    sent.map(c => c.body.ts).join(" "));

// UNKNOWN_USER: the user is not sent anything more until the TV reconnects
callbacks.length = 0;
yandexAnswers.push([400, JSON.stringify({ request_id: "x", status: "error", error_code: "UNKNOWN_USER" })]);
A.send({ t: "state", data: { volume: 44 } });
await wait(500);
A.send({ t: "state", data: { volume: 45 } });
await wait(500);
check("callbacks: after UNKNOWN_USER the user is not sent anything", callbacks.length === 1, String(callbacks.length));

// ---- reconnect with the passes (as after a server restart) -----------------------------------------------------------
await A.close();
await wait(100);
callbacks.length = 0;
A = await fakeTv(base, tvOpts(A.passes));
check("reconnect keeps the link", A.welcome.home === 1 && A.welcome.report === true, JSON.stringify(A.welcome));
check("works after reconnect", (await api(access, "/user/devices")).status === 200);
A.send({ t: "state", data: { on: true, volume: 45, muted: false, paused: false, scene: "" } });
await wait(600);
const disc = callbacks.find(c => c.url.endsWith("/callback/discovery"));
check("callbacks: discovery once after the reconnect", disc && disc.body.payload.user_id === list.payload.user_id
    && callbacks.filter(c => c.url.endsWith("/callback/discovery")).length === 1);
check("callbacks: the user hears the state again after the reconnect (UNKNOWN_USER lifted)",
    valueOf(callbacks.find(c => c.url.endsWith("/callback/state")), "tv", "volume") === 45, JSON.stringify(callbacks.map(c => c.url)));

// ---- bye: off at once, actions refused, then awake ------------------------------------------------------------
callbacks.length = 0;
A.send({ t: "bye" });
await wait(500);
n = A.got.length;
q = await (await api(access, "/user/devices/query", { devices: [{ id: "tv" }] })).json();
check("bye → query says off, the TV is not asked", q.payload.devices[0].capabilities?.find(c => c.state.instance === "on")?.state.value === false
    && A.got.length === n, JSON.stringify(q.payload.devices[0]));
res = await act(access, [{ id: "tv", capabilities: [{ type: "devices.capabilities.toggle", state: { instance: "pause", value: true } }] }]);
check("bye → actions DEVICE_UNREACHABLE «Телевизор выключен», nothing sent", res[0]?.error_code === "DEVICE_UNREACHABLE"
    && res[0]?.error_message === "Телевизор выключен" && A.got.length === n, JSON.stringify(res));
check("callbacks: bye reported as off", valueOf(callbacks.find(c => c.url.endsWith("/callback/state")), "tv", "on") === false, JSON.stringify(callbacks.map(c => c.body)));
res = await act(access, [{ id: "tv", capabilities: [{ type: "devices.capabilities.on_off", state: { instance: "on", value: true } }] }]);
check("…but «включи» reaches the asleep TV (wake)", res[0]?.status === "DONE" && A.got.at(-1)?.cmd === "wake", JSON.stringify(res));
A.send({ t: "state", data: { on: true } });
await wait(50);
res = await act(access, [{ id: "tv", capabilities: [{ type: "devices.capabilities.toggle", state: { instance: "pause", value: true } }] }]);
check("state on:true → actions work again", res[0]?.status === "DONE");

// ---- the TV goes away: static list, unreachable query, off after the grace time ---------------------------------------
await wait(500);
callbacks.length = 0;
await A.close();
await wait(100);
check("TV offline → the device list still comes (static)", (await api(access, "/user/devices")).status === 200);
q = await (await api(access, "/user/devices/query", { devices: [{ id: "tv" }] })).json();
check("TV offline → query DEVICE_UNREACHABLE", q.payload.devices[0].error_code === "DEVICE_UNREACHABLE");
await wait(300 + 300 + 300);
check("callbacks: a lost socket is reported off after the grace time", valueOf(callbacks.find(c => c.url.endsWith("/callback/state")), "tv", "on") === false,
    JSON.stringify(callbacks.map(c => c.body)));

// ---- unlink on the TV, then decline and timeout ---------------------------------------------------------------
// «Отвязать» on the TV: it reconnects without passes; the token is refused, refresh too
A = await fakeTv(base, tvOpts([]));
check("unlinked TV → 401", (await api(access, "/user/devices")).status === 401);
check("unlinked TV → refresh refused", (await token({ grant_type: "refresh_token", refresh_token: refresh })).status === 400);

confirmMode = false;
const code2 = await A.pairCode();
r = await signIn(code2);
w = await waitPoll(ridOf(r.text));
check("«Отмена» on the TV → the page says so, no redirect, no pass", w.status === 200 && /Подключение отклонено/.test(await w.text()) && A.passes.length === 0);
check("…and the code is burned", /Такого кода нет/.test((await signIn(code2)).text));

confirmMode = null;
const code3 = await A.pairCode();
r = await signIn(code3);
const t3 = Date.now();
w = await waitPoll(ridOf(r.text));
check("no answer on the TV → «Телевизор не ответил» after the confirmation time", w.status === 200 && /Телевизор не ответил/.test(await w.text())
    && Date.now() - t3 > 2000 && A.passes.length === 0, `${Date.now() - t3} ms`);
confirmMode = true;

// ---- limits on wrong codes ----------------------------------------------------------------------------------
// a spoofed first X-Forwarded-For entry does not give fresh tries: the last one (Heroku's) counts
const right = await A.pairCode();
for (let i = 0; i < 6; i++) await signIn(String(100000 + i), { xff: `203.0.113.${i}, 198.51.100.9` });
r = await signIn(right, { xff: "203.0.113.200, 198.51.100.9" });
check("6 wrong codes from one address → a right one is refused too (a spoofed first X-Forwarded-For entry does not help)",
    r.status === 429 && /Слишком много неверных кодов/.test(r.text), r.status);
check("…another address still signs in", ridOf((await signIn(right, { xff: "198.51.100.10" })).text) !== null);

// no X-Forwarded-For at all: the socket address counts
const right2 = await A.pairCode();
for (let i = 0; i < 6; i++) await signIn(String(200000 + i), { xff: null });
check("6 wrong codes from the socket address → 429", (await signIn(right2, { xff: null })).status === 429);

// more than 30 wrong codes in 10 minutes from anywhere → pairing closed for everyone (last: it lasts 10 minutes)
let lock = null;
for (let i = 0; i < 60 && !lock; i++) {
    r = await signIn(String(300000 + i), { xff: `192.0.2.${100 + Math.floor(i / 5)}` });
    if (r.status === 429) lock = r;
}
check("global lockout: > 30 wrong codes from many addresses → closed", /временно закрыто/.test(lock?.text ?? ""), lock?.status);
check("…even for a right code from a fresh address", (await signIn(right2, { xff: "198.51.100.77" })).status === 429);
await A.pairCode();
check("…and the TV gets {t: pair_code, error} instead of a code", /временно закрыто/.test(A.codeError ?? ""), A.codeError);

await A.close();
await server.stop();
const log = server.log();
check("log: one timing line per Smart Home request", /\[t\] sh \/user\/devices\/action caps=3 tv=\d+ tvexec=7 total=\d+/.test(log)
    && /\[t\] sh \/user\/devices\/query caps=1 /.test(log), log.split("\n").filter(l => l.includes("[t] sh")).slice(0, 3).join(" | "));
check("log: link ids are hashed", /linked home [0-9a-f]{8} → /.test(log) && !log.includes(list.payload.user_id.slice(5)));

yandex.close();
console.log(failed() ? `${failed()} failed` : "all passed");
process.exit(failed() ? 1 : 0);
