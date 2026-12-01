// End-to-end check against a running server (PORT=18080 WEBHOOK_SECRET=test-secret-1234567890 LINK_SECRET=…):
// a fake TV dials in and gets a code, "Alice" links with it and sends commands, the TV answers; then the TV
// reconnects with its signed pass (as after a server restart) and commands still reach it.
import WebSocket from "ws";

const base = process.env.BASE ?? "http://127.0.0.1:18080";
const secret = process.env.SECRET ?? "test-secret-1234567890";
const KEY = "k".repeat(48);
const alice = async (command, isNew = false) => {
    const r = await fetch(`${base}/alice/${secret}`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({
            version: "1.0",
            session: { new: isNew, user: { user_id: "U1" }, application: { application_id: "A1" } },
            request: { command, nlu: { entities: [] } },
        }),
    });
    return (await r.json()).response;
};

function connect(links, onMsg) {
    const tv = new WebSocket(base.replace("http", "ws") + "/tv");
    tv.on("open", () => tv.send(JSON.stringify({ t: "hello", key: KEY, links })));
    tv.on("message", d => onMsg(tv, JSON.parse(d)));
    return tv;
}
const answerCmd = (tv, m) => {
    console.log("   TV got:", JSON.stringify(m));
    tv.send(JSON.stringify({ t: "reply", id: m.id, ok: true, say: `Сделала: ${m.cmd}` }));
};

let pass = null, asked = false;
connect([], async (tv, m) => {
    if (m.t === "welcome" && !asked) { asked = true; tv.send(JSON.stringify({ t: "pair_code" })); }
    if (m.t === "linked") pass = { user: m.user, sig: m.sig };
    if (m.t === "cmd") answerCmd(tv, m);
    if (m.t !== "pair_code") return;
    console.log("TV shows code", m.code, "· device", "(hash of key)");
    console.log("not linked:", (await alice("открой ютуб")).text);
    console.log("wrong code:", (await alice("1 2 3 4")).text);
    console.log("pair:", (await alice(m.code.split("").join(" "))).text);
    for (const c of ["найди интерстеллар в кинопоиске", "пауза"]) console.log(`"${c}" →`, (await alice(c)).text);
    tv.close();
    await new Promise(r => setTimeout(r, 300));
    console.log("TV pass kept:", Boolean(pass));
    // reconnect with the pass, as the TV does after any restart
    connect([pass], async (tv2, m2) => {
        if (m2.t === "cmd") answerCmd(tv2, m2);
        if (m2.t !== "welcome") return;
        console.log("reconnected, server says linked =", m2.linked);
        console.log('"перемотай на минуту вперед" →', (await alice("перемотай на минуту вперед")).text);
        const forged = await new Promise(res => connect([{ user: "U1", sig: "00".repeat(32) }], (t3, m3) => { if (m3.t === "welcome") { res(m3.linked); t3.close(); } }));
        console.log("forged pass accepted =", forged);
        console.log("bad secret → HTTP", (await fetch(`${base}/alice/wrong`, { method: "POST", body: "{}" })).status);
        process.exit(0);
    });
});
setTimeout(() => { console.log("TIMEOUT"); process.exit(1); }, 15000);
