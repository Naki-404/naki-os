// The TVs' side: Naki Link dials out to wss://<host>/tv and keeps one WebSocket; commands go down it.
//
// TV → server:  hello {key, links} (once per socket) · pair_code · unlink · state {data} · bye · reply {id, ok, say,
//               data?, ms} · confirm {rid, ok}
// Server → TV:  welcome · pair_code {code, ttl} | {error} · linked {user, sig, via} · unlinked {user} ·
//               cmd {...command, t: "cmd", id} · confirm {rid, via}
//
// A reply is taken only from the TV the command went to. The server pings every 15 s; a TV silent for 35 s is
// "suspect" and is pinged (400 ms for the pong) before a command; silent for 50 s, it is closed. "bye" means the
// screen went off: the socket stays, but commands other than "wake" answer "off" at once.
import crypto from "node:crypto";

const clampVolume = v => Math.max(0, Math.min(100, Math.round(v)));

/** The pushed state, keeping only what the protocol has: {on, volume, muted, paused, scene, title, app}. */
function cleanState(d) {
    const out = {};
    if (typeof d.on === "boolean") out.on = d.on;
    if (typeof d.volume === "number" && Number.isFinite(d.volume)) out.volume = clampVolume(d.volume);
    if (typeof d.muted === "boolean") out.muted = d.muted;
    if (typeof d.paused === "boolean") out.paused = d.paused;
    if (typeof d.scene === "string") out.scene = d.scene.slice(0, 20);
    if (typeof d.title === "string" || d.title === null) out.title = d.title === null ? null : d.title.slice(0, 200);
    if (typeof d.app === "string" || d.app === null) out.app = d.app === null ? null : d.app.slice(0, 120);
    return out;
}

/**
 * events: { online(deviceId), state(deviceId, data, at), offline(deviceId, at) } — offline after "bye" at once,
 * after a lost socket once offlineGraceMs passed without a new one.
 */
