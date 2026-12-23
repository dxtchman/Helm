#!/usr/bin/env python3
"""Drives the Helm Phone window against tests/fake_adb.py. Run: python3 tests/test_phone.py [folder for pictures]"""
import json
import os
import socket
import sys
import tempfile
import time
from pathlib import Path

here = Path(__file__).resolve().parent
tmp = tempfile.mkdtemp(prefix="helm-phone-")
shots = Path(sys.argv[1] if len(sys.argv) > 1 else tmp)
with socket.create_server(("127.0.0.1", 0)) as s:
    port = s.getsockname()[1]
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
os.environ.update(HELM_ADB=str(here / "fake_adb.py"), HELM_SCRCPY_SERVER=__file__, HELM_AUDIO_SINK="fakesink",
                  FAKE_DIR=tmp, FAKE_PORT=str(port))
Path(tmp, "state").write_text("none")
# A real 29-module code as adb 37 draws it (its password was thrown away)
Path(tmp, "qr").write_text("\n".join("\x1b[97;40m" + "█" * 37 + "\x1b[0m" if y in (0, 1, 17) else
                                     "\x1b[97;40m████ ▄▄▄▄▄ █▄▄▄ ▀▄▀▄▀ █ ▄█ ▄▄▄▄▄ ████\x1b[0m" for y in range(19)))
sys.path.insert(0, str(here.parent / "pc"))
import helm_phone as hp  # noqa: E402
Path(tmp, "config.json").write_text('{"away": "https://helm.example.com"}')
hp.HELM_CONFIG = Path(tmp, "config.json")
from PySide6.QtCore import QEvent, QPointF, Qt, QSettings  # noqa: E402
from PySide6.QtGui import QGuiApplication, QKeyEvent, QMouseEvent, QWheelEvent  # noqa: E402
from PySide6.QtCore import QPoint  # noqa: E402

hp.Gst.init(None)
app = hp.QApplication([])
win = hp.PhoneWindow(QSettings(f"{tmp}/phone.ini", QSettings.IniFormat))
frames, whites = [0], []


