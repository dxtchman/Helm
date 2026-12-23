#!/usr/bin/env python3
"""Helm Phone against a real Android emulator, with the real scrcpy server, Helm app and agent.
Runs in GitHub Actions (.github/workflows/phone-test.yml):  emulator.py home|away APK"""
import json
import os
import re
import stat
import subprocess
import sys
import time
from pathlib import Path

mode, apk = sys.argv[1], sys.argv[2]
root = Path(__file__).resolve().parent.parent
out = Path("out")
out.mkdir(exist_ok=True)
SERIAL, TOKEN = "emulator-5554", "test-token"
ADB = subprocess.run(["which", "adb"], capture_output=True, text=True).stdout.strip()


def adb(*a, check=False):
    r = subprocess.run([ADB, "-s", SERIAL, *a], capture_output=True, text=True, timeout=90, errors="replace")
    if check and r.returncode:
        raise SystemExit(f"adb {a}: {r.stdout}{r.stderr}")
    return (r.stdout + r.stderr).strip()


# --- Helm app, paired with an agent on this machine (10.0.2.2 is this machine, seen from the emulator)
cfg = Path.home() / ".config/helm"
cfg.mkdir(parents=True, exist_ok=True)
URL = "http://10.0.2.2:8765"
(cfg / "config.json").write_text(json.dumps(
    {"away": URL, "devices": [{"id": "1", "name": "Emulator", "token": TOKEN, "added": 0}]}))
agent = subprocess.Popen(["dbus-run-session", "--", "/usr/bin/python3", str(root / "pc/helm_agent.py"), "run"],
                         stdout=open(out / "agent.log", "w"), stderr=subprocess.STDOUT)
adb("root")
time.sleep(3)
adb("wait-for-device")
adb("install", "-r", apk, check=True)
uid = re.search(r"(?:userId|appId)=(\d+)", adb("shell", "dumpsys", "package", "com.andy.helm")).group(1)
prefs = out / "helm.xml"
prefs.write_text(f"<map><string name='home'>{URL}</string><string name='away'>http://old.invalid</string>"
                 f"<string name='token'>{TOKEN}</string></map>")
d = "/data/data/com.andy.helm/shared_prefs"
adb("push", str(prefs), "/data/local/tmp/helm.xml", check=True)
adb("shell", f"mkdir -p {d} && cp /data/local/tmp/helm.xml {d}/ && chown -R {uid}:{uid} {d} && restorecon -R {d}")
adb("unroot")
time.sleep(3)
adb("wait-for-device")
adb("shell", "settings", "put", "secure", "immersive_mode_confirmations", "confirmed")

# An adb that can pretend the emulator isn't on the network, to force the way through the relay
wrap, hidden = out.resolve() / "adb.sh", out.resolve() / "hidden"
wrap.write_text(f'#!/bin/bash\nif [[ $1 == devices && -e {hidden} ]]; then {ADB} devices | grep -v {SERIAL}; '
                f'else exec {ADB} "$@"; fi\n')
wrap.chmod(wrap.stat().st_mode | stat.S_IXUSR)
os.environ["HELM_ADB"] = str(wrap)
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
os.environ.setdefault("HELM_AUDIO_SINK", "fakesink")
os.environ["HELM_DEBUG"] = "1"
sys.path.insert(0, str(root / "pc"))
import helm_phone as hp  # noqa: E402
from PySide6.QtCore import QEvent, QPointF, QSettings, Qt  # noqa: E402
from PySide6.QtGui import QGuiApplication, QKeyEvent, QMouseEvent  # noqa: E402

hp.Gst.init(None)
app = hp.QApplication([])
win = hp.PhoneWindow(QSettings(str(out / "phone.ini"), QSettings.IniFormat))
frames = [0]
win.link.frame.connect(lambda: frames.__setitem__(0, frames[0] + 1))
win.link.toast.connect(lambda t: print("toast", t))


def spin(secs):
    end = time.time() + secs
    while time.time() < end:
        app.processEvents()
        time.sleep(.003)


