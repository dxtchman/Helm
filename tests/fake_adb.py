#!/usr/bin/env python3
"""A pretend phone behind a pretend adb, for test_phone.py. Speaks scrcpy 5.2's protocol: real H.264 video that
changes size like a foldable, silent-ish sound, and it writes every control message it gets to $FAKE_LOG."""
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time

D = os.environ["FAKE_DIR"]
PORT = int(os.environ["FAKE_PORT"])
SIZES = [(824, 1920), (1728, 1920)]


def log(**k):
    with open(f"{D}/log", "a") as f:
        f.write(json.dumps({"at": time.time(), **k}) + "\n")


def clip(w, h):
    path = f"{D}/{w}.h264"
    if not os.path.exists(path):
        # one second of dark, one of white, so a test can time the change
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", f"testsrc2=s={w}x{h}:r=60:d=1",
                        "-f", "lavfi", "-i", f"color=white:s={w}x{h}:r=60:d=1", "-filter_complex", "concat",
                        "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-profile:v", "baseline",
                        "-x264-params", "aud=1:keyint=120:repeat-headers=1", "-f", "h264", path], check=True)
    raw = open(path, "rb").read()
    return [b"\0\0\0\1\x09" + p for p in raw.split(b"\0\0\0\1\x09")[1:]]


def exact(c, n):
    b = b""
    while len(b) < n:
        d = c.recv(n - len(b))
        if not d:
            raise EOFError
        b += d
    return b


def control(c):
    fmt = {0: ">BIII", 2: ">BqiiHHHII", 3: ">iiHHhhI", 4: ">B", 10: ">?"}
    c.sendall(struct.pack(">BI", 0, 10) + b"from phone")
    while True:
        t = exact(c, 1)[0]
        if t in fmt:
            log(t=t, v=struct.unpack(fmt[t], exact(c, struct.calcsize(fmt[t]))))
        elif t in (1, 22):
            log(t=t, s=exact(c, struct.unpack(">I", exact(c, 4))[0]).decode())
        elif t == 9:
            _, paste, n = struct.unpack(">Q?I", exact(c, 13))
            log(t=t, paste=paste, s=exact(c, n).decode())
        else:
            log(t=t)


def serve(args):
    opts = dict(a.split("=") for a in args if "=" in a and not a.startswith("CLASS"))
    log(t="start", opts=opts)
    clips = [clip(*s) for s in SIZES]
    srv = socket.create_server(("127.0.0.1", PORT))
    v = srv.accept()[0]
    v.sendall(b"\0")
    a, c = srv.accept()[0], srv.accept()[0]
    v.sendall(b"Fake Fold".ljust(64, b"\0"))
    v.sendall(b"h264")
    a.sendall(b"\0\0\0\0")
    threading.Thread(target=control, args=(c,), daemon=True).start()
    try:
        for (w, h), aus in list(zip(SIZES, clips)):
            v.sendall(struct.pack(">III", 0x80000000, w, h))
            for n, au in enumerate(aus * 2):
                cut = au.find(b"\0\0\1\x65") if n % 120 == 0 else 0
                if n % 120 == 0:
                    v.sendall(struct.pack(">QI", 1 << 62, cut) + au[:cut])
                if n % 120 == 60:
                    log(t="white")
                v.sendall(struct.pack(">QI", n * 16666, len(au) - cut) + au[cut:])
                time.sleep(1 / 60)
        log(t="unplugged")
    except OSError:
        log(t="closed")


args = sys.argv[1:]
if args[:1] == ["-s"]:
    args = args[2:]
if args[0] == "devices":
    state = open(f"{D}/state").read().strip()
    print("List of devices attached" + (f"\nFAKE123\t{state}" if state != "none" else ""))
elif args[0] == "forward" and args[1] == "tcp:0":
    print(PORT)
elif args[0] == "shell" and args[1].startswith("CLASSPATH"):
    serve(args)
elif args[:2] == ["shell", "getprop"]:
    print("FAKE123" if "serialno" in args[2] else "5555" if os.path.exists(f"{D}/armed") else "")
elif args[:2] == ["shell", "dumpsys"]:
    ok = os.path.exists(f"{D}/granted")
    print(f"  android.permission.WRITE_SECURE_SETTINGS: granted={str(ok).lower()}")
elif args[0] == "pair":
    print("Scan QR code:\n\n" + open(f"{D}/qr").read() + "\nWaiting for device to scan QR code...", flush=True)
    time.sleep(30)
else:
    for word, flag in (("grant", "granted"), ("tcpip", "armed")):
        if word in args:
            open(f"{D}/{flag}", "w").close()
    log(t="adb", args=args)
