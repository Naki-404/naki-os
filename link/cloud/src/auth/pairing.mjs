// Pairing: the 6-digit codes the TV shows, the limits on guessing them, and the confirmation on the TV screen.
//
//   * «Подключить» on the TV asks for a code: 6 random digits, 10 minutes, one-time; a new one replaces the TV's old
//     one; at most 100 codes are active at once (more is refused, not looped over).
//   * Guessing: at most 6 wrong codes per 10 minutes from one address or account; more than 30 wrong codes in
//     10 minutes from everyone together and all codes are dropped and pairing is closed for 10 minutes.
//   * A right code does not link yet: the TV asks «… хочет управлять телевизором — ОК?» and the link is made only
//     after OK. No answer in 2 minutes or «Отмена» and the code is gone (it was taken already).
import crypto from "node:crypto";

export const TEXT = {
    locked: "Подключение временно закрыто: было слишком много неверных кодов. Попробуйте через 10 минут.",
    tries: "Слишком много неверных кодов. Попробуйте через 10 минут.",
    full: "Сейчас слишком много кодов подключения. Попробуйте через несколько минут.",
};

const WINDOW_MS = 10 * 60000;

export function createPairing({ maxCodes = 100, codeTtlMs = 10 * 60000, triesPerWho = 6, globalFails = 30, lockMs = 10 * 60000,
    confirmMs = 120000, keepMs = 120000, log = () => {} } = {}) {
    const codes = new Map();      // "725104" → { deviceId, until }
    const tries = new Map();      // who guessed ("ip:…", "user:…") → [timestamps of wrong codes]
    let fails = [];               // every wrong code, from anyone
    let lockedUntil = 0;
    const confirms = new Map();   // rid → a confirmation (see startConfirm)

    const locked = () => lockedUntil > Date.now();

    function sweep() {
        const now = Date.now();
        for (const [c, v] of codes) if (v.until < now) codes.delete(c);
        for (const [w, list] of tries) {
            const recent = list.filter(t => now - t < WINDOW_MS);
            if (recent.length) tries.set(w, recent); else tries.delete(w);
        }
        fails = fails.filter(t => now - t < WINDOW_MS);
        for (const [rid, c] of confirms) if (c.status !== "wait" && c.keepUntil < now) confirms.delete(rid);
    }

    /** A new code for the TV: { code, ttl } or { error } (Russian, for the TV screen). */
    function issue(deviceId) {
        if (locked()) return { error: TEXT.locked };
        for (const [c, v] of codes) if (v.deviceId === deviceId) codes.delete(c);
        sweep();
        if (codes.size >= maxCodes) return { error: TEXT.full };
        for (let i = 0; i < 20; i++) {
            const code = String(crypto.randomInt(100000, 1000000));
            if (codes.has(code)) continue;
            codes.set(code, { deviceId, until: Date.now() + codeTtlMs });
            return { code, ttl: Math.round(codeTtlMs / 1000) };
        }
        return { error: TEXT.full };
    }

    function wrong(who) {
        const now = Date.now();
        tries.set(who, [...(tries.get(who) ?? []).filter(t => now - t < WINDOW_MS), now]);
        fails = [...fails.filter(t => now - t < WINDOW_MS), now];
        if (fails.length > globalFails) {
            log("pairing locked for", Math.round(lockMs / 60000), "min:", fails.length, "wrong codes in 10 min;", codes.size, "codes dropped");
            codes.clear();
            fails = [];
            lockedUntil = now + lockMs;
        }
    }

    /**
     * Takes a code once. who: "ip:…" or "user:…". Returns { deviceId } or { error: "locked" | "tries" | "wrong" }.
     */
    function take(code, who) {
        if (locked()) return { error: "locked" };
        const now = Date.now();
        if ((tries.get(who) ?? []).filter(t => now - t < WINDOW_MS).length >= triesPerWho) return { error: "tries" };
        const key = String(code ?? "");
        const c = /^\d{6}$/.test(key) ? codes.get(key) : null;
        if (!c || c.until < now) {
            wrong(who);
            return { error: "wrong" };
        }
        codes.delete(key);
        return { deviceId: c.deviceId };
    }

    /**
     * A right code waits for OK on the TV. via: "home" | "dialog"; extra: whatever the caller needs later.
     * onSettle(status) runs as soon as the TV answers or the time is up ("ok" | "no" | "expired").
     */
    function startConfirm(deviceId, via, extra = {}, onSettle = null) {
        const rid = crypto.randomUUID();
        let resolve;
        const c = { rid, deviceId, via, extra, status: "wait", until: Date.now() + confirmMs, keepUntil: 0, done: new Promise(r => (resolve = r)) };
        c.settle = status => {
            if (c.status !== "wait") return false;
            c.status = status;
            c.keepUntil = Date.now() + keepMs;
            clearTimeout(c.timer);
            try { onSettle?.(status, c); } catch (e) { log("confirm hook failed:", e.message); }
            resolve(status);
            return true;
        };
        c.timer = setTimeout(() => c.settle("expired"), confirmMs);
        c.timer.unref?.();
        confirms.set(rid, c);
        return c;
    }

    /** The TV's answer; only the TV the code belongs to can give it. */
    function settle(rid, deviceId, ok) {
        const c = confirms.get(String(rid ?? ""));
        if (!c || c.deviceId !== deviceId) return false;
        return c.settle(ok ? "ok" : "no");
    }

    /** Waits up to ms for the TV's answer; the status then (still "wait" if it did not come). */
    async function waitFor(rid, ms) {
        const c = confirms.get(rid);
        if (!c) return "gone";
        if (c.status !== "wait" || ms <= 0) return c.status;
        let timer;
        await Promise.race([c.done, new Promise(r => { timer = setTimeout(r, ms); })]);
        clearTimeout(timer);
        return c.status;
    }

    return {
        issue, take, locked, sweep,
        startConfirm, settle, waitFor,
        confirmation: rid => confirms.get(String(rid ?? "")) ?? null,
        forget: rid => { const c = confirms.get(rid); if (c) { clearTimeout(c.timer); confirms.delete(rid); } },
        codeCount: () => codes.size,
    };
}
