// naki-cloud: the TVs' connection point and both Alice integrations.
//
//   GET  /tv  (WebSocket)                  Naki Link on the TV keeps one connection here
//   POST /alice/<WEBHOOK_SECRET>           «Наки» dialog skill (free speech: search, seek, arrows…)
//   GET|POST /oauth/authorize              «Умный дом» sign-in: the 4-digit code from the TV screen
//   POST /oauth/token                      «Умный дом» tokens (authorization_code, refresh_token)
//   HEAD /sh/v1.0, /sh/v1.0/user/...       Yandex Smart Home API: a real «Телевизор» and app switches
//   GET  /healthz                          liveness
//
// Stateless, so it runs anywhere (Heroku wipes the disk every day):
//   * a TV is whoever holds its key: deviceId = first 24 hex of sha256(key);
//   * a link "Yandex user → TV" is a pass the server signs (HMAC with LINK_SECRET) and the TV keeps; the TV
//     shows its passes on every connect. «Умный дом» tokens are signed too and name a pass, so «Отвязать» on
//     the TV (which drops the passes) ends them as well.
// The TV never accepts connections: it dials out and waits for commands.
import http from "node:http";
import crypto from "node:crypto";
import { WebSocketServer } from "ws";
import { parse } from "./parse.mjs";
import * as sh from "./smarthome.mjs";

const PORT = Number(process.env.PORT ?? 8080);
const SECRET = process.env.WEBHOOK_SECRET ?? "";
const LINK_SECRET = process.env.LINK_SECRET ?? "";
const CLIENT_ID = process.env.OAUTH_CLIENT_ID ?? "naki-tv";
const CLIENT_SECRET = process.env.OAUTH_CLIENT_SECRET ?? "";
// Where Yandex's account linking returns; more can be added for tests (comma separated).
const REDIRECTS = ["https://social.yandex.net/broker/redirect", "https://social.yandex.ru/broker/redirect",
    ...(process.env.OAUTH_EXTRA_REDIRECTS ?? "").split(",").map(s => s.trim()).filter(Boolean)];
const REPLY_WAIT_MS = 1600;            // the dialog skill gets 3 s; leave room for the network
const SH_WAIT_MS = 2500;               // Smart Home requests are a little more patient
const RATE_PER_MIN = 30;
const ACCESS_TTL = 30 * 24 * 3600;     // seconds; Yandex refreshes with the refresh token

if (SECRET.length < 16 || LINK_SECRET.length < 32) {
    console.error("WEBHOOK_SECRET (16+) and LINK_SECRET (32+) must be set");
    process.exit(1);
}
const SMART_HOME = CLIENT_SECRET.length >= 16;
if (!SMART_HOME) console.warn("OAUTH_CLIENT_SECRET (16+) not set: «Умный дом» is off");

const sha = s => crypto.createHash("sha256").update(s).digest("hex");
const deviceIdOf = key => sha("naki-device:" + key).slice(0, 24);
const signLink = (user, deviceId) => crypto.createHmac("sha256", LINK_SECRET).update(`${user}|${deviceId}`).digest("hex");
const same = (a, b) => {
    const x = Buffer.from(String(a ?? "")), y = Buffer.from(String(b ?? ""));
    return x.length === y.length && crypto.timingSafeEqual(x, y);
};
const validLink = (user, deviceId, sig) => same(signLink(user, deviceId), sig);

// Tokens: "v1.<payload>.<mac>", payload = base64url JSON { k: kind, d: deviceId, l: link, exp?, r? }.
const TOKEN_KEY = crypto.createHmac("sha256", LINK_SECRET).update("naki-oauth").digest();
const b64 = b => Buffer.from(b).toString("base64url");
function token(payload) {
    const body = b64(JSON.stringify(payload));
    return `v1.${body}.${b64(crypto.createHmac("sha256", TOKEN_KEY).update(body).digest())}`;
}
function readToken(t, kind) {
    const [v, body, mac] = String(t ?? "").split(".");
    if (v !== "v1" || !body || !same(mac, b64(crypto.createHmac("sha256", TOKEN_KEY).update(body).digest()))) return null;
    try {
        const p = JSON.parse(Buffer.from(body, "base64url").toString());
        if (p.k !== kind || (p.exp && p.exp < Date.now() / 1000)) return null;
        return p;
    } catch { return null; }
}

