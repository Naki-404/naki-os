// Naki Link ↔ naki-cloud: the TV dials out to the «Наки» skill backend and waits for commands.
// Nothing listens on the TV. One WebSocket, pings from the server every ~45 s, reconnect with backoff.
// Messages are relayed to and from the Android side through `toApp`.
import WebSocket from "ws";

const BACKOFF = [1000, 2000, 5000, 10000, 30000, 60000];

export function startCloud({ url, key, links }, toApp) {
    let ws = null;
    let attempt = 0;
    let stopped = false;
    let passes = Array.isArray(links) ? links.slice() : [];

    function status(state, extra = {}) {
        toApp({ t: "cloud_status", state, ...extra });
    }

    function connect() {
        if (stopped) return;
        status("connecting");
        ws = new WebSocket(url, { handshakeTimeout: 15000, perMessageDeflate: false });
        ws.on("open", () => {
            attempt = 0;
            ws.send(JSON.stringify({ t: "hello", key, links: passes }));
        });
        ws.on("message", data => {
            let m;
            try { m = JSON.parse(String(data)); } catch { return; }
            if (m.t === "welcome") status("online", { linked: !!m.linked, device: m.device });
            else if (m.t === "pair_code") toApp({ t: "cloud_code", code: m.code, ttl: m.ttl });
            else if (m.t === "linked") {
                passes = passes.filter(p => p.user !== m.user).concat([{ user: m.user, sig: m.sig }]);
                toApp({ t: "cloud_linked", user: m.user, sig: m.sig });
                status("online", { linked: true });
            } else if (m.t === "cmd") toApp({ ...m, t: "cloud_cmd" });
        });
        ws.on("close", (code) => {
            status("offline", { code });
            if (stopped) return;
            const wait = BACKOFF[Math.min(attempt++, BACKOFF.length - 1)];
            setTimeout(connect, wait);
        });
        ws.on("error", () => { /* close follows */ });
    }

    connect();
    return {
        send(msg) {
            if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(msg));
        },
        unlink() {
            passes = [];
            if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ t: "unlink" }));
        },
        stop() { stopped = true; ws?.close(); },
    };
}
