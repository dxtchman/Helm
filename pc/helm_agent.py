#!/usr/bin/env python3
"""Helm PC agent: lets the Helm phone app control this Fedora KDE PC.

Runs as a systemd user service. Input and screen capture go through the
xdg-desktop-portal RemoteDesktop/ScreenCast portal, so KDE asks once for
permission and remembers it.

Commands:
  helm run            run the service (systemd does this)
  helm pair           show a 6-digit code to pair a phone
  helm approve        show KDE's permission dialog now (do this at the PC)
  helm devices        list paired phones
  helm revoke NAME    unpair a phone
  helm phone          open the phone in a window (Helm Phone)
  helm status         show service status
"""

import asyncio
import base64
import hashlib
import hmac
import http.client
import json
import logging
import os
import secrets
import shutil
import socket
import sys
import threading
import time
from pathlib import Path

VERSION = "1.0.4"
CONFIG_DIR = Path(os.environ.get("XDG_CONFIG_HOME", str(Path.home() / ".config"))) / "helm"
CONFIG = CONFIG_DIR / "config.json"
PAIR_FILE = CONFIG_DIR / "pair.json"
RUNTIME = Path(os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}"))
SOCK = RUNTIME / "helm.sock"

log = logging.getLogger("helm")

DEFAULT_CONFIG = {
    "port": 8765,
    "bind": "0.0.0.0",
    "keep_session": True,
    "devices": [],
    "restore_token": "",
    "away": "",  # public https address (through your VPS); phones pick it up by themselves
    "phone_port": 8766,  # local only: Helm Phone's way to a phone that is away
    "commands": [
        {"id": "terminal", "name": "Open Konsole", "icon": "terminal", "cmd": ["konsole"]},
        {"id": "uptime", "name": "Show uptime", "icon": "info", "cmd": ["uptime", "-p"], "wait": True},
    ],
}

_config_lock = threading.Lock()


def load_config():
    with _config_lock:
        try:
            cfg = json.loads(CONFIG.read_text())
        except FileNotFoundError:
            cfg = {}
        except json.JSONDecodeError as e:
            log.error("config.json is not valid JSON (%s); using defaults", e)
            cfg = {}
        out = json.loads(json.dumps(DEFAULT_CONFIG))
        out.update(cfg)
        return out


def save_config(cfg):
    with _config_lock:
        CONFIG_DIR.mkdir(parents=True, exist_ok=True)
        tmp = CONFIG.with_suffix(".tmp")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(cfg, f, indent=2)
        os.replace(tmp, CONFIG)


def update_config(fn):
    cfg = load_config()
    fn(cfg)
    save_config(cfg)
    return cfg


def display_connected():
    """True if a real monitor output (DP/HDMI/eDP...) is connected right now."""
    for st in Path("/sys/class/drm").glob("card*-*/status"):
        name = st.parent.name
        if "Writeback" in name:
            continue
        try:
            if st.read_text().strip() == "connected":
                return True
        except OSError:
            pass
    return False


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def default_mac():
    try:
        with open("/proc/net/route") as f:
            for line in f.readlines()[1:]:
                parts = line.split()
                if len(parts) > 2 and parts[1] == "00000000":
                    iface = parts[0]
                    return Path(f"/sys/class/net/{iface}/address").read_text().strip(), iface
    except OSError:
        pass
    return "", ""


# ---------------------------------------------------------------- keys

KEYSYMS = {
    "Return": 0xFF0D, "BackSpace": 0xFF08, "Tab": 0xFF09, "Escape": 0xFF1B,
    "Delete": 0xFFFF, "Home": 0xFF50, "Left": 0xFF51, "Up": 0xFF52,
    "Right": 0xFF53, "Down": 0xFF54, "Page_Up": 0xFF55, "Page_Down": 0xFF56,
    "End": 0xFF57, "Insert": 0xFF63, "Print": 0xFF61, "Menu": 0xFF67,
    "Shift_L": 0xFFE1, "Control_L": 0xFFE3, "Alt_L": 0xFFE9, "Super_L": 0xFFEB,
    "space": 0x20, "Caps_Lock": 0xFFE5,
}
for _i in range(1, 13):
    KEYSYMS[f"F{_i}"] = 0xFFBE + _i - 1

SHIFTED = set('ABCDEFGHIJKLMNOPQRSTUVWXYZ~!@#$%^&*()_+{}|:"<>?')
BUTTONS = {"left": 0x110, "right": 0x111, "middle": 0x112, "back": 0x113, "forward": 0x114}


def char_keysym(c):
    o = ord(c)
    if c == "\n":
        return KEYSYMS["Return"]
    if c == "\t":
        return KEYSYMS["Tab"]
    if 0x20 <= o <= 0x7E or 0xA0 <= o <= 0xFF:
        return o
    return 0x01000000 + o


# Physical keys (evdev codes) on a US layout. KDE turns a keysym like "$" into
# the "4" key and drops Shift, so printable ASCII is typed by key position with
# a real Shift press instead. Anything else still goes through keysyms.
KEY_SHIFT = 42
_ROWS = [
    ("`1234567890-=", "~!@#$%^&*()_+", [41, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13]),
    ("qwertyuiop[]\\", "QWERTYUIOP{}|", [16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 43]),
    ("asdfghjkl;'", 'ASDFGHJKL:"', [30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40]),
    ("zxcvbnm,./", "ZXCVBNM<>?", [44, 45, 46, 47, 48, 49, 50, 51, 52, 53]),
]
KEYCODES = {" ": (57, False), "\n": (28, False), "\t": (15, False)}
for _plain, _shifted, _codes in _ROWS:
    for _p, _s, _c in zip(_plain, _shifted, _codes):
        KEYCODES[_p] = (_c, False)
        KEYCODES[_s] = (_c, True)


def keysym_for(name):
    if name in KEYSYMS:
        return KEYSYMS[name]
    if len(name) == 1:
        return char_keysym(name)
    raise ValueError(f"unknown key {name!r}")


# ---------------------------------------------------------------- GLib / portal

class PortalError(Exception):
    pass


class Glib:
    """Runs the GLib main loop in a thread so D-Bus signals and GStreamer work."""

    def __init__(self):
        import gi
        gi.require_version("Gio", "2.0")
        gi.require_version("GLib", "2.0")
        from gi.repository import Gio, GLib
        self.Gio, self.GLib = Gio, GLib
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.loop = GLib.MainLoop()
        threading.Thread(target=self.loop.run, daemon=True, name="glib").start()

    def V(self, fmt, value):
        return self.GLib.Variant(fmt, value)

    def call(self, name, path, iface, method, params=None, reply="()", timeout=5000):
        GLib = self.GLib
        r = self.bus.call_sync(name, path, iface, method, params,
                               GLib.VariantType(reply) if reply else None,
                               self.Gio.DBusCallFlags.NONE, timeout, None)
        return r.unpack() if r is not None else None

    def fire(self, name, path, iface, method, params):
        self.bus.call(name, path, iface, method, params, None,
                      self.Gio.DBusCallFlags.NONE, -1, None, None, None)