const sockets = new Map();   // deviceId → ws
const links = new Map();     // yandex user, or "sh:<link>" → deviceId (rebuilt from the passes TVs show)
const codes = new Map();     // "7251" → { deviceId, until }
const pending = new Map();   // command id → resolve
const rate = new Map();      // deviceId → [timestamps]
const tries = new Map();     // who guessed a code ("ip:…", "user:…") → [timestamps]
let nextId = 1;

function log(...a) { console.log(new Date().toISOString(), ...a); }

/** At most 6 wrong codes per 10 minutes from one user or address: 4 digits must not be guessable. */
function tooManyTries(who) {
    const now = Date.now();
    const list = (tries.get(who) ?? []).filter(t => now - t < 600000);
    tries.set(who, list);
    return list.length >= 6;
}
const wrongTry = who => tries.get(who)?.push(Date.now()) ?? tries.set(who, [Date.now()]);

/** Takes a pairing code once; returns the TV it belongs to, or null. */
function takeCode(code) {
    const c = codes.get(String(code));
    if (!c || c.until < Date.now()) return null;
    codes.delete(String(code));
    return c.deviceId;
}

function link(user, deviceId, via) {
    links.set(user, deviceId);
    sockets.get(deviceId)?.send(JSON.stringify({ t: "linked", user, sig: signLink(user, deviceId), via }));
    log("linked", via, user.slice(0, 11), "→", deviceId);
}

// ---- TV side ----------------------------------------------------------------------------------------

function onTvMessage(ws, msg) {
    if (msg.t === "hello") {
        const key = String(msg.key ?? "");
        if (key.length < 32 || key.length > 256) return ws.close(4001, "bad hello");
        const id = deviceIdOf(key);
        ws.deviceId = id;
        sockets.get(id)?.close(4000, "replaced");
        sockets.set(id, ws);
        for (const [u, d] of links) if (d === id) links.delete(u);   // only the passes it shows now count
        let dialog = 0, home = 0;
        for (const l of Array.isArray(msg.links) ? msg.links.slice(0, 20) : []) {
            if (!validLink(l.user, id, l.sig)) continue;
            links.set(String(l.user), id);
            if (String(l.user).startsWith("sh:")) home++;
            else dialog++;
        }
        ws.send(JSON.stringify({ t: "welcome", device: id, linked: dialog + home > 0, dialog, home, smartHome: SMART_HOME }));
        log("tv online", id, `(${dialog} dialog, ${home} home)`);
        return;
    }
    if (!ws.deviceId) return ws.close(4002, "hello first");
    if (msg.t === "pair_code") {
        for (const [c, v] of codes) if (v.deviceId === ws.deviceId) codes.delete(c);
        let code;
        do { code = String(crypto.randomInt(1000, 10000)); } while (codes.has(code));
        codes.set(code, { deviceId: ws.deviceId, until: Date.now() + 10 * 60 * 1000 });
        ws.send(JSON.stringify({ t: "pair_code", code, ttl: 600 }));
        return;
    }
    if (msg.t === "unlink") {
        for (const [u, d] of links) if (d === ws.deviceId) links.delete(u);
        ws.send(JSON.stringify({ t: "welcome", device: ws.deviceId, linked: false, dialog: 0, home: 0, smartHome: SMART_HOME }));
        return;
    }
    if (msg.t === "reply" && pending.has(msg.id)) {
        pending.get(msg.id)(msg);
        pending.delete(msg.id);
    }
}

