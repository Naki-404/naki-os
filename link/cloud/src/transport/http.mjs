// HTTP: the routes, small response helpers, the client's address, and a count of requests in flight (so a
// shutdown can wait for them).
//
//   POST /alice/<WEBHOOK_SECRET>           «Наки ТВ» dialog skill
//   GET|POST /oauth/authorize              «Умный дом» sign-in: the 6-digit code from the TV screen
//   GET  /oauth/authorize/wait?rid=…       … waiting for OK on the TV, then back to Yandex
//   POST /oauth/token                      «Умный дом» tokens (authorization_code, refresh_token)
//   HEAD /sh/v1.0, /sh/v1.0/user/...       Yandex Smart Home API
//   GET  /healthz                          liveness
import http from "node:http";

export function readBody(req, max = 64 * 1024) {
    return new Promise((resolve, reject) => {
        let body = "";
        req.setEncoding("utf8");
        req.on("data", c => { body += c; if (body.length > max) { req.destroy(); reject(new Error("too big")); } });
        req.on("end", () => resolve(body));
        req.on("error", reject);
    });
}

export function json(res, status, obj, extra = {}) {
    res.writeHead(status, { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", ...extra });
    res.end(JSON.stringify(obj));
}

export function html(res, status, body) {
    res.writeHead(status, {
        "content-type": "text/html; charset=utf-8",
        "cache-control": "no-store",
        "content-security-policy": "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'",
        "referrer-policy": "no-referrer",
    });
    res.end(body);
}

/**
 * The client's address. Behind proxies the client is the entry `hops` places from the end of X-Forwarded-For
 * (Heroku's router and Caddy append the address they saw; whatever the client wrote comes before it).
 * hops = 0: the socket's own address.
 */
export function clientIp(req, hops) {
    const socketIp = String(req.socket?.remoteAddress ?? "");
    if (!hops) return socketIp;
    const list = String(req.headers["x-forwarded-for"] ?? "").split(",").map(s => s.trim()).filter(Boolean);
    if (!list.length) return socketIp;
    return list[Math.max(0, list.length - hops)];
}

/** routes: { alice(body) → reply, oauth: { authorize, wait, token }, smartHome(req, res, sub, body), health() → text } */
export function createHttpServer({ config, log, routes }) {
    let inflight = 0;
    const server = http.createServer(async (req, res) => {
        inflight++;
        res.on("close", () => { inflight--; });
        try {
            const url = new URL(req.url, "http://x");
            const path = url.pathname;
            if (req.method === "GET" && path === "/healthz") {
                res.writeHead(200, { "content-type": "text/plain" });
                return res.end(routes.health());
            }
            const oldSecret = config.webhookSecretOld && path === `/alice/${config.webhookSecretOld}`;
            if (oldSecret && req.method === "POST") log("skill came by the old webhook secret: change the URL in the console");
            if (req.method === "POST" && (path === `/alice/${config.webhookSecret}` || oldSecret)) {
                let body;
                try { body = JSON.parse(await readBody(req)); } catch { body = null; }
                return json(res, 200, await routes.alice(body));
            }
            if (path === "/oauth/authorize" && (req.method === "GET" || req.method === "POST")) {
                const q = Object.fromEntries(url.searchParams);
                if (req.method === "POST") Object.assign(q, Object.fromEntries(new URLSearchParams(await readBody(req, 8192))));
                return await routes.oauth.authorize(req, res, q);
            }
            if (path === "/oauth/authorize/wait" && req.method === "GET") {
                return await routes.oauth.wait(req, res, Object.fromEntries(url.searchParams));
            }
            if (path === "/oauth/token" && req.method === "POST") {
                const raw = await readBody(req, 8192);
                const q = (req.headers["content-type"] ?? "").includes("json") ? JSON.parse(raw || "{}") : Object.fromEntries(new URLSearchParams(raw));
                return await routes.oauth.token(req, res, q);
            }
            if (path.startsWith("/sh/v1.0") && config.smartHome) {
                const sub = path.slice("/sh/v1.0".length);
                if (req.method === "HEAD" && (sub === "" || sub === "/")) { res.writeHead(200); return res.end(); }
                const raw = req.method === "POST" ? await readBody(req) : "";
                return await routes.smartHome(req, res, sub, raw ? JSON.parse(raw) : {});
            }
            res.writeHead(404);
            res.end();
        } catch (e) {
            log("http error", e.message);
            if (!res.headersSent) { res.writeHead(400); res.end(); }
        }
    });
    return { server, inflight: () => inflight };
}
