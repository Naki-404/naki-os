#!/usr/bin/env python3
"""Naki OS — чистый и быстрый Google TV без рекламы и слежки.

Одна команда на каждый шаг: найти ТВ, подобрать профиль, убрать рекламу и трекинг, поставить
лаунчер Naki OS с темой и кнопками пульта, включить DNS-защиту, проверить состояние и откатить всё назад.

    python naki.py doctor                      что есть на компьютере, чего не хватает
    python naki.py setup                       создать tools/venv для инструментов
    python naki.py scan                        найти телевизоры с открытой отладкой в сети
    python naki.py probe   --tv 192.168.1.50   модель, Android, прошивка
    python naki.py match   --tv IP             какие профили из examples/ подходят этому ТВ
    python naki.py install --tv IP --profile examples/naki-tcl-c6k-google-tv-ru
    python naki.py status  --tv IP             что отключено, кто главный экран, DNS, память
    python naki.py keys learn --tv IP          узнать коды кнопок пульта
    python naki.py theme   --tv IP [--profile ...]  загрузить тему (и кнопки профиля)
    python naki.py tweaks  --tv IP             DNS AdGuard, анимации, имя, заставка
    python naki.py restore --tv IP --profile ...    вернуть всё как было

--tv можно не писать: берётся из TV_HOST или из последнего использованного адреса.
Только стандартная библиотека Python 3.8+. Инструменты в tools/ и лаунчер в launcher/ взяты из
Gathin23/cleanyourtv (MIT) и дополнены Naki OS.
"""
import argparse
import ipaddress
import json
import os
import platform
import re
import shutil
import socket
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parent
TOOLS = ROOT / "tools"
STATE = ROOT / ".naki"
DEFAULT_THEME = ROOT / "themes" / "naki-minimal"
GOOGLE_TV_PRIVACY = ROOT / "naki" / "privacy-google-tv.txt"
APP_ID = "com.gathin.tvhome"
WINDOWS = platform.system() == "Windows"
SETUPWRAITH = "com.google.android.tungsten.setupwraith"
# Слова из названий моделей, которые ничего не говорят о производителе («Smart TV Pro» у TCL).
GENERIC_WORDS = {"smart", "pro", "tv", "android", "google", "max", "plus", "box", "stick", "uhd", "4k"}
STOCK_LAUNCHERS = ["com.google.android.apps.tv.launcherx", "com.google.android.tvlauncher"]


# ---- вывод ----------------------------------------------------------------------------------------

def _tty():
    return sys.stdout.isatty() and os.environ.get("NO_COLOR") is None


def c(text, code):
    return f"\033[{code}m{text}\033[0m" if _tty() else text


def step(title):
    print("\n" + c("━━ " + title, "1;36"))


def ok(msg):
    print(c("  ✓ ", "32") + msg)


def warn(msg):
    print(c("  ! ", "33") + msg)


def fail(msg, code=1):
    print(c("  ✗ ", "31") + msg, file=sys.stderr)
    sys.exit(code)


def ask(question, yes=False):
    if yes:
        return True
    try:
        return input(c(f"  ? {question} [Y/n] ", "1")).strip().lower() in ("", "y", "yes", "д", "да")
    except EOFError:
        return False


def pause(message):
    try:
        input(c(f"  → {message} Нажмите Enter, когда готово. ", "1"))
    except EOFError:
        pass


# ---- окружение ------------------------------------------------------------------------------------

def venv_python():
    for p in (TOOLS / "venv" / "Scripts" / "python.exe", TOOLS / "venv" / "bin" / "python"):
        if p.exists():
            return str(p)
    return None


def find_bash():
    """Git Bash на Windows (не bash из WSL), обычный bash в остальных системах."""
    if not WINDOWS:
        return shutil.which("bash")
    candidates = [shutil.which("bash")] + [
        os.path.expandvars(p) for p in (r"%ProgramFiles%\Git\bin\bash.exe", r"%ProgramFiles(x86)%\Git\bin\bash.exe",
                                        r"%LOCALAPPDATA%\Programs\Git\bin\bash.exe")]
    for b in candidates:
        if b and os.path.exists(b) and "system32" not in b.lower():
            return b
    return None


