// «Умный дом» account linking (OAuth 2.0, authorization code), as Yandex's Smart Home expects:
//   GET  /oauth/authorize        the page with the code field
//   POST /oauth/authorize        a right code → the TV asks for OK → the waiting page
//   GET  /oauth/authorize/wait   long poll (≈15 s per request) until the TV answers; then a redirect to Yandex
//   POST /oauth/token            authorization_code (one-time, redirect_uri required and equal) and refresh_token
//                                (rotated: every use gives a new one and the old one stops working; 90 days)
// Tokens are signed (auth/passes.mjs). Which codes and refresh tokens were used is kept in memory until they expire.
import crypto from "node:crypto";
import { authorizePage, waitPage, failPage } from "./page.mjs";
import { TEXT } from "../auth/pairing.mjs";
import { same, sha } from "../auth/passes.mjs";
import { html, json, clientIp } from "../transport/http.mjs";

const POLL_MS = 15000;

export function createOAuth({ config, passes, pairing, gateway, log, tag }) {
    const usedCodes = new Map();     // jti of an authorization code → its exp (s)
    const usedRefresh = new Map();   // jti of a refresh token → its exp (s)
    const nowS = () => Math.floor(Date.now() / 1000);

    function check(q) {
        if (!config.smartHome) return "«Умный дом» на сервере выключен.";
        if (q.client_id !== config.clientId) return "Неизвестное приложение.";
        if (!config.redirects.includes(q.redirect_uri)) return "Неизвестный адрес возврата.";
        return "";
    }

    async function authorize(req, res, q) {
        const bad = check(q);
        if (bad) return html(res, 400, authorizePage({}, bad));
        if (req.method === "GET") return html(res, 200, authorizePage(q));
        const ip = clientIp(req, config.trustProxyHops);
        const r = pairing.take(String(q.code ?? "").replace(/\D/g, ""), "ip:" + ip);
        if (r.error === "locked") return html(res, 429, authorizePage(q, TEXT.locked));
        if (r.error === "tries") return html(res, 429, authorizePage(q, TEXT.tries));
        if (r.error) return html(res, 200, authorizePage(q, "Такого кода нет или он устарел. Нажмите «Новый код» на телевизоре."));
        const keep = { client_id: q.client_id, redirect_uri: q.redirect_uri, state: q.state, scope: q.scope, response_type: q.response_type };
        // the link is made the moment the TV says OK, so the TV hears «linked» at once; the browser picks up the code
        const c = pairing.startConfirm(r.deviceId, "home", { q: keep }, (status, conf) => {
            if (status !== "ok") return log("pairing", status, "on the TV", conf.deviceId, "(home)");
            conf.extra.link = crypto.randomBytes(8).toString("hex");
            gateway.link("sh:" + conf.extra.link, conf.deviceId, "home");
        });
        if (!gateway.requestConfirm(r.deviceId, c.rid, "home")) {
            pairing.forget(c.rid);
            return html(res, 200, authorizePage(q, "Телевизор не на связи или выключен. Включите его и получите новый код."));
        }
        return html(res, 200, waitPage(c.rid));
    }

    async function wait(req, res, q) {
        const c = pairing.confirmation(q.rid);
        if (!c || c.via !== "home") return html(res, 400, failPage("Ссылка устарела", "Начните подключение заново в приложении «Дом с Алисой»."));
        if (c.status === "wait") await pairing.waitFor(c.rid, POLL_MS);
        if (c.status === "wait") return html(res, 200, waitPage(c.rid));
        pairing.forget(c.rid);   // whatever the outcome, this page is shown once
        if (c.status === "no") return html(res, 200, failPage("Подключение отклонено", "На телевизоре выбрали «Отмена». Чтобы подключить, получите на телевизоре новый код.", c.extra.q));
        if (c.status !== "ok" || !c.extra.link) {
            return html(res, 200, failPage("Телевизор не ответил", "Подтверждения не было 2 минуты. Получите на телевизоре новый код и попробуйте ещё раз.", c.extra.q));
        }
        const { redirect_uri, state } = c.extra.q;
        const code = passes.token({ k: "c", d: c.deviceId, l: c.extra.link, r: redirect_uri, exp: nowS() + 300, jti: crypto.randomUUID() });
        const to = new URL(redirect_uri);
        to.searchParams.set("code", code);
        if (state) to.searchParams.set("state", state);
        res.writeHead(302, { location: to.toString(), "cache-control": "no-store", "referrer-policy": "no-referrer" });
        res.end();
    }

    function token(req, res, q) {
        if (!config.smartHome) return json(res, 400, { error: "unsupported_grant_type" });
        let id = q.client_id, secret = q.client_secret;
        const basic = /^Basic (.+)$/i.exec(req.headers.authorization ?? "");
        if (basic) [id, secret] = Buffer.from(basic[1], "base64").toString().split(":");
        if (id !== config.clientId || !same(secret, config.clientSecret)) return json(res, 401, { error: "invalid_client" });
        const invalid = () => json(res, 400, { error: "invalid_grant" });
        let grant;
        if (q.grant_type === "authorization_code") {
            grant = passes.readToken(q.code, "c");
            // one-time, and redirect_uri must be the one the code was given for
            if (!grant?.jti || !grant.exp || usedCodes.has(grant.jti) || !q.redirect_uri || q.redirect_uri !== grant.r) return invalid();
            usedCodes.set(grant.jti, grant.exp);
        } else if (q.grant_type === "refresh_token") {
            grant = passes.readToken(q.refresh_token, "r");
            if (!grant) return invalid();
            // refresh tokens from before rotation have no jti: the token's hash stands for it
            const jti = grant.jti ?? "legacy:" + sha(String(q.refresh_token));
            if (usedRefresh.has(jti)) {
                log("refresh token used again", tag("sh:" + grant.l));
                return invalid();
            }
            // a TV that is online and no longer shows this pass was unlinked on its screen
            if (gateway.connected(grant.d) && !gateway.hasLink("sh:" + grant.l, grant.d)) return invalid();
            usedRefresh.set(jti, grant.exp ?? nowS() + config.refreshTtl);
        } else {
            return json(res, 400, { error: "unsupported_grant_type" });
        }
        json(res, 200, {
            access_token: passes.token({ k: "a", d: grant.d, l: grant.l, exp: nowS() + config.accessTtl }),
            token_type: "bearer",
            expires_in: config.accessTtl,
            refresh_token: passes.token({ k: "r", d: grant.d, l: grant.l, exp: nowS() + config.refreshTtl, jti: crypto.randomUUID() }),
        });
    }

    function sweep() {
        const now = nowS();
        for (const m of [usedCodes, usedRefresh]) for (const [j, exp] of m) if (exp < now) m.delete(j);
    }

    return { authorize, wait, token, sweep };
}
