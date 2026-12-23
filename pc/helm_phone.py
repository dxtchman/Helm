#!/usr/bin/env python3
"""Helm Phone: your Android phone's screen in a window on the PC, with mouse, keyboard, sound and clipboard.

The phone side is scrcpy's small server (github.com/Genymobile/scrcpy), started over adb each time and removed
afterwards. Nothing listens on the PC. This file is the window, the connection and the first-time setup.

  Click / drag         touch and swipe          Ctrl + drag      pinch with two fingers
  Wheel / touchpad     scroll                   Right click      Back
  Middle click         Home                     Esc              Back
  Ctrl+1 / 2 / 3       Home / recent apps / notifications
  Ctrl+C, X, V         copy and paste between phone and PC
  Drop a file on it    copies it to Download on the phone (an .apk gets installed)
"""
import json
import math
import os
import random
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

import gi

gi.require_version("Gst", "1.0")
from gi.repository import Gst  # noqa: E402

from PySide6.QtCore import QEvent, QPointF, QRectF, QSettings, Qt, QTimer, Signal, QObject  # noqa: E402
from PySide6.QtGui import (QAction, QBrush, QColor, QFont, QGuiApplication, QIcon, QImage, QPainter,  # noqa: E402
                           QPainterPath, QPen, QRegion)
from PySide6.QtNetwork import QLocalServer, QLocalSocket  # noqa: E402
from PySide6.QtWidgets import QApplication, QMenu, QMessageBox, QPushButton, QWidget  # noqa: E402

SERVER_VERSION = "5.2"  # must match the scrcpy-server file exactly (see install-phone.sh)
SERVER_FILE = Path(os.environ.get("HELM_SCRCPY_SERVER",
                                  Path.home() / ".local/share/helm" / f"scrcpy-server-v{SERVER_VERSION}"))
REMOTE_SERVER = "/data/local/tmp/helm-scrcpy-server.jar"
PHONE_APP = "com.andy.helm"
HELM_CONFIG = Path.home() / ".config/helm/config.json"
SECURE = "android.permission.WRITE_SECURE_SETTINGS"
PORT_PROP = "service.adb.tcp.port"


def helm_config(key, default):
    try:
        return json.loads(HELM_CONFIG.read_text()).get(key, default)
    except (OSError, ValueError):
        return default


# The Helm service carries this to the phone through the VPS when it isn't home
AWAY_ADDR = f"127.0.0.1:{helm_config('phone_port', 8766)}"

# scrcpy control messages (ControlMessage.java, v5.2)
KEYCODE, TEXT, TOUCH, SCROLL, BACK_OR_ON, NOTIFICATIONS, QUICK_SETTINGS, COLLAPSE, _GET_CLIP, SET_CLIP, \
    DISPLAY_POWER, ROTATE = range(12)
SCAN_FILE = 22
DOWN, UP, MOVE = 0, 1, 2
FINGER, FINGER2 = -2, -3

K_HOME, K_BACK, K_POWER, K_RECENTS = 3, 4, 26, 187
KEYS = {
    Qt.Key_Return: 66, Qt.Key_Enter: 66, Qt.Key_Backspace: 67, Qt.Key_Tab: 61, Qt.Key_Backtab: 61,
    Qt.Key_Delete: 112, Qt.Key_Escape: K_BACK, Qt.Key_Up: 19, Qt.Key_Down: 20, Qt.Key_Left: 21, Qt.Key_Right: 22,
    Qt.Key_Home: 122, Qt.Key_End: 123, Qt.Key_PageUp: 92, Qt.Key_PageDown: 93, Qt.Key_Back: K_BACK,
    Qt.Key_VolumeUp: 24, Qt.Key_VolumeDown: 25, Qt.Key_VolumeMute: 164,
    Qt.Key_MediaPlay: 85, Qt.Key_MediaTogglePlayPause: 85, Qt.Key_MediaNext: 87, Qt.Key_MediaPrevious: 88,
}
META_SHIFT, META_ALT, META_CTRL = 0x1, 0x2, 0x1000


class LinkError(Exception):
    """Something the user can be told about in one sentence."""


# ------------------------------------------------------------------ adb

def find_adb():
    for c in (os.environ.get("HELM_ADB"), shutil.which("adb"), str(Path.home() / "Android/Sdk/platform-tools/adb")):
        if c and os.access(c, os.X_OK):
            return c
    return None


class Adb:
    def __init__(self):
        self.exe = find_adb()

    def run(self, *args, serial=None, timeout=15):
        cmd = [self.exe] + (["-s", serial] if serial else []) + list(args)
        try:
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, errors="replace")
        except subprocess.TimeoutExpired:
            return 124, "timed out"
        except OSError as e:
            return 127, str(e)
        return r.returncode, (r.stdout + r.stderr).strip()

    def devices(self):
        """[(serial, state)], fastest way first, for when the same phone is there twice."""
        code, out = self.run("devices")
        found = []
        for line in out.splitlines():
            p = line.split("\t")
            if len(p) == 2 and code == 0:
                found.append((p[0].strip(), p[1].strip()))
        return sorted(found, key=lambda d: 2 if d[0] == AWAY_ADDR else int(is_wireless(d[0])))

    def connect_known(self):
        """adb reconnects to paired phones by itself, but not always quickly. Nudge it."""
        _, out = self.run("mdns", "services", timeout=6)
        for line in out.splitlines():
            m = re.search(r"_adb-tls-connect\._tcp\.?\s+(\S+:\d+)", line)
            if m:
                self.run("connect", m.group(1), timeout=8)


def is_wireless(serial):
    return ":" in serial or "_adb-tls" in serial


def parse_qr(text):
    """Turn the QR code `adb pair --qr` draws with block characters into rows of booleans (True = dark)."""
    rows = []
    for line in re.sub(r"\x1b\[[0-9;]*m", "", text).splitlines():
        line = line.rstrip("\r\n")
        if len(line) < 21 or set(line) - set("█▀▄ "):
            continue
        rows.append([c in "▄ " for c in line])
        rows.append([c in "▀ " for c in line])
    return rows if len(rows) >= 21 else None


# ------------------------------------------------------------------ video and sound

def first_element(*names):
    for n in names:
        if Gst.ElementFactory.find(n):
            return n
    return None


