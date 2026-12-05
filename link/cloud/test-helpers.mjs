// Shared by the tests: a server of our own on a free port, a fake TV that speaks the Naki Link protocol, checks.
import { spawn } from "node:child_process";
import WebSocket from "ws";

export const wait = ms => new Promise(r => setTimeout(r, ms));

export function checker() {
    let failed = 0;
    const check = (name, ok, extra = "") => {
        console.log(`${ok ? "ok  " : "FAIL"} ${name}${extra ? "  · " + String(extra).slice(0, 300) : ""}`);
        if (!ok) failed++;
    };
    return { check, failed: () => failed };
}

/** A port the OS gives to a server listening on 0. */
export function portOf(server) {
    return new Promise(resolve => {
        if (server.listening) return resolve(server.address().port);
        server.once("listening", () => resolve(server.address().port));
    });
}

/**
 * Starts src/main.mjs with test settings on a free port. Returns { base, log(), stop() }.
 * No model and no network unless the env given here says so.
 */
export async function startServer(env = {}) {
    const child = spawn(process.execPath, ["src/main.mjs"], {
        env: {
            ...process.env,
            NODE_ENV: "test", PORT: "0",
            WEBHOOK_SECRET: "test-secret-1234567890", LINK_SECRET: "x".repeat(40),
            AI_API_KEY: "", AI_BASE_URL: "", AI_MODEL: "", GROQ_API_KEY: "", GEMINI_API_KEY: "", OPENROUTER_API_KEY: "",
            OAUTH_CLIENT_SECRET: "", OAUTH_EXTRA_REDIRECTS: "", SH_SKILL_ID: "", SH_OAUTH_TOKEN: "", LOG_PHRASES_UNTIL: "",
            ...env,
        },
        stdio: ["ignore", "pipe", "pipe"],
    });
    let out = "";
    child.stdout.on("data", d => (out += d));
    child.stderr.on("data", d => (out += d));
    const port = await new Promise((resolve, reject) => {
        const timer = setInterval(() => {
            const m = out.match(/naki-cloud on :(\d+)/);
            if (m) { clearInterval(timer); resolve(Number(m[1])); }
        }, 20);
        child.on("exit", code => { clearInterval(timer); reject(new Error(`server exited (${code}):\n${out}`)); });
        setTimeout(() => { clearInterval(timer); reject(new Error(`server did not start:\n${out}`)); }, 10000);
    });
    return {
        base: `http://127.0.0.1:${port}`,
        log: () => out,
        child,
        stop: () => new Promise(r => { if (child.exitCode !== null) return r(); child.once("exit", r); child.kill("SIGTERM"); }),
    };
}

/**
 * A fake Naki Link. Options: key, links (passes), headers (for the WebSocket upgrade), confirm (true | false | null =
 * never answer | fn(msg) → one of these), reply(msg, tv) → the reply fields ({ ok, say, data }) or null for none.
 * Resolves after "welcome" with { ws, welcome, got, passes, confirms, pairCode(), send(obj), close() }.
 */
export function fakeTv(base, { key = "k".repeat(48), links = [], headers, confirm = true, reply = null } = {}) {
    return new Promise((resolve, reject) => {
        const ws = new WebSocket(base.replace("http", "ws") + "/tv", { headers });
        const tv = {
            ws, welcome: null, got: [], passes: [...links], confirms: [], code: null, codeError: null, closedWith: null,
            send: obj => ws.send(JSON.stringify(obj)),
            close: () => new Promise(r => { if (ws.readyState === WebSocket.CLOSED) return r(); ws.once("close", r); ws.close(); }),
            async pairCode() {
                tv.code = null; tv.codeError = null;
                tv.send({ t: "pair_code" });
                for (let i = 0; i < 100 && !tv.code && !tv.codeError; i++) await wait(20);
                return tv.code;
            },
        };
        ws.on("open", () => tv.send({ t: "hello", key, links }));
        ws.on("message", d => {
            const m = JSON.parse(d);
            if (m.t === "welcome") { tv.welcome = m; resolve(tv); }
            if (m.t === "linked") tv.passes.push({ user: m.user, sig: m.sig });
            if (m.t === "unlinked") tv.passes = tv.passes.filter(p => p.user !== m.user);
            if (m.t === "pair_code") { tv.code = m.code ?? null; tv.codeError = m.error ?? null; }
            if (m.t === "confirm") {
                tv.confirms.push(m);
                const ok = typeof confirm === "function" ? confirm(m) : confirm;
                if (ok === true || ok === false) tv.send({ t: "confirm", rid: m.rid, ok });
            }
            if (m.t === "cmd") {
                tv.got.push(m);
                const r = reply ? reply(m, tv) : { ok: true, say: `Сделала: ${m.cmd}` };
                if (r) tv.send({ t: "reply", id: m.id, ms: 7, ...r });
            }
        });
        ws.on("close", code => { tv.closedWith = code; });
        ws.on("unexpected-response", (req, res) => reject(new Error(`HTTP ${res.statusCode}`)));
        ws.on("error", reject);
    });
}
