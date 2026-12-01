// Naki Link: Matter devices that run inside the TV app (nodejs-mobile).
//
// Every device in the config is its own Matter node — a plug ("розетка") with one on/off endpoint — because
// «Дом с Алисой» takes single Matter devices but refuses bridges. "Телевизор" wakes or sleeps the TV, each
// app device opens that app. Commands go to the Java side over a local socket (127.0.0.1, token-checked);
// Java does the work and reports the TV's screen state back. Only Matter itself is on the network:
// UDP 5540 and up (one port per device) and mDNS.
import net from "node:net";
import os from "node:os";
import { syncBuiltinESMExports } from "node:module";
import { randomInt } from "node:crypto";
import { DeviceTypeId, Endpoint, Environment, Logger, LogLevel, ServerNode, StorageService, VendorId } from "@matter/main";
import { OnOffPlugInUnitDevice } from "@matter/main/devices/on-off-plug-in-unit";
import { OnOffLightDevice } from "@matter/main/devices/on-off-light";
import { FixedLabelServer } from "@matter/main/behaviors/fixed-label";
import { UserLabelServer } from "@matter/main/behaviors/user-label";
import { BasicVideoPlayerDevice } from "@matter/main/devices/basic-video-player";
import { SpeakerDevice } from "@matter/main/devices/speaker";
import { MediaPlaybackServer } from "@matter/main/behaviors/media-playback";
import { KeypadInputServer } from "@matter/main/behaviors/keypad-input";
import { LevelControlServer } from "@matter/main/behaviors/level-control";
import { MediaPlayback, KeypadInput } from "@matter/main/clusters";

// Native TV-like Matter types (test): what the Station sends arrives here as plain commands for the app.
let currentDev = null;   // set while building an endpoint, read by the behaviors below via their endpoint id
const devOfEndpoint = new Map();
function playerCmd(endpointId, action, extra = {}) {
    const dev = devOfEndpoint.get(endpointId);
    send({ t: "cmd", id: dev?.id ?? endpointId, kind: dev?.kind ?? "player", action, ...extra });
}
class NakiPlayback extends MediaPlaybackServer {
    play() { playerCmd(this.endpoint.id, "play"); return { status: MediaPlayback.Status.Success }; }
    pause() { playerCmd(this.endpoint.id, "pause"); return { status: MediaPlayback.Status.Success }; }
    stop() { playerCmd(this.endpoint.id, "stop"); return { status: MediaPlayback.Status.Success }; }
}
class NakiKeypad extends KeypadInputServer {
    sendKey({ keyCode }) {
        playerCmd(this.endpoint.id, "key", { key: KeypadInput.CecKeyCode[keyCode] ?? keyCode });
        return { status: KeypadInput.Status.Success };
    }
}
import QRCode from "qrcode";
import { startCloud } from "./cloud.mjs";

const cfg = JSON.parse(process.argv[2] ?? "{}");
// cfg: { port, token, storage, iface?, debug?, devices: [{ id, name, kind: "tv" | "app" }] }

// Android hides the Wi-Fi MAC from apps (00:00:00:00:00:00), and matter.js drops interfaces without one, so
// GeneralDiagnostics.networkInterfaces came back empty and «Дом с Алисой» refused the device ("not on the same
// Wi-Fi"). Put the real MAC back — read once over ADB at install and passed in by the app.
// Apps that target Android 11+ also cannot list interfaces over netlink (Node gets nothing or an error); then
// the addresses the app read through Java (cfg.ifaces) stand in.
if (cfg.mac || cfg.ifaces?.length) {
    const original = os.networkInterfaces;
    const fromApp = () => {
        const all = { lo: [{ address: "127.0.0.1", netmask: "255.0.0.0", family: "IPv4", mac: "00:00:00:00:00:00", internal: true, cidr: "127.0.0.1/8" }] };
        for (const e of cfg.ifaces) {
            const { name, ...rest } = e;
            (all[name] ??= []).push(rest);
        }
        return all;
    };
    let warned = false;
    os.networkInterfaces = () => {
        let all;
        try { all = original(); } catch { all = {}; }
        const external = Object.values(all).some(list => list.some(e => !e.internal));
        if (!external && cfg.ifaces?.length) {
            if (!warned) { console.log("networkInterfaces: netlink hidden, using the addresses from the app"); warned = true; }
            all = fromApp();
        }
        if (cfg.mac) {
            for (const [name, list] of Object.entries(all)) {
                if (cfg.iface && name !== cfg.iface) continue;
                for (const e of list) if (!e.mac || e.mac === "00:00:00:00:00:00") e.mac = cfg.mac;
            }
        }
        return all;
    };
    syncBuiltinESMExports();
}

