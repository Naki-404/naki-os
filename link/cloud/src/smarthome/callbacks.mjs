// «Умный дом» notifications to Yandex (callback/state, callback/discovery), in the manner of dext0r/yandex_smart_home:
//   * changes are gathered per user for SH_BATCH_MS (1 s) and sent as one callback;
//   * ts is when the change happened on the TV (seconds, fractional), never smaller than the last one for that TV;
//   * 5xx and network errors are retried up to 3 times with growing pauses, keeping the original ts;
//   * 400 UNKNOWN_USER (the link was removed in the Дом app) stops callbacks for that user until the TV reconnects;
//   * a TV that said "bye" or lost its socket for 90 s is reported off.
// Docs: https://yandex.ru/dev/dialogs/smart-home/doc/reference-alerts/resources-alerts.html
import * as model from "./model.mjs";

const RETRIES = 3;

export function createCallbacks({ config, log, tag, usersOf, fetch: fetchImpl = null }) {
    const off = { online() {}, state() {}, offline() {} };
    if (!config.callbacks) return off;
    const doFetch = (...a) => (fetchImpl ?? globalThis.fetch)(...a);
    const reported = new Map();   // deviceId → the last devices sent (JSON), so the same state is not sent twice
    const lastTs = new Map();     // deviceId → the last ts sent
    const batches = new Map();    // user_id → { devices: Map(id → Map(capability key → capability)), ts, timer }
    const blocked = new Set();    // user_ids Yandex does not know
    const discovered = new Set(); // users told to re-read the device list since this server started

    async function post(kind, payload, ts, attempt = 0) {
        const retry = why => {
            if (attempt >= RETRIES) return log("callback", kind, why, "— giving up");
            const t = setTimeout(() => post(kind, payload, ts, attempt + 1), 500 * 2 ** attempt);
            t.unref?.();
        };
        try {
            const r = await doFetch(`${config.callbackBase}/api/v1/skills/${config.shSkillId}/callback/${kind}`, {
                method: "POST",
                headers: { authorization: `OAuth ${config.shToken}`, "content-type": "application/json" },
                body: JSON.stringify({ ts, payload }),
                signal: AbortSignal.timeout(5000),
            });
            if (r.ok) return void r.body?.cancel?.();
            const text = (await r.text().catch(() => "")).slice(0, 500);
            if (r.status === 400 && /UNKNOWN_USER/.test(text)) {
                blocked.add(payload.user_id);
                return log("callback", kind, "UNKNOWN_USER", tag(payload.user_id), "— paused until the TV reconnects");
            }
            if (r.status >= 500) return retry(`HTTP ${r.status}`);
            log("callback", kind, r.status);
        } catch (e) {
            retry(e?.name ?? "error");
        }
    }

    function flush(user) {
        const b = batches.get(user);
        batches.delete(user);
        if (!b || blocked.has(user)) return;
        const devices = [...b.devices].map(([id, caps]) => ({ id, capabilities: [...caps.values()] }));
        post("state", { user_id: user, devices }, b.ts);
    }

    function enqueue(user, devices, ts) {
        if (blocked.has(user)) return;
        let b = batches.get(user);
        if (!b) {
            b = { devices: new Map(), ts: 0 };
            batches.set(user, b);
            b.timer = setTimeout(() => flush(user), config.shBatchMs);
            b.timer.unref?.();
        }
        for (const d of devices) {
            const caps = b.devices.get(d.id) ?? new Map();
            for (const c of d.capabilities ?? []) caps.set(`${c.type}/${c.state?.instance}`, c);   // the newest value wins
            b.devices.set(d.id, caps);
        }
        b.ts = Math.max(b.ts, ts);
    }

    /** The TV's state at `at` (epoch ms): every «Дом с Алисой» it is in hears it, once per change. */
    function state(deviceId, s, at = Date.now()) {
        const devices = model.report(s);
        const json = JSON.stringify(devices);
        if (reported.get(deviceId) === json) return;
        reported.set(deviceId, json);
        const ts = Math.max(at / 1000, lastTs.get(deviceId) ?? 0);
        lastTs.set(deviceId, ts);
        for (const user of usersOf(deviceId)) enqueue(user, devices, ts);
    }

    /**
     * A TV connected: its users are heard again, its next state is sent even if unchanged, and after a deploy each
     * home is asked once to re-read the device list (it may have grown, as with «Режим кино»).
     */
    function online(deviceId) {
        reported.delete(deviceId);
        for (const user of usersOf(deviceId)) {
            blocked.delete(user);
            if (discovered.has(user)) continue;
            discovered.add(user);
            post("discovery", { user_id: user }, Date.now() / 1000);
        }
    }

    return { online, state, offline: (deviceId, at) => state(deviceId, { on: false }, at) };
}