/** Sends a command to the TV and waits briefly for its answer. Polls (state, device list) are not rate limited. */
function toTv(deviceId, command, { wait = REPLY_WAIT_MS, counted = true } = {}) {
    const ws = sockets.get(deviceId);
    if (!ws || ws.readyState !== ws.OPEN) return Promise.resolve({ offline: true });
    if (counted) {
        const now = Date.now();
        const recent = (rate.get(deviceId) ?? []).filter(t => now - t < 60000);
        if (recent.length >= RATE_PER_MIN) return Promise.resolve({ ok: false, busy: true, say: "Слишком много команд, подождите минуту." });
        recent.push(now);
        rate.set(deviceId, recent);
    }
    const id = nextId++;
    ws.send(JSON.stringify({ t: "cmd", id, ...command }));
    return new Promise(resolve => {
        pending.set(id, resolve);
        setTimeout(() => { if (pending.delete(id)) resolve({ late: true }); }, wait);
    });
}

// ---- «Наки» (dialog skill) ------------------------------------------------------------------------------

const HELP = "Я управляю телевизором. Скажите, например: найди Интерстеллар в Кинопоиске, пауза, продолжи, "
    + "перемотай на минуту вперёд, громкость двадцать, открой Ютуб, что сейчас идёт. "
    + "А ещё как пульт: вниз, два раза вправо, ок, назад. Чтобы закончить — хватит.";

function answer(req, text, end = false) {
    return {
        version: "1.0",
        response: { text: text.slice(0, 1024), tts: text.slice(0, 1024), end_session: end },
    };
}

async function onAlice(req) {
    const user = req?.session?.user?.user_id ?? req?.session?.application?.application_id;
    if (!user) return answer(req, "Не получилось понять, кто говорит.", true);
    const oneShot = Boolean(req?.session?.new && req?.request?.command);  // «Алиса, попроси Наки …»
    const parsed = parse(req);
    const deviceId = links.get(user);

    if (parsed?.cmd === "pair") {
        if (tooManyTries("user:" + user)) return answer(req, "Слишком много неверных кодов. Попробуйте через десять минут.");
        const d = takeCode(parsed.code);
        if (!d) {
            wrongTry("user:" + user);
            return answer(req, "Такого кода нет или он устарел. Откройте Naki Link на телевизоре и нажмите «Подключить».");
        }
        link(user, d, "dialog");
        return answer(req, "Готово, телевизор подключён. Что включить?");
    }
    if (!deviceId) {
        return answer(req, "Телевизор не на связи или ещё не подключён. Если он включён — откройте на нём Naki Link, "
            + "нажмите «Подключить» и назовите мне код с экрана.");
    }
    if (!parsed || parsed.cmd === "hello") {
        return answer(req, parsed ? "Слушаю. Что сделать с телевизором?" : "Не поняла команду. Скажите «что ты умеешь», чтобы услышать примеры.");
    }
    if (parsed.cmd === "exit") return answer(req, "Хорошо, до встречи.", true);
    if (parsed.cmd === "help") return answer(req, HELP);

    const r = await toTv(deviceId, { ...parsed, via: "dialog" });
    if (r.offline) return answer(req, "Телевизор не на связи. Он выключен или Naki Link не подключён к интернету.", oneShot);
    if (r.late) return answer(req, "Отправила на телевизор.", oneShot);
    return answer(req, r.say || (r.ok ? "Готово." : "Не получилось."), oneShot);
}

// ---- «Умный дом»: sign-in --------------------------------------------------------------------------------

