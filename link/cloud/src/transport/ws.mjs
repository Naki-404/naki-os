// The /tv WebSocket endpoint: at most TV_SOCKETS_PER_IP (5) open sockets per address, 64 KB per message; the
// sockets themselves belong to the gateway.
import { WebSocketServer } from "ws";
import { clientIp } from "./http.mjs";

export function attachWs(server, { config, gateway, log }) {
    const wss = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 });
    server.on("upgrade", (req, socket, head) => {
        let path = "";
        try { path = new URL(req.url, "http://x").pathname; } catch { /* bad url */ }
        if (path !== "/tv") return socket.destroy();
        const ip = clientIp(req, config.trustProxyHops);
        if (!gateway.admit(ip)) {
            log("tv refused: too many sockets from one address");
            socket.end("HTTP/1.1 429 Too Many Requests\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
            return;
        }
        wss.handleUpgrade(req, socket, head, ws => gateway.accept(ws, ip));
    });
    return wss;
}
