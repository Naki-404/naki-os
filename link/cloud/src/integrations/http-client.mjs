// Outbound HTTP for the whole process (models, YouTube, Yandex callbacks): one keep-alive pool for the built-in
// fetch, so a turn of the skill does not pay a new TCP + TLS handshake to the other side of the ocean each time.
// Idle connections live 30 s (up to 10 min if the server allows), connecting gives up after 1.5 s.
import { Agent, setGlobalDispatcher } from "undici";

setGlobalDispatcher(new Agent({
    keepAliveTimeout: 30_000,
    keepAliveMaxTimeout: 10 * 60_000,
    connect: { timeout: 1500 },
}));

const warmed = new Map();   // origin → when it was last warmed
let enabled = true;

/** Tests run without the network: warm() does nothing then. */
export function setWarmup(on) { enabled = !!on; }

/**
 * Opens a connection to the URL's origin ahead of time (HEAD, answer ignored), at most once a minute per origin.
 * Errors do not matter: the real request will connect again.
 */
export function warm(url, everyMs = 60_000) {
    if (!enabled) return;
    let origin;
    try { origin = new URL(url).origin; } catch { return; }
    const now = Date.now();
    if (now - (warmed.get(origin) ?? 0) < everyMs) return;
    warmed.set(origin, now);
    fetch(origin + "/", { method: "HEAD", signal: AbortSignal.timeout(4000) })
        .then(r => r.body?.cancel?.())
        .catch(() => {});
}