class Portal:
    BUS = "org.freedesktop.portal.Desktop"
    PATH = "/org/freedesktop/portal/desktop"
    RD = "org.freedesktop.portal.RemoteDesktop"
    SC = "org.freedesktop.portal.ScreenCast"

    def __init__(self, g, aloop):
        self.g = g
        self.aloop = aloop
        self.session = None
        self.stream = None  # (node_id, width, height)
        self.lock = asyncio.Lock()
        self.sender = g.bus.get_unique_name()[1:].replace(".", "_")
        self._closed_sub = None
        self.last_error = ""

    def _request(self, iface, method, build, timeout=60):
        Gio = self.g.Gio
        token = "helm_" + secrets.token_hex(6)
        path = f"{self.PATH}/request/{self.sender}/{token}"
        ev = threading.Event()
        box = {}

        def on_response(_con, _sender, _path, _iface, _sig, params, *_):
            box["r"] = params.unpack()
            ev.set()

        sid = self.g.bus.signal_subscribe(self.BUS, "org.freedesktop.portal.Request", "Response",
                                          path, None, Gio.DBusSignalFlags.NONE, on_response)
        try:
            self.g.bus.call_sync(self.BUS, self.PATH, iface, method, build(token), None,
                                 Gio.DBusCallFlags.NONE, -1, None)
            if not ev.wait(timeout):
                try:  # take KDE's dialog back down so they don't pile up on screen
                    self.g.bus.call_sync(self.BUS, path, "org.freedesktop.portal.Request", "Close",
                                         None, None, Gio.DBusCallFlags.NONE, 2000, None)
                except Exception:
                    pass
                raise PortalError(f"{method}: no answer (is someone at the PC to approve?)")
        finally:
            self.g.bus.signal_unsubscribe(sid)
        code, results = box["r"]
        if code != 0:
            raise PortalError(f"{method} was {'cancelled' if code == 1 else 'refused'} on the PC")
        return results

    def _start_sync(self, start_timeout=300):
        V = self.g.V
        res = self._request(self.RD, "CreateSession", lambda t: V("(a{sv})", ({
            "handle_token": V("s", t),
            "session_handle_token": V("s", "helm" + secrets.token_hex(4)),
        },)))
        session = res["session_handle"]
        cfg = load_config()
        dev = {"types": V("u", 3), "persist_mode": V("u", 2)}
        if cfg.get("restore_token"):
            dev["restore_token"] = V("s", cfg["restore_token"])
        self._request(self.RD, "SelectDevices",
                      lambda t: V("(oa{sv})", (session, dict(dev, handle_token=V("s", t)))))
        try:
            self._request(self.SC, "SelectSources", lambda t: V("(oa{sv})", (session, {
                "handle_token": V("s", t), "types": V("u", 1),
                "multiple": V("b", False), "cursor_mode": V("u", 2)})))
        except Exception as e:  # some versions dislike cursor_mode
            log.warning("SelectSources with cursor failed (%s); retrying without", e)
            self._request(self.SC, "SelectSources", lambda t: V("(oa{sv})", (session, {
                "handle_token": V("s", t), "types": V("u", 1), "multiple": V("b", False)})))
        res = self._request(self.RD, "Start",
                            lambda t: V("(osa{sv})", (session, "", {"handle_token": V("s", t)})),
                            timeout=start_timeout)
        streams = res.get("streams") or []
        stream = None
        if streams:
            node, props = streams[0]
            w, h = props.get("size", (1920, 1080))
            stream = (node, w, h)
        rt = res.get("restore_token")
        if rt:
            update_config(lambda c: c.__setitem__("restore_token", rt))

        def on_closed(*_):
            log.info("portal session closed")
            self.session = None
            self.stream = None

        if self._closed_sub:
            self.g.bus.signal_unsubscribe(self._closed_sub)
        self._closed_sub = self.g.bus.signal_subscribe(
            self.BUS, "org.freedesktop.portal.Session", "Closed", session, None,
            self.g.Gio.DBusSignalFlags.NONE, on_closed)
        return session, stream

    async def ensure(self, start_timeout=300):
        if self.session:
            return
        async with self.lock:
            if self.session:
                return
            log.info("starting portal session")
            try:
                self.session, self.stream = await self.aloop.run_in_executor(
                    None, self._start_sync, start_timeout)
                self.last_error = ""
            except Exception as e:
                self.last_error = str(e)
                raise PortalError(str(e)) from e
            log.info("portal session ready, stream=%s", self.stream)

    def close(self):
        if self.session:
            try:
                self.g.call(self.BUS, self.session, "org.freedesktop.portal.Session", "Close", None, None)
            except Exception:
                pass
        self.session = None
        self.stream = None

    def open_pipewire(self):
        Gio, GLib = self.g.Gio, self.g.GLib
        ret, fds = self.g.bus.call_with_unix_fd_list_sync(
            self.BUS, self.PATH, self.SC, "OpenPipeWireRemote",
            self.g.V("(oa{sv})", (self.session, {})), GLib.VariantType("(h)"),
            Gio.DBusCallFlags.NONE, -1, None, None)
        return fds.get(ret.unpack()[0])

    # input -------------------------------------------------------------
    def _rd(self, method, fmt, *args):
        if not self.session:
            raise PortalError("no session")
        V = self.g.V
        self.g.fire(self.BUS, self.PATH, self.RD, method, V(fmt, (self.session, {}) + args))

    def motion(self, dx, dy):
        self._rd("NotifyPointerMotion", "(oa{sv}dd)", float(dx), float(dy))

    def motion_abs(self, nx, ny):
        if not self.stream:
            raise PortalError("no screen stream")
        node, w, h = self.stream
        x = min(max(nx, 0.0), 1.0) * (w - 1)
        y = min(max(ny, 0.0), 1.0) * (h - 1)
        self._rd("NotifyPointerMotionAbsolute", "(oa{sv}udd)", node, float(x), float(y))

    def button(self, code, pressed):
        self._rd("NotifyPointerButton", "(oa{sv}iu)", int(code), 1 if pressed else 0)

    def axis(self, dx, dy, finish=False):
        V = self.g.V
        if not self.session:
            raise PortalError("no session")
        self.g.fire(self.BUS, self.PATH, self.RD, "NotifyPointerAxis",
                    V("(oa{sv}dd)", (self.session, {"finish": V("b", finish)}, float(dx), float(dy))))

    def keysym(self, sym, pressed):
        self._rd("NotifyKeyboardKeysym", "(oa{sv}iu)", int(sym), 1 if pressed else 0)

    def keycode(self, code, pressed):
        self._rd("NotifyKeyboardKeycode", "(oa{sv}iu)", int(code), 1 if pressed else 0)

    async def type_char(self, c, by_keycode=True):
        """Types one character, by physical key when it's on a US keyboard."""
        kc = KEYCODES.get(c) if by_keycode else None
        if kc is None:
            sym = char_keysym(c)
            shifted = c in SHIFTED
            if shifted:
                self.keysym(KEYSYMS["Shift_L"], True)
            self.keysym(sym, True)
            self.keysym(sym, False)
            if shifted:
                self.keysym(KEYSYMS["Shift_L"], False)
            return
        code, shifted = kc
        if shifted:
            self.keycode(KEY_SHIFT, True)
            await asyncio.sleep(0.006)
        self.keycode(code, True)
        await asyncio.sleep(0.004)
        self.keycode(code, False)
        if shifted:
            await asyncio.sleep(0.004)
            self.keycode(KEY_SHIFT, False)


# ---------------------------------------------------------------- screen

