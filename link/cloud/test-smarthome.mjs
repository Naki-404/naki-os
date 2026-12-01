// «Умный дом» end to end against a running server, with a fake TV that answers like Naki Link:
//   PORT=18080 WEBHOOK_SECRET=test-secret-1234567890 LINK_SECRET=<32+> OAUTH_CLIENT_SECRET=test-client-secret-123 \
//   OAUTH_EXTRA_REDIRECTS=https://example.test/cb node src/server.mjs
// Sign-in with the code from the "screen", token exchange, discovery, query, actions, refresh, unlink on the
// TV (tokens stop working), and the brute-force limit on codes.
import WebSocket from "ws";

const base = process.env.BASE ?? "http://127.0.0.1:18080";
const CLIENT_SECRET = process.env.CLIENT_SECRET ?? "test-client-secret-123";
const REDIRECT = process.env.REDIRECT ?? "https://example.test/cb";
const KEY = "h".repeat(48);
let fails = 0;
const check = (what, ok, extra = "") => { console.log(`${ok ? "ok  " : "FAIL"} ${what}${extra ? " · " + extra : ""}`); if (!ok) fails++; };

const tvState = { on: true, volume: 20, muted: false, paused: false, front: "ru.kinopoisk.tv",
    apps: { "app-ru-kinopoisk-tv": "ru.kinopoisk.tv", "app-com-google-android-youtube-tv": "com.google.android.youtube.tv" } };
let passes = [];
const got = [];

function tv(links) {
    return new Promise(resolve => {
        const ws = new WebSocket(base.replace("http", "ws") + "/tv");
        ws.on("open", () => ws.send(JSON.stringify({ t: "hello", key: KEY, links })));
        ws.on("message", d => {
            const m = JSON.parse(d);
            if (m.t === "welcome") resolve({ ws, welcome: m });
            if (m.t === "linked") passes.push({ user: m.user, sig: m.sig });
            if (m.t === "unlinked") passes = passes.filter(p => p.user !== m.user);
            if (m.t === "pair_code") ws.code = m.code;
            if (m.t !== "cmd") return;
            got.push(m);
            let data;
            if (m.cmd === "sh_devices") data = { apps: [{ id: "app-ru-kinopoisk-tv", pkg: "ru.kinopoisk.tv", name: "Кинопоиск" },
                { id: "app-com-google-android-youtube-tv", pkg: "com.google.android.youtube.tv", name: "Ютуб" }] };
            if (m.cmd === "sh_state") data = tvState;
            if (m.cmd === "volume_set") tvState.volume = m.level;
            if (m.cmd === "volume_rel") tvState.volume += m.delta;
            ws.send(JSON.stringify({ t: "reply", id: m.id, ok: true, say: "ok", data }));
        });
    });
}
const wait = ms => new Promise(r => setTimeout(r, ms));
const form = o => new URLSearchParams(o).toString();

async function codeFrom(ws) {
    ws.code = null;
    ws.send(JSON.stringify({ t: "pair_code" }));
    for (let i = 0; i < 20 && !ws.code; i++) await wait(50);
    return ws.code;
}

async function signIn(code) {
    const q = { response_type: "code", client_id: "naki-tv", redirect_uri: REDIRECT, state: "s123" };
    const page = await fetch(`${base}/oauth/authorize?${form(q)}`);
    check("sign-in page", page.status === 200 && (await page.text()).includes("Подключить телевизор"));
    const r = await fetch(`${base}/oauth/authorize`, { method: "POST", redirect: "manual",
        headers: { "content-type": "application/x-www-form-urlencoded" }, body: form({ ...q, code }) });
    return r;
}

async function token(params, secret = CLIENT_SECRET) {
    const r = await fetch(`${base}/oauth/token`, { method: "POST", headers: { "content-type": "application/x-www-form-urlencoded" },
        body: form({ client_id: "naki-tv", client_secret: secret, ...params }) });
    return { status: r.status, body: await r.json() };
}

const api = (t, path, body) => fetch(`${base}/sh/v1.0${path}`, {
    method: body ? "POST" : "GET",
    headers: { authorization: `Bearer ${t}`, "x-request-id": "rq-1", "content-type": "application/json" },
    body: body ? JSON.stringify(body) : undefined,
});

const { ws } = await tv([]);
check("HEAD /sh/v1.0", (await fetch(`${base}/sh/v1.0`, { method: "HEAD" })).status === 200);
check("bad redirect refused", (await fetch(`${base}/oauth/authorize?${form({ client_id: "naki-tv", redirect_uri: "https://evil.test/" })}`)).status === 400);

