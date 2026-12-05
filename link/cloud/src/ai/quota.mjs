// Free models have daily quotas: a few questions a minute per person, and a cap for the whole server.

export function createQuota({ perMin = 12, perDay = 800 } = {}) {
    const use = new Map();   // yandex user → [timestamps]
    let day = { day: "", n: 0 };

    /** "" if the user may ask the model now (and counts it), else what to say. */
    function allow(user) {
        const now = Date.now(), today = new Date().toISOString().slice(0, 10);
        const recent = (use.get(user) ?? []).filter(t => now - t < 60000);
        if (recent.length >= perMin) return "Слишком много вопросов подряд. Давайте через минуту.";
        if (day.day !== today) day = { day: today, n: 0 };
        if (day.n >= perDay) return "На сегодня мои бесплатные вопросы закончились. Обычные команды работают.";
        recent.push(now);
        use.set(user, recent);
        day.n++;
        return "";
    }

    function sweep() {
        const now = Date.now();
        for (const [u, list] of use) if (!list.some(t => now - t < 60000)) use.delete(u);
    }

    return { allow, sweep };
}
