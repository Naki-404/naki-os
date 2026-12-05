// What one dialog remembers, and the skill's answer (which carries part of it back to Alice as session_state).

/**
 * Per dialog: titles the model offered (also kept in Alice's session_state, so a server restart does not lose
 * them), the mode ("recs" while «включи второй» means an offered title), what the TV last said is playing, a few
 * turns of history for the model, an answer that missed its turn («ну что»), the last reply. Forgotten after 30 min.
 */
export function createMemory({ ttlMs = 30 * 60000 } = {}) {
    const talks = new Map();   // dialog session id → memory

    function memoryOf(sid, state) {
        let m = talks.get(sid);
        if (!m) {
            const recs = Array.isArray(state?.recs)
                ? state.recs.filter(r => typeof r?.t === "string").slice(0, 5).map(r => ({
                    title: r.t, ...(typeof r.o === "string" ? { original: r.o } : {}), ...(Number(r.y) ? { year: Number(r.y) } : {}) }))
                : [];
            m = { recs, mode: state?.mode === "recs" ? "recs" : "", playing: null, history: [], pending: null, last: null, at: 0 };
            if (Number.isInteger(state?.last) && state.last >= 0 && state.last < recs.length) m.lastRec = state.last;
            if (typeof state?.sr === "string" && state.sr.length <= 60) m.series = state.sr;
            talks.set(sid, m);
        }
        m.at = Date.now();
        return m;
    }

    function sweep() {
        const now = Date.now();
        for (const [s, m] of talks) if (now - m.at > ttlMs) talks.delete(s);
    }

    return { memoryOf, sweep };
}

/** Alice keeps session_state only while every answer returns it (1 KB at most): the offered titles, short. */
export function sessionState(m) {
    return {
        recs: m.recs.map(r => ({ t: r.title.slice(0, 60), ...(r.original ? { o: r.original.slice(0, 40) } : {}), ...(r.year ? { y: r.year } : {}) })),
        mode: m.mode,
        ...(m.lastRec !== undefined ? { last: m.lastRec } : {}),
        ...(m.series ? { sr: m.series } : {}),
    };
}

/**
 * The skill's answer. state: the dialog memory (its session_state goes back to Alice), or, when there is none,
 * Alice's own session_state as it came, so an error does not wipe it.
 */
export function answer(state, text, end = false, tts = text) {
    const out = { version: "1.0", response: { text: text.slice(0, 1024), tts: tts.slice(0, 1024), end_session: end } };
    if (state?.recs) out.session_state = sessionState(state);
    else if (state && typeof state === "object") out.session_state = state;
    return out;
}
