# Naki OS

**Google TV without ads or tracking — one command, over Wi-Fi, no root, nothing uninstalled.**

[Русский](README.md)

![Naki OS home screen](docs/home.jpg)

Naki OS turns a stock Google TV / Android TV into a clean, fast system:

- **removes the vendor's ads and tracking** — promo rows, vendor "channels", telemetry, viewing tracking
  (ACR), Android ad services, silent partner-app installs;
- **installs its own home screen** — one row of apps at the bottom, a clock, 40 wallpapers from 4K sources
  (nature, cities, landscapes), switchable from the remote;
- **remaps remote buttons** — useless partner buttons open the apps you actually use;
- **the "?" button shows a system card** — RAM, swap, storage, Wi-Fi, DNS protection;
- **blocks ads in every app** with encrypted AdGuard DNS;
- **speeds up the UI** and frees memory;
- **rolls back with one command** — packages are only disabled, every change is recorded.

## Quick start

On the TV: Settings → System → About → press "Android TV OS build" 7 times → Developer options →
**USB debugging** on (no cable needed).

```bash
git clone https://github.com/Naki-404/naki-os && cd naki-os
python naki.py doctor
python naki.py setup
python naki.py scan
python naki.py match --tv 192.168.1.50
python naki.py install --tv 192.168.1.50 --profile examples/naki-tcl-c6k-google-tv-ru
```

Needs Python 3.8+, Git for Windows (bash) on Windows, and for the launcher JDK 17–22 plus Android SDK
`platforms;android-34` and `build-tools;34.0.0`. Without them use `install --no-launcher`.

Commands: `doctor`, `setup`, `scan`, `probe`, `match`, `install`, `status`, `keys learn`, `theme`, `tweaks`,
`restore`. The CLI speaks Russian; `python naki.py <command> --help` lists the options.

A Claude Code skill lives in [`.claude/skills/naki-os`](.claude/skills/naki-os/SKILL.md).

Built on [CleanYourTV](https://github.com/Gathin23/cleanyourtv) (MIT) — the launcher, the ADB tools and the
520+ tested lists are theirs. Wallpapers: Wikimedia Commons, see
[`themes/naki-minimal/CREDITS.md`](themes/naki-minimal/CREDITS.md). License: MIT.