def java_version(java):
    try:
        out = subprocess.run([java, "-version"], capture_output=True, text=True, timeout=20).stderr
    except Exception:
        return None
    m = re.search(r'version "(\d+)(?:\.(\d+))?', out)
    if not m:
        return None
    major = int(m.group(1))
    return int(m.group(2)) if major == 1 and m.group(2) else major


def find_jdk():
    """JAVA_HOME с JDK 17–22 (нужен jlink), иначе None."""
    roots = []
    if os.environ.get("JAVA_HOME"):
        roots.append(Path(os.environ["JAVA_HOME"]))
    if WINDOWS:
        for base in (r"%ProgramFiles%\Microsoft", r"%ProgramFiles%\Eclipse Adoptium", r"%ProgramFiles%\Java",
                     r"%ProgramFiles%\Zulu", r"%ProgramFiles%\Android\Android Studio"):
            b = Path(os.path.expandvars(base))
            if b.is_dir():
                roots += [p for p in b.iterdir() if p.is_dir()] + [b / "jbr"]
    else:
        for base in ("/usr/lib/jvm", "/Library/Java/JavaVirtualMachines", "/opt/homebrew/opt"):
            b = Path(base)
            if b.is_dir():
                roots += [p for p in b.iterdir()] + [p / "Contents" / "Home" for p in b.iterdir()]
                roots += [p / "libexec" / "openjdk.jdk" / "Contents" / "Home" for p in b.iterdir()]
    for r in roots:
        java = r / "bin" / ("java.exe" if WINDOWS else "java")
        jlink = r / "bin" / ("jlink.exe" if WINDOWS else "jlink")
        if java.exists() and jlink.exists():
            v = java_version(str(java))
            if v and 17 <= v <= 22:
                return r
    return None


