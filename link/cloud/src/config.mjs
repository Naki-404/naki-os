// Everything naki-cloud reads from the environment, checked once at startup. loadConfig() never exits: main.mjs
// prints the errors and stops.
//
// Required:  WEBHOOK_SECRET (16+), LINK_SECRET (32+)
// «Умный дом»: OAUTH_CLIENT_SECRET (16+; without it Smart Home is off), OAUTH_CLIENT_ID (naki-tv),
//            SH_SKILL_ID + SH_OAUTH_TOKEN (state callbacks to Yandex), SH_CALLBACK_BASE (tests only)
// Optional:  PORT, WEBHOOK_SECRET_OLD, TRUST_PROXY_HOPS (1), DIALOG_HARD_MS (3600), AI_DAILY_MAX (800),
//            AI_HEDGE_MS (1200, read by ai/providers.mjs), SH_CACHE_MS (10000), LOG_PHRASES_UNTIL (obs/log.mjs),
//            OAUTH_EXTRA_REDIRECTS (tests only: refused when NODE_ENV=production)
// Test knobs (keep the defaults in production): PAIR_CONFIRM_MS, SH_BATCH_MS, SH_OFFLINE_GRACE_MS,
//            TV_SOCKETS_PER_IP, PAIR_CODES_PER_IP, YT_BASE (integrations/youtube.mjs)

/** A number from the environment within [lo, hi], or the default. */
function num(env, name, def, lo, hi) {
    const raw = env[name];
    if (raw === undefined || raw === "") return def;
    const v = Number(raw);
    return Number.isFinite(v) && v >= lo && v <= hi ? v : def;
}

export function loadConfig(env = process.env) {
    const errors = [], warnings = [];
    const webhookSecret = env.WEBHOOK_SECRET ?? "";
    const linkSecret = env.LINK_SECRET ?? "";
    if (webhookSecret.length < 16 || linkSecret.length < 32) errors.push("WEBHOOK_SECRET (16+) and LINK_SECRET (32+) must be set");

    const production = env.NODE_ENV === "production";
    const extraRedirects = (env.OAUTH_EXTRA_REDIRECTS ?? "").split(",").map(s => s.trim()).filter(Boolean);
    if (production && extraRedirects.length) errors.push("OAUTH_EXTRA_REDIRECTS is for tests only: remove it when NODE_ENV=production");

    const clientSecret = env.OAUTH_CLIENT_SECRET ?? "";
    const smartHome = clientSecret.length >= 16;
    if (!smartHome) warnings.push("OAUTH_CLIENT_SECRET (16+) not set: «Умный дом» is off");
    const shSkillId = env.SH_SKILL_ID ?? "";
    const shToken = env.SH_OAUTH_TOKEN ?? "";

    const config = {
        port: num(env, "PORT", 8080, 0, 65535),
        production,
        test: env.NODE_ENV === "test",
        webhookSecret,
        // Changing the secret: the new one in WEBHOOK_SECRET, the old one here; the old path keeps working until the
        // skill's webhook URL in the Yandex console is changed, then WEBHOOK_SECRET_OLD is removed.
        webhookSecretOld: (env.WEBHOOK_SECRET_OLD ?? "").length >= 16 ? env.WEBHOOK_SECRET_OLD : "",
        linkSecret,
        clientId: env.OAUTH_CLIENT_ID ?? "naki-tv",
        clientSecret,
        // where Yandex's account linking returns; more only in tests
        redirects: ["https://social.yandex.net/broker/redirect", "https://social.yandex.ru/broker/redirect", ...extraRedirects],
        smartHome,
        // «Умный дом» callbacks (state changes reach the Дом app at once): the skill's id and an OAuth token from Yandex
        callbacks: smartHome && /^[0-9a-f-]{36}$/i.test(shSkillId) && shToken.length >= 20,
        shSkillId,
        shToken,
        callbackBase: (env.SH_CALLBACK_BASE ?? "https://dialogs.yandex.net").replace(/\/+$/, ""),

        // which X-Forwarded-For entry is the client: the last one (Heroku's router appends the real address)
        trustProxyHops: num(env, "TRUST_PROXY_HOPS", 1, 0, 10),

        replyWaitMs: 1600,                                     // the TV's own answer; past this the skill says "sent"
        dialogBudgetMs: 3300,                                  // what a dialog turn plans with
        dialogHardMs: num(env, "DIALOG_HARD_MS", 3600, 500, 4400),   // Alice waits 4.5 s: the watchdog answers by then
        aiJobMs: 12000,                                        // a model answer that missed its turn is kept this long
        aiPerMin: 12,
        aiPerDay: num(env, "AI_DAILY_MAX", 800, 0, 1e7),

        shWaitMs: 2500,                                        // Smart Home requests are a little more patient
        shCacheMs: num(env, "SH_CACHE_MS", 10000, 0, 3600000), // /query answers from the TV's pushed state this fresh
        shBatchMs: num(env, "SH_BATCH_MS", 1000, 0, 60000),    // state callbacks: changes per user gathered this long
        offlineGraceMs: num(env, "SH_OFFLINE_GRACE_MS", 90000, 0, 3600000),   // a lost socket is "off" after this

        ratePerMin: 30,                                        // commands per TV
        accessTtl: 30 * 24 * 3600,                             // seconds; Yandex refreshes with the refresh token
        refreshTtl: 90 * 24 * 3600,

        pingMs: 15000,                                         // server → TV pings (Heroku drops 55 s of silence)
        suspectMs: 35000,                                      // silent this long: ping before a command
        deadMs: 50000,                                         // silent this long: closed
        pongWaitMs: 400,
        confirmMs: num(env, "PAIR_CONFIRM_MS", 120000, 500, 600000),   // a new link waits this long for OK on the TV
        maxCodes: 100,
        socketsPerIp: num(env, "TV_SOCKETS_PER_IP", 5, 1, 10000),
        pairCodesPerIp: num(env, "PAIR_CODES_PER_IP", 20, 1, 100000),   // per 10 minutes
    };
    return { config, errors, warnings };
}