const env = Environment.default;
env.vars.set("storage.path", cfg.storage);
if (cfg.iface) env.vars.set("mdns.networkInterface", cfg.iface);
Logger.format = "plain";   // logcat shows no colours
// Quiet by default: every debug line is CPU time and a logcat write on a small TV.
Logger.defaultLogLevel = cfg.debug ? LogLevel.DEBUG : LogLevel.NOTICE;
// A controller that still holds a deleted device retries CASE several times a second (FabricNotFound), and
// subscriptions to clusters a node does not have fail on every poll: both harmless, both would flood logcat.
if (!cfg.debug) Logger.facilityLevels = { CaseServer: LogLevel.FATAL, InteractionServer: LogLevel.FATAL };

// ---- link to Java ----------------------------------------------------------------------------------

let socket = null;
let pending = [];
const handlers = new Map();

function send(msg) {
    const line = JSON.stringify(msg) + "\n";
    if (socket && !socket.destroyed && socket.readyState === "open") socket.write(line);
    else pending.push(line);
}

function connect() {
    socket = net.createConnection({ host: "127.0.0.1", port: cfg.port }, () => {
        socket.write(JSON.stringify({ t: "hello", token: cfg.token }) + "\n");
        for (const l of pending) socket.write(l);
        pending = [];
    });
    let buf = "";
    socket.setEncoding("utf8");
    socket.on("data", chunk => {
        buf += chunk;
        let i;
        while ((i = buf.indexOf("\n")) >= 0) {
            const line = buf.slice(0, i);
            buf = buf.slice(i + 1);
            if (!line) continue;
            try {
                const msg = JSON.parse(line);
                handlers.get(msg.t)?.(msg);
            } catch (e) {
                console.error("bad message from app", e);
            }
        }
    });
    socket.on("close", () => setTimeout(connect, 1000));
    socket.on("error", () => {});
}

// ---- one Matter node per device --------------------------------------------------------------------

const INVALID = new Set([0, 11111111, 22222222, 33333333, 44444444, 55555555, 66666666, 77777777, 88888888,
    99999999, 12345678, 87654321]);

const store = (await env.get(StorageService).open("naki")).createContext("link");

/** Passcode, discriminator and id for a device: made once, kept across restarts. */
async function identity(devId) {
    const key = `dev-${devId}`;
    const saved = await store.get(key, null);
    if (saved) return saved;
    let passcode = 0;
    while (!passcode || INVALID.has(passcode)) passcode = randomInt(1, 99999999);
    const made = { passcode, discriminator: randomInt(0, 4096), uniqueId: `nk${Date.now().toString(36)}${randomInt(0, 1296).toString(36)}` };
    await store.set(key, made);
    return made;
}

// Devices are grouped into Matter nodes: dev.node names the group (default: its own node). A node with several
// devices is one "power strip" — one QR code, one endpoint per device. Yandex identifies a node by the MAC in
// GeneralDiagnostics, so a second node needs its own MAC (dev.fakeMac: a locally administered address).
const groups = new Map();    // node key → { devs: [], server, fakeMac }
for (const dev of cfg.devices ?? []) {
    const key = dev.node ?? dev.id;
    if (!groups.has(key)) groups.set(key, { key, devs: [], fakeMac: false });
    const g = groups.get(key);
    g.devs.push(dev);
    if (dev.fakeMac) g.fakeMac = true;
}

const endpoints = new Map(); // dev id → { endpoint, dev }
const quiet = new Set();     // endpoints whose next change came from us, not from Alice

async function setOn(id, value) {
    const e = endpoints.get(id);
    if (!e || e.endpoint.state.onOff.onOff === value) return;
    quiet.add(id);
    try {
        await e.endpoint.set({ onOff: { onOff: value } });
    } finally {
        quiet.delete(id);
    }
}

function localMac(mac, n) {
    const b = mac.split(":").map(h => parseInt(h, 16));
    b[0] = (b[0] | 0x02) & 0xfe;          // locally administered, unicast
    b[5] = (b[5] + n) & 0xff;
    return b.map(x => x.toString(16).padStart(2, "0")).join(":");
}