def find_sdk():
    cands = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")]
    if WINDOWS:
        cands.append(os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk"))
    cands += [os.path.expanduser("~/Android/Sdk"), os.path.expanduser("~/Library/Android/sdk"),
              "/opt/homebrew/share/android-commandlinetools"]
    for cand in cands:
        if cand and (Path(cand) / "platforms" / "android-34").is_dir():
            return Path(cand)
    return None


def tool_env(tv=None):
    env = dict(os.environ)
    if tv:
        env["TV_HOST"] = tv
    jdk, sdk = find_jdk(), find_sdk()
    if jdk:
        env["JAVA_HOME"] = str(jdk)
    if sdk:
        env["ANDROID_HOME"] = str(sdk)
    env["PYTHONIOENCODING"] = "utf-8"
    return env


# ---- телевизор ------------------------------------------------------------------------------------

def remember_tv(tv):
    STATE.mkdir(exist_ok=True)
    (STATE / "last_tv").write_text(tv, encoding="utf-8")


def resolve_tv(args, required=True):
    tv = getattr(args, "tv", None) or os.environ.get("TV_HOST")
    if not tv and (STATE / "last_tv").exists():
        tv = (STATE / "last_tv").read_text(encoding="utf-8").strip()
    if not tv and required:
        fail("Укажите адрес телевизора: --tv 192.168.1.50 (или найдите его: python naki.py scan)")
    if tv:
        remember_tv(tv)
    return tv


def port_open(host, port, timeout=1.5):
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def shell(tv, command, check=False, timeout=180):
    py = venv_python()
    if not py:
        fail("Нет tools/venv. Сначала: python naki.py setup")
    try:
        r = subprocess.run([py, "-I", str(TOOLS / "tv.py"), command], capture_output=True, text=True,
                           encoding="utf-8", errors="replace", env=tool_env(tv), timeout=timeout)
    except subprocess.TimeoutExpired:
        fail("Телевизор не ответил. На экране ТВ может висеть «Разрешить отладку?» — отметьте «Всегда» и "
             "нажмите OK, затем повторите команду.")
    out = (r.stdout or "").replace("\r", "")
    err = (r.stderr or "").strip()
    if r.returncode != 0 and not out.strip() and err:   # пустой grep — не ошибка: у него stderr пустой
        # tv.py сам объясняет, что не так (не авторизован, порт закрыт, отказ в соединении).
        hint = "\n  Если на ТВ висит «Разрешить отладку?» — отметьте «Всегда» и нажмите OK." \
            if re.search(r"auth|unauthori|approv|allow", err, re.I) else ""
        fail(f"Нет ответа от ТВ на «{command[:60]}»:\n  {err[-600:]}{hint}")
    if check and r.returncode != 0:
        fail(f"Команда на ТВ не выполнилась: {command}\n{out}{err}")
    return out


def need_adb(tv):
    if port_open(tv, 5555):
        return
    print(c(f"\n  Телевизор {tv} не принимает отладку по сети (порт 5555 закрыт).", "33"))
    print("  На ТВ: Настройки → Система → Об устройстве → 7 раз нажать на «Сборка ОС Android TV».")
    print("  Затем: Настройки → Система → Для разработчиков → включить «Отладка по USB».")
    print("  После перезагрузки ТВ некоторые прошивки (TCL) закрывают порт: выключите и включите отладку снова.")
    pause("Включите отладку и разрешите подключение на экране ТВ.")
    if not port_open(tv, 5555):
        fail("Порт 5555 всё ещё закрыт.")


def run_script(name, args, tv, extra_env=None):
    """tools/*.sh или launcher/*.sh через bash; на Windows без Git Bash — их .ps1-двойники."""
    env = tool_env(tv)
    env.update(extra_env or {})
    bash = find_bash()
    sh = ROOT / name
    if bash:
        cmd = [bash, str(sh).replace("\\", "/")] + [str(a).replace("\\", "/") for a in args]
        return subprocess.run(cmd, cwd=str(ROOT), env=env).returncode
    ps1 = sh.with_suffix(".ps1")
    if not WINDOWS or not ps1.exists():
        fail(f"Нужен bash для {name} (на Windows: Git for Windows).")
    ps_args = list(args) + ["-TvHost", tv]
    if name.endswith("restore.sh") and len(args) > 1:
        ps_args = [args[0], "-Stock", args[1], "-TvHost", tv]
    if name.endswith("theme.sh") and args and str(args[0]) == "--reset":
        ps_args = ["-Reset", "-TvHost", tv]
    if name.endswith("build-and-install.sh"):
        ps_args = ["-TvHost", tv] + (["-HomeKeyService"] if env.get("HOME_KEY_SERVICE") == "1" else [])
    return subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(ps1)] + ps_args,
                          cwd=str(ROOT), env=env).returncode


def packages(tv, flag=""):
    return {l.split(":", 1)[1].strip() for l in shell(tv, f"pm list packages {flag}").splitlines()
            if l.startswith("package:")}


def list_entries(path):
    out = []
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        s = line.split("#", 1)[0].strip()
        if s:
            out.append(s)
    return out


def tv_list(tv, source, installed):
    """Копия списка только с пакетами, которые есть на этом ТВ, в .naki/<tv>/ — по ней же потом откат."""
    src = Path(source)
    keep = [p for p in list_entries(src) if p in installed]
    folder = STATE / tv.replace(":", "_")
    folder.mkdir(parents=True, exist_ok=True)
    dest = folder / (src.parent.name + "-" + src.name)
    header = f"# Naki OS: {src} для {tv}, только установленные пакеты.\n"
    dest.write_text(header + "\n".join(keep) + "\n", encoding="utf-8")
    return dest, keep


def rel(path):
    try:
        return Path(path).resolve().relative_to(ROOT)
    except ValueError:
        return path


