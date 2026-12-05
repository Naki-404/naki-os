// One timing line per request, always on, with no phrases and no ids:
//   [t] alice rule=<cmd|ai|none> tv=<ms> tvexec=<ms> ai=<ms> yt=<ms> total=<ms> out=ok|late|offline|think|busy
//   [t] sh <path> caps=N tv=<ms> tvexec=<ms> total=<ms>
// tv = round trips to the TV (summed), tvexec = what the TV itself spent on the last command, "-" when none.

export function createTimer() {
    return { start: Date.now(), rule: "none", tv: null, tvexec: null, ai: null, yt: null, out: "ok" };
}

/** Adds one TV round trip (the gateway's answer) to the timer. */
export function addTv(t, r) {
    if (!t || !r) return;
    if (Number.isFinite(r.rtt)) t.tv = (t.tv ?? 0) + r.rtt;
    if (Number.isFinite(r.ms)) t.tvexec = r.ms;
}

const v = x => (Number.isFinite(x) ? Math.round(x) : "-");

export function aliceLine(t) {
    return `[t] alice rule=${t.rule} tv=${v(t.tv)} tvexec=${v(t.tvexec)} ai=${v(t.ai)} yt=${v(t.yt)} total=${Date.now() - t.start} out=${t.out}`;
}

export function shLine(path, caps, t) {
    return `[t] sh ${path} caps=${caps} tv=${v(t.tv)} tvexec=${v(t.tvexec)} total=${Date.now() - t.start}`;
}
