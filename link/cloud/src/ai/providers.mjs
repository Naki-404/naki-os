// Free language models behind one call: complete({ system, messages, deadline }) → { text, provider } | null.
//
// Every provider here speaks the OpenAI chat-completions protocol, so one fetch covers them all. They are asked in
// order, hedged: the first starts at once, the next one after AI_HEDGE_MS (1200 ms) or as soon as a running one
// fails (429 = free quota spent, 5xx, timeout); at most two run at a time. The first valid answer wins and the
// others are cancelled. A provider that said no rests for a while. A provider is on only if its key is set:
//
//   GROQ_API_KEY        console.groq.com     no card, works from Kazakhstan; first choice (≈0.5–1.5 s).
//                       Two models with separate free quotas (about 30 per minute and 1000 per day each).
//   GEMINI_API_KEY      aistudio.google.com  no card; slower (Gemini 3+ always reasons a little); free-tier
//                       prompts may be used by Google for training
//   OPENROUTER_API_KEY  openrouter.ai        ":free" models, 50 requests a day
//   AI_API_KEY + AI_BASE_URL + AI_MODEL     any other OpenAI-compatible endpoint (also used by the tests).
//                       Asked first when set. AI_MODEL may list several models, comma separated: each is tried
//                       in turn ("glm-5.3-flash,gpt-5-6-luna").
//
// <NAME>_MODEL overrides a provider's model. Keys never leave this module: not logged, not echoed.
// What is sent: the system prompt and what the user said (plus titles from the conversation) — no Yandex ids.
import { warm as warmOrigin } from "../integrations/http-client.mjs";

function providersOf(env) {
    const customBase = (env.AI_BASE_URL || "").replace(/\/+$/, "");
    return [
        ...(env.AI_MODEL || "").split(",").map(m => m.trim()).filter(Boolean)
            .map(model => ({ name: `custom:${model}`, key: env.AI_API_KEY, base: customBase, model })),
        { name: "groq", key: env.GROQ_API_KEY, base: "https://api.groq.com/openai/v1", model: env.GROQ_MODEL || "llama-3.3-70b-versatile" },
        {
            name: "groq-oss", key: env.GROQ_API_KEY, base: "https://api.groq.com/openai/v1", model: env.GROQ_MODEL_2 || "openai/gpt-oss-120b",
            extra: { reasoning_effort: "low" },   // a reasoning model: keep the thinking short, the skill has seconds
        },
        {
            name: "gemini", key: env.GEMINI_API_KEY, base: "https://generativelanguage.googleapis.com/v1beta/openai",
            model: env.GEMINI_MODEL || "gemini-3.5-flash-lite", extra: { reasoning_effort: "low" }, plainJson: true,
        },
        { name: "openrouter", key: env.OPENROUTER_API_KEY, base: "https://openrouter.ai/api/v1", model: env.OPENROUTER_MODEL || "google/gemma-4-31b-it:free" },
    ].filter(p => p.key && p.base && p.model);
}

function log(...a) { console.log(new Date().toISOString(), "[ai]", ...a); }

/** How long to leave a provider alone after it said no. */
function restFor(status, retryAfter) {
    const s = Number(retryAfter);
    if (Number.isFinite(s) && s > 0) return Math.min(s, 3600) * 1000;
    // bad key, region, or billing (402: prepaid credits spent): no point asking every turn
    if (status === 401 || status === 402 || status === 403) return 30 * 60000;
    if (status === 429) return 60000;
    return 20000;
}