export function createGateway({ config, passes, pairing, log, tag, events = {} }) {
    const sockets = new Map();    // deviceId → the TV's current socket
    const links = new Map();      // yandex user, or "sh:<link>" → deviceId (rebuilt from the passes TVs show)
    const peers = new WeakMap();  // socket → { ip, deviceId, hello, lastSeen, probes }
    const all = new Set();        // every open socket, with or without hello
    const pending = new Map();    // command id → { deviceId, ws, cmd, done }
    const rate = new Map();       // deviceId → [timestamps of commands]
    const perIp = new Map();      // ip → open /tv sockets
    const pairAsks = new Map();   // ip → [timestamps of pair_code]
    const states = new Map();     // deviceId → { data, at }: the latest state the TV pushed
    const asleep = new Set();     // TVs that said "bye" (screen off) on a socket that is still open
    const grace = new Map();      // deviceId → timer: a lost socket becomes "off" for «Умный дом» after a while

    const sendTo = (ws, obj) => { try { ws.send(JSON.stringify(obj)); return true; } catch { return false; } };

    /** May one more /tv socket come from this address? */
    const admit = ip => (perIp.get(ip) ?? 0) < config.socketsPerIp;

    function accept(ws, ip) {
        perIp.set(ip, (perIp.get(ip) ?? 0) + 1);
        const peer = { ip, deviceId: null, hello: false, lastSeen: Date.now(), probes: [] };
        peers.set(ws, peer);
        all.add(ws);
        const seen = () => {
            peer.lastSeen = Date.now();
            for (const p of peer.probes.splice(0)) p(true);
        };
        ws.on("pong", seen);
        ws.on("message", data => {
            seen();
            let msg;
            try { msg = JSON.parse(String(data)); } catch { return ws.close(4004, "bad message"); }
            if (!msg || typeof msg !== "object") return ws.close(4004, "bad message");
            try { onMessage(ws, peer, msg); } catch (e) { log("tv message failed:", e.message); }
        });
        ws.on("close", () => onClose(ws, peer));
        ws.on("error", () => {});
        const t = setTimeout(() => { if (!peer.hello) ws.close(4002, "hello timeout"); }, 10000);
        t.unref?.();
    }

    function welcome(ws, id) {
        let dialog = 0, home = 0;
        for (const [u, d] of links) if (d === id) { if (u.startsWith("sh:")) home++; else dialog++; }
        sendTo(ws, { t: "welcome", device: id, linked: dialog + home > 0, dialog, home, smartHome: config.smartHome, report: config.callbacks });
        return { dialog, home };
    }

    function hello(ws, peer, msg) {
        if (peer.hello) return ws.close(4003, "hello again");
        const key = String(msg.key ?? "");
        if (key.length < 32 || key.length > 256) return ws.close(4001, "bad hello");
        const id = passes.deviceIdOf(key);
        peer.hello = true;
        peer.deviceId = id;
        const old = sockets.get(id);
        sockets.set(id, ws);
        if (old && old !== ws) old.close(4000, "replaced");
        clearTimeout(grace.get(id));
        grace.delete(id);
        asleep.delete(id);
        for (const [u, d] of links) if (d === id) links.delete(u);   // only the passes it shows now count
        for (const l of Array.isArray(msg.links) ? msg.links.slice(0, 20) : []) {
            if (passes.validLink(l?.user, id, l?.sig)) links.set(String(l.user), id);
        }
        const { dialog, home } = welcome(ws, id);
        log("tv online", id, `(${dialog} dialog, ${home} home)`);
        events.online?.(id);
    }

    function pairCode(ws, peer) {
        const now = Date.now();
        const asks = (pairAsks.get(peer.ip) ?? []).filter(t => now - t < 10 * 60000);
        if (asks.length >= config.pairCodesPerIp) {
            pairAsks.set(peer.ip, asks);
            return sendTo(ws, { t: "pair_code", error: "Слишком много запросов кода. Попробуйте через 10 минут." });
        }
        asks.push(now);
        pairAsks.set(peer.ip, asks);
        const r = pairing.issue(peer.deviceId);
        sendTo(ws, r.code ? { t: "pair_code", code: r.code, ttl: r.ttl } : { t: "pair_code", error: r.error });
    }

    /** Keeps the TV's latest state; quiet: true for a state that came as a reply (no change to report). */
    function keepState(id, data, quiet = false) {
        const at = Date.now();
        const merged = { ...states.get(id)?.data, ...cleanState(data) };
        states.set(id, { data: merged, at });
        if (merged.on === true && asleep.delete(id)) log("tv awake", id);
        if (!quiet) events.state?.(id, merged, at);
    }

    function onMessage(ws, peer, msg) {
        if (msg.t === "hello") return hello(ws, peer, msg);
        if (!peer.hello) return ws.close(4002, "hello first");
        const id = peer.deviceId;
        switch (msg.t) {
            case "pair_code": return pairCode(ws, peer);
            case "unlink":
                for (const [u, d] of links) if (d === id) links.delete(u);
                welcome(ws, id);
                return;
            case "state":
                if (msg.data && typeof msg.data === "object") keepState(id, msg.data);
                return;
            case "bye": {
                if (asleep.has(id)) return;
                asleep.add(id);
                states.set(id, { data: { ...states.get(id)?.data, on: false }, at: Date.now() });
                log("tv asleep", id);
                events.offline?.(id, Date.now());
                return;
            }
            case "reply": {
                const key = String(msg.id ?? "");
                const p = pending.get(key);
                if (!p || p.deviceId !== id) return;   // a reply from another TV is ignored
                pending.delete(key);
                const data = msg.data && typeof msg.data === "object" ? msg.data : undefined;
                if (p.cmd === "sh_state" && data) keepState(id, data, true);
                p.done({
                    status: msg.ok ? "ok" : "no",
                    ok: !!msg.ok,
                    say: typeof msg.say === "string" ? msg.say.slice(0, 1000) : "",
                    data,
                    ms: Number.isFinite(msg.ms) ? msg.ms : null,
                });
                return;
            }
            case "confirm":
                pairing.settle(msg.rid, id, msg.ok === true);
                return;
            default:
                return;
        }
    }

    function onClose(ws, peer) {
        all.delete(ws);
        const n = (perIp.get(peer.ip) ?? 1) - 1;
        if (n > 0) perIp.set(peer.ip, n); else perIp.delete(peer.ip);
        for (const p of peer.probes.splice(0)) p(false);
        for (const [k, p] of pending) if (p.ws === ws) { pending.delete(k); p.done({ status: "offline", offline: true, ok: false, say: "" }); }
        const id = peer.deviceId;
        if (!id || sockets.get(id) !== ws) return;
        sockets.delete(id);
        states.delete(id);
        asleep.delete(id);
        log("tv offline", id);
        // asleep, not a blip: the Дом app shows it off (the socket of a sleeping TV dies within a minute or two)
        const closedAt = Date.now();
        const t = setTimeout(() => { grace.delete(id); if (!sockets.has(id)) events.offline?.(id, closedAt); }, config.offlineGraceMs);
        t.unref?.();
        grace.set(id, t);
    }

    /** Ping, and true if anything comes back within ms. */
    function probe(ws, peer, ms) {
        return new Promise(resolve => {
            let fn;
            const timer = setTimeout(() => { peer.probes = peer.probes.filter(p => p !== fn); resolve(false); }, ms);
            fn = ok => { clearTimeout(timer); resolve(ok); };
            peer.probes.push(fn);
            try { ws.ping(); } catch { fn(false); }
        });
    }

    /**
     * Sends a command to the TV and waits up to budgetMs for its answer. Polls (state, screen) pass counted: false
     * and are not rate limited. Returns { status: "ok" | "no" | "late" | "offline" | "busy", ok, say, data, ms, rtt,
     * offline?, late?, busy?, asleep? } — ms is the TV's own time, rtt the whole round trip.
     */
    async function send(deviceId, command, { budgetMs = config.replyWaitMs, counted = true } = {}) {
        const started = Date.now();
        const out = (status, extra = {}) => ({ status, ok: false, say: "", ms: null, ...(status === "offline" ? { offline: true } : {}),
            ...(status === "late" ? { late: true } : {}), ...(status === "busy" ? { busy: true } : {}), ...extra, rtt: Date.now() - started });
        const ws = sockets.get(deviceId);
        if (!ws || ws.readyState !== ws.OPEN) return out("offline");
        if (asleep.has(deviceId) && command.cmd !== "wake") return out("offline", { asleep: true });
        if (counted) {
            const now = Date.now();
            const recent = (rate.get(deviceId) ?? []).filter(t => now - t < 60000);
            if (recent.length >= config.ratePerMin) return out("busy", { say: "Слишком много команд, подождите минуту." });
            recent.push(now);
            rate.set(deviceId, recent);
        }
        const peer = peers.get(ws);
        if (Date.now() - peer.lastSeen > config.suspectMs) {
            if (!await probe(ws, peer, config.pongWaitMs)) {
                log("tv silent, closing", deviceId);
                ws.terminate();
                return out("offline");
            }
        }
        const id = crypto.randomUUID();
        if (!sendTo(ws, { ...command, t: "cmd", id })) return out("offline");
        const wait = budgetMs - (Date.now() - started);
        if (wait <= 0) return out("late");
        return new Promise(resolve => {
            const timer = setTimeout(() => { if (pending.delete(id)) resolve(out("late")); }, wait);
            pending.set(id, { deviceId, ws, cmd: command.cmd, done: r => { clearTimeout(timer); resolve({ ...r, rtt: Date.now() - started }); } });
        });
    }

    /** Asks the TV to confirm a new link on its screen; false if the TV is not there to ask. */
    function requestConfirm(deviceId, rid, via) {
        const ws = sockets.get(deviceId);
        if (!ws || ws.readyState !== ws.OPEN || asleep.has(deviceId)) return false;
        return sendTo(ws, { t: "confirm", rid, via });
    }

    function link(user, deviceId, via) {
        links.set(user, deviceId);
        const ws = sockets.get(deviceId);
        if (ws) sendTo(ws, { t: "linked", user, sig: passes.signLink(user, deviceId), via });
        log("linked", via, tag(user), "→", deviceId);
    }

    function unlink(user) {
        const deviceId = links.get(user);
        links.delete(user);
        const ws = deviceId && sockets.get(deviceId);
        if (ws) sendTo(ws, { t: "unlinked", user });
        return deviceId;
    }

    /** The latest pushed state if the TV is connected and it is at most maxAgeMs old (off after "bye"). */
    function stateOf(deviceId, maxAgeMs = Infinity) {
        if (!sockets.has(deviceId)) return null;
        const s = states.get(deviceId);
        if (asleep.has(deviceId)) return { ...s?.data, on: false };
        if (!s || Date.now() - s.at > maxAgeMs) return null;
        return s.data;
    }

    /** Every 15 s: ping every TV, close the silent ones, forget old counters. */
    function tick() {
        const now = Date.now();
        for (const ws of all) {
            const peer = peers.get(ws);
            if (now - peer.lastSeen > config.deadMs) { ws.terminate(); continue; }
            try { ws.ping(); } catch { /* closing anyway */ }
        }
        for (const [d, list] of rate) if (!list.some(t => now - t < 60000)) rate.delete(d);
        for (const [ip, list] of pairAsks) if (!list.some(t => now - t < 10 * 60000)) pairAsks.delete(ip);
    }

    /** Shutdown: every TV is told to come back at once (1012 = service restart). */
    function closeAll(code = 1012, reason = "restart") {
        for (const ws of all) { try { ws.close(code, reason); } catch { /* gone */ } }
    }

    return {
        admit, accept, send, requestConfirm, link, unlink, stateOf, tick, closeAll,
        linkOf: user => links.get(user),
        hasLink: (user, deviceId) => links.get(user) === deviceId,
        connected: deviceId => sockets.has(deviceId),
        isAsleep: deviceId => asleep.has(deviceId),
        homeUsers: deviceId => [...links].filter(([u, d]) => d === deviceId && u.startsWith("sh:")).map(([u]) => "naki-" + u.slice(3)),
        size: () => sockets.size,
    };
}