const wrong = await signIn("0000");
check("wrong code shows an error", wrong.status === 200 && (await wrong.text()).includes("Такого кода нет"));

const code = await codeFrom(ws);
const ok = await signIn(code);
const loc = new URL(ok.headers.get("location") ?? "http://x/");
check("right code redirects to Yandex", ok.status === 302 && loc.origin + loc.pathname === REDIRECT && loc.searchParams.get("state") === "s123");
await wait(100);
check("TV got a pass", passes.length === 1 && passes[0].user.startsWith("sh:"));
check("code is one-time", (await (await signIn(code)).text()).includes("Такого кода нет"));

check("bad client secret refused", (await token({ grant_type: "authorization_code", code: loc.searchParams.get("code") }, "nope")).status === 401);
const tok = await token({ grant_type: "authorization_code", code: loc.searchParams.get("code"), redirect_uri: REDIRECT });
check("token issued", tok.status === 200 && tok.body.access_token && tok.body.refresh_token);
const access = tok.body.access_token;

const list = await (await api(access, "/user/devices")).json();
const ids = list.payload?.devices?.map(d => `${d.id}:${d.type}`) ?? [];
check("discovery", ids.length === 3 && ids[0] === "tv:devices.types.media_device.tv", ids.join(", "));

const q = await (await api(access, "/user/devices/query", { devices: [{ id: "tv" }, { id: "app-ru-kinopoisk-tv" }, { id: "app-com-google-android-youtube-tv" }] })).json();
const st = q.payload.devices;
check("query: TV volume 20, Kinopoisk on, YouTube off",
    st[0].capabilities.find(c => c.state.instance === "volume").state.value === 20
    && st[1].capabilities[0].state.value === true && st[2].capabilities[0].state.value === false);

const act = await (await api(access, "/user/devices/action", { payload: { devices: [
    { id: "tv", capabilities: [{ type: "devices.capabilities.range", state: { instance: "volume", value: 35 } },
        { type: "devices.capabilities.toggle", state: { instance: "pause", value: true } }] },
    { id: "app-com-google-android-youtube-tv", custom_data: { pkg: "com.google.android.youtube.tv" },
        capabilities: [{ type: "devices.capabilities.on_off", state: { instance: "on", value: true } }] },
] } })).json();
const statuses = act.payload.devices.flatMap(d => d.capabilities.map(c => c.state.action_result.status));
check("actions DONE", statuses.join() === "DONE,DONE,DONE", statuses.join());
check("TV got volume_set 35, pause, open_app youtube", ["volume_set", "pause", "open_app"].every(c => got.some(m => m.cmd === c && m.via === "home"))
    && got.find(m => m.cmd === "open_app").pkg === "com.google.android.youtube.tv");

await api(access, "/user/devices/action", { payload: { devices: [{ id: "tv", capabilities: [
    { type: "devices.capabilities.range", state: { instance: "volume", value: -5, relative: true } }] }] } });
check("relative volume", got.some(m => m.cmd === "volume_rel" && m.delta === -5));

const ref = await token({ grant_type: "refresh_token", refresh_token: tok.body.refresh_token });
check("refresh", ref.status === 200 && ref.body.access_token);

// TV reconnects with its passes (as after a server restart): still linked.
ws.close();
await wait(200);
const again = await tv(passes);
check("reconnect keeps the link", again.welcome.home === 1);
check("works after reconnect", (await api(access, "/user/devices")).status === 200);

// Offline TV: query says unreachable.
again.ws.close();
await wait(200);
const off = await (await api(access, "/user/devices/query", { devices: [{ id: "tv" }] })).json();
check("offline → DEVICE_UNREACHABLE", off.payload.devices[0].error_code === "DEVICE_UNREACHABLE");

// «Отвязать» on the TV: it reconnects without passes; the token is refused, refresh too.
const bare = await tv([]);
check("unlinked TV → 401", (await api(access, "/user/devices")).status === 401);
check("unlinked TV → refresh refused", (await token({ grant_type: "refresh_token", refresh_token: tok.body.refresh_token })).status === 400);

// Brute force: after 6 wrong codes the page refuses even a right one.
for (let i = 0; i < 6; i++) await signIn(String(1000 + i));
const right = await codeFrom(bare.ws);
check("6 wrong codes → locked", (await signIn(right)).status === 429);

bare.ws.close();
console.log(fails ? `${fails} FAILED` : "all passed");
process.exit(fails ? 1 : 0);