def wifi_owner(tv):
    m = re.findall(r"cname=([\w.]+)", shell(tv, "dumpsys wifi | grep -o 'cname=[^ ]*' | sort -u"))
    return m


def home_activity(tv):
    out = shell(tv, "cmd package resolve-activity --brief -c android.intent.category.HOME "
                    "-a android.intent.action.MAIN | tail -1").strip()
    return out


# ---- команды --------------------------------------------------------------------------------------

def cmd_doctor(args):
    step("Naki OS doctor")
    v = sys.version_info
    (ok if v >= (3, 8) else warn)(f"Python {v.major}.{v.minor}")
    (ok if venv_python() else warn)("tools/venv " + ("готов" if venv_python() else "нет — python naki.py setup"))
    b = find_bash()
    (ok if b else warn)(f"bash: {b}" if b else "bash не найден (на Windows поставьте Git for Windows)")
    jdk = find_jdk()
    (ok if jdk else warn)(f"JDK 17–22: {jdk}" if jdk else "JDK 17–22 не найден — нужен для сборки лаунчера")
    sdk = find_sdk()
    (ok if sdk else warn)(f"Android SDK 34: {sdk}" if sdk else
                          "Android SDK (platforms;android-34, build-tools;34.0.0) не найден — нужен для сборки")
    tv = resolve_tv(args, required=False)
    if tv:
        (ok if port_open(tv, 5555) else warn)(f"ТВ {tv}: отладка " + ("доступна" if port_open(tv, 5555) else "закрыта"))
    print("\n  Без JDK и SDK можно сделать всё, кроме сборки лаунчера (install --no-launcher).")


def cmd_setup(args):
    step("Окружение инструментов")
    venv = TOOLS / "venv"
    if not venv_python():
        subprocess.run([sys.executable, "-m", "venv", str(venv)], check=True)
    py = venv_python()
    subprocess.run([py, "-m", "pip", "install", "-q", "-r", str(TOOLS / "requirements.txt")], check=True)
    subprocess.run([py, "-m", "pip", "install", "-q", "-r", str(TOOLS / "requirements-photos.txt")], check=False)
    ok(f"tools/venv готов: {py}")


def cmd_scan(args):
    step("Поиск телевизоров в сети")
    nets = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        nets.add(ipaddress.ip_network(s.getsockname()[0] + "/24", strict=False))
        s.close()
    except OSError:
        pass
    if args.net:
        nets = {ipaddress.ip_network(args.net, strict=False)}
    if not nets:
        fail("Не понял, в какой сети компьютер. Укажите: --net 192.168.1.0/24")
    hosts = [str(h) for n in nets for h in n.hosts()]

    def probe(h):
        adb, cast = port_open(h, 5555, 0.6), port_open(h, 8009, 0.6)
        return (h, adb, cast) if adb or cast else None

    with ThreadPoolExecutor(64) as pool:
        found = [r for r in pool.map(probe, hosts) if r]
    if not found:
        warn("Ничего не нашлось. Телевизор в той же сети? Включена «Отладка по USB»?")
        return
    for h, adb, cast in found:
        print(f"  {h:15}  " + ("ADB открыт" if adb else "ADB закрыт") + ("  · Google Cast" if cast else ""))
    print("\n  Дальше: python naki.py probe --tv <адрес>")


def cmd_probe(args):
    tv = resolve_tv(args)
    need_adb(tv)
    step(f"Телевизор {tv}")
    print("  На экране ТВ может появиться «Разрешить отладку?» — отметьте «Всегда» и нажмите OK.")
    py = venv_python() or fail("Нет tools/venv. Сначала: python naki.py setup")
    subprocess.run([py, "-I", str(TOOLS / "tv.py"), "--probe"], env=tool_env(tv))