class Screen:
    def __init__(self, agent):
        self.agent = agent
        self.pipeline = None
        self.frame = None
        self.seq = 0
        self.size = (0, 0)
        self.settings = {"w": 1280, "q": 55, "fps": 20}
        self.subscribers = set()
        self.error = ""
        self._gst = None
        self._gap = 0.05
        self._last_sample = 0.0

    def _gst_mod(self):
        if self._gst is None:
            import gi
            gi.require_version("Gst", "1.0")
            from gi.repository import Gst
            Gst.init(None)
            self._gst = Gst
        return self._gst

    async def subscribe(self, client, settings):
        changed = any(settings.get(k) and settings[k] != self.settings[k] for k in self.settings)
        for k in self.settings:
            if settings.get(k):
                self.settings[k] = int(settings[k])
        self.subscribers.add(client)
        if self.pipeline is None or changed:
            await self.restart()

    def unsubscribe(self, client):
        self.subscribers.discard(client)
        if not self.subscribers:
            self.stop()

    async def restart(self):
        self.stop()
        await self.agent.portal.ensure()
        portal = self.agent.portal
        if not portal.stream:
            raise PortalError("KDE did not share a screen")
        Gst = self._gst_mod()
        fd = await self.agent.aloop.run_in_executor(None, portal.open_pipewire)
        node = portal.stream[0]
        s = self.settings
        w = max(320, min(3840, s["w"]))
        sw, sh = portal.stream[1] or 1920, portal.stream[2] or 1080
        w = min(w, sw) // 2 * 2
        # Fix both sides: KWin's PipeWire caps make videoscale overflow when it
        # has to work out the height itself.
        h = max(2, round(w * sh / sw) // 2 * 2)
        q = max(10, min(95, s["q"]))
        fps = max(2, min(60, s["fps"]))
        # No videorate: it holds each frame until the next one arrives, and KWin only sends
        # frames on change, so the last cursor position showed up late. Instead a leaky
        # queue keeps only the newest frame, and _on_sample paces the encoder to fps.
        self._gap = 1.0 / fps
        self._last_sample = 0.0
        desc = (f"pipewiresrc fd={fd} path={node} always-copy=true do-timestamp=true keepalive-time=500 "
                f"! queue max-size-buffers=1 max-size-bytes=0 max-size-time=0 leaky=downstream "
                f"! videoconvert n-threads=4 ! videoscale n-threads=4 "
                f"! video/x-raw,width={w},height={h},pixel-aspect-ratio=1/1 ! jpegenc quality={q} "
                f"! appsink name=sink emit-signals=true max-buffers=1 drop=true sync=false")
        log.info("screen pipeline: %s", desc)
        pipe = Gst.parse_launch(desc)
        sink = pipe.get_by_name("sink")
        sink.connect("new-sample", self._on_sample)
        bus = pipe.get_bus()
        bus.add_signal_watch()
        bus.connect("message::error", self._on_error)
        self.pipeline = pipe
        self.error = ""
        pipe.set_state(Gst.State.PLAYING)

    def _on_sample(self, sink):
        Gst = self._gst
        sample = sink.emit("pull-sample")
        if sample is None:
            return Gst.FlowReturn.OK
        buf = sample.get_buffer()
        caps = sample.get_caps().get_structure(0)
        ok, info = buf.map(Gst.MapFlags.READ)
        if ok:
            data = bytes(info.data)
            buf.unmap(info)
            size = (caps.get_value("width"), caps.get_value("height"))
            self.agent.aloop.call_soon_threadsafe(self._set_frame, data, size)
        # Pace to fps by holding this streaming thread after the frame is out. Meanwhile
        # the leaky queue swaps in newer frames, so the next one sent is the latest and
        # the final position after a movement is never dropped.
        wait = self._gap - (time.monotonic() - self._last_sample)
        if wait > 0:
            time.sleep(min(wait, 0.5))
        self._last_sample = time.monotonic()
        return Gst.FlowReturn.OK

    def _on_error(self, _bus, msg):
        err, dbg = msg.parse_error()
        log.error("screen error: %s (%s)", err, dbg)
        self.agent.aloop.call_soon_threadsafe(self._failed, str(err.message))

    def _failed(self, text):
        self.error = text
        self.stop()
        for c in list(self.subscribers):
            c.send_soon({"t": "screen_error", "msg": text})

    def _set_frame(self, data, size):
        self.frame = data
        self.seq += 1
        if size != self.size:
            self.size = size
            for c in list(self.subscribers):
                c.send_soon({"t": "screeninfo", "w": size[0], "h": size[1]})
        for c in list(self.subscribers):
            c.frame_event.set()

    def stop(self):
        if self.pipeline is not None:
            Gst = self._gst
            p = self.pipeline
            self.pipeline = None
            p.set_state(Gst.State.NULL)
            try:
                p.get_bus().remove_signal_watch()
            except Exception:
                pass
        self.frame = None


# ---------------------------------------------------------------- system info

class Stats:
    def __init__(self):
        self._cpu = None
        self._net = None
        self._net_t = 0

    def _cpu_pct(self):
        with open("/proc/stat") as f:
            vals = [int(x) for x in f.readline().split()[1:]]
        idle = vals[3] + (vals[4] if len(vals) > 4 else 0)
        total = sum(vals[:8])
        pct = None
        if self._cpu:
            dt, di = total - self._cpu[0], idle - self._cpu[1]
            pct = round(100 * (dt - di) / dt, 1) if dt else 0
        self._cpu = (total, idle)
        return pct

    @staticmethod
    def _hwmon():
        temps = {}
        for d in Path("/sys/class/hwmon").glob("hwmon*"):
            try:
                name = (d / "name").read_text().strip()
            except OSError:
                continue
            t = None
            for f in sorted(d.glob("temp*_input")):
                try:
                    t = int(f.read_text()) / 1000
                    break
                except (OSError, ValueError):
                    pass
            if t is not None:
                temps[name] = t
        return temps

    def _net_rate(self):
        rx = tx = 0
        with open("/proc/net/dev") as f:
            for line in f.readlines()[2:]:
                iface, data = line.split(":", 1)
                if iface.strip() == "lo":
                    continue
                v = data.split()
                rx += int(v[0])
                tx += int(v[8])
        now = time.monotonic()
        rate = None
        if self._net:
            dt = now - self._net_t
            if dt > 0:
                rate = ((rx - self._net[0]) / dt, (tx - self._net[1]) / dt)
        self._net, self._net_t = (rx, tx), now
        return rate

    def snapshot(self):
        out = {"t": "stats"}
        try:
            out["cpu"] = self._cpu_pct()
        except OSError:
            pass
        try:
            mem = {}
            with open("/proc/meminfo") as f:
                for line in f:
                    k, v = line.split(":", 1)
                    mem[k] = int(v.split()[0]) * 1024
            out["mem_used"] = mem["MemTotal"] - mem["MemAvailable"]
            out["mem_total"] = mem["MemTotal"]
        except (OSError, KeyError):
            pass
        temps = self._hwmon()
        for key in ("coretemp", "k10temp", "zenpower", "cpu_thermal"):
            if key in temps:
                out["cpu_temp"] = temps[key]
                break
        if "amdgpu" in temps:
            out["gpu_temp"] = temps["amdgpu"]
        for card in sorted(Path("/sys/class/drm").glob("card[0-9]")):
            try:
                out["gpu"] = int((card / "device/gpu_busy_percent").read_text())
                used = int((card / "device/mem_info_vram_used").read_text())
                total = int((card / "device/mem_info_vram_total").read_text())
                out["vram_used"], out["vram_total"] = used, total
                break
            except (OSError, ValueError):
                continue
        try:
            du = shutil.disk_usage("/")
            out["disk_used"], out["disk_total"] = du.used, du.total
        except OSError:
            pass
        try:
            out["uptime"] = float(Path("/proc/uptime").read_text().split()[0])
        except OSError:
            pass
        try:
            rate = self._net_rate()
            if rate:
                out["net_rx"], out["net_tx"] = rate
        except OSError:
            pass
        try:
            out["load"] = os.getloadavg()[0]
        except OSError:
            pass
        return out


# ---------------------------------------------------------------- apps

ICON_DIRS = [
    Path.home() / ".local/share/icons", Path.home() / ".icons", Path("/usr/share/icons"),
    Path.home() / ".local/share/flatpak/exports/share/icons",
    Path("/var/lib/flatpak/exports/share/icons"),
]
ICON_THEMES = ["hicolor", "breeze", "breeze-dark"]


class Apps:
    def __init__(self, g):
        self.g = g
        self._index = None
        self._cache = None
        self._cache_t = 0
        self._icons = {}

    def _build_index(self):
        idx = {}
        roots = [d / t for d in ICON_DIRS for t in ICON_THEMES] + [Path("/usr/share/pixmaps")]
        for root in roots:
            if not root.is_dir():
                continue
            for dirpath, _dirs, files in os.walk(root):
                for fn in files:
                    stem, ext = os.path.splitext(fn)
                    if ext in (".png", ".svg", ".svgz", ".xpm"):
                        idx.setdefault(stem, []).append(os.path.join(dirpath, fn))
        self._index = idx

    @staticmethod
    def _score(path):
        if path.endswith((".svg", ".svgz")):
            return 1000 if "/symbolic" not in path else 1
        for part in path.split("/"):
            if "x" in part and part.split("x")[0].isdigit():
                n = int(part.split("x")[0])
                return n if n <= 256 else 300 - n / 100
            if part.isdigit():
                return int(part)
        return 50

    def _icon_png(self, gicon):
        if gicon is None:
            return None
        Gio = self.g.Gio
        paths = []
        if isinstance(gicon, Gio.FileIcon):
            p = gicon.get_file().get_path()
            if p:
                paths.append(p)
        elif isinstance(gicon, Gio.ThemedIcon):
            if self._index is None:
                self._build_index()
            for name in gicon.get_names():
                if name.startswith("/"):
                    paths.append(name)
                    break
                cands = self._index.get(name)
                if cands:
                    paths.append(max(cands, key=self._score))
                    break
        if not paths:
            return None
        path = paths[0]
        if path in self._icons:
            return self._icons[path]
        png = None
        try:
            import gi
            gi.require_version("GdkPixbuf", "2.0")
            from gi.repository import GdkPixbuf
            pb = GdkPixbuf.Pixbuf.new_from_file_at_scale(path, 96, 96, True)
            ok, data = pb.save_to_bufferv("png", [], [])
            if ok:
                png = base64.b64encode(data).decode()
        except Exception as e:
            log.debug("icon %s failed: %s", path, e)
        self._icons[path] = png
        return png

    def list(self):
        if self._cache and time.time() - self._cache_t < 300:
            return self._cache
        Gio = self.g.Gio
        out = []
        for app in Gio.AppInfo.get_all():
            try:
                if not app.should_show():
                    continue
                out.append({"id": app.get_id(), "name": app.get_name(),
                            "icon": self._icon_png(app.get_icon())})
            except Exception as e:
                log.debug("skipping app: %s", e)
        out.sort(key=lambda a: a["name"].lower())
        self._cache, self._cache_t = out, time.time()
        return out

    def filename(self, app_id):
        app = self.g.Gio.DesktopAppInfo.new(app_id)
        return app.get_filename() if app else None


def detached(cmd):
    """Run a program outside our service's cgroup so it survives restarts."""
    if shutil.which("systemd-run"):
        return ["systemd-run", "--user", "--scope", "--collect", "--quiet", "--"] + cmd
    return cmd


# ---------------------------------------------------------------- media / audio / power

class Desktop:
    def __init__(self, g):
        self.g = g
        self._art_cache = ("", None)

    def players(self):
        names = self.g.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                            "ListNames", None, "(as)")[0]
        return [n for n in names if n.startswith("org.mpris.MediaPlayer2.") and "kdeconnect" not in n]

    def _prop(self, name, iface, prop):
        return self.g.call(name, "/org/mpris/MediaPlayer2", "org.freedesktop.DBus.Properties", "Get",
                           self.g.V("(ss)", (iface, prop)), "(v)")[0]

    def active_player(self):
        best, best_rank = None, 9
        for n in self.players():
            try:
                st = self._prop(n, "org.mpris.MediaPlayer2.Player", "PlaybackStatus")
            except Exception:
                continue
            rank = {"Playing": 0, "Paused": 1}.get(st, 2)
            if rank < best_rank:
                best, best_rank = n, rank
        return best

    def media_state(self):
        n = self.active_player()
        if not n:
            return {"t": "media", "player": None}
        P = "org.mpris.MediaPlayer2.Player"
        try:
            md = self._prop(n, P, "Metadata") or {}
            status = self._prop(n, P, "PlaybackStatus")
        except Exception:
            return {"t": "media", "player": None}
        try:
            ident = self._prop(n, "org.mpris.MediaPlayer2", "Identity")
        except Exception:
            ident = n.split(".")[-1]
        artist = md.get("xesam:artist") or []
        if isinstance(artist, str):
            artist = [artist]
        art_url = md.get("mpris:artUrl") or ""
        art = None
        if art_url.startswith("file://"):
            if self._art_cache[0] == art_url:
                art = self._art_cache[1]
            else:
                try:
                    from urllib.parse import unquote
                    p = Path(unquote(art_url[7:]))
                    if p.stat().st_size < 600_000:
                        art = base64.b64encode(p.read_bytes()).decode()
                except OSError:
                    pass
                self._art_cache = (art_url, art)
        elif art_url.startswith("http"):
            art = art_url
        length = md.get("mpris:length") or 0
        return {"t": "media", "player": ident, "status": status,
                "title": md.get("xesam:title") or "", "artist": ", ".join(artist),
                "album": md.get("xesam:album") or "", "art": art, "length": length / 1e6}

    def media_action(self, action):
        n = self.active_player()
        if not n:
            raise RuntimeError("Nothing is playing on the PC")
        method = {"play_pause": "PlayPause", "next": "Next", "prev": "Previous",
                  "stop": "Stop", "play": "Play", "pause": "Pause"}[action]
        self.g.call(n, "/org/mpris/MediaPlayer2", "org.mpris.MediaPlayer2.Player", method, None, None)

    def lock(self):
        self.g.call("org.freedesktop.ScreenSaver", "/ScreenSaver", "org.freedesktop.ScreenSaver",
                    "Lock", None, None)

    def clip_get(self):
        try:
            return self.g.call("org.kde.klipper", "/klipper", "org.kde.klipper.klipper",
                               "getClipboardContents", None, "(s)")[0]
        except Exception:
            import subprocess
            return subprocess.run(["wl-paste", "-n"], capture_output=True, text=True, timeout=3).stdout

    def clip_set(self, text):
        try:
            self.g.call("org.kde.klipper", "/klipper", "org.kde.klipper.klipper",
                        "setClipboardContents", self.g.V("(s)", (text,)), None)
        except Exception:
            import subprocess
            subprocess.run(["wl-copy"], input=text, text=True, timeout=3)


