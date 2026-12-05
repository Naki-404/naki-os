// The «Умный дом» sign-in pages: one field for the 6 digits from the TV screen, then "confirm on the TV" while the
// TV asks for OK. No scripts (the CSP forbids them): the waiting page reloads itself with <meta http-equiv=refresh>.

export const esc = s => String(s ?? "").replace(/[&<>"']/g, c => `&#${c.charCodeAt(0)};`);

const PARAMS = ["client_id", "redirect_uri", "state", "scope", "response_type"];

function shell(title, inner, head = "") {
    return `<!doctype html><html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Naki — телевизор</title>${head}
<style>
:root{color-scheme:dark}*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:grid;place-items:center;background:#060607;color:#f2f2f4;
font:400 16px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;padding:24px}
.card{width:100%;max-width:380px;padding:28px;border-radius:16px;border:1px solid transparent;
background:linear-gradient(180deg,#111114,#0d0d0f) padding-box,linear-gradient(180deg,rgba(255,255,255,.11),rgba(255,255,255,.035)) border-box}
.mark{width:40px;height:40px;border-radius:10px;display:grid;place-items:center;font-weight:700;color:#0a0a0c;
background:linear-gradient(180deg,#f6f6f8,#dcdce0)}
h1{font-size:22px;font-weight:600;margin:18px 0 6px}p{margin:0;color:#a7a7af}
.hint{font:13px/1.4 ui-monospace,Consolas,monospace;color:#86868f;margin-top:14px}
input[name=code]{width:100%;margin-top:22px;padding:14px 16px;border-radius:10px;border:1px solid rgba(255,255,255,.11);
background:#17171b;color:#f2f2f4;font:500 30px/1 ui-monospace,Consolas,monospace;letter-spacing:.3em;text-align:center}
input[name=code]:focus{outline:2px solid #f2f2f4;outline-offset:2px}
button,.button{display:block;width:100%;margin-top:14px;height:48px;border:0;border-radius:10px;font:600 16px/48px system-ui,sans-serif;
color:#0a0a0c;background:linear-gradient(180deg,#f6f6f8,#dcdce0);cursor:pointer;text-align:center;text-decoration:none}
.err{margin-top:14px;color:#ff4545}
</style></head><body><main class="card">
<div class="mark">N</div><h1>${esc(title)}</h1>
${inner}
</main></body></html>`;
}

/** The query Yandex opened the page with, as hidden fields or as a URL query. */
const hidden = q => PARAMS.map(k => `<input type="hidden" name="${k}" value="${esc(q[k])}">`).join("");
export const queryOf = q => new URLSearchParams(PARAMS.filter(k => q[k] !== undefined).map(k => [k, String(q[k])])).toString();

export function authorizePage(q, error = "") {
    return shell("Подключить телевизор", `<p>На телевизоре откройте Naki Link и нажмите «Подключить» — появятся 6 цифр. Введите их здесь.</p>
<form method="post" action="/oauth/authorize" autocomplete="off">${hidden(q)}
<input name="code" inputmode="numeric" pattern="[0-9]{3} ?[0-9]{3}" maxlength="7" required autofocus aria-label="Код с экрана телевизора" placeholder="000000">
${error ? `<p class="err" role="alert">${esc(error)}</p>` : ""}
<button type="submit">Подключить</button></form>
<p class="hint">Код действует 10 минут. Телевизор должен быть включён.</p>`);
}

/** Waiting for OK on the TV: the page asks again by itself (the server holds each request up to ~15 s). */
export function waitPage(rid) {
    const next = `/oauth/authorize/wait?rid=${encodeURIComponent(rid)}`;
    return shell("Подтвердите подключение на телевизоре", `<p role="status">На экране телевизора появился вопрос о подключении. Нажмите «ОК» на пульте — эта страница продолжит сама.</p>
<p class="hint">Ждём до 2 минут.</p>
<a class="button" href="${esc(next)}">Я нажал ОК</a>`, `\n<meta http-equiv="refresh" content="1;url=${esc(next)}">`);
}

/** The end of a failed sign-in, with a way back to the code field. */
export function failPage(title, text, q = null) {
    const again = q ? `<a class="button" href="/oauth/authorize?${esc(queryOf(q))}">Ввести новый код</a>` : "";
    return shell(title, `<p class="err" role="alert">${esc(text)}</p>${again}`);
}