def cmd_match(args):
    tv = resolve_tv(args)
    need_adb(tv)
    step("Подбор профиля")
    props = shell(tv, "getprop ro.product.manufacturer; getprop ro.product.device; getprop ro.boot.product; "
                      "getprop ro.product.model").split()
    installed = packages(tv)
    scores = []
    for d in sorted((ROOT / "examples").iterdir()):
        lst = d / "debloat.txt"
        if not lst.exists():
            continue
        entries = list_entries(lst)
        if not entries:
            continue
        hit = sum(1 for p in entries if p in installed)
        name = d.name.lower()
        bonus = sum(3 for w in props if w and len(w) > 2 and w.lower() not in GENERIC_WORDS and w.lower() in name)
        scores.append((hit / len(entries) + bonus, hit, len(entries), d))
    scores.sort(key=lambda s: -s[0])
    print(f"  Устройство: {' · '.join(props)}\n")
    for score, hit, total, d in scores[:args.top]:
        print(f"  {hit:3}/{total:<3} пакетов есть на ТВ   {d.relative_to(ROOT)}")
    print("\n  Чем больше совпадений и чем ближе имя к вашей модели, тем лучше. Профиль Naki OS для TCL C6K:"
          "\n  examples/naki-tcl-c6k-google-tv-ru. Подробнее про каждый пакет: tools/match.py")


def cmd_status(args):
    tv = resolve_tv(args)
    need_adb(tv)
    step(f"Состояние {tv}")
    disabled = packages(tv, "-d")
    print(f"  Модель:          {shell(tv, 'getprop ro.product.manufacturer').strip()} "
          f"{shell(tv, 'getprop ro.product.model').strip()} · Android {shell(tv, 'getprop ro.build.version.release').strip()}")
    home = home_activity(tv)
    print(f"  Главный экран:   {home}" + ("  (Naki OS)" if APP_ID in home else ""))
    print(f"  Отключено:       {len(disabled)} пакетов")
    dns = shell(tv, "settings get global private_dns_mode; settings get global private_dns_specifier").split()
    print(f"  Private DNS:     {' '.join(dns)}")
    print(f"  Имя устройства:  {shell(tv, 'settings get global device_name').strip()}")
    print(f"  Заставка:        {shell(tv, 'settings get secure screensaver_components').strip()}")
    acc = shell(tv, "settings get secure enabled_accessibility_services").strip()
    print(f"  Кнопки пульта:   " + ("помощник включён" if "HomeKeyService" in acc else "помощник выключен"))
    mem = shell(tv, "grep -E 'MemTotal|MemAvailable|SwapTotal|SwapFree' /proc/meminfo")
    kb = dict((l.split(":")[0], int(l.split()[1])) for l in mem.splitlines() if ":" in l)
    if "MemTotal" in kb:
        print(f"  Память:          свободно {kb['MemAvailable'] / 1048576:.2f} из {kb['MemTotal'] / 1048576:.2f} ГБ, "
              f"подкачка свободна {kb.get('SwapFree', 0) / 1048576:.2f} из {kb.get('SwapTotal', 0) / 1048576:.2f} ГБ")
    for p in STOCK_LAUNCHERS + [SETUPWRAITH]:
        if p in disabled:
            print(f"  отключён:        {p}")