def on_frame():
    frames[0] += 1
    img = win.img
    c = img.pixelColor(img.width() // 2, img.height() // 2)
    white = min(c.red(), c.green(), c.blue()) > 240
    if white and not getattr(win, "was_white", False):
        whites.append(time.time())
    win.was_white = white


win.link.frame.connect(on_frame)


def log():
    p = Path(tmp, "log")
    return [json.loads(x) for x in p.read_text().splitlines()] if p.exists() else []


def wait(cond, what, secs=20):
    end = time.time() + secs
    while time.time() < end:
        app.processEvents()
        if cond():
            return print("ok  ", what)
        time.sleep(0.002)
    raise SystemExit(f"FAIL {what}: {log()[-5:]} title={win.title!r} {win.detail!r}")


def shot(name):
    win.grab().save(str(shots / f"{name}.png"))


def mouse(kind, fx, fy, button=Qt.LeftButton, mods=Qt.NoModifier):
    r = win.screen_rect()
    p = QPointF(r.x() + fx * r.width(), r.y() + fy * r.height())
    app.sendEvent(win, QMouseEvent(kind, p, p, button, button, mods))


def key(k, text="", mods=Qt.NoModifier):
    app.sendEvent(win, QKeyEvent(QEvent.KeyPress, k, mods, text))
    app.sendEvent(win, QKeyEvent(QEvent.KeyRelease, k, mods, text))


def got(cond):
    return lambda: any(cond(m) for m in log())


win.show()
win.link.thread.start()
wait(lambda: win.setting_up and win.qr, "first run shows the setup page with a QR code")
shot("1-setup")
Path(tmp, "state").write_text("unauthorized")
wait(lambda: win.title == "Check your phone", "asks to tap Allow")
shot("2-allow")
Path(tmp, "state").write_text("device")
wait(lambda: win.img is not None, "picture arrives")
wait(lambda: win.grant_serial, "offers reconnecting by itself")
wait(lambda: frames[0] > 20, "video plays")
shot("3-cover-screen")
start = next(m for m in log() if m["t"] == "start")["opts"]
assert start["power_off_on_close"] == "true" and start["max_size"] == "1920", start
assert abs(win.screen_rect().width() / win.screen_rect().height() - 824 / 1920) < 0.01
wait(got(lambda m: m["t"] == 10 and m["v"] == [False]), "phone's own screen goes dark")
assert QGuiApplication.clipboard().text() == "from phone"
print("ok   phone clipboard reaches the PC")

yes, _ = win.offer_buttons()
app.sendEvent(win, QMouseEvent(QEvent.MouseButtonPress, yes.center(), yes.center(), Qt.LeftButton, Qt.LeftButton,
                               Qt.NoModifier))
wait(got(lambda m: m["t"] == "adb" and "grant" in m["args"]), "Allow grants the permission")
wait(lambda: win.grant_kind == "away" and win.grant_serial, "then offers working away from home")
shot("3b-away-offer")
yes, _ = win.offer_buttons()
app.sendEvent(win, QMouseEvent(QEvent.MouseButtonPress, yes.center(), yes.center(), Qt.LeftButton, Qt.LeftButton,
                               Qt.NoModifier))
wait(got(lambda m: m["t"] == "adb" and m["args"] == ["tcpip", "5555"]), "Allow opens the phone's port")
assert any(m["t"] == "adb" and "+com.andy.helm" in m["args"] for m in log())
assert not any(m["t"] == 2 for m in log()), "clicking Allow must not touch the phone behind it"

mouse(QEvent.MouseButtonPress, .25, .5)
mouse(QEvent.MouseMove, .5, .75)
mouse(QEvent.MouseMove, 5, .75)
mouse(QEvent.MouseButtonRelease, .5, .75)
wait(got(lambda m: m["t"] == 2 and m["v"][0] == 1), "swipe")
t = [m["v"] for m in log() if m["t"] == 2]
assert [v[0] for v in t] == [0, 2, 2, 1] and t[0][1] == -2 and t[0][4:7] == [824, 1920, 65535], t
assert abs(t[0][2] - 206) <= 2 and abs(t[0][3] - 960) <= 2 and t[2][2] == 823, t
mouse(QEvent.MouseButtonPress, .25, .25, mods=Qt.ControlModifier)
mouse(QEvent.MouseButtonRelease, .25, .25, mods=Qt.ControlModifier)
wait(lambda: len([m for m in log() if m["t"] == 2]) == 8, "pinch uses two fingers")
t = [m["v"] for m in log() if m["t"] == 2][4:]
assert [v[1] for v in t] == [-2, -3, -3, -2] and abs(t[1][2] - 618) <= 2, t
mouse(QEvent.MouseButtonPress, .5, .5, Qt.RightButton)
wait(got(lambda m: m["t"] == 4), "right click is Back")

key(Qt.Key_A, "a")
key(Qt.Key_E, "é")
key(Qt.Key_Return, "\r")
key(Qt.Key_C, "\x03", Qt.ControlModifier)
key(Qt.Key_Tab, "\t")
key(Qt.Key_1, "1", Qt.ControlModifier)
QGuiApplication.clipboard().setText("from PC ✓")
key(Qt.Key_V, "\x16", Qt.ControlModifier)
wait(got(lambda m: m.get("s") == "from PC ✓" and m["paste"]), "Ctrl+V pastes the PC's clipboard")
m = log()
assert any(x["t"] == 1 and x["s"] == "a" for x in m) and any(x["t"] == 9 and x["s"] == "é" for x in m)
keys = [x["v"] for x in m if x["t"] == 0]
assert [0, 66, 0, 0] in keys and [1, 66, 0, 0] in keys and [0, 31, 0, 0x1000] in keys
assert [0, 61, 0, 0] in keys and [0, 3, 0, 0] in keys
print("ok   typing, Enter, Tab, Ctrl+C, accents, Home")
r = win.screen_rect().center()
app.sendEvent(win, QWheelEvent(r, r, QPoint(), QPoint(0, 120), Qt.NoButton, Qt.NoModifier, Qt.NoScrollPhase, False))
wait(got(lambda m: m["t"] == 3 and m["v"][5] == 2048), "wheel scrolls one notch")

win.link.send_files([__file__])
wait(got(lambda m: m["t"] == 22), "dropped file is sent and shows up in the gallery")

wait(lambda: win.video == (1728, 1920) and win.img and win.img.width() / win.img.height() > .8, "unfolds")
shot("4-unfolded")
assert abs(win.screen_rect().width() / win.screen_rect().height() - .9) < 0.01
wait(got(lambda m: m["t"] == "unplugged"), "phone goes away")
wait(lambda: len([m for m in log() if m["t"] == "start"]) >= 2 and win.img, "reconnects by itself")
Path(tmp, "state").write_text("none")
wait(lambda: win.title.startswith("Looking"), "looks for a lost phone")
wait(got(lambda m: m["t"] == "adb" and m["args"][:1] == ["connect"]), "tries through the VPS")
wait(lambda: win.again.isVisible(), "explains what to do")
shot("5-looking")
sent = [m["at"] for m in log() if m["t"] == "white"]
lag = sorted(min(w - s for s in sent if s <= w + .001) * 1000 for w in whites)
print(f"     lag from phone packet to window: median {lag[len(lag) // 2]:.0f} ms, worst {lag[-1]:.0f} ms")
assert lag[len(lag) // 2] < 60, lag
win.close()
win.link.thread.join(5)
assert not win.link.thread.is_alive()
print("ok   closes cleanly\nALL PASSED")
