// The Yandex Smart Home side: what «Дом с Алисой» sees and how its commands become TV commands.
// Protocol: https://yandex.ru/dev/dialogs/smart-home/doc/reference/resources.html
//
// Devices: one real "Телевизор" (on/off, volume 0–100, mute, pause) and one switch per installed app
// («Алиса, включи Кинопоиск» opens it, «выключи» pauses and goes home). The TV says which apps it has.

const VERSION = "1.2";

const cap = (type, parameters) => ({ type, retrievable: true, reportable: false, ...(parameters ? { parameters } : {}) });

/** Device list for discovery, from the TV's answer to "sh_devices". */
export function devices(apps) {
    const out = [{
        id: "tv",
        name: "Телевизор",
        description: "Naki Link",
        type: "devices.types.media_device.tv",
        capabilities: [
            cap("devices.capabilities.on_off"),
            cap("devices.capabilities.range", { instance: "volume", random_access: true, range: { min: 0, max: 100, precision: 1 } }),
            cap("devices.capabilities.toggle", { instance: "mute" }),
            cap("devices.capabilities.toggle", { instance: "pause" }),
        ],
        device_info: { manufacturer: "Naki", model: "Naki Link", sw_version: VERSION },
    }];
    for (const a of Array.isArray(apps) ? apps.slice(0, 30) : []) {
        if (!/^app-[A-Za-z0-9-]{1,80}$/.test(String(a.id)) || !a.pkg || !a.name) continue;
        out.push({
            id: a.id,
            name: String(a.name).slice(0, 25),
            description: "Приложение на телевизоре",
            type: "devices.types.switch",
            custom_data: { pkg: String(a.pkg) },
            capabilities: [cap("devices.capabilities.on_off")],
            device_info: { manufacturer: "Naki", model: "Naki Link app", sw_version: VERSION },
        });
    }
    return out;
}

/** State of one device for /query, from the TV's answer to "sh_state". */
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
    const pkg = (s.apps ?? {})[id];
    if (!pkg) return { id, error_code: "DEVICE_NOT_FOUND", error_message: "Нет такого приложения" };
    return { id, capabilities: [{ type: "devices.capabilities.on_off", state: { instance: "on", value: !!s.on && s.front === pkg } }] };
}

/** One capability change → one TV command, or null if it is not ours. */
export function command(id, c, customData) {
    const inst = c?.state?.instance, v = c?.state?.value;
    if (id === "tv") {
        if (c.type === "devices.capabilities.on_off" && inst === "on") return { cmd: v ? "wake" : "tv_off" };
        if (c.type === "devices.capabilities.range" && inst === "volume" && Number.isFinite(v)) {
            return c.state.relative ? { cmd: "volume_rel", delta: Math.round(v) } : { cmd: "volume_set", level: clamp(v) };
        }
        if (c.type === "devices.capabilities.toggle" && inst === "mute") return { cmd: v ? "mute" : "unmute" };
        if (c.type === "devices.capabilities.toggle" && inst === "pause") return { cmd: v ? "pause" : "resume" };
        return null;
    }
    if (c.type === "devices.capabilities.on_off" && inst === "on" && customData?.pkg) {
        return v ? { cmd: "open_app", pkg: String(customData.pkg) } : { cmd: "home" };
    }
    return null;
}

const clamp = v => Math.max(0, Math.min(100, Math.round(Number(v) || 0)));