def cmd_keys_learn(args):
    tv = resolve_tv(args)
    need_adb(tv)
    step("Коды кнопок пульта")
    print("  Введите название кнопки (например «Иви»), нажмите Enter, затем нажмите эту кнопку на пульте.\n"
          "  Пустая строка — закончить.")
    learned = {}
    while True:
        try:
            name = input(c("  Кнопка: ", "1")).strip()
        except EOFError:
            break
        if not name:
            break
        shell(tv, "logcat -c")
        pause(f"Нажмите «{name}» на пульте.")
        time.sleep(0.5)
        log = shell(tv, "logcat -d -v brief -s InputReader:D | grep ACTION_DOWN")
        codes = re.findall(r"keyCode=(\d+)", log)
        if not codes:
            warn("Нажатие не видно в журнале. Эта прошивка может не писать TIDD-строки; попробуйте ещё раз.")
            continue
        learned[name] = int(codes[-1])
        ok(f"{name}: {codes[-1]}")
    if learned:
        out = STATE / "learned-keys.json"
        STATE.mkdir(exist_ok=True)
        out.write_text(json.dumps(learned, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"\n  Сохранено в {out}. Впишите нужные в keys.json профиля, например:\n"
              f'    "app_keys": ["{next(iter(learned.values()))}:com.google.android.youtube.tv"]')


def build_theme(theme, profile):
    """Тема + keys.json профиля → .naki/theme-build (то, что уходит на ТВ)."""
    out = STATE / "build" / Path(theme).name   # на ТВ тема называется по папке: naki-minimal
    if out.exists():
        shutil.rmtree(out)
    shutil.copytree(theme, out, ignore=shutil.ignore_patterns("CREDITS.md", "README.md"))
    cfg = json.loads((out / "config.json").read_text(encoding="utf-8"))
    keys = Path(profile) / "keys.json" if profile else None
    if keys and keys.exists():
        k = json.loads(keys.read_text(encoding="utf-8"))
        for key, value in k.items():
            if not key.startswith("_"):
                cfg[key] = value
    (out / "config.json").write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
    return out, bool(cfg.get("app_keys") or cfg.get("settings_key_keycodes"))


def cmd_theme(args):
    tv = resolve_tv(args)
    need_adb(tv)
    step("Тема Naki OS")
    theme_dir, _ = build_theme(Path(args.theme), args.profile)
    if run_script("tools/theme.sh", [theme_dir], tv) != 0:
        fail("theme.sh не смог загрузить тему.")
    ok("Тема на телевизоре. Обои меняются в: зажать OK на шестерёнке → Настройки главного экрана → Обои.")


def cmd_tweaks(args):
    tv = resolve_tv(args)
    need_adb(tv)
    step("Твики системы")
    cmds = [f"settings put global {k} {args.anim}" for k in
            ("window_animation_scale", "transition_animation_scale", "animator_duration_scale")]
    if args.name:
        name = args.name.replace("'", "")
        cmds += [f"settings put global device_name '{name}'", f"settings put secure bluetooth_name '{name}'"]
    if args.dns == "adguard":
        cmds += ["settings put global private_dns_mode hostname",
                 "settings put global private_dns_specifier dns.adguard-dns.com"]
    elif args.dns == "off":
        cmds += ["settings put global private_dns_mode opportunistic"]
    if APP_ID in shell(tv, f"pm list packages {APP_ID}"):
        cmds += [f"settings put secure screensaver_components {APP_ID}/.ClockDream"]
    shell(tv, "; ".join(cmds), check=True)
    ok(f"Анимации ×{args.anim}" + (f", имя «{args.name}»" if args.name else "") +
       (", DNS AdGuard" if args.dns == "adguard" else ""))
    if args.dns == "adguard":
        time.sleep(3)
        if "127.0.0.1" in shell(tv, "ping -c1 -W2 pagead2.googlesyndication.com 2>&1 | head -1") or \
                "0.0.0.0" in shell(tv, "ping -c1 -W2 pagead2.googlesyndication.com 2>&1 | head -1"):
            ok("Проверка: рекламный домен Google заблокирован")
        else:
            warn("Рекламный домен пока не блокируется — DNS мог ещё не примениться, проверьте через минуту.")
    print("  Вручную на ТВ (командой не открыть): Настройки → Конфиденциальность → Реклама → "
          "«Удалить рекламный идентификатор»; «Использование и диагностика» → выкл.")


def cmd_install(args):
    tv = resolve_tv(args)
    need_adb(tv)
    profile = Path(args.profile) if args.profile else None
    if profile and not (profile / "debloat.txt").exists():
        fail(f"В профиле нет debloat.txt: {profile}")
    if not profile:
        warn("Профиль не указан: будет только общий список приватности Google TV. Подбор: python naki.py match")

    step("1/6 Телевизор")
    print(shell(tv, "getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.release; "
                    "getprop ro.build.display.id").replace("\n", " · ").strip(" ·"))
    installed = packages(tv)

    lists = []
    if profile:
        lists.append(profile / "debloat.txt")
    lists.append(profile / "privacy.txt" if profile and (profile / "privacy.txt").exists() else GOOGLE_TV_PRIVACY)
    step("2/6 Реклама и слежка")
    naki_coming = APP_ID in installed or not args.no_launcher
    for src in lists:
        dest, keep = tv_list(tv, src, installed)
        print(f"  {rel(src)}: {len(keep)} пакетов на этом ТВ")
        if not keep:
            continue
        if ask(f"Отключить {len(keep)} пакетов из {src.name}? Ничего не удаляется, откат одной командой.", args.yes):
            text = dest.read_text(encoding="utf-8")
            if "com.google.android.apps.tv.dreamx" in text:
                if naki_coming:
                    # Заставка Google уходит только тогда, когда её место займут часы Naki OS.
                    shell(tv, f"settings put secure screensaver_components {APP_ID}/.ClockDream")
                else:
                    warn("dreamx (заставка Google) оставлен: без лаунчера Naki OS другой заставки нет.")
                    dest.write_text(text.replace("com.google.android.apps.tv.dreamx",
                                                 "# com.google.android.apps.tv.dreamx"), encoding="utf-8")
            if run_script("tools/disable.sh", [dest], tv) != 0:
                fail(f"disable.sh остановился на {dest.name}. Ничего не потеряно: смотрите вывод выше.")
            ok(f"{src.name}: отключено")

    if not args.no_launcher:
        step("3/6 Лаунчер Naki OS")
        if not find_jdk() or not find_sdk():
            fail("Для сборки нужны JDK 17–22 и Android SDK 34 (python naki.py doctor). "
                 "Или запустите с --no-launcher.")
        owners = wifi_owner(tv)
        if any(SETUPWRAITH in o for o in owners):
            print("  Сеть Wi-Fi записана за мастером первой настройки. Если его отключить, ТВ потеряет Wi-Fi.")
            print("  На ТВ: Настройки → Сеть → ваша сеть → «Удалить сеть», затем подключитесь к ней заново.")
            print("  Отладка по сети при этом выключится — включите её снова.")
            pause("Переподключите Wi-Fi и снова включите отладку.")
            need_adb(tv)
            if any(SETUPWRAITH in o for o in wifi_owner(tv)):
                fail("Сеть всё ещё за мастером настройки. Повторите «Удалить сеть» и подключение.")
        if SETUPWRAITH in packages(tv) and SETUPWRAITH not in packages(tv, "-d"):
            sw = STATE / tv.replace(":", "_") / "setupwraith.txt"
            sw.parent.mkdir(parents=True, exist_ok=True)
            sw.write_text(f"# Мастер первой настройки: держит Home через .RecoveryActivity\n{SETUPWRAITH}\n",
                          encoding="utf-8")
            if run_script("tools/disable.sh", [sw], tv) != 0:
                fail("Не получилось отключить мастер первой настройки.")
            ok("Мастер первой настройки отключён, Wi-Fi на месте")
        _, has_keys = build_theme(Path(args.theme), profile)
        env = {"HOME_KEY_SERVICE": "1"} if has_keys else {}
        if run_script("launcher/build-and-install.sh", [], tv, env) != 0:
            fail("Сборка или установка лаунчера не удалась.")
        ok("Naki OS — главный экран")

        step("4/6 Тема и кнопки")
        theme_dir, _ = build_theme(Path(args.theme), profile)
        if run_script("tools/theme.sh", [theme_dir], tv) != 0:
            fail("Тема не загрузилась.")
        ok("Тема загружена" + (", кнопки пульта переназначены" if has_keys else ""))

    step("5/6 Защита и скорость")
    args.anim = "0.5"
    if args.dns == "ask":
        args.dns = "adguard" if ask("Включить DNS AdGuard (блокирует рекламу и трекеры во всех приложениях)?",
                                    args.yes) else "keep"
    cmd_tweaks(args)

    step("6/6 Готово")
    cmd_status(args)
    print("\n  Проверьте кнопки пульта и трансляцию. Когда всё устроит — выключите отладку на ТВ:")
    print("  Настройки → Система → Для разработчиков → «Отладка по USB».")


def cmd_restore(args):
    tv = resolve_tv(args)
    need_adb(tv)
    step("Откат")
    folder = STATE / tv.replace(":", "_")
    # Обратный порядок: сначала основной список (вернёт стандартный главный экран), мастер настройки — последним,
    # иначе его .RecoveryActivity может перехватить Home, пока стандартный лаунчер ещё выключен.
    lists = sorted(folder.glob("*.txt"), key=lambda p: (p.name == "setupwraith.txt", "debloat" not in p.name))
    if not lists:
        fail(f"Нет списков в {folder}: на этом компьютере установка для {tv} не делалась.")
    stock = next((p for p in STOCK_LAUNCHERS if p in packages(tv)), STOCK_LAUNCHERS[0])
    if not ask(f"Включить обратно всё из {len(lists)} списков и вернуть {stock}?", args.yes):
        return
    for lst in lists:
        extra = [stock] if "debloat" in lst.name else []
        run_script("tools/restore.sh", [lst] + extra, tv)
    run_script("tools/theme.sh", ["--reset"], tv)
    shell(tv, "settings put global private_dns_mode opportunistic; settings delete secure screensaver_components; "
              "settings put global window_animation_scale 1; settings put global transition_animation_scale 1; "
              "settings put global animator_duration_scale 1")
    ok("Всё включено обратно. Лаунчер Naki OS можно удалить: Настройки → Приложения → Naki OS.")


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    p = argparse.ArgumentParser(prog="naki", description="Naki OS: Google TV без рекламы и слежки.")
    sub = p.add_subparsers(dest="cmd", required=True)

    def add(name, fn, help_text):
        sp = sub.add_parser(name, help=help_text)
        sp.add_argument("--tv", help="адрес телевизора (или TV_HOST)")
        sp.set_defaults(fn=fn)
        return sp

    add("doctor", cmd_doctor, "проверить компьютер")
    add("setup", cmd_setup, "создать tools/venv")
    add("scan", cmd_scan, "найти ТВ в сети").add_argument("--net", help="подсеть, например 192.168.1.0/24")
    add("probe", cmd_probe, "модель и прошивка")
    add("match", cmd_match, "подобрать профиль").add_argument("--top", type=int, default=12)
    add("status", cmd_status, "текущее состояние")
    keys = add("keys", None, "кнопки пульта")
    keys.add_argument("action", choices=["learn"])
    keys.set_defaults(fn=cmd_keys_learn)
    th = add("theme", cmd_theme, "загрузить тему")
    th.add_argument("--theme", default=str(DEFAULT_THEME))
    th.add_argument("--profile")
    tw = add("tweaks", cmd_tweaks, "DNS, анимации, имя")
    tw.add_argument("--dns", choices=["adguard", "off", "keep"], default="adguard")
    tw.add_argument("--anim", default="0.5")
    tw.add_argument("--name", default="Naki OS")
    ins = add("install", cmd_install, "полная установка")
    ins.add_argument("--profile", help="папка профиля в examples/")
    ins.add_argument("--theme", default=str(DEFAULT_THEME))
    ins.add_argument("--no-launcher", action="store_true", help="только очистка, без лаунчера")
    ins.add_argument("--dns", choices=["adguard", "off", "keep", "ask"], default="ask")
    ins.add_argument("--name", default="Naki OS")
    ins.add_argument("--yes", "-y", action="store_true", help="не спрашивать подтверждений")
    rs = add("restore", cmd_restore, "вернуть всё как было")
    rs.add_argument("--yes", "-y", action="store_true")
    args = p.parse_args()
    args.fn(args)


if __name__ == "__main__":
    main()
