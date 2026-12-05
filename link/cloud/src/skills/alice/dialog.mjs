// One turn of «Наки ТВ»: rules first (nlu/parse.mjs), the offered titles, then the model (ai/brain.mjs) for what
// the rules did not get. A turn is { req, user, mem, deadline, oneShot, trace, timer, thinking, sent, expired }:
// everything a turn learns is kept there, the request itself is never changed.
import { parse, APPS } from "../../nlu/parse.mjs";
import { TEXT as PAIR_TEXT } from "../../auth/pairing.mjs";
import { addTv } from "../../obs/timing.mjs";
import { answer } from "./memory.mjs";
import { HELP, HELP_AI, ORD, SENT, THINK, OFFLINE, ASLEEP, NOT_LINKED, PAIR } from "./texts.mjs";

const sleep = ms => new Promise(r => setTimeout(r, ms));
const remember = (m, role, content) => { m.history.push({ role, content: String(content).slice(0, 400) }); m.history = m.history.slice(-6); };
/** «ну что», «готово», «дальше»: the user is asking for the answer that was not ready. */
const WAITING = /^(?:ну\s+)?(?:что|и что|что там|как там|готово|дальше|давай|говори|слушаю|ну|какие|что придумала|придумала)$/;
/** «готово», «нажал», «ок»: said after pressing OK on the TV for a new link. */
const CONFIRMED = /^(?:ок|окей|да|все|всё|есть)$|(?:^|\s)(?:готово|подтвердил\S*|нажал\S*|сделал\S*|сделано|подключил\S*)(?:\s|$)/;
/** Commands that put a new list on the screen: «второй» then means it, not the offered titles. */
const NEW_LIST = ["search", "watch", "press", "open_app", "pick", "play_first", "episode", "resume_last", "yt_latest"];

