// Signed passes and tokens, pure functions of LINK_SECRET (nothing is stored):
//   * a TV is whoever holds its key: deviceId = first 24 hex of sha256(key);
//   * a link "Yandex user → TV" is a pass the server signs (HMAC with LINK_SECRET) and the TV keeps; the TV shows its
//     passes on every connect;
//   * «Умный дом» tokens are "v1.<payload>.<mac>", payload = base64url JSON { k: kind, d: deviceId, l: link, exp,
//     jti?, r? }; kinds: "c" authorization code, "a" access token, "r" refresh token.
import crypto from "node:crypto";

export const sha = s => crypto.createHash("sha256").update(s).digest("hex");
const b64 = b => Buffer.from(b).toString("base64url");

/** Constant-time comparison of two strings. */
export function same(a, b) {
    const x = Buffer.from(String(a ?? "")), y = Buffer.from(String(b ?? ""));
    return x.length === y.length && crypto.timingSafeEqual(x, y);
}

export function createPasses(linkSecret) {
    const tokenKey = crypto.createHmac("sha256", linkSecret).update("naki-oauth").digest();
    const mac = body => b64(crypto.createHmac("sha256", tokenKey).update(body).digest());

    const deviceIdOf = key => sha("naki-device:" + key).slice(0, 24);
    const signLink = (user, deviceId) => crypto.createHmac("sha256", linkSecret).update(`${user}|${deviceId}`).digest("hex");
    const validLink = (user, deviceId, sig) => same(signLink(user, deviceId), sig);

    function token(payload) {
        const body = b64(JSON.stringify(payload));
        return `v1.${body}.${mac(body)}`;
    }

    /** The payload of a valid, unexpired token of this kind, or null. */
    function readToken(t, kind) {
        const [v, body, m] = String(t ?? "").split(".");
        if (v !== "v1" || !body || !same(m, mac(body))) return null;
        try {
            const p = JSON.parse(Buffer.from(body, "base64url").toString());
            if (p.k !== kind || (p.exp && p.exp < Date.now() / 1000)) return null;
            return p;
        } catch { return null; }
    }

    return { deviceIdOf, signLink, validLink, token, readToken };
}
