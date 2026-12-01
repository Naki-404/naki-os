// naki-cloud: the «Наки» skill backend and the TVs' connection point.
//
//   POST /alice/<WEBHOOK_SECRET>   Yandex Dialogs webhook (the skill)
//   GET  /tv  (WebSocket)          Naki Link on the TV keeps one connection here
//   GET  /healthz                  liveness
//
// Stateless, so it runs anywhere (Heroku wipes the disk every day):
//   * a TV is whoever holds its key: deviceId = first 24 hex of sha256(key);
//   * a link "Yandex user → TV" is a pass the server signs (HMAC with LINK_SECRET) and the TV keeps; the TV
//     shows it on every connect and the server checks the signature. Nothing to store, nothing to forge.
// The TV never accepts connections: it dials out and waits for commands.
import http from "node:http";
import crypto from "node:crypto";
import { WebSocketServer } from "ws";
import { parse } from "./parse.mjs";

const PORT = Number(process.env.PORT ?? 8080);
const SECRET = process.env.WEBHOOK_SECRET ?? "";
const LINK_SECRET = process.env.LINK_SECRET ?? "";
const REPLY_WAIT_MS = 1600;            // Yandex gives the skill 3 s; leave room for the network
const RATE_PER_MIN = 30;

if (SECRET.length < 16 || LINK_SECRET.length < 32) {
    console.error("WEBHOOK_SECRET (16+) and LINK_SECRET (32+) must be set");
    process.exit(1);
}

const sha = s => crypto.createHash("sha256").update(s).digest("hex");
const deviceIdOf = key => sha("naki-device:" + key).slice(0, 24);
const signLink = (user, deviceId) => crypto.createHmac("sha256", LINK_SECRET).update(`${user}|${deviceId}`).digest("hex");
const validLink = (user, deviceId, sig) => {
    const want = Buffer.from(signLink(user, deviceId), "hex");
    const got = Buffer.from(String(sig ?? ""), "hex");
    return got.length === want.length && crypto.timingSafeEqual(got, want);
};

const sockets = new Map();   // deviceId → ws
const links = new Map();     // yandex user → deviceId (rebuilt from the passes the connected TVs show)
const codes = new Map();     // "7251" → { deviceId, until }
const pending = new Map();   // command id → resolve
const rate = new Map();      // deviceId → [timestamps]
let nextId = 1;

function log(...a) { console.log(new Date().toISOString(), ...a); }

// ---- TV side ----------------------------------------------------------------------------------------

function onTvMessage(ws, msg) {
    if (msg.t === "hello") {
        const key = String(msg.key ?? "");
        if (key.length < 32 || key.length > 256) return ws.close(4001, "bad hello");
        const id = deviceIdOf(key);
        ws.deviceId = id;
        sockets.get(id)?.close(4000, "replaced");
        sockets.set(id, ws);
        let linked = 0;
        for (const l of Array.isArray(msg.links) ? msg.links.slice(0, 10) : []) {
            if (validLink(l.user, id, l.sig)) { links.set(String(l.user), id); linked++; }
        }
        ws.send(JSON.stringify({ t: "welcome", device: id, linked: linked > 0 }));
        log("tv online", id, linked ? `(${linked} link)` : "(not linked)");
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
        ws.send(JSON.stringify({ t: "welcome", device: ws.deviceId, linked: false }));
        return;
    }
    if (msg.t === "reply" && pending.has(msg.id)) {
        pending.get(msg.id)(msg);
        pending.delete(msg.id);
    }
}

/** Sends a command to the TV and waits briefly for its answer. */
function toTv(deviceId, command) {
    const ws = sockets.get(deviceId);
    if (!ws || ws.readyState !== ws.OPEN) return Promise.resolve({ offline: true });
    const now = Date.now();
    const recent = (rate.get(deviceId) ?? []).filter(t => now - t < 60000);
    if (recent.length >= RATE_PER_MIN) return Promise.resolve({ ok: false, say: "Слишком много команд, подождите минуту." });
    recent.push(now);
    rate.set(deviceId, recent);
    const id = nextId++;
    ws.send(JSON.stringify({ t: "cmd", id, ...command }));
    return new Promise(resolve => {
        pending.set(id, resolve);
        setTimeout(() => { if (pending.delete(id)) resolve({ late: true }); }, REPLY_WAIT_MS);
    });
}

