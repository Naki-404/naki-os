// Logging. Yandex user ids never reach the log: tag() turns any id into a short keyed hash, the same for the same
// id while LINK_SECRET stays, so two lines about one account can still be matched.
import crypto from "node:crypto";

let tagKey = crypto.randomBytes(32);

export function setTagKey(secret) {
    tagKey = crypto.createHmac("sha256", String(secret)).update("naki-log-tag").digest();
}

export function log(...a) { console.log(new Date().toISOString(), ...a); }

/** 8 hex characters standing for an id in the log. */
export const tag = id => crypto.createHmac("sha256", tagKey).update(String(id ?? "")).digest("hex").slice(0, 8);

/**
 * Debugging, off by default: while LOG_PHRASES_UNTIL (an ISO date) is in the future, each dialog turn is logged as
 * the phrase, what the rules made of it, the command sent to the TV with its reply, and Alice's answer.
 * No Yandex ids, no pairing codes. After that date nothing is logged, even if the variable stays.
 */
export function phraseLogOn(env = process.env) {
    const until = Date.parse(env.LOG_PHRASES_UNTIL ?? "");
    return Number.isFinite(until) && Date.now() < until;
}
