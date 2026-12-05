// The Yandex Smart Home side: what «Дом с Алисой» sees and how its commands become TV commands.
// Protocol: https://yandex.ru/dev/dialogs/smart-home/doc/reference/resources.html
//
// Two devices: «Телевизор» (on/off, volume 0–100, channel = next/previous episode, mute, pause, the source) and
// «Режим кино», a switch for the cinema scene (picture and sound «Кино» plus Kinopoisk; off restores them).

const VERSION = "1.3";

// reportable: the server pushes changes of these to Yandex itself (callback API), when SH_SKILL_ID and SH_OAUTH_TOKEN are set
let reportable = false;
export function setReportable(on) { reportable = !!on; }
const cap = (type, parameters, retrievable = true) => ({ type, retrievable, reportable: reportable && retrievable, ...(parameters ? { parameters } : {}) });

/**
 * Discovery: one device, «Телевизор». Apps, search and the remote's arrows go through the «Наки ТВ» skill; Yandex's
 * TV type has no command for "open an app", so here it is power, volume, mute, pause and the source: the first
 * source is the TV itself (home screen), the second a game console on HDMI («переключи телевизор на второй источник»).
 */
export function devices() {
    return [{
        id: "tv",
        name: "Телевизор",
        description: "Naki Link",
        type: "devices.types.media_device.tv",
        capabilities: [
            cap("devices.capabilities.on_off"),
            cap("devices.capabilities.range", { instance: "volume", random_access: true, range: { min: 0, max: 100, precision: 1 } }),
            // «следующий канал» / «канал назад»: next or previous episode, video or track; there is no channel number
            cap("devices.capabilities.range", { instance: "channel", random_access: false }, false),
            cap("devices.capabilities.toggle", { instance: "mute" }),
            cap("devices.capabilities.toggle", { instance: "pause" }),
            // the TV cannot tell which source is on, so the source is not retrievable
            cap("devices.capabilities.mode", { instance: "input_source", modes: [{ value: "one" }, { value: "two" }] }, false),
        ],
        device_info: { manufacturer: "Naki", model: "Naki Link", sw_version: VERSION },
    }, {
        id: "scene-cinema",
        name: "Режим кино",
        description: "Изображение и звук «Кино», Кинопоиск; выключение возвращает как было",
        type: "devices.types.switch",
        capabilities: [cap("devices.capabilities.on_off")],
        device_info: { manufacturer: "Naki", model: "Naki Link", sw_version: VERSION },
    }];
}

/** State of one device for /query, from the TV's state (pushed, or its answer to "sh_state"). */
export function state(id, s) {
    if (id === "tv") {
        return {
            id,
            capabilities: [
                { type: "devices.capabilities.on_off", state: { instance: "on", value: !!s.on } },
                { type: "devices.capabilities.range", state: { instance: "volume", value: clamp(s.volume) } },
                { type: "devices.capabilities.toggle", state: { instance: "mute", value: !!s.muted } },
                { type: "devices.capabilities.toggle", state: { instance: "pause", value: !!s.paused } },
            ],
        };
    }
    if (id === "scene-cinema") {
        return { id, capabilities: [{ type: "devices.capabilities.on_off", state: { instance: "on", value: s.scene === "cinema" } }] };
    }
    return { id, error_code: "DEVICE_NOT_FOUND", error_message: "Нет такого устройства" };
}

/**
 * What changed on the TV, for the callback to Yandex: «Телевизор» and «Режим кино». A TV that went to sleep is only
 * "off" (its volume is unknown then).
 */
export function report(s) {
    if (!s.on) return [{ id: "tv", capabilities: [{ type: "devices.capabilities.on_off", state: { instance: "on", value: false } }] }];
    return [state("tv", s), state("scene-cinema", s)];
}

/** One capability change → one TV command, or null if it is not ours. */
export function command(id, c) {
    const inst = c?.state?.instance, v = c?.state?.value;
    if (id === "tv") {
        if (c.type === "devices.capabilities.on_off" && inst === "on") return { cmd: v ? "wake" : "tv_off" };
        if (c.type === "devices.capabilities.range" && inst === "volume" && Number.isFinite(v)) {
            return c.state.relative ? { cmd: "volume_rel", delta: Math.max(-100, Math.min(100, Math.round(v))) } : { cmd: "volume_set", level: clamp(v) };
        }
        if (c.type === "devices.capabilities.range" && inst === "channel" && Number.isFinite(v)) {
            if (!c.state.relative || v === 0) return null;
            return { cmd: v > 0 ? "next" : "prev" };
        }
        if (c.type === "devices.capabilities.toggle" && inst === "mute") return { cmd: v ? "mute" : "unmute" };
        if (c.type === "devices.capabilities.toggle" && inst === "pause") return { cmd: v ? "pause" : "resume" };
        if (c.type === "devices.capabilities.mode" && inst === "input_source") {
            if (v === "one") return { cmd: "home" };
            if (v === "two") return { cmd: "input", name: "playstation" };
        }
        return null;
    }
    if (id === "scene-cinema" && c.type === "devices.capabilities.on_off" && inst === "on") {
        return { cmd: "scene", name: v ? "cinema" : "normal" };
    }
    return null;
}

const clamp = v => Math.max(0, Math.min(100, Math.round(Number(v) || 0)));