async def run_cmd(cmd, timeout=30, capture=True):
    proc = await asyncio.create_subprocess_exec(
        *cmd, stdout=asyncio.subprocess.PIPE if capture else asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.STDOUT if capture else asyncio.subprocess.DEVNULL)
    try:
        out, _ = await asyncio.wait_for(proc.communicate(), timeout)
    except asyncio.TimeoutError:
        proc.kill()
        return -1, "timed out"
    return proc.returncode, (out or b"").decode(errors="replace")


async def spawn(cmd):
    proc = await asyncio.create_subprocess_exec(*cmd, stdin=asyncio.subprocess.DEVNULL,
                                                stdout=asyncio.subprocess.DEVNULL,
                                                stderr=asyncio.subprocess.DEVNULL)
    asyncio.get_running_loop().create_task(proc.wait())


# ---------------------------------------------------------------- clients

class Client:
    def __init__(self, agent, ws, device):
        self.agent = agent
        self.ws = ws
        self.device = device
        self.frame_event = asyncio.Event()
        self.inflight = 0
        self.ack_event = asyncio.Event()
        self.tasks = []
        self.want_stats = False
        self.want_media = False
        self.screen_on = False
        self.held_buttons = set()
        self.held_keys = set()

    def send_soon(self, obj):
        if not self.ws.closed:
            self.agent.aloop.create_task(self._send(obj))

    async def _send(self, obj):
        try:
            await self.ws.send_str(json.dumps(obj))
        except Exception:
            pass

    async def run(self):
        a = self.agent
        mac, iface = default_mac()
        cfg = load_config()
        await self._send({"t": "ok", "name": socket.gethostname(), "version": VERSION, "mac": mac,
                          "away": cfg.get("away", ""), "iface": iface, "session": bool(a.portal.session),
                          "commands": [{"id": c["id"], "name": c["name"], "icon": c.get("icon", "")}
                                       for c in cfg.get("commands", [])]})
        a.clients.add(self)
        self.tasks = [a.aloop.create_task(self._stats_loop()),
                      a.aloop.create_task(self._media_loop()),
                      a.aloop.create_task(self._screen_loop())]
        try:
            async for msg in self.ws:
                if msg.type.name != "TEXT":
                    continue
                try:
                    data = json.loads(msg.data)
                    await self.handle(data)
                except PortalError as e:
                    await self._send({"t": "error", "msg": f"PC permission needed: {e}"})
                except Exception as e:
                    log.exception("message failed")
                    await self._send({"t": "error", "msg": str(e)})
        finally:
            a.clients.discard(self)
            for t in self.tasks:
                t.cancel()
            a.screen.unsubscribe(self)
            self._release_all()
        return self.ws

    def _release_all(self):
        p = self.agent.portal
        if not p.session:
            return
        for b in list(self.held_buttons):
            try:
                p.button(b, False)
            except Exception:
                pass
        for k in list(self.held_keys):
            try:
                p.keysym(k, False)
            except Exception:
                pass

    async def _stats_loop(self):
        while True:
            if self.want_stats:
                await self._send(self.agent.stats.snapshot())
            await asyncio.sleep(2)

    async def _media_loop(self):
        last = None
        while True:
            if self.want_media:
                try:
                    st = await self.agent.aloop.run_in_executor(None, self.agent.desktop.media_state)
                except Exception as e:
                    st = {"t": "media", "player": None, "err": str(e)}
                if st != last:
                    await self._send(st)
                    last = st
            else:
                last = None
            await asyncio.sleep(1)

    async def _screen_loop(self):
        scr = self.agent.screen
        sent = 0
        while True:
            await self.frame_event.wait()
            self.frame_event.clear()
            # One frame in flight: the phone acks on arrival, so this keeps the network
            # from queueing stale frames (lag) while still sending as fast as it can.
            while self.screen_on and self.inflight >= 1:
                self.ack_event.clear()
                try:
                    await asyncio.wait_for(self.ack_event.wait(), 3)
                except asyncio.TimeoutError:
                    self.inflight = 0
            if not self.screen_on or scr.frame is None or scr.seq == sent:
                continue
            sent = scr.seq
            self.inflight += 1
            try:
                await self.ws.send_bytes(scr.frame)
            except Exception:
                return

    async def handle(self, d):
        t = d.get("t")
        a = self.agent
        p = a.portal
        if t == "ping":
            await self._send({"t": "pong", "ts": d.get("ts")})
        elif t == "move":
            await p.ensure()
            p.motion(d.get("dx", 0), d.get("dy", 0))
        elif t == "abs":
            await p.ensure()
            p.motion_abs(d.get("x", 0), d.get("y", 0))
        elif t == "btn":
            await p.ensure()
            code = BUTTONS[d.get("b", "left")]
            s = d.get("s", "click")
            if s in ("down", "click"):
                p.button(code, True)
                self.held_buttons.add(code)
            if s in ("up", "click"):
                if s == "click":
                    await asyncio.sleep(0.02)
                p.button(code, False)
                self.held_buttons.discard(code)
            if s == "double":
                for _ in range(2):
                    p.button(code, True)
                    await asyncio.sleep(0.02)
                    p.button(code, False)
                    await asyncio.sleep(0.05)
        elif t == "scroll":
            await p.ensure()
            p.axis(d.get("dx", 0), d.get("dy", 0), bool(d.get("finish")))
        elif t == "key":
            await p.ensure()
            k = d["k"]
            s = d.get("s", "click")
            mods = [KEYSYMS[m] for m in d.get("mods", []) if m in KEYSYMS]
            by_code = load_config().get("keyboard", "us") == "us"
            if len(k) == 1 and s == "click" and by_code and k in KEYCODES:
                # A character with sticky modifiers (Ctrl+C, Shift+4...): hold
                # the modifiers, then press the physical key.
                code, shifted = KEYCODES[k]
                for m in mods:
                    p.keysym(m, True)
                if shifted and KEYSYMS["Shift_L"] not in mods:
                    p.keycode(KEY_SHIFT, True)
                await asyncio.sleep(0.006)
                p.keycode(code, True)
                await asyncio.sleep(0.004)
                p.keycode(code, False)
                if shifted and KEYSYMS["Shift_L"] not in mods:
                    p.keycode(KEY_SHIFT, False)
                for m in reversed(mods):
                    p.keysym(m, False)
                return
            sym = keysym_for(k)
            for m in mods:
                p.keysym(m, True)
            if s in ("down", "click"):
                p.keysym(sym, True)
                self.held_keys.add(sym)
            if s in ("up", "click"):
                p.keysym(sym, False)
                self.held_keys.discard(sym)
            for m in reversed(mods):
                p.keysym(m, False)
        elif t == "combo":
            await p.ensure()
            syms = [keysym_for(k) for k in d.get("keys", [])]
            for s_ in syms:
                p.keysym(s_, True)
                await asyncio.sleep(0.01)
            for s_ in reversed(syms):
                p.keysym(s_, False)
        elif t == "text":
            await p.ensure()
            by_code = load_config().get("keyboard", "us") == "us"
            for c in d.get("s", ""):
                await p.type_char(c, by_code)
                await asyncio.sleep(0.004)
        elif t == "sub":
            if "stats" in d:
                self.want_stats = bool(d["stats"])
                if self.want_stats:
                    await self._send(a.stats.snapshot())
            if "media" in d:
                self.want_media = bool(d["media"])
        elif t == "screen":
            if d.get("on"):
                self.screen_on = True
                self.inflight = 0
                try:
                    await a.screen.subscribe(self, d)
                except Exception as e:
                    log.warning("screen failed: %s", e)
                    self.screen_on = False
                    a.screen.unsubscribe(self)
                    await self._send({"t": "screen_error", "msg": str(e)})
                    return
                if a.screen.size[0]:
                    await self._send({"t": "screeninfo", "w": a.screen.size[0], "h": a.screen.size[1]})
            else:
                self.screen_on = False
                a.screen.unsubscribe(self)
        elif t == "snap":
            frame = await a.grab_frame()
            await self._send({"t": "snap", "jpg": base64.b64encode(frame).decode()})
        elif t == "ack":
            self.inflight = max(0, self.inflight - 1)
            self.ack_event.set()
        elif t == "media":
            await a.aloop.run_in_executor(None, a.desktop.media_action, d["a"])
        elif t == "vol":
            await self.volume(d)
        elif t == "power":
            await self.power(d["a"])
        elif t == "killswitch":
            await self.killswitch()
        elif t == "apps":
            apps = await a.aloop.run_in_executor(None, a.apps.list)
            await self._send({"t": "apps", "list": apps})
        elif t == "launch":
            fn = await a.aloop.run_in_executor(None, a.apps.filename, d["id"])
            if not fn:
                raise RuntimeError("App not found")
            launcher = ["gio", "launch", fn] if shutil.which("gio") else ["kioclient", "exec", fn]
            await spawn(detached(launcher))
            await self._send({"t": "toast", "msg": "Launched"})
        elif t == "run":
            cmd = next((c for c in load_config().get("commands", []) if c["id"] == d["id"]), None)
            if not cmd:
                raise RuntimeError("Unknown command")
            if cmd.get("wait"):
                code, out = await run_cmd(cmd["cmd"], timeout=cmd.get("timeout", 30))
                await self._send({"t": "cmd_result", "id": cmd["id"], "code": code, "out": out[-4000:]})
            else:
                await spawn(detached(cmd["cmd"]))
                await self._send({"t": "toast", "msg": f"Started {cmd['name']}"})
        elif t == "clip_set":
            await a.aloop.run_in_executor(None, a.desktop.clip_set, d.get("s", ""))
            await self._send({"t": "toast", "msg": "Copied to PC clipboard"})
        elif t == "clip_get":
            text = await a.aloop.run_in_executor(None, a.desktop.clip_get)
            await self._send({"t": "clip", "s": text})
        elif t == "approve":
            await p.ensure()
            await self._send({"t": "toast", "msg": "PC control ready"})
        else:
            raise RuntimeError(f"unknown message {t}")

    async def volume(self, d):
        sink = "@DEFAULT_AUDIO_SINK@"
        a = d.get("a")
        if a == "up":
            await run_cmd(["wpctl", "set-volume", "-l", "1.0", sink, "5%+"])
        elif a == "down":
            await run_cmd(["wpctl", "set-volume", sink, "5%-"])
        elif a == "mute":
            await run_cmd(["wpctl", "set-mute", sink, "toggle"])
        elif "set" in d:
            v = max(0.0, min(1.0, float(d["set"])))
            await run_cmd(["wpctl", "set-volume", sink, f"{v:.2f}"])
        _code, out = await run_cmd(["wpctl", "get-volume", sink])
        level, muted = 0.0, "MUTED" in out
        try:
            level = float(out.split()[1])
        except (IndexError, ValueError):
            pass
        await self._send({"t": "vol", "level": level, "muted": muted})

    async def power(self, action):
        g = self.agent.g
        d = self.agent.desktop
        loop = self.agent.aloop
        if action == "lock":
            try:
                await loop.run_in_executor(None, d.lock)
            except Exception:
                await run_cmd(["loginctl", "lock-sessions"])
        elif action == "sleep":
            try:
                await loop.run_in_executor(None, lambda: g.call(
                    "org.freedesktop.PowerManagement", "/org/freedesktop/PowerManagement",
                    "org.freedesktop.PowerManagement", "Suspend", None, None))
            except Exception:
                await run_cmd(["systemctl", "suspend"])
        elif action in ("restart", "shutdown", "logout"):
            method = {"restart": "logoutAndReboot", "shutdown": "logoutAndShutdown", "logout": "logout"}[action]
            try:
                await loop.run_in_executor(None, lambda: g.call(
                    "org.kde.Shutdown", "/Shutdown", "org.kde.Shutdown", method, None, None))
            except Exception:
                if action != "logout":
                    await run_cmd(["systemctl", "reboot" if action == "restart" else "poweroff"])
        else:
            raise RuntimeError("unknown power action")
        await self._send({"t": "toast", "msg": f"{action.capitalize()} sent"})

    async def killswitch(self):
        """Lock, wipe the keys this user holds in memory, then hand over to the
        root helper (helm-killswitch.service), which closes the encrypted
        volumes (wiping their keys) and powers off. Never touches anything else."""
        log.warning("KILLSWITCH from %s", self.device.get("name"))
        await self._send({"t": "toast", "msg": "Killswitch: wiping keys and powering off"})
        g, d, loop = self.agent.g, self.agent.desktop, self.agent.aloop

        def bus(name, path, iface, method):
            try:
                g.call(name, path, iface, method, None, None, timeout=3000)
            except Exception as e:
                log.info("killswitch: %s.%s: %s", iface, method, e)

        steps = [
            lambda: d.lock(),
            lambda: bus("org.kde.kwalletd6", "/modules/kwalletd6", "org.kde.KWallet", "closeAllWallets"),
            lambda: bus("org.kde.klipper", "/klipper", "org.kde.klipper.klipper", "clearClipboardHistory"),
        ]
        for step in steps:
            try:
                await loop.run_in_executor(None, step)
            except Exception as e:
                log.info("killswitch: %s", e)

        runtime = os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}")
        socks = {os.environ.get("SSH_AUTH_SOCK"), f"{runtime}/ssh-agent.socket"}
        for sock in filter(None, socks):
            if os.path.exists(sock):
                await run_cmd(["env", f"SSH_AUTH_SOCK={sock}", "ssh-add", "-D"], timeout=5)
        for cmd in (["gpgconf", "--kill", "all"], ["keyctl", "clear", "@u"]):
            if shutil.which(cmd[0]):
                await run_cmd(cmd, timeout=5)

        code, out = await run_cmd(["systemctl", "start", "--no-block", "helm-killswitch.service"], timeout=10)
        if code != 0:
            log.error("killswitch helper didn't start (%s); plain power-off instead", out.strip())
            await self._send({"t": "error", "msg": "Killswitch helper isn't installed (run pc/install-killswitch.sh). "
                                                   "Powering off without closing the encrypted drives first."})
            await run_cmd(["systemctl", "poweroff", "-i"], timeout=10)


