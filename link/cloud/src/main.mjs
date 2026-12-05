// naki-cloud: the TVs' connection point and both Alice integrations (see transport/http.mjs for the routes).
//
// Stateless, so it runs anywhere (Heroku wipes the disk every day): a TV is whoever holds its key, a link
// "Yandex user → TV" is a pass the server signs and the TV keeps and shows on every connect (auth/passes.mjs).
// The TV never accepts connections: it dials out and waits for commands (tv/gateway.mjs).
//
// config → modules → HTTP + WebSocket → listen. SIGTERM: TVs are told to reconnect at once (1012), requests in
// flight get up to 3 s, then the process exits.
import { setWarmup } from "./integrations/http-client.mjs";
import { loadConfig } from "./config.mjs";
import { log, tag, setTagKey } from "./obs/log.mjs";
import { createPasses } from "./auth/passes.mjs";
import { createPairing } from "./auth/pairing.mjs";
import { createGateway } from "./tv/gateway.mjs";
import { createCallbacks } from "./smarthome/callbacks.mjs";
import { createSmartHome } from "./smarthome/routes.mjs";
import * as shModel from "./smarthome/model.mjs";
import { createOAuth } from "./oauth/routes.mjs";
import { createQuota } from "./ai/quota.mjs";
import * as brain from "./ai/brain.mjs";
import * as youtube from "./integrations/youtube.mjs";
import { createMemory } from "./skills/alice/memory.mjs";
import { createDialog } from "./skills/alice/dialog.mjs";
import { createAliceHandler } from "./skills/alice/handler.mjs";
import { createHttpServer } from "./transport/http.mjs";
import { attachWs } from "./transport/ws.mjs";

const { config, errors, warnings } = loadConfig();
if (errors.length) {
    for (const e of errors) console.error(e);
    process.exit(1);
}
for (const w of warnings) console.warn(w);
setTagKey(config.linkSecret);
setWarmup(!config.test);
shModel.setReportable(config.callbacks);

const passes = createPasses(config.linkSecret);
const pairing = createPairing({ maxCodes: config.maxCodes, confirmMs: config.confirmMs, log });
let gateway = null;
const callbacks = createCallbacks({ config, log, tag, usersOf: id => gateway.homeUsers(id) });
gateway = createGateway({
    config, passes, pairing, log, tag,
    events: {
        online: id => callbacks.online(id),
        state: (id, data, at) => callbacks.state(id, data, at),
        offline: (id, at) => callbacks.offline(id, at),
    },
});
const memory = createMemory();
const quota = createQuota({ perMin: config.aiPerMin, perDay: config.aiPerDay });
const warmup = () => { brain.warm(); youtube.warm(); };
const dialog = createDialog({ config, gateway, pairing, brain, youtube, quota, log, tag });
const alice = createAliceHandler({ config, memory, dialog, warmup, log });
const oauth = createOAuth({ config, passes, pairing, gateway, log, tag });
const smartHome = createSmartHome({ config, passes, gateway, log, tag });

const { server, inflight } = createHttpServer({
    config, log,
    routes: { alice, oauth, smartHome, health: () => `ok ${gateway.size()} tv\n` },
});
const wss = attachWs(server, { config, gateway, log });

// pings keep the TVs' connections alive (Heroku's router closes one after 55 s without data) and find dead ones
const ticker = setInterval(() => {
    gateway.tick();
    pairing.sweep();
    memory.sweep();
    quota.sweep();
    oauth.sweep();
    dialog.sweep();
}, config.pingMs);

server.listen(config.port, () => {
    log(`naki-cloud on :${server.address().port}${config.smartHome ? " (Умный дом on" + (config.callbacks ? ", callbacks" : "") + ")" : ""}`
        + (config.webhookSecretOld ? " (old webhook secret still accepted)" : "")
        + (brain.enabled() ? ` (ИИ: ${brain.names().join(", ")})` : " (ИИ выключен: нет ключа)"));
    warmup();
});

let stopping = false;
function shutdown(signal) {
    if (stopping) return;
    stopping = true;
    log("shutting down on", signal);
    clearInterval(ticker);
    gateway.closeAll(1012, "restart");   // the TVs reconnect at once (to the new dyno)
    wss.close();
    server.close();
    server.closeIdleConnections?.();
    const until = Date.now() + 3000;
    const check = setInterval(() => {
        if (inflight() > 0 && Date.now() < until) return;
        clearInterval(check);
        process.exit(0);
    }, 50);
}
process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));