class Video:
    """H.264 packets in, window-sized pictures out."""

    def __init__(self, on_image, size):
        dec = first_element("avdec_h264", "vah264dec", "openh264dec")
        if not dec:
            raise LinkError("No H.264 decoder found. Install gstreamer1-plugin-libav.")
        # One slice thread, no frame threads: those hold frames back, which feels like lag.
        opts = " max-threads=1 thread-type=slice" if dec == "avdec_h264" else ""
        self.on_image = on_image
        self.pipe = Gst.parse_launch(
            "appsrc name=src is-live=true format=time do-timestamp=true "
            "caps=video/x-h264,stream-format=byte-stream,alignment=au ! h264parse ! "
            f"{dec}{opts} ! videoconvertscale n-threads=4 ! capsfilter name=out ! "
            "appsink name=sink sync=false max-buffers=1 drop=true emit-signals=true")
        self.src = self.pipe.get_by_name("src")
        self.out = self.pipe.get_by_name("out")
        self.pipe.get_by_name("sink").connect("new-sample", self._sample)
        self.config = b""
        self.resize(size)
        self.pipe.set_state(Gst.State.PLAYING)

    def resize(self, size):
        w, h = (max(16, int(v)) for v in size)
        self.out.set_property("caps", Gst.Caps.from_string(
            f"video/x-raw,format=BGRx,width={w},height={h},pixel-aspect-ratio=1/1"))

    def push(self, data, config):
        if config:
            self.config = data
            return
        if self.config:
            data, self.config = self.config + data, b""
        self.src.emit("push-buffer", Gst.Buffer.new_wrapped(data))

    def _sample(self, sink):
        sample = sink.emit("pull-sample")
        s = sample.get_caps().get_structure(0)
        w, h = s.get_value("width"), s.get_value("height")
        buf = sample.get_buffer()
        ok, info = buf.map(Gst.MapFlags.READ)
        if ok:
            try:
                self.on_image(QImage(bytes(info.data), w, h, info.size // h, QImage.Format_RGB32).copy())
            finally:
                buf.unmap(info)
        return Gst.FlowReturn.OK

    def error(self):
        msg = self.pipe.get_bus().pop_filtered(Gst.MessageType.ERROR)
        return msg.parse_error()[0].message if msg else None

    def stop(self):
        self.pipe.set_state(Gst.State.NULL)


class Audio:
    def __init__(self, muted):
        sink = os.environ.get("HELM_AUDIO_SINK") or first_element("pulsesink", "pipewiresink") or "fakesink"
        extra = " buffer-time=60000 latency-time=10000 client-name=\"Helm Phone\"" if sink == "pulsesink" else ""
        self.pipe = Gst.parse_launch(
            "appsrc name=src is-live=true format=time do-timestamp=true "
            "caps=audio/x-opus,channel-mapping-family=0,channels=2,rate=48000 ! "
            "queue leaky=downstream max-size-time=200000000 ! opusdec ! audioconvert ! audioresample ! "
            f"volume name=vol ! {sink}{extra} sync=false")
        self.src = self.pipe.get_by_name("src")
        self.mute(muted)
        self.pipe.set_state(Gst.State.PLAYING)

    def mute(self, on):
        self.pipe.get_by_name("vol").set_property("mute", on)

    def push(self, data):
        self.src.emit("push-buffer", Gst.Buffer.new_wrapped(data))

    def stop(self):
        self.pipe.set_state(Gst.State.NULL)


# ------------------------------------------------------------------ one mirroring session

def read_exact(sock, n):
    out = bytearray()
    while len(out) < n:
        chunk = sock.recv(n - len(out))
        if not chunk:
            raise EOFError
        out += chunk
    return bytes(out)


class Session:
    def __init__(self, link, serial):
        self.link, self.adb, self.serial = link, link.adb, serial
        self.away = serial == AWAY_ADDR
        self.size = (0, 0)
        self.video = self.audio = self.proc = self.control = None
        self.socks, self.port, self.log = [], None, []
        self.wlock = threading.Lock()
        self.closed = threading.Event()

    # The phone only accepts connections once its side is up, hence the retries.
    def _dial(self, first=False):
        deadline = time.time() + 12
        while not self.closed.is_set():
            s = None
            try:
                s = socket.create_connection(("127.0.0.1", self.port), 5)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                if not first or s.recv(1) == b"\0":
                    s.settimeout(None)
                    return s
            except OSError:
                pass
            if s:
                s.close()
            if self.proc.poll() is not None or time.time() > deadline:
                raise LinkError(self._why())
            time.sleep(0.1)
        raise EOFError

    def _why(self):
        tail = " ".join(l for l in self.log[-12:] if "ERROR" in l or "Exception" in l)[:200]
        return "The phone didn't start sharing its screen." + (f" It said: {tail}" if tail else "")

    def _drain_log(self):
        for line in self.proc.stdout:
            self.log = self.log[-60:] + [line.strip()]
            if os.environ.get("HELM_DEBUG"):
                print("phone:", line.strip(), file=sys.stderr)

    def run(self):
        """Mirror until the phone goes away or stop() is called."""
        s = self.link.settings
        dark = s.value("dark", True, bool)
        try:
            code, out = self.adb.run("push", str(SERVER_FILE), REMOTE_SERVER, serial=self.serial, timeout=40)
            if code:
                raise LinkError(f"Couldn't reach the phone: {out[-150:]}")
            scid = f"{random.randrange(1 << 31):08x}"
            code, out = self.adb.run("forward", "tcp:0", f"localabstract:scrcpy_{scid}", serial=self.serial)
            if code or not out.split()[-1].isdigit():
                raise LinkError(f"Couldn't open a channel to the phone: {out[-150:]}")
            self.port = int(out.split()[-1])
            quality = (["video_bit_rate=4000000", "max_size=1440", "max_fps=30", "audio_bit_rate=64000"] if self.away
                       else ["video_bit_rate=16000000", "max_size=1920", "max_fps=60"])
            opts = [f"scid={scid}", f"log_level={'verbose' if os.environ.get('HELM_DEBUG') else 'info'}", "tunnel_forward=true", *quality, "keep_active=true",
                    f"power_off_on_close={str(dark).lower()}"]
            self.proc = subprocess.Popen(
                [self.adb.exe, "-s", self.serial, "shell", f"CLASSPATH={REMOTE_SERVER}", "app_process", "/",
                 "com.genymobile.scrcpy.Server", SERVER_VERSION, *opts],
                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
            threading.Thread(target=self._drain_log, daemon=True).start()
            video = self._dial(first=True)
            self.socks.append(video)
            audio = self._dial()
            self.socks.append(audio)
            control = self._dial()
            self.socks.append(control)
            name = read_exact(video, 64).split(b"\0")[0].decode(errors="replace")
            self.control = control
            threading.Thread(target=self._audio_loop, args=(audio,), daemon=True).start()
            threading.Thread(target=self._control_loop, args=(control,), daemon=True).start()
            self.link.started.emit(self, f"{name} · away" if self.away else name)
            threading.Thread(target=self.link.check_offers, args=(self.serial,), daemon=True).start()
            if dark:
                self.send(DISPLAY_POWER, "?", False)
            self._video_loop(video)
        except (EOFError, ConnectionError, TimeoutError):
            pass
        except OSError:
            if not self.closed.is_set():
                raise
        finally:
            self.stop()

    def _video_loop(self, sock):
        if read_exact(sock, 4) != b"h264":
            raise LinkError(self._why())
        while True:
            head = read_exact(sock, 12)
            if head[0] & 0x80:  # new picture size: turned, folded or unfolded
                self.size = struct.unpack(">II", head[4:])
                if self.video:
                    self.video.stop()
                self.link.resized.emit(*self.size)
                self.video = Video(self.link.image, self.link.target(self.size))
                continue
            data = read_exact(sock, struct.unpack(">I", head[8:])[0])
            self.video.push(data, bool(head[0] & 0x40))
            err = self.video.error()
            if err:
                raise LinkError(f"Video problem: {err}")

    def _audio_loop(self, sock):
        try:
            if read_exact(sock, 4) != b"opus":
                return  # phone can't share sound (Android 10 or older); the picture still works
            self.audio = Audio(self.link.settings.value("muted", False, bool))
            while True:
                head = read_exact(sock, 12)
                data = read_exact(sock, struct.unpack(">I", head[8:])[0])
                if not head[0] & 0x40:
                    self.audio.push(data)
        except (EOFError, OSError):
            pass

    def _control_loop(self, sock):
        try:
            while True:
                t = read_exact(sock, 1)[0]
                if t == 0:
                    text = read_exact(sock, struct.unpack(">I", read_exact(sock, 4))[0]).decode(errors="replace")
                    self.link.clipboard.emit(text)
                elif t == 1:
                    read_exact(sock, 8)
                elif t == 2:
                    read_exact(sock, struct.unpack(">HH", read_exact(sock, 4))[1])
                else:
                    return
        except (EOFError, OSError):
            pass

    def send(self, kind, fmt="", *args, tail=b""):
        if self.control is None or self.closed.is_set():
            return
        try:
            with self.wlock:
                self.control.sendall(struct.pack(">B" + fmt, kind, *args) + tail)
        except OSError:
            pass

    # what the window calls
    def key(self, code, action=None, repeat=0, meta=0):
        for a in ((DOWN, UP) if action is None else (action,)):
            self.send(KEYCODE, "BIII", a, code, repeat, meta)

    def text(self, s):
        if s.isascii():
            raw = s.encode()
            self.send(TEXT, "I", len(raw), tail=raw)
        else:  # the phone can only "type" plain characters, so accents and emoji are pasted
            self.paste(s)

    def paste(self, s, now=True):
        raw = s.encode()[:200_000].decode(errors="ignore").encode()
        self.send(SET_CLIP, "Q?I", 0, now, len(raw), tail=raw)

    def touch(self, action, x, y, finger=FINGER):
        w, h = self.size
        if w and h:
            x, y = min(max(int(x * w), 0), w - 1), min(max(int(y * h), 0), h - 1)
            self.send(TOUCH, "BqiiHHHII", action, finger, x, y, w, h, 0 if action == UP else 0xFFFF, 0, 0)

    def scroll(self, x, y, dx, dy):
        w, h = self.size

        def fixed(v):
            return max(-0x8000, min(0x7FFF, int(v / 16 * 0x8000)))

        if w and h:
            self.send(SCROLL, "iiHHhhI", int(x * w), int(y * h), w, h, fixed(dx), fixed(dy), 0)

    def stop(self):
        if self.closed.is_set():
            return
        self.closed.set()
        for s in self.socks:
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            s.close()
        for p in (self.video, self.audio):
            if p:
                p.stop()
        if self.proc:
            try:
                self.proc.wait(2)  # lets the phone put its screen and settings back
            except subprocess.TimeoutExpired:
                self.proc.terminate()
        if self.port:
            self.adb.run("forward", "--remove", f"tcp:{self.port}", serial=self.serial, timeout=5)


# ------------------------------------------------------------------ finding the phone

class Link(QObject):
    """Background thread: find the phone, mirror it, and find it again when it drops."""
    status = Signal(str, str)     # title, detail
    setup = Signal(object)        # QR rows, or None
    started = Signal(object, str)
    resized = Signal(int, int)
    frame = Signal()
    ended = Signal()
    clipboard = Signal(str)
    offer = Signal(str, str)
    toast = Signal(str)

    def __init__(self, settings):
        super().__init__()
        self.settings, self.adb = settings, Adb()
        self.session = None
        self.quit = threading.Event()
        self.want_setup = threading.Event()
        self.pairing = None
        self.latest, self.pending = None, False
        self.armed = False
        self.box = (400, 800)
        self.thread = threading.Thread(target=self._loop, daemon=True)

    def image(self, img):  # decoder thread; skips pictures the window hasn't had time for
        self.latest = img
        if not self.pending:
            self.pending = True
            self.frame.emit()

    def target(self, video):
        """Picture size for the current window: never bigger than the video itself."""
        vw, vh = video
        k = min(self.box[0] / vw, self.box[1] / vh, 1)
        return round(vw * k), round(vh * k)

    def fit(self, w, h):
        self.box = (w, h)
        s = self.session
        if s and s.video and s.size[0]:
            s.video.resize(self.target(s.size))

    def _pick(self):
        """(serial, state) of the phone to use. Sticks to the phone from last time when it's among several."""
        devs = self.adb.devices()
        ready = [d for d in devs if d[1] == "device"]
        devs = [d for d in devs if d[1] != "offline"]
        if len(ready) > 1 and self.settings.value("phone"):
            for d in ready:
                if self._id(d[0]) == self.settings.value("phone"):
                    return d
        return ready[0] if ready else devs[0] if devs else (None, None)

    def _id(self, serial):
        return self.adb.run("shell", "getprop", "ro.serialno", serial=serial)[1].strip()

    def _loop(self):
        misses = 0
        while not self.quit.is_set():
            if not self.adb.exe:
                self.status.emit("adb isn't installed", "Run: sudo dnf install android-tools")
                self.quit.wait(5)
                self.adb = Adb()
                continue
            if not SERVER_FILE.exists():
                self.status.emit("One file is missing", "Run ~/Helm/pc/install-phone.sh, then open this again.")
                self.quit.wait(5)
                continue
            serial, state = self._pick()
            if state == "device":
                self._end_pairing()
                self.want_setup.clear()
                misses = 0
                self._mirror(serial)
                continue
            if state in ("unauthorized", "authorizing"):
                self._end_pairing()
                self.status.emit("Check your phone", "Tick “Always allow from this computer”, then tap Allow.")
                self.quit.wait(1)
                continue
            if self.want_setup.is_set() or not self.settings.value("phone"):
                self._pair()
                self.quit.wait(1)
                continue
            misses += 1
            self.status.emit("Looking for your phone…", "Same Wi-Fi as this PC? Opening Helm on the phone for a "
                             "moment wakes the connection. A USB cable works too." if misses > 3 else "")
            self.adb.connect_known()
            if misses > 1 and self.settings.value("away", False, bool):
                self.adb.run("connect", AWAY_ADDR, timeout=16)
            self.quit.wait(1)

    def _mirror(self, serial):
        self.status.emit("Connecting…", "")
        self.session = Session(self, serial)
        t0 = time.time()
        try:
            if self._arm_away(serial):
                return
            self.settings.setValue("phone", self._id(serial))
            self.session.run()
        except LinkError as e:
            self.status.emit("That didn't work", str(e))
            self.quit.wait(4)
        except Exception as e:  # keep the window alive and say what happened
            self.status.emit("That didn't work", f"{type(e).__name__}: {e}")
            self.quit.wait(4)
        finally:
            self.session.stop()
            self.ended.emit()
            if serial == AWAY_ADDR:
                self.adb.run("disconnect", AWAY_ADDR, timeout=5)  # so home Wi-Fi gets a chance again
        if time.time() - t0 < 3:
            self.quit.wait(1)

    # first-time setup
    def _pair(self):
        if self.pairing and self.pairing.poll() is None:
            return
        env = dict(os.environ, TERM="xterm-256color")
        self.pairing = subprocess.Popen([self.adb.exe, "pair", "--qr"], stdin=subprocess.DEVNULL,
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env)
        threading.Thread(target=self._read_pairing, args=(self.pairing,), daemon=True).start()

    def _read_pairing(self, proc):
        text, shown = "", False
        for line in proc.stdout:
            text += line
            if not shown and "Waiting" in line:
                shown = True
                self.setup.emit(parse_qr(text))
        proc.wait()
        if not shown and not self.quit.is_set() and proc is self.pairing:
            self.setup.emit(None)  # an older adb without QR pairing: the cable still works

    def _end_pairing(self):
        p, self.pairing = self.pairing, None
        if p and p.poll() is None:
            p.terminate()

    # things the phone has to allow once, asked in the window
    def check_offers(self, serial):
        """Ask for what isn't settled yet: first reconnecting at home, then working away from home."""
        done = self.settings.value("reconnect_asked", False, bool)
        away_done = self.settings.value("away_asked", False, bool) or not helm_config("away", "")
        if (done and away_done) or serial == AWAY_ADDR:
            return
        _, out = self.adb.run("shell", "dumpsys", "package", PHONE_APP, serial=serial)
        if SECURE not in out:
            return  # Helm isn't on this phone, or is too old
        granted = f"{SECURE}: granted=true" in out
        if not granted and not done:
            self.offer.emit("reconnect", serial)
        elif granted and not away_done:
            self.offer.emit("away", serial)

    def answer(self, kind, serial, yes):
        def work():
            ok = True
            if yes and kind == "reconnect":
                code, out = self.adb.run("shell", "pm", "grant", PHONE_APP, SECURE, serial=serial)
                ok = code == 0 and "xception" not in out
                self.toast.emit("Done. Open Helm on the phone once to start it." if ok else "The phone refused that.")
            if ok:
                self.settings.setValue(f"{kind}_asked", True)
            if yes and kind == "away":
                self.set_away(serial, True)
            elif ok:
                self.check_offers(serial)
        threading.Thread(target=work, daemon=True).start()

    def set_away(self, serial, on):
        # The battery exemption is also how the Helm app knows it may keep its connection to this PC
        code, out = self.adb.run("shell", "cmd", "deviceidle", "whitelist", ("+" if on else "-") + PHONE_APP, serial=serial)
        if code:
            self.toast.emit(f"The phone refused that: {out[-100:]}")
            return
        self.settings.setValue("away", on)
        self.toast.emit("Done. Open Helm on the phone once to start it." if on else "Off. It only works at home now.")
        time.sleep(1.5)
        if on:
            self.armed = False
            self._arm_away(serial)
        elif serial != AWAY_ADDR:
            self.adb.run("usb", serial=serial)  # closes the port again

    def _arm_away(self, serial):
        """Open the phone's adb port, which Android closes at every restart. True if that restarts the connection."""
        if self.armed or serial == AWAY_ADDR or not self.settings.value("away", False, bool):
            return False
        self.armed = True
        # Without this, adb stops on the phone as soon as it leaves the Wi-Fi
        self.adb.run("shell", "settings", "put", "global", "adb_enabled", "1", serial=serial)
        if self.adb.run("shell", "getprop", PORT_PROP, serial=serial)[1].strip() == "5555":
            return False
        self.adb.run("tcpip", "5555", serial=serial)
        self.quit.wait(2)
        return True

    def send_files(self, paths):
        s = self.session

        def work():
            for p in paths:
                name = os.path.basename(p)
                self.toast.emit(f"Sending {name}…")
                if p.lower().endswith(".apk"):
                    code, out = self.adb.run("install", "-r", p, serial=s.serial, timeout=600)
                else:
                    dest = f"/sdcard/Download/{name}"
                    code, out = self.adb.run("push", p, dest, serial=s.serial, timeout=3600)
                    raw = dest.encode()
                    if not code:
                        s.send(SCAN_FILE, "I", len(raw), tail=raw)
                what = "Installed" if p.lower().endswith(".apk") else "In Download on your phone:"
                self.toast.emit(f"Couldn't send {name}: {out[-120:]}" if code else f"{what} {name}")
        if s:
            threading.Thread(target=work, daemon=True).start()

    def close(self):
        self.quit.set()
        self._end_pairing()
        if self.session:
            self.session.stop()


# ------------------------------------------------------------------ window

BAR, BEZEL, GAP = 46, 9, 6
BG, FG, MUTED = QColor("#0b0b0d"), QColor("#f2f2f4"), QColor("#9a9aa2")


class IconButton(QWidget):
    clicked = Signal()

    def __init__(self, parent, shape, tip):
        super().__init__(parent)
        self.shape = shape
        self.setToolTip(tip)
        self.setAccessibleName(tip)
        self.setFixedSize(34, 34)
        self.setCursor(Qt.PointingHandCursor)

    def enterEvent(self, _):
        self.update()

    leaveEvent = enterEvent

    def mousePressEvent(self, e):
        e.accept()

    def mouseReleaseEvent(self, e):
        if self.rect().contains(e.position().toPoint()):
            self.clicked.emit()

    def paintEvent(self, _):
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        if self.underMouse():
            p.setPen(Qt.NoPen)
            p.setBrush(QColor(200, 50, 50) if self.shape == "close" else QColor(255, 255, 255, 34))
            p.drawEllipse(self.rect().adjusted(2, 2, -2, -2))
        p.setPen(QPen(FG, 1.8, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
        p.setBrush(Qt.NoBrush)
        p.translate(17, 17)
        if self.shape == "back":
            p.drawPolyline([QPointF(3, -6), QPointF(-3, 0), QPointF(3, 6)])
        elif self.shape == "home":
            p.drawEllipse(QPointF(0, 0), 5.5, 5.5)
        elif self.shape == "recents":
            for x in (-5, 0, 5):
                p.drawLine(QPointF(x, -5), QPointF(x, 5))
        elif self.shape == "menu":
            p.setPen(Qt.NoPen)
            p.setBrush(FG)
            for x in (-5, 0, 5):
                p.drawEllipse(QPointF(x, 0), 1.7, 1.7)
        elif self.shape == "close":
            p.drawLine(QPointF(-4, -4), QPointF(4, 4))
            p.drawLine(QPointF(-4, 4), QPointF(4, -4))


class PhoneWindow(QWidget):
    def __init__(self, settings):
        super().__init__(None, Qt.FramelessWindowHint | Qt.Window)
        self.settings = settings
        self.setAttribute(Qt.WA_TranslucentBackground)
        self.setMouseTracking(True)
        self.setAcceptDrops(True)
        self.setAttribute(Qt.WA_InputMethodEnabled, False)
        self.setWindowTitle("Phone")
        self.setMinimumSize(220, 260)

        self.video = (1080, 2340)
        self.area = float(settings.value("area", 0) or 0)
        self.session, self.img, self.name = None, None, "Phone"
        self.title, self.detail, self.qr, self.setting_up = "Looking for your phone…", "", None, False
        self.toast_text, self.finger, self.pinch = "", None, False
        self.bar_on, self.self_sized = True, None
        self.grant_kind, self.grant_serial = "", None

        self.back = IconButton(self, "back", "Back (Esc)")
        self.home = IconButton(self, "home", "Home (Ctrl+1)")
        self.recents = IconButton(self, "recents", "Recent apps (Ctrl+2)")
        self.menu = IconButton(self, "menu", "More")
        self.x = IconButton(self, "close", "Close")
        self.back.clicked.connect(lambda: self.key(K_BACK))
        self.home.clicked.connect(lambda: self.key(K_HOME))
        self.recents.clicked.connect(lambda: self.key(K_RECENTS))
        self.menu.clicked.connect(self.show_menu)
        self.x.clicked.connect(self.close)
        self.again = QPushButton("Set up this phone again", self)
        self.again.setCursor(Qt.PointingHandCursor)
        self.again.setStyleSheet("QPushButton{color:#f2f2f4;background:#2a2a30;border:0;border-radius:14px;"
                                 "padding:8px 16px}QPushButton:hover{background:#3a3a42}")
        self.again.clicked.connect(self.start_setup)
        self.again.hide()

        self.hide_bar = QTimer(self, singleShot=True, interval=700)
        self.hide_bar.timeout.connect(self._bar_off)
        self.snap = QTimer(self, singleShot=True, interval=250)
        self.snap.timeout.connect(self._snap)
        self.toast_timer = QTimer(self, singleShot=True, interval=3500)
        self.toast_timer.timeout.connect(lambda: self.show_toast(""))

        self.link = link = Link(settings)
        link.status.connect(self.on_status)
        link.setup.connect(self.on_setup)
        link.started.connect(self.on_started)
        link.resized.connect(self.on_resized)
        link.frame.connect(self.on_frame)
        link.ended.connect(self.on_ended)
        link.clipboard.connect(self.on_clipboard)
        link.offer.connect(self.on_offer)
        link.toast.connect(self.show_toast)
        self.fit_window()

    # -------------------------------------------------- geometry

    def body(self):
        """The phone, bezel included: centred under the bar, always in the phone's own proportions."""
        w, h = self.width() - 2 * BEZEL, self.height() - BAR - GAP - 2 * BEZEL
        k = min(w / self.video[0], h / self.video[1])
        bw, bh = self.video[0] * k + 2 * BEZEL, self.video[1] * k + 2 * BEZEL
        return QRectF((self.width() - bw) / 2, BAR + GAP, bw, bh)

    def screen_rect(self):
        return self.body().adjusted(BEZEL, BEZEL, -BEZEL, -BEZEL)

    def radius(self):
        return max(14, min(self.body().width(), self.body().height()) * 0.085)

    def fit_window(self):
        """Give the window the phone's shape, keeping about the same size when it turns or unfolds."""
        avail = (self.screen() or QGuiApplication.primaryScreen()).availableGeometry()
        vw, vh = self.video
        max_w, max_h = avail.width() * 0.92, avail.height() * 0.92 - BAR - GAP - 2 * BEZEL
        if not self.area:
            h = max_h * 0.88
            self.area = h * h * 1080 / 2340
        h = math.sqrt(self.area * vh / vw)
        k = min(1, max_h / h, max_w / (h * vw / vh))
        h *= k
        size = (round(h * vw / vh) + 2 * BEZEL, round(h) + BAR + GAP + 2 * BEZEL)
        self.self_sized = size
        self.resize(*size)

    def resizeEvent(self, _):
        x = self.width()
        for b, off in ((self.x, 38), (self.menu, 74), (self.recents, 116), (self.home, 150), (self.back, 184)):
            b.move(x - off, 6)
        if (self.width(), self.height()) != self.self_sized:
            self.snap.start()  # the user is dragging an edge
        self.sync_size()
        self._mask()

    def _snap(self):
        r = self.screen_rect()
        self.area = r.width() * r.height()
        self.settings.setValue("area", self.area)
        if not (self.isMaximized() or self.isFullScreen()):
            self.fit_window()

    def sync_size(self):
        r, d = self.screen_rect(), self.devicePixelRatioF()
        self.link.fit(round(r.width() * d), round(r.height() * d))
        r = self.body()
        self.again.adjustSize()
        self.again.move(round(r.center().x() - self.again.width() / 2), round(r.bottom() - 90))

    def _mask(self):
        """Clicks beside the phone go to whatever is behind it."""
        region = QRegion(self.body().toAlignedRect())
        if self.bar_on:
            region += QRegion(0, 0, self.width(), BAR + GAP)
        self.setMask(region)

    def _show_bar(self, on):
        if on != self.bar_on:
            self.bar_on = on
            for b in (self.back, self.home, self.recents, self.menu, self.x):
                b.setVisible(on)
            self._mask()
            self.update()

    def _bar_off(self):
        if self.session and not self.underMouse():
            self._show_bar(False)

    def enterEvent(self, _):
        self.hide_bar.stop()
        self._show_bar(True)

    def leaveEvent(self, _):
        if not self.finger:
            self.hide_bar.start()

    # -------------------------------------------------- news from the phone

    def on_status(self, title, detail):
        self.title, self.detail, self.setting_up = title, detail, False
        self.again.setVisible(title.startswith("Looking") and bool(detail))
        self._show_bar(True)
        self.update()

    def on_setup(self, qr):
        self.qr, self.setting_up = qr, True
        self.again.hide()
        self._show_bar(True)
        self.update()

    def start_setup(self):
        self.link.want_setup.set()
        self.again.hide()

    def on_started(self, session, name):
        self.session, self.name, self.setting_up = session, name or "Phone", False
        self.setWindowTitle(self.name)
        self.again.hide()

    def on_resized(self, w, h):
        self.finger = None
        if (w, h) != self.video:
            self.video = (w, h)
            self.fit_window()
            self.sync_size()
            self._mask()
        self.update()

    def on_frame(self):
        self.link.pending = False
        self.img = self.link.latest
        self.update(self.screen_rect().toAlignedRect())

    def on_ended(self):
        self.session, self.finger, self.img = None, None, None
        self.grant_serial = None
        self.link.latest = None
        self.update()

    def on_clipboard(self, text):
        QGuiApplication.clipboard().setText(text)

    def on_offer(self, kind, serial):
        if self.session:
            self.grant_kind, self.grant_serial = kind, serial
            self.update()

    def show_toast(self, text):
        self.toast_text = text
        if text:
            self.toast_timer.start()
        self.update()

    # -------------------------------------------------- drawing

    def paintEvent(self, _):
        p = QPainter(self)
        p.setRenderHints(QPainter.Antialiasing | QPainter.SmoothPixmapTransform)
        if self.bar_on:
            p.setPen(Qt.NoPen)
            p.setBrush(QColor(28, 28, 32, 240))
            p.drawRoundedRect(QRectF(0, 0, self.width(), BAR), 16, 16)
            p.setPen(FG)
            f = QFont(self.font())
            f.setWeight(QFont.DemiBold)
            p.setFont(f)
            room = QRectF(16, 0, self.width() - 16 - 190, BAR)
            p.drawText(room, Qt.AlignVCenter | Qt.AlignLeft,
                       p.fontMetrics().elidedText(self.name, Qt.ElideRight, int(room.width())))
        body, scr, rad = self.body(), self.screen_rect(), self.radius()
        p.setPen(QPen(QColor(70, 70, 76), 1))
        p.setBrush(BG)
        p.drawRoundedRect(body.adjusted(.5, .5, -.5, -.5), rad, rad)
        clip = QPainterPath()
        clip.addRoundedRect(scr, rad - BEZEL * .8, rad - BEZEL * .8)
        if self.session and self.img:
            # A brush rather than a clip, because clipping leaves jagged corners
            b = QBrush(self.img)
            t = b.transform()
            t.translate(scr.x(), scr.y())
            t.scale(scr.width() / self.img.width(), scr.height() / self.img.height())
            b.setTransform(t)
            p.setPen(Qt.NoPen)
            p.setBrush(b)
            p.drawPath(clip)
            if self.pinch and self.finger:
                p.setBrush(QColor(255, 255, 255, 120))
                x, y = self.finger
                for fx, fy in ((x, y), (1 - x, 1 - y)):
                    p.drawEllipse(QPointF(scr.x() + fx * scr.width(), scr.y() + fy * scr.height()), 11, 11)
        elif self.setting_up:
            self.paint_setup(p, scr)
        else:
            self.paint_message(p, scr, self.title, self.detail)
        if self.grant_serial:
            self.paint_offer(p)
        elif self.toast_text:
            r = self.offer_rect()
            r.setHeight(54)
            p.setPen(Qt.NoPen)
            p.setBrush(QColor(20, 20, 24, 235))
            p.drawRoundedRect(r, 16, 16)
            p.setPen(FG)
            p.drawText(r.adjusted(14, 4, -14, -4), Qt.AlignCenter | Qt.TextWordWrap, self.toast_text)

    def paint_message(self, p, r, title, detail):
        f = QFont(self.font())
        f.setPointSizeF(f.pointSizeF() * 1.35)
        f.setWeight(QFont.DemiBold)
        p.setFont(f)
        p.setPen(FG)
        mid = r.center().y()
        p.drawText(QRectF(r.x() + 20, mid - 90, r.width() - 40, 80), Qt.AlignHCenter | Qt.AlignBottom | Qt.TextWordWrap, title)
        p.setFont(self.font())
        p.setPen(MUTED)
        p.drawText(QRectF(r.x() + 24, mid + 2, r.width() - 48, 150), Qt.AlignHCenter | Qt.AlignTop | Qt.TextWordWrap, detail)

    def paint_setup(self, p, r):
        steps = ("On the phone, turn on Developer options: Settings › About phone › Software information, "
                 "then tap Build number 7 times.",
                 "Settings › Developer options › turn on Wireless debugging, and tick “Always allow”.",
                 "Tap the words Wireless debugging › Pair device with QR code, and scan this:")
        if not self.qr:
            steps = (steps[0], "Settings › Developer options › turn on USB debugging.",
                     "Plug the phone into this PC with a USB cable and tap Allow on the phone.")
        x, w, y = r.x() + 20, r.width() - 40, r.y() + 30
        f = QFont(self.font())
        f.setPointSizeF(f.pointSizeF() * 1.35)
        f.setWeight(QFont.DemiBold)
        p.setFont(f)
        p.setPen(FG)
        p.drawText(QRectF(x, y, w, 34), Qt.AlignLeft | Qt.AlignVCenter, "Set up your phone")
        y += 46
        p.setFont(self.font())
        for i, s in enumerate(steps, 1):
            box = p.boundingRect(QRectF(x + 26, y, w - 26, 300), Qt.AlignLeft | Qt.TextWordWrap, s)
            p.setPen(MUTED)
            p.drawText(QRectF(x, y, 24, 24), Qt.AlignLeft, f"{i}")
            p.setPen(FG)
            p.drawText(box, Qt.AlignLeft | Qt.TextWordWrap, s)
            y = box.bottom() + 14
        if self.qr:
            n = len(self.qr[0])
            m = len(self.qr)
            cell = math.floor(min(w, r.bottom() - 24 - y) / max(n, m))
            left = round(r.center().x() - cell * n / 2)
            p.setRenderHint(QPainter.Antialiasing, False)
            p.fillRect(left, round(y), cell * n, cell * n, Qt.white)
            for j, row in enumerate(self.qr[:n]):
                for i, dark in enumerate(row):
                    if dark:
                        p.fillRect(left + i * cell, round(y) + j * cell, cell, cell, Qt.black)
            p.setRenderHint(QPainter.Antialiasing)

    def offer_rect(self):
        r = self.screen_rect()
        w = min(r.width() - 20, 420)
        return QRectF(r.center().x() - w / 2, r.bottom() - 178, w, 164)

    def offer_buttons(self):
        r = self.offer_rect()
        return (QRectF(r.right() - 90, r.bottom() - 44, 78, 34), QRectF(r.right() - 186, r.bottom() - 44, 88, 34))

    def paint_offer(self, p):
        r = self.offer_rect()
        yes, no = self.offer_buttons()
        p.setPen(Qt.NoPen)
        p.setBrush(QColor(20, 20, 24, 245))
        p.drawRoundedRect(r, 18, 18)
        p.setBrush(QColor("#3b82f6"))
        p.drawRoundedRect(yes, 12, 12)
        p.setBrush(QColor("#33333a"))
        p.drawRoundedRect(no, 12, 12)
        p.setPen(FG)
        p.drawText(yes, Qt.AlignCenter, "Allow")
        p.drawText(no, Qt.AlignCenter, "Not now")
        p.drawText(r.adjusted(16, 12, -16, -50), Qt.AlignLeft | Qt.TextWordWrap,
                   "Reconnect without setup next time? Helm on your phone may then turn on wireless debugging "
                   "by itself, only at home." if self.grant_kind == "reconnect" else
                   "Also work when the phone isn't home, through your VPS? This turns on USB debugging and leaves its "
                   "network port open on the phone. Only computers it trusts, like this PC, can use it.")

    # -------------------------------------------------- mouse

    def at(self, pos, clamp=False):
        r = self.screen_rect()
        x, y = (pos.x() - r.x()) / r.width(), (pos.y() - r.y()) / r.height()
        if clamp:
            return min(max(x, 0), 1), min(max(y, 0), 1)
        return (x, y) if 0 <= x < 1 and 0 <= y < 1 else None

    def edge(self, pos):
        b = self.body()
        if self.at(pos) or not b.contains(pos):
            return Qt.Edges()
        e, m = Qt.Edges(), BEZEL + 16
        if pos.x() < b.left() + m:
            e |= Qt.LeftEdge
        if pos.x() > b.right() - m:
            e |= Qt.RightEdge
        if pos.y() > b.bottom() - m:
            e |= Qt.BottomEdge
        return e

    def mousePressEvent(self, e):
        pos, at = e.position(), self.at(e.position())
        if pos.y() < BAR + GAP:
            if e.button() == Qt.LeftButton:
                self.windowHandle().startSystemMove()
            return
        if self.grant_serial and self.offer_rect().contains(pos):
            yes, no = self.offer_buttons()
            if not (yes.contains(pos) or no.contains(pos)):
                return
            kind, serial, self.grant_serial = self.grant_kind, self.grant_serial, None
            self.link.answer(kind, serial, yes.contains(pos))
            self.update()
            return
        if not at:
            edges = self.edge(pos)
            if e.button() == Qt.LeftButton and edges:
                self.windowHandle().startSystemResize(edges)
            return
        s = self.session
        if not s:
            if e.button() == Qt.LeftButton and not self.setting_up:
                self.windowHandle().startSystemMove()
            return
        if e.button() == Qt.LeftButton:
            self.finger, self.pinch = at, bool(e.modifiers() & Qt.ControlModifier)
            s.touch(DOWN, *at)
            if self.pinch:
                s.touch(DOWN, 1 - at[0], 1 - at[1], FINGER2)
        elif e.button() in (Qt.RightButton, Qt.BackButton):
            s.send(BACK_OR_ON, "B", DOWN)
            s.send(BACK_OR_ON, "B", UP)
        elif e.button() == Qt.MiddleButton:
            s.key(K_HOME)

    def mouseMoveEvent(self, e):
        if self.finger and self.session:
            self.finger = at = self.at(e.position(), clamp=True)
            self.session.touch(MOVE, *at)
            if self.pinch:
                self.session.touch(MOVE, 1 - at[0], 1 - at[1], FINGER2)
            return
        edges = self.edge(e.position()) if e.position().y() > BAR + GAP else Qt.Edges()
        side = edges & (Qt.LeftEdge | Qt.RightEdge)
        self.setCursor(Qt.ArrowCursor if not edges else
                       (Qt.SizeFDiagCursor if edges & Qt.RightEdge else Qt.SizeBDiagCursor)
                       if side and edges & Qt.BottomEdge else Qt.SizeHorCursor if side else Qt.SizeVerCursor)

    def mouseReleaseEvent(self, e):
        if e.button() == Qt.LeftButton and self.finger:
            self.lift()
            if not self.underMouse():
                self.hide_bar.start()

    def lift(self):
        at, self.finger = self.finger, None
        if at and self.session:
            if self.pinch:
                self.session.touch(UP, 1 - at[0], 1 - at[1], FINGER2)
            self.session.touch(UP, *at)
        self.pinch = False
        self.update()

    def wheelEvent(self, e):
        at = self.at(e.position())
        if at and self.session:
            d = e.angleDelta()
            self.session.scroll(*at, d.x() / 120, d.y() / 120)

    # -------------------------------------------------- keyboard and clipboard

    def key(self, code):
        if self.session:
            self.session.key(code)

    def focusNextPrevChild(self, _next):
        return False  # Tab belongs to the phone

    def keyPressEvent(self, e):
        s, k, mods = self.session, e.key(), e.modifiers()
        ctrl = bool(mods & Qt.ControlModifier)
        if ctrl and k == Qt.Key_Q:
            self.close()
        elif not s or mods & Qt.MetaModifier:
            return
        elif ctrl and k in (Qt.Key_1, Qt.Key_2, Qt.Key_3):
            if k == Qt.Key_3:
                s.send(NOTIFICATIONS)
            else:
                s.key(K_HOME if k == Qt.Key_1 else K_RECENTS)
        elif ctrl and k == Qt.Key_V:
            s.paste(QGuiApplication.clipboard().text())
        elif k in KEYS:
            s.key(KEYS[k], DOWN, int(e.isAutoRepeat()), self.meta(e))
        elif ctrl:
            code = 29 + k - Qt.Key_A if Qt.Key_A <= k <= Qt.Key_Z else 7 + k - Qt.Key_0 if Qt.Key_0 <= k <= Qt.Key_9 else 0
            if code:
                s.key(code, meta=self.meta(e))
        elif e.text() and e.text().isprintable():
            s.text(e.text())

    def keyReleaseEvent(self, e):
        if self.session and e.key() in KEYS and not e.isAutoRepeat():
            self.session.key(KEYS[e.key()], UP, 0, self.meta(e))

    @staticmethod
    def meta(e):
        m = e.modifiers()
        shift = m & Qt.ShiftModifier or e.key() == Qt.Key_Backtab
        return (META_SHIFT if shift else 0) | (META_CTRL if m & Qt.ControlModifier else 0) | \
            (META_ALT if m & Qt.AltModifier else 0)

    def changeEvent(self, e):
        if e.type() == QEvent.ActivationChange and not self.isActiveWindow() and self.finger:
            self.lift()
        super().changeEvent(e)

    # -------------------------------------------------- files

    def dragEnterEvent(self, e):
        if self.session and e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e):
        files = [u.toLocalFile() for u in e.mimeData().urls() if u.isLocalFile() and os.path.isfile(u.toLocalFile())]
        if files:
            e.acceptProposedAction()
            self.link.send_files(files)
        else:
            self.show_toast("Only files can be sent, not folders.")

    # -------------------------------------------------- menu

    def show_menu(self):
        m, s = QMenu(self), self.session

        def add(text, fn, checked=None, needs=True):
            a = QAction(text, m)
            if checked is not None:
                a.setCheckable(True)
                a.setChecked(checked)
            a.triggered.connect(fn)
            a.setEnabled(bool(s) or not needs)
            m.addAction(a)

        add("Notifications", lambda: s.send(NOTIFICATIONS))
        add("Quick settings", lambda: s.send(QUICK_SETTINGS))
        add("Rotate", lambda: s.send(ROTATE))
        add("Power button", lambda: s.key(K_POWER))
        add("Save a screenshot", self.screenshot)
        m.addSeparator()
        add("Keep the phone's own screen dark", self.set_dark, self.settings.value("dark", True, bool), False)
        add("Mute phone sound here", self.set_muted, self.settings.value("muted", False, bool), False)
        if helm_config("away", ""):
            add("Also work away from home", self.set_away, self.settings.value("away", False, bool))
        m.addSeparator()
        add("Shortcuts", self.show_help, needs=False)
        add("Set up another phone", self.forget, needs=False)
        m.exec(self.menu.mapToGlobal(self.menu.rect().bottomLeft()))

    def set_dark(self, on):
        self.settings.setValue("dark", on)
        if self.session:
            self.session.send(DISPLAY_POWER, "?", not on)

    def set_away(self, on):
        self.settings.setValue("away_asked", True)
        threading.Thread(target=self.link.set_away, args=(self.session.serial, on), daemon=True).start()

    def set_muted(self, on):
        self.settings.setValue("muted", on)
        if self.session and self.session.audio:
            self.session.audio.mute(on)

    def screenshot(self):
        s = self.session
        folder = Path.home() / "Pictures"

        def work():
            folder.mkdir(exist_ok=True)
            path = folder / time.strftime("Phone %Y-%m-%d %H.%M.%S.png")
            try:
                r = subprocess.run([s.adb.exe, "-s", s.serial, "exec-out", "screencap", "-p"],
                                   capture_output=True, timeout=20)
                start = r.stdout.find(b"\x89PNG")  # phones with two screens print a warning first
                if start < 0:
                    raise OSError("the phone sent no picture")
                path.write_bytes(r.stdout[start:])
                self.link.toast.emit(f"Saved in Pictures: {path.name}")
            except (OSError, subprocess.TimeoutExpired) as e:
                self.link.toast.emit(f"No screenshot: {e}")
        threading.Thread(target=work, daemon=True).start()

    def show_help(self):
        QMessageBox.information(self, "Shortcuts", __doc__.split("\n\n", 2)[2])

    def forget(self):
        self.settings.remove("phone")
        for k in ("reconnect_asked", "away_asked", "away"):
            self.settings.remove(k)
        self.link.want_setup.set()
        self.show_toast("Unplug or disconnect the current phone to set up another.")

    def closeEvent(self, e):
        self.hide()
        self.link.close()
        e.accept()


def main():
    if len(sys.argv) > 1 and sys.argv[1] in ("-h", "--help"):
        print(__doc__)
        return 0
    Gst.init(None)
    QGuiApplication.setDesktopFileName("helm-phone")
    app = QApplication(sys.argv[:1])
    app.setApplicationName("helm-phone")
    app.setApplicationDisplayName("Helm Phone")
    app.setWindowIcon(QIcon.fromTheme("helm-phone"))

    # Opening it twice shows the window that's already there
    name = os.environ.get("HELM_PHONE_INSTANCE", "helm-phone")
    probe = QLocalSocket()
    probe.connectToServer(name)
    if probe.waitForConnected(300):
        probe.write(b"show")
        probe.waitForBytesWritten(300)
        return 0
    QLocalServer.removeServer(name)
    server = QLocalServer()
    server.setSocketOptions(QLocalServer.UserAccessOption)
    server.listen(name)

    if os.environ.get("HELM_PHONE_CONFIG"):
        settings = QSettings(os.environ["HELM_PHONE_CONFIG"], QSettings.IniFormat)
    else:
        settings = QSettings(str(Path.home() / ".config/helm/phone.ini"), QSettings.IniFormat)
    win = PhoneWindow(settings)

    def raise_window():
        server.nextPendingConnection()
        win.showNormal()
        win.raise_()
        win.activateWindow()

    server.newConnection.connect(raise_window)
    signal.signal(signal.SIGINT, lambda *_: win.close())
    signal.signal(signal.SIGTERM, lambda *_: win.close())
    tick = QTimer()  # lets Python notice those signals
    tick.start(300)
    tick.timeout.connect(lambda: None)
    win.show()
    win.link.thread.start()
    code = app.exec()
    win.link.close()
    win.link.thread.join(4)
    return code


if __name__ == "__main__":
    sys.exit(main())