# ---------------------------------------------------------------- agent / http

FORWARD_HEADERS = ("X-Forwarded-For", "X-Real-IP", "Forwarded", "CF-Connecting-IP")


class Agent:
    def __init__(self):
        self.aloop = asyncio.get_running_loop()
        self.g = Glib()
        self.portal = Portal(self.g, self.aloop)
        self.screen = Screen(self)
        self.stats = Stats()
        self.apps = Apps(self.g)
        self.desktop = Desktop(self.g)
        self.clients = set()
        self.fail = {}
        self.links = []      # phones waiting for Helm Phone, newest last
        self.relays = {}     # id -> future for the connection the phone opens back

    def check_auth(self, nonce, mac):
        for dev in load_config().get("devices", []):
            want = hmac.new(dev["token"].encode(), nonce.encode(), hashlib.sha256).hexdigest()
            if hmac.compare_digest(want, str(mac)):
                return dev
        return None

    async def ws_handler(self, request):
        from aiohttp import web
        # raw: a phone's standby link or its relayed adb. Rare pings spare its battery, and video doesn't compress.
        raw = "raw" in request.query
        ws = web.WebSocketResponse(heartbeat=300 if raw else 20, compress=not raw, max_msg_size=8 * 1024 * 1024)
        await ws.prepare(request)
        peer = request.headers.get("X-Forwarded-For", request.remote or "?").split(",")[0].strip()
        now = time.time()
        fails = [t for t in self.fail.get(peer, []) if now - t < 300]
        if len(fails) >= 10:
            await ws.send_json({"t": "denied", "msg": "Too many failed attempts, try later"})
            await ws.close()
            return ws
        nonce = secrets.token_hex(16)
        await ws.send_json({"t": "hello", "nonce": nonce, "name": socket.gethostname(), "v": VERSION})
        try:
            msg = await asyncio.wait_for(ws.receive(), 10)
            data = json.loads(msg.data) if msg.type.name == "TEXT" else {}
        except (asyncio.TimeoutError, ValueError, TypeError):
            data = {}
        dev = self.check_auth(nonce, data.get("mac", ""))
        if not dev:
            fails.append(now)
            self.fail[peer] = fails
            log.warning("auth failed from %s", peer)
            await asyncio.sleep(1)
            await ws.send_json({"t": "denied", "msg": "This phone isn't paired (or was unpaired)"})
            await ws.close()
            return ws
        if data.get("role") == "link":
            return await self.serve_link(ws, dev)
        if data.get("role") == "relay":
            return await self.serve_relay(ws, str(data.get("id")))
        log.info("%s connected from %s", dev.get("name"), peer)
        try:
            await Client(self, ws, dev).run()
        finally:
            log.info("%s disconnected", dev.get("name"))
        return ws

    # ---- Helm Phone, away from home: adb on this PC -> phone_port -> the phone's connection -> its adbd

    async def serve_link(self, ws, dev):
        self.links.append(ws)
        log.info("%s is ready for Helm Phone", dev.get("name"))
        try:
            await ws.send_json({"t": "ok"})
            async for _ in ws:
                pass
        finally:
            self.links.remove(ws)
        return ws

    async def serve_relay(self, ws, rid):
        waiting = self.relays.pop(rid, None)
        if waiting is None or waiting.done():
            await ws.close()
            return ws
        done = asyncio.Event()
        waiting.set_result((ws, done))
        await done.wait()
        return ws

    async def phone_conn(self, reader, writer):
        """One adb connection from this PC, carried to the phone that connected last."""
        rid, tasks, done = secrets.token_hex(16), [], None
        try:
            if not self.links:
                return
            fut = self.relays[rid] = self.aloop.create_future()
            await self.links[-1].send_json({"t": "relay", "id": rid})
            ws, done = await asyncio.wait_for(fut, 12)
            await ws.send_json({"t": "ok"})
            writer.get_extra_info("socket").setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

            async def to_phone():
                while chunk := await reader.read(65536):
                    await ws.send_bytes(chunk)

            async def to_adb():
                async for msg in ws:
                    if msg.type.name == "BINARY":
                        writer.write(msg.data)
                        await writer.drain()

            tasks = [asyncio.create_task(to_phone()), asyncio.create_task(to_adb())]
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            await ws.close()
        except (asyncio.TimeoutError, OSError, RuntimeError) as e:
            log.info("Helm Phone couldn't reach the phone: %s", e or "no answer")
        finally:
            self.relays.pop(rid, None)
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            if done:
                done.set()
            writer.close()

    async def pair_handler(self, request):
        from aiohttp import web
        if any(h in request.headers for h in FORWARD_HEADERS):
            return web.json_response({"error": "Pair on your home Wi-Fi, not through the VPS"}, status=403)
        try:
            body = await request.json()
        except ValueError:
            return web.json_response({"error": "bad request"}, status=400)
        try:
            pair = json.loads(PAIR_FILE.read_text())
        except (OSError, ValueError):
            pair = None
        if not pair or time.time() > pair.get("expires", 0):
            return web.json_response({"error": "No pairing code active. Run `helm pair` on the PC."}, status=403)
        pair["attempts"] = pair.get("attempts", 0) + 1
        if not hmac.compare_digest(str(body.get("code", "")).strip(), pair["code"]):
            if pair["attempts"] >= 5:
                PAIR_FILE.unlink(missing_ok=True)
                msg = "Too many wrong codes. Run `helm pair` again."
            else:
                PAIR_FILE.write_text(json.dumps(pair))
                msg = "Wrong code"
            await asyncio.sleep(1)
            return web.json_response({"error": msg}, status=403)
        token = secrets.token_urlsafe(32)
        name = str(body.get("name") or "Phone")[:40]
        dev = {"id": secrets.token_hex(4), "name": name, "token": token, "added": int(time.time())}
        update_config(lambda c: c.setdefault("devices", []).append(dev))
        PAIR_FILE.write_text(json.dumps({"paired": name}))
        mac, _ = default_mac()
        log.info("paired %s", name)
        return web.json_response({"token": token, "name": socket.gethostname(), "mac": mac,
                                  "away": load_config().get("away", "")})

    async def index(self, _request):
        from aiohttp import web
        return web.Response(text=f"Helm {VERSION} is running.\n")

    # local control over the unix socket
    async def local_status(self, _request):
        from aiohttp import web
        p = self.portal
        return web.json_response({"version": VERSION, "clients": [c.device.get("name") for c in self.clients],
                                  "phones_ready": len(self.links),
                                  "session": bool(p.session), "stream": p.stream,
                                  "portal_error": p.last_error, "screen_error": self.screen.error})

    async def local_approve(self, _request):
        from aiohttp import web
        try:
            await self.portal.ensure()
            return web.json_response({"ok": True, "stream": self.portal.stream})
        except PortalError as e:
            return web.json_response({"ok": False, "error": str(e)})

    async def grab_frame(self, timeout=10):
        """One JPEG of the live screen (reuses the running stream if a phone is watching)."""

        class Probe:
            def __init__(self):
                self.frame_event = asyncio.Event()
                self.err = ""

            def send_soon(self, obj):
                if obj.get("t") == "screen_error":
                    self.err = obj.get("msg", "error")
                    self.frame_event.set()

        probe = Probe()
        try:
            await self.screen.subscribe(probe, {})
            await asyncio.wait_for(probe.frame_event.wait(), timeout)
            if probe.err:
                raise PortalError(probe.err)
            if not self.screen.frame:
                raise PortalError("no frame")
            return self.screen.frame
        except asyncio.TimeoutError:
            raise PortalError(f"no screen frame within {timeout} s") from None
        finally:
            self.screen.unsubscribe(probe)

    async def local_snapshot(self, _request):
        """Grab one frame from the live screen (local socket only)."""
        from aiohttp import web
        try:
            frame = await self.grab_frame()
        except PortalError as e:
            return web.json_response({"ok": False, "error": str(e)}, status=500)
        return web.Response(body=frame, content_type="image/jpeg")

    async def local_reset(self, _request):
        from aiohttp import web
        self.screen.stop()
        self.portal.close()
        update_config(lambda c: c.__setitem__("restore_token", ""))
        return web.json_response({"ok": True})