/** A set of providers from the environment. fetch is looked up on every call unless given (tests replace it). */
export function createAi({ env = process.env, fetch: fetchImpl = null } = {}) {
    const providers = providersOf(env);
    const resting = new Map();    // provider name → until (ms)
    const hedgeEnv = Number(env.AI_HEDGE_MS);
    const hedgeDefault = env.AI_HEDGE_MS && Number.isFinite(hedgeEnv) && hedgeEnv >= 0 ? hedgeEnv : 1200;
    const doFetch = (...a) => (fetchImpl ?? globalThis.fetch)(...a);

    /** One provider, once (plus a retry without response_format): the text, or null. */
    async function attempt(p, req, deadline, race) {
        const started = Date.now();
        const ctrl = new AbortController();
        race.controllers.add(ctrl);
        const timer = setTimeout(() => ctrl.abort(new DOMException("timeout", "TimeoutError")), Math.max(1, deadline - Date.now()));
        try {
            for (let tries = 0; tries < 2; tries++) {
                const res = await doFetch(p.base + "/chat/completions", {
                    method: "POST",
                    headers: { authorization: `Bearer ${p.key}`, "content-type": "application/json" },
                    body: JSON.stringify({
                        model: p.model,
                        messages: [{ role: "system", content: req.system }, ...req.messages],
                        temperature: req.temperature,
                        max_tokens: req.maxTokens,
                        // json_object is not confirmed on Gemini's compatibility layer: there the prompt alone asks for JSON
                        ...(req.json && !p.plainJson ? { response_format: { type: "json_object" } } : {}),
                        ...p.extra,
                    }),
                    signal: ctrl.signal,
                });
                // a model behind a proxy may not take response_format: ask again with the prompt alone, then remember
                if (res.status === 400 && req.json && !p.plainJson) {
                    p.plainJson = true;
                    log(p.name, "HTTP 400 with response_format — retrying without it");
                    continue;
                }
                if (!res.ok) {
                    resting.set(p.name, Date.now() + restFor(res.status, res.headers.get("retry-after")));
                    log(p.name, "HTTP", res.status, "— resting");
                    return null;
                }
                const body = await res.json();
                const text = body?.choices?.[0]?.message?.content;
                if (typeof text !== "string" || !text.trim()) { log(p.name, "empty answer"); return null; }
                if (!race.settled) log(p.name, "ok", Date.now() - started, "ms");
                return text;
            }
            return null;
        } catch (e) {
            if (race.settled) return null;   // another provider answered first: cancelled, not a failure
            const timeout = e?.name === "TimeoutError" || ctrl.signal.reason?.name === "TimeoutError";
            if (timeout) resting.set(p.name, Date.now() + 15000);
            log(p.name, timeout ? `timeout after ${Date.now() - started} ms` : `failed: ${e?.message ?? e}`);
            return null;
        } finally {
            clearTimeout(timer);
            race.controllers.delete(ctrl);
        }
    }

    /**
     * Asks the providers, hedged, until one answers or the deadline (epoch ms) comes.
     * json: ask for a JSON object (response_format json_object where the provider supports it).
     * hedgeMs: how long a running provider has alone before the next one starts too.
     */
    function complete({ system, messages, json = true, maxTokens = 400, temperature = 0.3, deadline, hedgeMs = hedgeDefault }) {
        const queue = providers.filter(p => (resting.get(p.name) ?? 0) <= Date.now());
        const req = { system, messages, json, maxTokens, temperature };
        return new Promise(resolve => {
            const race = { settled: false, controllers: new Set() };
            let running = 0, next = 0, hedge = null;
            const finish = v => {
                if (race.settled) return;
                race.settled = true;
                clearTimeout(hedge);
                for (const c of race.controllers) c.abort();
                resolve(v);
            };
            const launch = () => {
                clearTimeout(hedge);
                if (race.settled) return;
                if (next >= queue.length || deadline - Date.now() < 350) {
                    if (running === 0) finish(null);
                    return;
                }
                const p = queue[next++];
                running++;
                attempt(p, req, deadline, race).then(text => {
                    running--;
                    if (text !== null) finish({ text, provider: p.name });
                    else launch();   // failed: the next one starts now
                });
                if (running < 2 && next < queue.length) hedge = setTimeout(launch, Math.max(0, hedgeMs));
            };
            launch();
        });
    }

    /** Opens the connection to the first provider ahead of time (TLS takes a round trip or two). */
    function warm() {
        if (providers[0]) warmOrigin(providers[0].base);
    }

    return {
        complete,
        warm,
        enabled: () => providers.length > 0,
        names: () => providers.map(p => p.name),
    };
}

/** The first JSON object in a model's answer (some wrap it in ```json fences or add a sentence). */
export function jsonOf(text) {
    if (typeof text !== "string") return null;
    const s = text.indexOf("{"), e = text.lastIndexOf("}");
    if (s < 0 || e <= s) return null;
    try {
        const v = JSON.parse(text.slice(s, e + 1));
        return v && typeof v === "object" && !Array.isArray(v) ? v : null;
    } catch { return null; }
}

const ai = createAi();
export const complete = ai.complete;
export const warm = ai.warm;
export const enabled = ai.enabled;
export const names = ai.names;