def wait(cond, what, secs=40, every=0):
    end = time.time() + secs
    while time.time() < end:
        spin(every or .01)
        if cond():
            print("ok  ", what, flush=True)
            return
    win.grab().save(str(out / f"{mode}-FAIL.png"))
    (out / "logcat.txt").write_text(adb("logcat", "-d", "-t", "4000"))
    phone_log = win.session.log[-15:] if win.session else ""
    raise SystemExit(f"FAIL {what}\ntitle={win.title!r} {win.detail!r}\n{phone_log}\n{(out / 'agent.log').read_text()[-2000:]}")


def shot(name):
    spin(.8)
    win.grab().save(str(out / f"{mode}-{name}.png"))


def mouse(kind, p, mods=Qt.NoModifier):
    app.sendEvent(win, QMouseEvent(kind, p, p, Qt.LeftButton, Qt.LeftButton, mods))


def on_screen(fx, fy):
    r = win.screen_rect()
    return QPointF(r.x() + fx * r.width(), r.y() + fy * r.height())


def tap(fx, fy):
    mouse(QEvent.MouseButtonPress, on_screen(fx, fy))
    spin(.06)
    mouse(QEvent.MouseButtonRelease, on_screen(fx, fy))


def key(k, text="", mods=Qt.NoModifier):
    for kind in (QEvent.KeyPress, QEvent.KeyRelease):
        app.sendEvent(win, QKeyEvent(kind, k, mods, text))
    spin(.05)


def dump():
    ui = ""
    for _ in range(5):  # it gives up when the screen is busy
        ui = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        if "<hierarchy" in ui:
            break
        spin(1)
    (out / "ui.xml").write_text(ui)
    return ui


def size():
    """Pixels of the active screen, as apps see it now."""
    # Display 0 only: scrcpy's own hidden display, in the video's size, is in this list too
    t = adb("shell", "dumpsys", "window", "displays")
    m = re.search(r"mDisplayId=0\b.*?cur=(\d+)x(\d+)", t, re.S)
    return int(m.group(1)), int(m.group(2))


def allow(kind):
    wait(lambda: win.grant_kind == kind and win.grant_serial, f"offers: {kind}")
    shot(f"offer-{kind}")
    mouse(QEvent.MouseButtonPress, win.offer_buttons()[0].center())


def status():
    return hp_agent("/status")


def hp_agent(path):
    sys.path.insert(0, str(root / "pc"))
    import helm_agent
    return helm_agent.local("GET", path)