async def serve():
    from aiohttp import web
    agent = Agent()
    cfg = load_config()
    if not cfg.get("devices"):
        log.info("no phones paired yet; run `helm pair`")

    app = web.Application()
    app.router.add_get("/", agent.index)
    app.router.add_get("/ws", agent.ws_handler)
    app.router.add_post("/pair", agent.pair_handler)
    runner = web.AppRunner(app)
    await runner.setup()
    await web.TCPSite(runner, cfg.get("bind", "0.0.0.0"), int(cfg.get("port", 8765))).start()

    try:
        await asyncio.start_server(agent.phone_conn, "127.0.0.1", int(cfg.get("phone_port", 8766)))
    except OSError as e:  # never let this take the remote itself down
        log.warning("Helm Phone won't work away from home: %s", e)

    local = web.Application()
    local.router.add_get("/status", agent.local_status)
    local.router.add_post("/approve", agent.local_approve)
    local.router.add_post("/reset", agent.local_reset)
    local.router.add_get("/snapshot", agent.local_snapshot)
    lrunner = web.AppRunner(local)
    await lrunner.setup()
    SOCK.unlink(missing_ok=True)
    await web.UnixSite(lrunner, str(SOCK)).start()
    os.chmod(SOCK, 0o600)

    log.info("Helm %s listening on port %s", VERSION, cfg.get("port", 8765))
    if cfg.get("restore_token") and display_connected():
        try:
            await agent.portal.ensure(start_timeout=20)
        except PortalError as e:
            log.warning("could not restore PC permission: %s", e)

    async def idle_closer():
        idle_since = None
        while True:
            await asyncio.sleep(30)
            if load_config().get("keep_session", True) or agent.clients:
                idle_since = None
                continue
            idle_since = idle_since or time.time()
            if agent.portal.session and time.time() - idle_since > 600:
                log.info("closing idle portal session")
                agent.portal.close()

    async def reconnector():
        """Bring screen sharing back by itself after the monitor sleeps, is switched
        off, or KDE drops the session. Only uses the saved permission: if KDE wants
        a click at the PC, the dialog is taken down again and we back off."""
        backoff, next_try, had_display = 30, 0.0, display_connected()
        while True:
            await asyncio.sleep(5)
            p = agent.portal
            disp = display_connected()
            if disp and not had_display:
                log.info("monitor is back; reconnecting screen sharing")
                backoff, next_try = 30, 0.0
            had_display = disp
            cfg = load_config()
            if p.session or not disp or not cfg.get("restore_token") or p.lock.locked():
                continue
            if not (cfg.get("keep_session", True) or agent.clients or agent.screen.subscribers):
                continue
            if time.time() < next_try:
                continue
            try:
                await p.ensure(start_timeout=20)
            except PortalError as e:
                log.warning("auto-reconnect failed (%s); next try in %ss", e, backoff)
                next_try, backoff = time.time() + backoff, min(backoff * 2, 600)
                continue
            backoff = 30
            log.info("screen sharing reconnected")
            if agent.screen.subscribers:
                try:
                    await agent.screen.restart()
                except Exception as e:
                    log.warning("screen restart after reconnect failed: %s", e)
            for c in list(agent.clients):
                c.send_soon({"t": "toast", "msg": "PC screen reconnected"})

    agent.aloop.create_task(idle_closer())
    agent.aloop.create_task(reconnector())
    await asyncio.Event().wait()