let port = 5540;
let fakeIndex = 0;
for (const g of groups.values()) {
    const { passcode, discriminator, uniqueId } = await identity(g.key);
    const first = g.devs[0];
    const label = g.devs.length > 1 ? (first.nodeLabel ?? "Naki") : (first.label ?? first.name);
    const FirstType = first.type === "light" ? OnOffLightDevice : OnOffPlugInUnitDevice;
    g.server = await ServerNode.create({
        id: `naki-${g.key}`,
        network: { port: port++ },
        commissioning: { passcode, discriminator },
        productDescription: { name: label, deviceType: DeviceTypeId(FirstType.deviceType) },
        basicInformation: {
            vendorName: "Naki",
            vendorId: VendorId(0xfff1),
            nodeLabel: label,
            productName: label,
            productLabel: label,
            productId: 0x8000,
            serialNumber: `NK-${uniqueId.slice(-10)}`,   // Matter: at most 32 characters, not equal to uniqueId
            uniqueId,
        },
    });
    let n = 0;
    for (const dev of g.devs) {
        const name = [{ label: "name", value: dev.name.slice(0, 16) }];
        const epId = `onoff${++n}`;
        devOfEndpoint.set(epId, dev);
        let endpoint;
        if (dev.kind === "player") {
            endpoint = new Endpoint(BasicVideoPlayerDevice.with(NakiPlayback, NakiKeypad), {
                id: epId,
                mediaPlayback: { currentState: MediaPlayback.PlaybackState.NotPlaying },
            });
        } else if (dev.kind === "speaker") {
            endpoint = new Endpoint(SpeakerDevice.with(LevelControlServer), {
                id: epId,
                levelControl: { currentLevel: 76, minLevel: 0, maxLevel: 254 },
            });
        } else {
            const Base = dev.type === "light" ? OnOffLightDevice : OnOffPlugInUnitDevice;
            // The outlet's name, the standard Matter way (label "name"), so the app can show it instead of "Розетка".
            endpoint = new Endpoint(Base.with(FixedLabelServer, UserLabelServer), {
                id: epId,
                fixedLabel: { labelList: name },
                userLabel: { labelList: name },
            });
        }
        await g.server.add(endpoint);
        endpoints.set(dev.id, { endpoint, dev });
        if (dev.kind === "speaker") {
            endpoint.events.levelControl.currentLevel$Changed.on(level => {
                if (level !== null) send({ t: "cmd", id: dev.id, kind: "speaker", action: "level", level });
            });
        }
        endpoint.events.onOff.onOff$Changed.on(value => {
            if (quiet.has(dev.id)) return;
            // The TV reports the real state back: an app outlet is on while that app is in front.
            send({ t: "cmd", id: dev.id, kind: dev.kind, on: value });
            if (dev.kind === "button" && value) {
                // A button: switch itself off again, so the next "включи" is a press again.
                setTimeout(() => setOn(dev.id, false).catch(() => {}), 1500);
            }
        });
    }
    if (g.fakeMac) g.macIndex = ++fakeIndex;
    g.server.lifecycle.commissioned.on(() => reportPairing());
    g.server.lifecycle.decommissioned.on(() => reportPairing());
}

handlers.set("state", msg => { setOn(msg.id, !!msg.on).catch(e => console.error(e)); });
handlers.set("reset", async msg => {
    for (const g of groups.values()) {
        if (!msg.id || msg.id === g.key) await g.server.erase();
    }
    process.exit(0);          // the app restarts the service; erased devices come back uncommissioned
});

function reportPairing() {
    const devices = [];
    for (const g of groups.values()) {
        const commissioned = g.server.lifecycle.isCommissioned;
        const d = { id: g.key, name: g.devs.map(x => x.name).join(", "), commissioned };
        if (!commissioned) {
            const { qrPairingCode, manualPairingCode } = g.server.state.commissioning.pairingCodes;
            const qr = QRCode.create(qrPairingCode, { errorCorrectionLevel: "M" });
            let bits = "";
            for (let i = 0; i < qr.modules.data.length; i++) bits += qr.modules.data[i] ? "1" : "0";
            Object.assign(d, { qr: qrPairingCode, manual: manualPairingCode, size: qr.modules.size, bits });
        }
        devices.push(d);
    }
    send({ t: "pairing", devices });
}

connect();

// «Наки» skill: the TV keeps one outgoing connection to naki-cloud (only if the app configured it).
if (cfg.cloud?.url && cfg.cloud?.key) {
    const cloud = startCloud(cfg.cloud, send);
    handlers.set("cloud_reply", m => cloud.send({ t: "reply", id: m.id, ok: !!m.ok, say: m.say ?? "" }));
    handlers.set("cloud_pair", () => cloud.send({ t: "pair_code" }));
    handlers.set("cloud_unlink", () => cloud.unlink());
}

for (const g of groups.values()) {
    await g.server.start();
    let ifs = g.server.state.generalDiagnostics.networkInterfaces;
    if (g.macIndex && cfg.mac) {
        const mac = localMac(cfg.mac, g.macIndex);
        ifs = ifs.map(i => ({ ...i, hardwareAddress: Uint8Array.from(mac.split(":").map(h => parseInt(h, 16))) }));
        await g.server.set({ generalDiagnostics: { networkInterfaces: ifs } });
        ifs = g.server.state.generalDiagnostics.networkInterfaces;
    }
    console.log(`node ${g.key}: ${g.devs.length} endpoint(s), networkInterfaces ${JSON.stringify(ifs.map(i => ({ name: i.name, mac: Buffer.from(i.hardwareAddress).toString("hex") })))}`);
}
reportPairing();
send({ t: "ready" });
