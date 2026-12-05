// The «Наки ТВ» webhook: one Alice request → one answer, always in time.
//
// Alice waits 4.5 s for the whole round trip (Heroku US ↔ Yandex included). The dialog plans with 3.3 s
// (DIALOG_BUDGET); a watchdog answers at DIALOG_HARD_MS (3.6 s) whatever the dialog is still doing: «Думаю…» while
// the model thinks (its answer waits for «ну что»), else «Отправила на телевизор.». Either way session_state goes
// back. The same message_id again (a retry) gets the same answer, not a second command.
import { answer } from "./memory.mjs";
import { SENT, THINK, FAILED } from "./texts.mjs";
import { createTimer, aliceLine } from "../../obs/timing.mjs";
import { phraseLogOn } from "../../obs/log.mjs";

export function createAliceHandler({ config, memory, dialog, warmup = () => {}, log }) {
    /** The phrase log line (only while LOG_PHRASES_UNTIL is in the future): no Yandex ids, no pairing codes. */
    function tracePhrase(turn, reply) {
        const tr = turn.trace;
        if (tr.parsed === "pair") return;
        log("[phrase]", JSON.stringify(String(turn.req?.request?.original_utterance ?? turn.req?.request?.command ?? "").slice(0, 200)),
            "rules:", tr.parsed ?? "—",
            ...(tr.model ? ["model:", tr.model] : []),
            ...(tr.tv ? ["tv:", tr.tv] : []),
            "→", JSON.stringify(String(reply?.response?.text ?? "").slice(0, 200)), `${Date.now() - turn.timer.start} ms`);
    }

    return async function handle(body) {
        const timer = createTimer();
        if (!body || typeof body !== "object") {
            timer.out = "error";
            log(aliceLine(timer));
            return answer(null, FAILED);
        }
        if (body.request?.original_utterance === "ping") return answer(null, "ok", true);   // Yandex's health check: no TV, no model
        const user = body.session?.user?.user_id ?? body.session?.application?.application_id;
        if (!user) return answer(body.state?.session, "Не получилось понять, кто говорит.", true);
        const mem = memory.memoryOf(String(body.session?.session_id ?? user), body.state?.session);
        const msgId = body.session?.message_id;
        if (msgId !== undefined && mem.last?.id === msgId) return mem.last.reply;
        if (body.session?.new) warmup();

        const turn = {
            req: body, user, mem, deviceId: null,
            deadline: timer.start + config.dialogBudgetMs,
            oneShot: Boolean(body.session?.new && body.request?.command),   // «Алиса, попроси Наки …»
            trace: {}, timer, thinking: false, sent: false, expired: false,
        };
        const work = dialog.dialog(turn).catch(e => {
            log("alice error", e.message);
            timer.out = "error";
            return answer(mem, FAILED);
        });
        let guard;
        const watchdog = new Promise(resolve => {
            guard = setTimeout(() => {
                turn.expired = true;
                timer.out = turn.thinking ? "think" : "late";
                resolve(turn.thinking ? answer(mem, THINK) : answer(mem, SENT, turn.oneShot));
            }, Math.max(0, timer.start + config.dialogHardMs - Date.now()));
        });
        const reply = Promise.race([work, watchdog]).finally(() => clearTimeout(guard));
        if (msgId !== undefined) mem.last = { id: msgId, reply };
        const r = await reply;
        log(aliceLine(timer));
        if (phraseLogOn()) tracePhrase(turn, r);
        return r;
    };
}