# ---------------------------------------------------------------- CLI

class _UnixConn(http.client.HTTPConnection):
    def __init__(self, path, timeout=320):
        super().__init__("localhost", timeout=timeout)
        self._path = path

    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self._path)


def local(method, path):
    try:
        c = _UnixConn(str(SOCK))
        c.request(method, path)
        return json.loads(c.getresponse().read())
    except (FileNotFoundError, ConnectionRefusedError):
        sys.exit("The Helm service isn't running. Start it with: systemctl --user start helm")


def cmd_pair():
    code = f"{secrets.randbelow(1_000_000):06d}"
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    PAIR_FILE.write_text(json.dumps({"code": code, "expires": time.time() + 300, "attempts": 0}))
    os.chmod(PAIR_FILE, 0o600)
    port = load_config().get("port", 8765)
    print("\n  Pair your phone with Helm\n")
    print(f"  Home address:  http://{lan_ip()}:{port}")
    print(f"  Pairing code:  {code[:3]} {code[3:]}\n")
    print("  In the app: Settings > Pair with PC. The code works for 5 minutes,")
    print("  and your phone must be on the same Wi-Fi as this PC.\n")
    deadline = time.time() + 300
    try:
        while time.time() < deadline:
            time.sleep(1)
            data = json.loads(PAIR_FILE.read_text())
            if "paired" in data:
                print(f"  Paired with {data['paired']}.")
                PAIR_FILE.unlink(missing_ok=True)
                return
        print("  Code expired. Run `helm pair` again.")
    except (OSError, ValueError):
        print("  Code cancelled (too many wrong tries?). Run `helm pair` again.")
    except KeyboardInterrupt:
        pass
    PAIR_FILE.unlink(missing_ok=True)