const esc = s => String(s ?? "").replace(/[&<>"']/g, c => `&#${c.charCodeAt(0)};`);

function authorizePage(q, error = "") {
    const hidden = ["client_id", "redirect_uri", "state", "scope", "response_type"]
        .map(k => `<input type="hidden" name="${k}" value="${esc(q[k])}">`).join("");
    return `<!doctype html><html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Naki — телевизор</title>
<style>
:root{color-scheme:dark}*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:grid;place-items:center;background:#060607;color:#f2f2f4;
font:400 16px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;padding:24px}
.card{width:100%;max-width:380px;padding:28px;border-radius:16px;border:1px solid transparent;
background:linear-gradient(180deg,#111114,#0d0d0f) padding-box,linear-gradient(180deg,rgba(255,255,255,.11),rgba(255,255,255,.035)) border-box}
.mark{width:40px;height:40px;border-radius:10px;display:grid;place-items:center;font-weight:700;color:#0a0a0c;
background:linear-gradient(180deg,#f6f6f8,#dcdce0)}
h1{font-size:22px;font-weight:600;margin:18px 0 6px}p{margin:0;color:#a7a7af}
.hint{font:13px/1.4 ui-monospace,Consolas,monospace;color:#86868f;margin-top:14px}
input[name=code]{width:100%;margin-top:22px;padding:14px 16px;border-radius:10px;border:1px solid rgba(255,255,255,.11);
background:#17171b;color:#f2f2f4;font:500 32px/1 ui-monospace,Consolas,monospace;letter-spacing:.4em;text-align:center}
input[name=code]:focus{outline:2px solid #f2f2f4;outline-offset:2px}
button{width:100%;margin-top:14px;height:48px;border:0;border-radius:10px;font:600 16px system-ui,sans-serif;color:#0a0a0c;
background:linear-gradient(180deg,#f6f6f8,#dcdce0);cursor:pointer}
.err{margin-top:14px;color:#ff4545}
</style></head><body><main class="card">
<div class="mark">N</div><h1>Подключить телевизор</h1>
<p>На телевизоре откройте Naki Link и нажмите «Подключить» — появятся 4 цифры. Введите их здесь.</p>
<form method="post" action="/oauth/authorize" autocomplete="off">${hidden}
<input name="code" inputmode="numeric" pattern="[0-9]{4}" maxlength="4" required autofocus aria-label="Код с экрана телевизора">
${error ? `<p class="err" role="alert">${esc(error)}</p>` : ""}
<button type="submit">Подключить</button></form>
<p class="hint">Код действует 10 минут. Телевизор должен быть включён.</p>
</main></body></html>`;
}

function html(res, status, body) {
    res.writeHead(status, {
        "content-type": "text/html; charset=utf-8",
        "cache-control": "no-store",
        "content-security-policy": "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'",
        "referrer-policy": "no-referrer",
    });
    res.end(body);
}

function json(res, status, obj, extra = {}) {
    res.writeHead(status, { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", ...extra });
    res.end(JSON.stringify(obj));
}

function oauthCheck(q) {
    if (!SMART_HOME) return "«Умный дом» на сервере выключен.";
    if (q.client_id !== CLIENT_ID) return "Неизвестное приложение.";
    if (!REDIRECTS.includes(q.redirect_uri)) return "Неизвестный адрес возврата.";
    return "";
}

function onAuthorize(req, res, q) {
    const bad = oauthCheck(q);
    if (bad) return html(res, 400, authorizePage({}, bad));
    if (req.method === "GET") return html(res, 200, authorizePage(q));
    const ip = String(req.headers["x-forwarded-for"] ?? req.socket.remoteAddress ?? "").split(",")[0].trim();
    if (tooManyTries("ip:" + ip)) return html(res, 429, authorizePage(q, "Слишком много неверных кодов. Попробуйте через 10 минут."));
    const deviceId = takeCode(q.code);
    if (!deviceId) {
        wrongTry("ip:" + ip);
        return html(res, 200, authorizePage(q, "Такого кода нет или он устарел. Нажмите «Новый код» на телевизоре."));
    }
    const l = crypto.randomBytes(8).toString("hex");
    link("sh:" + l, deviceId, "home");
    const code = token({ k: "c", d: deviceId, l, r: q.redirect_uri, exp: Math.floor(Date.now() / 1000) + 300 });
    const to = new URL(q.redirect_uri);
    to.searchParams.set("code", code);
    if (q.state) to.searchParams.set("state", q.state);
    res.writeHead(302, { location: to.toString(), "cache-control": "no-store" });
    res.end();
}

function onToken(req, res, q) {
    if (!SMART_HOME) return json(res, 400, { error: "unsupported_grant_type" });
    let id = q.client_id, secret = q.client_secret;
    const basic = /^Basic (.+)$/i.exec(req.headers.authorization ?? "");
    if (basic) [id, secret] = Buffer.from(basic[1], "base64").toString().split(":");
    if (id !== CLIENT_ID || !same(secret, CLIENT_SECRET)) return json(res, 401, { error: "invalid_client" });
    let grant;
    if (q.grant_type === "authorization_code") {
        grant = readToken(q.code, "c");
        if (!grant || (q.redirect_uri && q.redirect_uri !== grant.r)) return json(res, 400, { error: "invalid_grant" });
    } else if (q.grant_type === "refresh_token") {
        grant = readToken(q.refresh_token, "r");
        // A TV that is online and no longer shows this pass was unlinked on its screen.
        if (!grant || (sockets.has(grant.d) && links.get("sh:" + grant.l) !== grant.d)) return json(res, 400, { error: "invalid_grant" });
    } else {
        return json(res, 400, { error: "unsupported_grant_type" });
    }
    json(res, 200, {
        access_token: token({ k: "a", d: grant.d, l: grant.l, exp: Math.floor(Date.now() / 1000) + ACCESS_TTL }),
        token_type: "bearer",
        expires_in: ACCESS_TTL,
        refresh_token: token({ k: "r", d: grant.d, l: grant.l }),
    });
}

// ---- «Умный дом»: devices ----------------------------------------------------------------------------------

async function onSmartHome(req, res, path, body) {
    const rid = String(req.headers["x-request-id"] ?? "");
    const t = readToken(/^Bearer (.+)$/i.exec(req.headers.authorization ?? "")?.[1], "a");
    if (!t) return json(res, 401, { request_id: rid });
    const online = sockets.has(t.d);
    if (online && links.get("sh:" + t.l) !== t.d) return json(res, 401, { request_id: rid });   // unlinked on the TV

    if (path === "/user/unlink") {
        if (links.get("sh:" + t.l) === t.d) links.delete("sh:" + t.l);
        sockets.get(t.d)?.send(JSON.stringify({ t: "unlinked", user: "sh:" + t.l }));
        log("unlinked home", t.l);
        return json(res, 200, { request_id: rid });
    }
    if (path === "/user/devices") {
        const r = await toTv(t.d, { cmd: "sh_devices" }, { wait: SH_WAIT_MS, counted: false });
        if (r.offline || r.late || !r.data) return json(res, 503, { request_id: rid });
        return json(res, 200, { request_id: rid, payload: { user_id: "naki-" + t.l, devices: sh.devices(r.data.apps) } });
    }
    const wanted = (path === "/user/devices/query" ? body?.devices : body?.payload?.devices) ?? [];
    if (path === "/user/devices/query") {
        const r = await toTv(t.d, { cmd: "sh_state" }, { wait: SH_WAIT_MS, counted: false });
        const devices = wanted.slice(0, 40).map(d => r.data ? sh.state(String(d.id), r.data)
            : { id: d.id, error_code: "DEVICE_UNREACHABLE", error_message: "Телевизор не на связи" });
        return json(res, 200, { request_id: rid, payload: { devices } });
    }
    if (path === "/user/devices/action") {
        const devices = await Promise.all(wanted.slice(0, 40).map(async d => {
            const caps = await Promise.all((d.capabilities ?? []).slice(0, 8).map(async c => {
                const command = sh.command(String(d.id), c, d.custom_data);
                const done = status => ({ type: c.type, state: { instance: c.state?.instance, action_result: status } });
                if (!command) return done({ status: "ERROR", error_code: "INVALID_ACTION" });
                const r = await toTv(t.d, { ...command, via: "home" }, { wait: SH_WAIT_MS });
                if (r.offline) return done({ status: "ERROR", error_code: "DEVICE_UNREACHABLE", error_message: "Телевизор не на связи" });
                if (r.busy) return done({ status: "ERROR", error_code: "DEVICE_BUSY" });
                if (r.late || r.ok) return done({ status: "DONE" });
                return done({ status: "ERROR", error_code: "INVALID_ACTION", error_message: String(r.say ?? "").slice(0, 120) });
            }));
            return { id: d.id, capabilities: caps };
        }));
        return json(res, 200, { request_id: rid, payload: { devices } });
    }
    json(res, 404, { request_id: rid });
}

// ---- HTTP -------------------------------------------------------------------------------------------

function readBody(req, max = 64 * 1024) {
    return new Promise((resolve, reject) => {
        let body = "";
        req.setEncoding("utf8");
        req.on("data", c => { body += c; if (body.length > max) { req.destroy(); reject(new Error("too big")); } });
        req.on("end", () => resolve(body));
        req.on("error", reject);
    });
}

const server = http.createServer(async (req, res) => {
    try {
        const url = new URL(req.url, "http://x");
        const path = url.pathname;
        if (req.method === "GET" && path === "/healthz") {
            res.writeHead(200, { "content-type": "text/plain" });
            return res.end(`ok ${sockets.size} tv\n`);
        }
        if (req.method === "POST" && path === `/alice/${SECRET}`) {
            let out;
            try { out = await onAlice(JSON.parse(await readBody(req))); }
            catch (e) { log("alice error", e.message); out = answer({}, "Что-то пошло не так, попробуйте ещё раз."); }
            return json(res, 200, out);
        }
        if (path === "/oauth/authorize" && (req.method === "GET" || req.method === "POST")) {
            const q = Object.fromEntries(url.searchParams);
            if (req.method === "POST") Object.assign(q, Object.fromEntries(new URLSearchParams(await readBody(req, 8192))));
            return onAuthorize(req, res, q);
        }
        if (path === "/oauth/token" && req.method === "POST") {
            const raw = await readBody(req, 8192);
            const q = (req.headers["content-type"] ?? "").includes("json") ? JSON.parse(raw || "{}") : Object.fromEntries(new URLSearchParams(raw));
            return onToken(req, res, q);
        }
        if (path.startsWith("/sh/v1.0") && SMART_HOME) {
            const sub = path.slice("/sh/v1.0".length);
            if (req.method === "HEAD" && (sub === "" || sub === "/")) { res.writeHead(200); return res.end(); }
            const raw = req.method === "POST" ? await readBody(req) : "";
            return await onSmartHome(req, res, sub, raw ? JSON.parse(raw) : {});
        }
        res.writeHead(404);
        res.end();
    } catch (e) {
        log("http error", e.message);
        if (!res.headersSent) { res.writeHead(400); res.end(); }
    }
});

const wss = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 });
server.on("upgrade", (req, socket, head) => {
    if (req.url !== "/tv") return socket.destroy();
    wss.handleUpgrade(req, socket, head, ws => {
        ws.isAlive = true;
        ws.on("pong", () => { ws.isAlive = true; });
        ws.on("message", data => {
            ws.isAlive = true;
            try { onTvMessage(ws, JSON.parse(String(data))); } catch { ws.close(4004, "bad message"); }
        });
        ws.on("close", () => { if (ws.deviceId && sockets.get(ws.deviceId) === ws) { sockets.delete(ws.deviceId); log("tv offline", ws.deviceId); } });
        setTimeout(() => { if (!ws.deviceId) ws.close(4002, "hello timeout"); }, 10000);
    });
});
// Heroku's router closes a connection after 55 s without data; this ping keeps the TVs' connections alive.
setInterval(() => {
    for (const ws of wss.clients) {
        if (!ws.isAlive) { ws.terminate(); continue; }
        ws.isAlive = false;
        ws.ping();
    }
    const now = Date.now();
    for (const [c, v] of codes) if (v.until < now) codes.delete(c);
    for (const [w, list] of tries) if (!list.some(t => now - t < 600000)) tries.delete(w);
}, 45000);

server.listen(PORT, () => log(`naki-cloud on :${PORT}${SMART_HOME ? " (Умный дом on)" : ""}`));
