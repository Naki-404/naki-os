// Phrases → TV commands (rules only, no server): prints what everyday phrases become and checks the pairing codes
// and the grammar intents of the skill console.
import { parse } from "./src/nlu/parse.mjs";
import { checker } from "./test-helpers.mjs";

const p = (command, intents) => parse({ request: { command, nlu: { intents: intents ?? {}, entities: [] } } });
const cases = [
  "запусти кинопоиск и найди интерстеллар", "найди котиков на ютубе", "найди дюну", "поставь на паузу", "пауза",
  "продолжи", "возобнови", "перемотай на минуту вперед", "перемотай назад на 30 секунд", "перемотай на 1 час 20 минут",
  "перемотай вперед на две минуты", "отмотай на десять секунд", "громкость 20", "громкость двадцать пять", "сделай громче",
  "тише на 5", "без звука", "включи звук", "следующая серия", "включи третью серию второго сезона друзей", "следующий сезон", "что сейчас идет", "открой ютуб", "включи ютуб музыку",
  "домой", "назад", "выключи телевизор", "включи первое", "хватит", "что ты умеешь", "1 2 3 4 5 6", "код семь два пять один ноль три", "в начало",
];
for (const c of cases) console.log(c.padEnd(42), JSON.stringify(p(c)));

const { check, failed } = checker();
const code = c => { const r = p(c); return r?.cmd === "pair" ? r.code : null; };
check("6 digits said as digits", code("123456") === "123456" && code("123 456") === "123456" && code("1 2 3 4 5 6") === "123456"
    && code("123-456") === "123456", [code("123456"), code("123 456"), code("1 2 3 4 5 6"), code("123-456")].join());
check("6 digits said as number words", code("сто двадцать три четыреста пятьдесят шесть") === "123456"
    && code("семь два пять один ноль три") === "725103" && code("двадцать пять сорок семь девяносто девять") === "254799",
    [code("сто двадцать три четыреста пятьдесят шесть"), code("семь два пять один ноль три"), code("двадцать пять сорок семь девяносто девять")].join());
check("«код …» prefix", code("код 725 103") === "725103" && code("мой код сто двадцать три четыреста пятьдесят шесть") === "123456");
check("other numbers are not a code", code("громкость 20") === null && code("20") === null && code("1234") === null
    && JSON.stringify(p("громкость 20")) === '{"cmd":"volume_set","level":20}');
check("«очисти память» cleans the TV memory", JSON.stringify(p("алиса очисти память телевизора")) === '{"cmd":"memory","clean":true}');
check("«сколько свободной памяти» asks for the status", JSON.stringify(p("сколько свободной памяти")) === '{"cmd":"memory","clean":false}');
check("«освободи оперативку» cleans too", p("освободи оперативку")?.cmd === "memory");
check("«открой аниксарт» opens Anixart", JSON.stringify(p("открой аниксарт")) === '{"cmd":"open_app","pkg":"com.swiftsoft.anixartd","app":"Аниксарт"}');
check("grammar intent: open_app with a known app", JSON.stringify(p("x", { open_app: { slots: { app: { value: "youtube" } } } })) === '{"cmd":"open_app","pkg":"com.google.android.youtube.tv","app":"Ютуб"}');
check("grammar intent: an unknown name does not become a command", p("пауза", { sh_state: { slots: {} } })?.cmd === "pause"
    && p("пауза", { open_app: { slots: { pkg: { value: "com.evil" } } } })?.cmd === "pause");
check("grammar intent: volume_set never NaN", JSON.stringify(p("громкость 30", { volume_set: { slots: { level: { value: "abc" } } } })) === '{"cmd":"volume_set","level":30}'
    && JSON.stringify(p("x", { volume_set: { slots: { level: { value: 25 } } } })) === '{"cmd":"volume_set","level":25}');
check("grammar intent: search needs a query", p("пауза", { search: { slots: {} } })?.cmd === "pause");
console.log(failed() ? `${failed()} failed` : "all passed");
process.exit(failed() ? 1 : 0);