def cmd_devices():
    devs = load_config().get("devices", [])
    if not devs:
        print("No phones paired. Run `helm pair`.")
    for d in devs:
        print(f"{d['id']}  {d['name']}  (paired {time.strftime('%Y-%m-%d', time.localtime(d.get('added', 0)))})")


def cmd_revoke(name):
    removed = []

    def fn(c):
        keep = []
        for d in c.get("devices", []):
            (removed if name in (d["id"], d["name"]) else keep).append(d)
        c["devices"] = keep

    update_config(fn)
    print(f"Unpaired {len(removed)} phone(s)." if removed else "No phone with that name or id.")


def main():
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    args = sys.argv[1:] or ["help"]
    cmd = args[0]
    if cmd == "run":
        asyncio.run(serve())
    elif cmd == "pair":
        cmd_pair()
    elif cmd == "devices":
        cmd_devices()
    elif cmd == "revoke" and len(args) > 1:
        cmd_revoke(args[1])
    elif cmd == "approve":
        print("Look at your PC screen: KDE will ask to allow remote control and screen sharing.")
        print("Tick 'Allow restoring' / remember, pick your main screen, then click Share/Allow.")
        r = local("POST", "/approve")
        print("Done. Helm can control this PC." if r.get("ok") else f"Not approved: {r.get('error')}")
    elif cmd == "reset-permission":
        local("POST", "/reset")
        print("Permission cleared. Run `helm approve` at the PC to grant it again.")
    elif cmd == "status":
        print(json.dumps(local("GET", "/status"), indent=2))
    elif cmd == "phone":
        os.execv(sys.executable, [sys.executable, str(Path(__file__).with_name("helm_phone.py"))])
    elif cmd == "version":
        print(VERSION)
    else:
        print(__doc__)


if __name__ == "__main__":
    main()
