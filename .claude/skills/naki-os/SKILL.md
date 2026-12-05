---
name: naki-os
description: Set up a Google TV or Android TV with Naki OS over Wi-Fi ADB — find the TV, pick or build a debloat profile, turn off ads and tracking, install the Naki OS launcher with its theme and remote-button remap, enable AdGuard DNS, verify after a reboot, and roll everything back. Use when the user wants to clean up, debloat, speed up or restyle a TV, remap its remote, or asks about Naki OS.
---

# Naki OS: настройка телевизора

Всё делается через `python naki.py` из корня репозитория. Скрипты в `tools/` и лаунчер в `launcher/`
взяты из CleanYourTV; `naki.py` склеивает их в один сценарий. Отвечай пользователю на его языке.

## Порядок

1. `python naki.py doctor` — что есть на компьютере. Сборке лаунчера нужны JDK 17–22 (с `jlink`) и
   Android SDK `platforms;android-34` + `build-tools;34.0.0`. Нет их — предложи установить
   (спроси перед скачиванием: что, откуда, сколько весит) или работай с `--no-launcher`.
2. `python naki.py setup` — один раз, создаёт `tools/venv`.
3. На ТВ: Настройки → Система → Об устройстве → 7 раз «Сборка» → Для разработчиков → «Отладка по USB».
   На Google TV раздела «Настройки устройства» нет — всё в «Система».
4. `python naki.py scan`, затем `python naki.py probe --tv <ip>`. Попроси пользователя нажать
   «Разрешить» на экране ТВ.
5. `python naki.py match` — какие профили в `examples/` подходят. Если есть `naki-*` под модель — бери его.
   Иначе возьми ближайший список cleanyourtv, сверь с `pm list packages` и **спроси пользователя** про
   всё, чем он может пользоваться: голосовой ассистент, Chromecast, AirPlay, предустановленные стриминги.
   Сохрани выбор как новый профиль `examples/naki-<бренд>-<модель>/` (debloat.txt, privacy.txt, keys.json).
6. `python naki.py install --profile examples/<профиль>` — шаги подтверждаются по одному.
7. Кнопки пульта: `python naki.py keys learn`, затем впиши коды в `keys.json` профиля и
   `python naki.py theme --profile ...`.
8. Перезагрузи ТВ (`tools/tv.py --reboot`), снова открой отладку и проверь `python naki.py status`.
9. Напомни выключить отладку на ТВ, когда всё устроит.

## Правила, которые нельзя нарушать

- **Только отключение** (`pm disable-user`), никогда не удаление. Перед каждым списком — подтверждение.
- **Никогда не коммить `tools/adbkey`** — это ключ, которому доверяет телевизор пользователя. Он в `.gitignore`.
- **Wi-Fi и мастер настройки.** Если `dumpsys wifi` показывает `cname=...setupwraith`, отключение мастера
  сотрёт сеть, и ТВ пропадёт. Сначала пользователь «удаляет» сеть и подключается заново в Настройки → Сеть;
  после этого отладка по сети выключается — попроси включить её снова. `naki.py install` делает это сам.
- **Заставка Google (`dreamx`)** отключается только после того, как заставкой стали часы Naki OS
  (`com.gathin.tvhome/.ClockDream`).
- **TCL и многие другие закрывают порт 5555 после перезагрузки.** Это не поломка: отладку включают заново. На TCL 55C6K порт переживает перезагрузку, если включена «Отладка по USB» (`settings get global adb_enabled` = 1).
- **Нажатия, имитированные через `input keyevent`, обходят помощник кнопок** — переназначение проверяется
  только настоящим пультом. Коды кнопок читаются из `logcat` (`InputReader ... TIDD: keyCode=`).
- Рекламный ID Google и «Использование и диагностика» командой не выключаются — проведи пользователя
  по экрану (Настройки → Конфиденциальность) или открой `am start -a com.google.android.gms.settings.ADS_PRIVACY`.
- DNS AdGuard меняет, кто видит DNS-запросы ТВ, — включай только с согласия пользователя.

## Что где

| Путь | Что это |
|---|---|
| `naki.py` | CLI Naki OS |
| `naki/privacy-google-tv.txt` | общий список приватности для любого Google TV |
| `examples/` | 520+ проверенных списков cleanyourtv и профили `naki-*` |
| `themes/naki-minimal/` | тема: один ряд внизу, 40 обоев, выбор обоев с русскими названиями |
| `launcher/` | лаунчер (Naki OS): имя, надпись над часами, карточка состояния `NakiInfoActivity` |
| `tools/` | tv.py (чистый ADB на Python), disable/restore/theme, recovery-записи |
| `.naki/` | локальное состояние: применённые списки по каждому ТВ (нужны для отката), не в git |