def center(ui, pattern):
    m = re.search(pattern + r'[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui)
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    w, h = size()
    return (x1 + x2) / 2 / w, (y1 + y2) / 2 / h


def awake():
    adb("shell", "input", "keyevent", "WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    spin(1)


def typing(where):
    awake()
    adb("shell", "am", "start", "-n", "com.andy.helm/.MainActivity", "--ei", "tab", "0")
    spin(3)
    gear = center(dump(), 'content-desc="Settings"')
    if gear:
        tap(*gear)
        spin(1.5)
    ui = dump()
    box = center(ui, 'class="android.widget.EditText"')
    if not box:
        shot(f"{where}-no-field")
        raise SystemExit(f"FAIL no text field on screen: {ui[:1500]}")
    tap(*box)
    spin(1)
    key(Qt.Key_A, "\x01", Qt.ControlModifier)
    for c in "hello 42":
        key(Qt.Key_unknown, c)
    wait(lambda: 'text="hello 42"' in dump(), f"{where}: tap lands on a text field and typing works", 20, .5)
    QGuiApplication.clipboard().setText("né ✓")
    key(Qt.Key_V, "\x16", Qt.ControlModifier)
    wait(lambda: "hello 42né ✓" in dump(), f"{where}: Ctrl+V pastes PC text", 20, .5)
    key(Qt.Key_A, "\x01", Qt.ControlModifier)
    key(Qt.Key_C, "\x03", Qt.ControlModifier)
    wait(lambda: QGuiApplication.clipboard().text() == "hello 42né ✓", f"{where}: Ctrl+C copies to the PC", 15)


win.show()
win.link.thread.start()
wait(lambda: win.img is not None, "real phone picture arrives", 60)
print("     video", win.video, "audio", bool(win.session.audio))
allow("reconnect")
wait(lambda: "WRITE_SECURE_SETTINGS: granted=true" in adb("shell", "dumpsys", "package", "com.andy.helm"),
     "permission granted", 20, .5)
allow("away")
wait(lambda: "com.andy.helm" in adb("shell", "cmd", "deviceidle", "whitelist"), "battery exemption", 20, .5)
wait(lambda: adb("shell", "getprop", "service.adb.tcp.port") == "5555", "phone's port is open", 30, .5)
spin(5)  # opening it restarts adb on the phone, and with that the session
wait(lambda: win.session and win.img is not None, "connected again after that", 40)
adb("shell", "am", "start", "-n", "com.andy.helm/.MainActivity")
wait(lambda: status().get("phones_ready") == 1, "Helm app keeps a link to the PC, at the address the PC gave it", 60, .5)

wifi = lambda: adb("shell", "settings", "get", "global", "adb_wifi_enabled")  # noqa: E731
awake()
spin(5)
ui = dump()
if "Allow wireless debugging" in ui:
    print("ok   Helm turned wireless debugging on and Android asks about this Wi-Fi")
    tap(*center(ui, 'class="android.widget.CheckBox"'))
    spin(.5)
    tap(*center(ui, 'text="Allow"'))
wait(lambda: wifi() == "1", "wireless debugging is on", 15, .5)

if mode == "home":
    typing("cover")
    shot("cover")
    before = win.video
    adb("emu", "unfold")
    spin(4)
    if win.video == before:
        adb("emu", "fold")
    wait(lambda: win.video != before and win.img is not None, f"folding changes the picture ({before})", 30)
    print("     video now", win.video, "same session:", win.session is not None)
    typing("other screen")
    shot("other-screen")
    before = frames[0]
    key(Qt.Key_1, "1", Qt.ControlModifier)
    wait(lambda: "com.andy.helm" not in re.search(r"mCurrentFocus=.*", adb("shell", "dumpsys", "window")).group(0),
         "Ctrl+1 goes Home", 20, .5)
    start = ("shell", "am", "start", "-n", "com.andy.helm/.MainActivity")
    awake()
    adb(*start)  # notices that the question was answered with Allow
    spin(4)
    key(Qt.Key_1, "1", Qt.ControlModifier)
    spin(1)
    adb("shell", "settings", "put", "global", "adb_wifi_enabled", "0")
    spin(3)
    adb(*start)
    wait(lambda: wifi() == "1", "opening Helm turns it on again without asking", 30, .5)
    wait(lambda: win.session and win.img, "still mirroring", 40)
    win.close()
    win.link.thread.join(8)
    time.sleep(2)
    state = re.search(r"mWakefulness=(\w+)", adb("shell", "dumpsys", "power")).group(1)
    assert state != "Awake", state
    print("ok   closing the window puts the phone to sleep")
else:
    hidden.touch()
    old = win.session
    old.stop()
    wait(lambda: win.session and win.session is not old and win.session.away and win.img, "reconnects through the relay", 60)
    assert win.name.endswith("away"), win.name
    print("     video", win.video)
    typing("away")
    n, t = frames[0], time.time()
    while time.time() - t < 5:  # keep the picture moving
        mouse(QEvent.MouseButtonPress, on_screen(.5, .8))
        for i in range(10):
            mouse(QEvent.MouseMove, on_screen(.5, .8 - i * .05))
            spin(.02)
        mouse(QEvent.MouseButtonRelease, on_screen(.5, .3))
        spin(.1)
    print(f"     {(frames[0] - n) / 5:.0f} pictures a second while scrolling")
    assert frames[0] - n > 10
    shot("relay")
    adb("shell", "am", "force-stop", "com.andy.helm")
    wait(lambda: win.session is None, "notices when the phone drops off", 40)
    adb("shell", "am", "start", "-n", "com.andy.helm/.MainActivity")
    wait(lambda: win.session and win.img, "and comes back by itself", 90)
    win.close()
    win.link.thread.join(8)
crash = adb("logcat", "-b", "crash", "-d")
assert "com.andy.helm" not in crash, crash
agent.terminate()
print("ALL PASSED")
os._exit(0)