export function createDialog({ config, gateway, pairing, brain, youtube, quota, log, tag }) {
    const linkWaits = new Map();   // yandex user → the confirmation of a code said to the skill

    const say = (turn, text, end = false, tts = text) => answer(turn.mem, text, end, tts);
    /** Time for a poll of the TV (screen, what is on) that still leaves `reserve` ms of the turn. */
    const pollBudget = (turn, ms, reserve = 2000) => Math.max(0, Math.min(ms, turn.deadline - Date.now() - reserve));

    async function tv(turn, command, opts) {
        const r = await gateway.send(turn.deviceId, command, opts);
        addTv(turn.timer, r);
        return r;
    }

    /**
     * Sends one command and says what the TV answered. rescue: called instead when the TV did not see the button
     * it was asked to press («Не вижу на экране …») — the model then gets a look at the screen (time is kept for it).
     */
    async function sendToTv(turn, command, rescue = null) {
        const { mem } = turn;
        if (NEW_LIST.includes(command.cmd)) mem.mode = "";
        // a channel's newest video: found here (YouTube search + the channel's feed), then the TV opens it by its id
        if (command.cmd === "yt_latest") {
            const started = Date.now();
            const v = await youtube.latestVideo(command.channel, turn.deadline - 900).catch(() => null);
            turn.timer.yt = Date.now() - started;
            turn.trace.tv = `yt ${JSON.stringify(command.channel)} → ${v ? v.video : "none"}`;
            command = v ? { cmd: "yt_video", video: v.video, title: v.title, channel: v.channel }
                : { cmd: "search", query: command.channel, pkg: APPS.find(a => a.key === "youtube").pkg };
        }
        // «вторую серию» right after «включи Друзья»: the series asked for last, if the TV has none playing
        if (command.cmd === "episode") {
            if (command.title) mem.series = command.title.slice(0, 60);
            else if (mem.series) command = { ...command, last: mem.series };
        }
        // no floor: with no time left the command still goes, and the answer is "sent"
        const budgetMs = Math.max(0, Math.min(config.replyWaitMs, turn.deadline - Date.now() - (rescue ? 1700 : 0)));
        turn.sent = true;
        const r = await tv(turn, { ...command, via: "dialog" }, { budgetMs });
        turn.timer.out = r.status === "ok" || r.status === "no" ? "ok" : r.status;
        const said = `${JSON.stringify(command)} = ${r.offline ? "offline" : r.late ? "late" : `${r.ok ? "ok" : "no"} ${JSON.stringify(r.say ?? "")}`}`;
        turn.trace.tv = turn.trace.tv ? `${turn.trace.tv}; ${said}` : said;
        if (rescue && r.ok === false && /^Не вижу на экране/.test(r.say ?? "")) return rescue();
        if (r.data?.title) mem.playing = { title: String(r.data.title).slice(0, 120), at: Date.now() };
        if (r.offline) return say(turn, r.asleep ? ASLEEP : OFFLINE, turn.oneShot);
        if (r.late) return say(turn, SENT, turn.oneShot);
        return say(turn, r.say || (r.ok ? "Готово." : "Не получилось."), turn.oneShot);
    }

    /** What the model said, turned into the skill's answer (and a TV command if it was one). */
    async function useThought(turn, phrase, th) {
        const { mem } = turn;
        turn.trace.model = th ? (th.type === "command" ? JSON.stringify(th.command) : th.type) : "no answer";
        if (!th) return say(turn, "Не получилось разобрать. Скажите иначе или «что ты умеешь».");
        if (th.type === "unknown") return say(turn, "Такое я не умею. Скажите «что ты умеешь», чтобы услышать примеры.");
        remember(mem, "user", phrase);
        if (th.type === "answer") {
            remember(mem, "assistant", th.say);
            return say(turn, th.say);
        }
        if (th.type === "recommend") {
            mem.recs = th.items;
            mem.mode = "recs";
            mem.lastRec = undefined;
            const line = r => `${r.title}${r.year ? ` (${r.year})` : ""}${r.note ? ` — ${r.note}` : ""}`;
            const intro = th.intro || "Вот что можно посмотреть.";
            const tail = th.items.length > 1 ? "Скажите «включи второй» или название — найду в Кинопоиске." : "Скажите «включи его» — найду в Кинопоиске.";
            remember(mem, "assistant", "Предложила: " + th.items.map(line).join("; "));
            return say(turn,
                [intro, ...th.items.map((r, i) => `${i + 1}. ${line(r)}`), tail].join("\n"),
                false,
                [intro, ...th.items.map((r, i) => `${ORD[i]}: ${line(r).replace(/[()]/g, "")}.`), tail].join(" sil <[200]> "));
        }
        remember(mem, "assistant", JSON.stringify(th.command));
        return sendToTv(turn, th.command);
    }

    /**
     * Asks the model and waits while the turn allows; a slower answer is kept for the next «ну что».
     * One question at a time per dialog; what is sent: the phrase, offered titles, what is on, a few turns,
     * and (for phrases the rules did not get) the labels visible on the TV screen, as separate untrusted data.
     */
    async function askModel(turn, phrase, hint, screen = null) {
        const { mem } = turn;
        turn.timer.rule = "ai";
        const busy = quota.allow(turn.user);
        if (busy) return say(turn, busy);
        const ctx = {
            recs: mem.recs,
            playing: mem.playing && Date.now() - mem.playing.at < 30 * 60000 ? mem.playing.title : null,
            history: mem.history,
            hint,
            screen,
        };
        const started = Date.now();
        const job = { phrase, oneShot: turn.oneShot, done: false, result: null, at: started };
        job.promise = brain.think(phrase, ctx, started + config.aiJobMs, { maxTokens: hint.startsWith("recommend") ? 450 : 300 })
            .catch(() => null)
            .then(th => { job.done = true; job.result = th; return th; });
        // kept from the start: if the turn ends first (the watchdog included), «ну что» picks the answer up
        mem.pending = job;
        turn.thinking = true;
        await Promise.race([job.promise, sleep(Math.max(0, turn.deadline - 700 - Date.now()))]);
        turn.timer.ai = Date.now() - started;
        if (job.done && !turn.expired) {
            turn.thinking = false;
            mem.pending = null;
            return useThought(turn, phrase, job.result);
        }
        turn.timer.out = "think";
        return say(turn, THINK);
    }

    /** A code said to the skill: the TV asks for OK, the link is made when it comes. */
    function pair(turn, code) {
        const { user } = turn;
        const r = pairing.take(code, "user:" + user);
        if (r.error === "locked") return say(turn, PAIR_TEXT.locked);
        if (r.error === "tries") return say(turn, PAIR.tries);
        if (r.error) return say(turn, PAIR.wrong);
        const c = pairing.startConfirm(r.deviceId, "dialog", {}, status => {
            if (status === "ok") gateway.link(user, r.deviceId, "dialog");
            else log("pairing", status, "on the TV", r.deviceId, "(dialog)");
        });
        if (!gateway.requestConfirm(r.deviceId, c.rid, "dialog")) {
            pairing.forget(c.rid);
            return say(turn, PAIR.offline);
        }
        linkWaits.set(user, c);
        return say(turn, PAIR.confirm);
    }

    async function dialog(turn) {
        const { req, user, mem } = turn;
        const parsed = parse(req);
        turn.timer.rule = parsed?.cmd ?? "none";
        turn.trace.parsed = parsed?.cmd === "pair" ? "pair" : parsed ? JSON.stringify(parsed) : null;
        const phrase = String(req?.request?.command ?? "").toLowerCase().replace(/ё/g, "е").replace(/^(алиса|наки тв|наки)\s+/, "").trim();

        if (parsed?.cmd === "pair") return pair(turn, parsed.code);

        // a code was said earlier: has the TV said OK?
        const waiting = linkWaits.get(user);
        if (waiting) {
            if (waiting.status === "wait" && !gateway.linkOf(user)) {
                await pairing.waitFor(waiting.rid, pollBudget(turn, 1500, 500));
                if (waiting.status === "wait") return say(turn, PAIR.waiting);
            }
            if (waiting.status !== "wait") {
                linkWaits.delete(user);
                if (waiting.status !== "ok") return say(turn, PAIR.declined);
                // «готово» after OK: say so; anything else is already a command for the linked TV
                if (["hello", "nav"].includes(parsed?.cmd) || CONFIRMED.test(phrase)) return say(turn, PAIR.done);
            }
        }

        const deviceId = turn.deviceId = gateway.linkOf(user);
        if (!deviceId) return say(turn, NOT_LINKED);
        if (parsed?.cmd === "hello") return say(turn, "Слушаю. Что сделать с телевизором?");
        if (parsed?.cmd === "exit") {
            // whatever the TV is still doing for this conversation (typing a search, walking to an episode) stops too
            gateway.send(deviceId, { cmd: "cancel", via: "dialog" }, { budgetMs: 300, counted: false }).catch(() => {});
            return say(turn, "Хорошо, до встречи.", true);
        }
        if (parsed?.cmd === "unlink_me") {
            // only this Yandex account: the TV drops its pass for it, «Дом с Алисой» and other accounts stay
            gateway.unlink(user);
            log("unlinked dialog", tag(user));
            return say(turn, "Телевизор отвязан от вашего аккаунта. Подключить снова — кодом из Naki Link.", true);
        }
        if (parsed?.cmd === "help") return say(turn, brain.enabled() ? HELP + HELP_AI : HELP);
        if (parsed?.cmd === "nolike") return say(turn, "Лайк голосом поставить не могу: Ютуб на телевизоре не показывает свои кнопки другим приложениям.");

        // the model's answer that missed the previous turn
        if (mem.pending) {
            const job = mem.pending;
            if (WAITING.test(phrase) && Date.now() - job.at < config.aiJobMs + 30000) {
                turn.timer.rule = "ai";
                if (!job.done) {
                    turn.thinking = true;
                    await Promise.race([job.promise, sleep(Math.max(0, turn.deadline - 700 - Date.now()))]);
                }
                if (!job.done || turn.expired) { turn.timer.out = "think"; return say(turn, "Ещё думаю. Спросите через секунду."); }
                turn.thinking = false;
                mem.pending = null;
                turn.oneShot = job.oneShot;
                return useThought(turn, job.phrase, job.result);
            }
            mem.pending = null;   // the user moved on
        }

        // the offered titles: «включи второй», «включи его», «давай Дюну», then «следующий фильм»
        const watchRec = i => {
            const rec = mem.recs[i];
            mem.lastRec = i;
            remember(mem, "user", phrase);
            turn.oneShot = false;
            return sendToTv(turn, { cmd: "watch", title: rec.title, ...(rec.original ? { alt: rec.original } : {}) });
        };
        if (mem.recs.length) {
            // «следующий фильм», «другой вариант» after one of them was opened: the next one on the list
            if (mem.lastRec !== undefined && /^(?:(?:включи|давай|открой|покажи)\s+)?(?:следующ|друг)\S*\s+(?:фильм|сериал|вариант|мульт\S*|из списка)$/.test(phrase)) {
                if (mem.lastRec + 1 < mem.recs.length) return watchRec(mem.lastRec + 1);
                return say(turn, "Это был последний из предложенных. Скажите «посоветуй ещё».");
            }
            if (["press", "search", "watch"].includes(parsed?.cmd)) {
                const rec = brain.recByName(parsed.text ?? parsed.query ?? parsed.title, mem.recs);
                if (rec) return watchRec(mem.recs.indexOf(rec));
            }
        }
        if (mem.mode === "recs" && mem.recs.length) {
            let i = -1;
            const alone = phrase.match(/^(?:а\s+|давай\s+|номер\s+)?(перв|втор|трет|четв[её]рт|пят)\S*(?:\s+(?:фильм|сериал|вариант))?$/);
            if (alone) i = { перв: 0, втор: 1, трет: 2, четверт: 3, четвёрт: 3, пят: 4 }[alone[1]];
            else if (parsed?.cmd === "pick") i = parsed.n - 1;
            else if (/(?:^|\s)последн/.test(phrase)) i = mem.recs.length - 1;
            else if (parsed?.cmd === "play_first" && (/(?:^|\s)перв/.test(phrase) || mem.recs.length === 1)) i = 0;
            else if (parsed?.cmd === "play_first") {
                return say(turn, "Какой из них: " + mem.recs.map((r, n) => `${ORD[n].toLowerCase()} — ${r.title}`).join(", ") + "?");
            }
            if (i >= 0 && i < mem.recs.length) return watchRec(i);
            if (parsed?.cmd === "pick") return say(turn, `Я предложила ${mem.recs.length}. Скажите номер от одного до ${mem.recs.length} или название.`);
        }

        // «что идёт»: the state the TV pushed, if it is fresh
        if (parsed?.cmd === "what_playing") {
            const s = gateway.stateOf(deviceId, config.shCacheMs);
            if (s && s.on !== false && s.title) {
                mem.playing = { title: s.title.slice(0, 120), at: Date.now() };
                return say(turn, `Сейчас идёт: ${s.title}.`);
            }
        }

        if (brain.enabled()) {
            if (brain.RECOMMEND.test(phrase) || (mem.recs.length && brain.MORE.test(phrase)))
                return askModel(turn, phrase, "recommend: the user wants something to watch");
            if (brain.QUESTION.test(phrase)) {
                // «кто там играет?» is about what is on: the pushed state, else ask the TV (quick), then the model knows the title
                if (!mem.playing || Date.now() - mem.playing.at > 120000) {
                    const s = gateway.stateOf(deviceId, config.shCacheMs);
                    if (s?.title) mem.playing = { title: s.title.slice(0, 120), at: Date.now() };
                    else if (pollBudget(turn, 700) > 0) {
                        const r = await tv(turn, { cmd: "what_playing", via: "dialog" }, { budgetMs: pollBudget(turn, 700), counted: false });
                        if (r.data?.title) mem.playing = { title: String(r.data.title).slice(0, 120), at: Date.now() };
                    }
                }
                return askModel(turn, phrase, "question: answer briefly");
            }
            if (!parsed) {
                // what is on the screen, so the model can name a real button («нажми на кнопку с сердечком»)
                const s = pollBudget(turn, 600) > 0
                    ? await tv(turn, { cmd: "screen", via: "dialog" }, { budgetMs: pollBudget(turn, 600), counted: false }) : {};
                return askModel(turn, phrase, "", s.data);
            }
        }
        if (!parsed) return say(turn, "Не поняла команду. Скажите «что ты умеешь», чтобы услышать примеры.");
        // «нажми на кнопку с сердечком»: if the TV sees no such label, the model reads the screen and picks the button
        const rescue = parsed.cmd === "press" && brain.enabled() ? async () => {
            const s = pollBudget(turn, 500, 1500) > 0
                ? await tv(turn, { cmd: "screen", via: "dialog" }, { budgetMs: pollBudget(turn, 500, 1500), counted: false }) : {};
            return askModel(turn, phrase,
                `The TV found no button labelled «${parsed.text}». Choose the label from "On screen" that the user means (press), another command, or unknown.`,
                s.data);
        } : null;
        return sendToTv(turn, parsed, rescue);
    }

    function sweep() {
        const now = Date.now();
        for (const [u, c] of linkWaits) if (c.status !== "wait" && c.keepUntil < now) linkWaits.delete(u);
    }

    return { dialog, sweep };
}
