// «Умный дом»: the Yandex Smart Home API under /sh/v1.0 (HEAD /, /user/devices, /user/devices/query,
// /user/devices/action, /user/unlink). The device list is static, state comes from what the TV pushed (when fresh)
// or from asking the TV, actions are TV commands.
import * as model from "./model.mjs";
import { createTimer, addTv, shLine } from "../obs/timing.mjs";
import { json } from "../transport/http.mjs";

export function createSmartHome({ config, passes, gateway, log, tag }) {
    const unreachable = (id, text = "Телевизор не на связи") => ({ id, error_code: "DEVICE_UNREACHABLE", error_message: text });

    /** The TV's state for /query: pushed and fresh, else asked; a TV that said "bye" is off. */
    async function stateFor(deviceId, timer) {
        const cached = gateway.stateOf(deviceId, config.shCacheMs);
        if (cached) return cached;
        const r = await gateway.send(deviceId, { cmd: "sh_state" }, { budgetMs: config.shWaitMs, counted: false });
        addTv(timer, r);
        if (r.data) return r.data;
        return gateway.stateOf(deviceId);   // no answer in time: the last pushed state, however old
    }

    return async function handle(req, res, sub, body) {
        const timer = createTimer();
        const rid = String(req.headers["x-request-id"] ?? "").slice(0, 100);
        const t = passes.readToken(/^Bearer (.+)$/i.exec(req.headers.authorization ?? "")?.[1], "a");
        if (!t) return json(res, 401, { request_id: rid });
        // a TV that is online and no longer shows this pass was unlinked on its screen
        if (gateway.connected(t.d) && !gateway.hasLink("sh:" + t.l, t.d)) return json(res, 401, { request_id: rid });
        let caps = 0;
        try {
            if (sub === "/user/unlink") {
                if (gateway.hasLink("sh:" + t.l, t.d)) gateway.unlink("sh:" + t.l);
                log("unlinked home", tag("sh:" + t.l));
                return json(res, 200, { request_id: rid });
            }
            if (sub === "/user/devices") {
                // static: the TV is not asked, so the list comes at once even when it is asleep
                return json(res, 200, { request_id: rid, payload: { user_id: "naki-" + t.l, devices: model.devices() } });
            }
            if (sub === "/user/devices/query") {
                const wanted = Array.isArray(body?.devices) ? body.devices.slice(0, 40) : [];
                caps = wanted.length;
                const s = wanted.length ? await stateFor(t.d, timer) : null;
                const devices = wanted.map(d => (s ? model.state(String(d.id), s) : unreachable(d.id)));
                return json(res, 200, { request_id: rid, payload: { devices } });
            }
            if (sub === "/user/devices/action") {
                const wanted = Array.isArray(body?.payload?.devices) ? body.payload.devices.slice(0, 40) : [];
                const devices = await Promise.all(wanted.map(async d => {
                    const list = Array.isArray(d.capabilities) ? d.capabilities.slice(0, 8) : [];
                    caps += list.length;
                    const out = await Promise.all(list.map(async c => {
                        const command = model.command(String(d.id), c);
                        const done = status => ({ type: c.type, state: { instance: c.state?.instance, action_result: status } });
                        if (!command) return done({ status: "ERROR", error_code: "INVALID_ACTION" });
                        // DONE as soon as the TV took the command; the state callback then carries what really happened
                        const r = await gateway.send(t.d, { ...command, via: "home" }, { budgetMs: config.shWaitMs });
                        addTv(timer, r);
                        if (r.offline) return done({ status: "ERROR", error_code: "DEVICE_UNREACHABLE", error_message: r.asleep ? "Телевизор выключен" : "Телевизор не на связи" });
                        if (r.busy) return done({ status: "ERROR", error_code: "DEVICE_BUSY" });
                        if (r.late || r.ok) return done({ status: "DONE" });
                        return done({ status: "ERROR", error_code: "INVALID_ACTION", error_message: String(r.say ?? "").slice(0, 120) });
                    }));
                    return { id: d.id, capabilities: out };
                }));
                return json(res, 200, { request_id: rid, payload: { devices } });
            }
            return json(res, 404, { request_id: rid });
        } finally {
            log(shLine(sub, caps, timer));
        }
    };
}