// ---- Alice side -------------------------------------------------------------------------------------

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
        const c = codes.get(parsed.code);
        if (!c || c.until < Date.now()) return answer(req, "Такого кода нет или он устарел. Откройте Naki Link на телевизоре и нажмите «Подключить Наки».");
        codes.delete(parsed.code);
        links.set(user, c.deviceId);
        // The TV keeps this signed pass and shows it on every connect: the link survives server restarts.
        sockets.get(c.deviceId)?.send(JSON.stringify({ t: "linked", user, sig: signLink(user, c.deviceId) }));
        log("linked", user.slice(0, 8), "→", c.deviceId);
        return answer(req, "Готово, телевизор подключён. Что включить?");
    }
    if (!deviceId) {
        return answer(req, "Телевизор не на связи или ещё не подключён. Если он включён — откройте на нём Naki Link, "
            + "нажмите «Подключить Наки» и назовите мне код с экрана.");
    }
    if (!parsed || parsed.cmd === "hello") {
        return answer(req, parsed ? "Слушаю. Что сделать с телевизором?" : "Не поняла команду. Скажите «что ты умеешь», чтобы услышать примеры.");
    }
    if (parsed.cmd === "exit") return answer(req, "Хорошо, до встречи.", true);
    if (parsed.cmd === "help") return answer(req, HELP);

    const r = await toTv(deviceId, parsed);
    if (r.offline) return answer(req, "Телевизор не на связи. Он выключен или Naki Link не подключён к интернету.", oneShot);
    if (r.late) return answer(req, "Отправила на телевизор.", oneShot);
    return answer(req, r.say || (r.ok ? "Готово." : "Не получилось."), oneShot);
}

// ---- HTTP -------------------------------------------------------------------------------------------

const server = http.createServer(async (req, res) => {
    if (req.method === "GET" && req.url === "/healthz") {
        res.writeHead(200, { "content-type": "text/plain" });
        return res.end(`ok ${sockets.size} tv\n`);
    }
    if (req.method === "POST" && req.url === `/alice/${SECRET}`) {
        let body = "";
        req.setEncoding("utf8");
        req.on("data", c => { body += c; if (body.length > 64 * 1024) req.destroy(); });
        req.on("end", async () => {
            let out;
            try { out = await onAlice(JSON.parse(body)); }
            catch (e) { log("alice error", e.message); out = answer({}, "Что-то пошло не так, попробуйте ещё раз."); }
            res.writeHead(200, { "content-type": "application/json; charset=utf-8" });
            res.end(JSON.stringify(out));
        });
        return;
    }
    res.writeHead(404);
    res.end();
});

const wss = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 });
server.on("upgrade", (req, socket, head) => {
    if (req.url !== "/tv") return socket.destroy();
    wss.handleUpgrade(req, socket, head, ws => {
        ws.isAlive = true;
        ws.on("pong", () => { ws.isAlive = true; });
        ws.on("message", data => {
            try { onTvMessage(ws, JSON.parse(String(data))); } catch { ws.close(4004, "bad message"); }
        });
        ws.on("close", () => { if (ws.deviceId && sockets.get(ws.deviceId) === ws) { sockets.delete(ws.deviceId); log("tv offline", ws.deviceId); } });
        setTimeout(() => { if (!ws.deviceId) ws.close(4002, "hello timeout"); }, 10000);
    });
});
setInterval(() => {
    for (const ws of wss.clients) {
        if (!ws.isAlive) { ws.terminate(); continue; }
        ws.isAlive = false;
        ws.ping();
    }
    for (const [c, v] of codes) if (v.until < Date.now()) codes.delete(c);
}, 45000);

server.listen(PORT, () => log(`naki-cloud on :${PORT}`));
