# Naki OS

Настройка Google TV / Android TV по Wi-Fi ADB: без рекламы и слежки, с лаунчером Naki OS.
Порядок работы и правила безопасности — в скилле `.claude/skills/naki-os/SKILL.md`; читай его перед любым
действием с телевизором. Точка входа — `python naki.py`.

- Никогда не коммить `tools/adbkey`, `tools/venv`, `.naki/`, `launcher/local.properties`, APK.
- Пакеты только отключаются, не удаляются; каждый список — с подтверждением пользователя.
- `launcher/` и `tools/` пришли из Gathin23/cleanyourtv (MIT): правки помечай комментарием `Naki OS`.
