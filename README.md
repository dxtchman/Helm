# Helm

Control your Fedora KDE PC from your Android phone: touchpad, keyboard, shortcuts, a live view of the screen, media and volume, app launcher, system stats, power and clipboard. It works on your home Wi-Fi and from anywhere through your VPS.

It has two parts:

- **The app** (`helm.apk`), built by GitHub Actions on every push.
- **The PC agent** (`pc/`): a small Python service that runs as your user. Mouse, keyboard and screen go through KDE's own remote-desktop permission (the XDG portal), so nothing runs as root and KDE asks you once.

## 1. Install on the PC

Open a terminal on the PC and run:

```sh
curl -L https://github.com/dxtchman/Helm/releases/latest/download/helm-pc.tar.gz | tar xz && ./helm-pc/install.sh
```

The installer:

1. Installs the packages it needs with `dnf` and asks for your password.
2. Sets Helm up as a user service that starts when the PC boots, so it works even when nobody is logged in. It also sets up the rescue path (see [When Claude stops](#when-claude-stops)).
3. Opens port 8765 in the firewall.
4. **Shows a KDE prompt asking to allow remote control and screen sharing.** Choose your screen, tick the option to allow restoring/remembering, and click Allow. After that it won't ask again, which is what makes it work while you're away.
5. Prints your **home address** and a **6-digit pairing code**.

## 2. Install on the phone

Download `helm.apk` from the [latest release](https://github.com/dxtchman/Helm/releases/latest) and install it. Open Helm → Settings, enter the home address and the code, then tap **Pair**. Your phone has to be on the same Wi-Fi to pair.

## 3. Use it away from home (through your VPS)

The agent listens on port 8765. Your VPS should forward a domain to it the same way it forwards Jellyfin, with HTTPS. Use the same upstream address your Jellyfin config uses, but change the port to `8765`.

**Caddy** (WebSockets work automatically):

```
helm.yourdomain.com {
    reverse_proxy 10.0.0.2:8765
}
```

**nginx:**

```nginx
server {
    listen 443 ssl;
    server_name helm.yourdomain.com;
    # ssl_certificate ... (same as your Jellyfin block)

    location / {
        proxy_pass http://10.0.0.2:8765;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_read_timeout 1h;
    }
}
```

Replace `10.0.0.2` with whatever address your Jellyfin block uses to reach home. If the tunnel ends at a different machine than this PC, forward from there to the PC's LAN address on port 8765.

Then in the app, set **Away address** to `https://helm.yourdomain.com`, or put it in `~/.config/helm/config.json` as `"away"` and every phone picks it up by itself. The app tries the home address first and switches to the away address when home isn't reachable.

**Always use HTTPS for the away address.** Logins are protected either way (a challenge-response, so your key is never sent), but your keystrokes and screen are only encrypted over HTTPS.

## Your phone on the PC

**Helm Phone** shows your phone in a window on the PC, with mouse, keyboard, sound and copy/paste. Open it from the app menu, or run `helm phone`.

**First time only:** the window shows a QR code and the three steps to scan it with. When it connects, click **Allow** so it can reconnect by itself from then on.

After that, just open it. The phone can stay locked and in another room, as long as it's on the same Wi-Fi (or see *Away from home* below). Its own screen stays dark meanwhile, and it locks again when you close the window. The window takes the phone's shape, also when you fold or unfold it.

| | |
|---|---|
| Click, drag | Touch, swipe |
| Wheel or touchpad | Scroll |
| Right click or Esc | Back |
| Middle click or Ctrl+1 | Home |
| Ctrl+2, Ctrl+3 | Recent apps, notifications |
| Ctrl+drag | Pinch |
| Ctrl+C, Ctrl+V | Copy and paste between phone and PC |
| Drop a file on it | Copies it to Download (an `.apk` is installed) |

How it works: [scrcpy](https://github.com/Genymobile/scrcpy)'s phone part, over Android's encrypted wireless debugging. Android turns that off whenever the phone leaves Wi-Fi or restarts. The Helm app turns it back on, but only when your PC answers on the same Wi-Fi. You can stop that in the app: Settings → **Let my PC open this phone**. Only computers you paired can connect.

**Away from home:** set `"away": "https://helm.yourdomain.com"` in `~/.config/helm/config.json` (the address from [step 3](#3-use-it-away-from-home-through-your-vps)). Helm Phone then offers to work away from home too. The Helm app keeps one small connection to the PC through your VPS, and the mirroring goes through that, also on mobile data, with a slightly less sharp picture. It leaves Android's debugging port (5555) open on the phone, on whatever network it's on. Only computers the phone trusts can use it, but on a public Wi-Fi someone else could make the phone ask whether to trust them: always say no. Turn it off from the window's ••• menu. After the phone restarts, it works away again once it has been opened from the PC at home.

Some apps, such as banking apps, hide their screen from any kind of sharing and show up black.

## Widgets

Long-press your home screen → Widgets → Helm:

- **PC status**: online or offline, with bars for CPU, RAM, GPU and VRAM, plus temperatures and uptime. Tap ↻ to check now, tap the bars to open the System tab.
- **PC now playing**: album art, title and artist, with previous / play-pause / next and volume buttons. Tap the text to refresh, the art to open Helm.
- **PC screen peek**: a snapshot of your PC screen. Tap ↻ for a new one, tap the picture to open the live view.
- **PC quick actions**: Wake, Lock, Play/Pause, Mute, and Screen.
- **PC power**: Wake, Lock, Sleep, Restart and Shut down. Sleep, Restart and Shut down ask first.
- **PC: my buttons**: up to six of your own buttons (see below). Commands with `"wait": true` show their output.

Wake uses Wake-on-LAN, so it only works on your home Wi-Fi. Widgets make their own short connection, so they work with the app closed: the home address on Wi-Fi, the away address otherwise. They refresh every 30 minutes, when you tap them, and when you leave the app. Screen peek needs the PC agent from the same release.

## Killswitch

System tab → **Killswitch** (red, under Power) locks the PC, wipes keys from memory and powers it off right away:

1. **On the phone's say-so, as you:** locks the screen, closes KDE Wallet, clears the clipboard history, removes keys from ssh-agent (`ssh-add -D`), stops gpg-agent (which wipes its cached passphrases) and clears your kernel keyring.
2. **As root** (`helm-killswitch.service`): forgets LUKS passphrases cached in the kernel keyring, then for every encrypted volume other than the one `/` runs on: stops whatever uses it, unmounts it and closes it, which wipes its key. A volume that won't unmount is `luksSuspend`-ed instead (key wiped, I/O frozen).
3. **Powers off.** The root volume's key is wiped when shutdown tears it down at the end, then RAM loses power.

It only acts on dm-crypt volumes, and never on anything listed in `PROTECT`, which is `/mnt/MaSS` by default. To protect more, put `PROTECT+=(/some/mount)` in `/etc/helm-killswitch.conf`. To see what it would do right now without changing anything, run `/usr/local/libexec/helm-killswitch --dry-run`.

The installer sets up the root half. On an existing install, run `./pc/install-killswitch.sh` once; it asks for your password. A polkit rule lets Helm start that one service and nothing else. Without it, the button still locks the PC, wipes your keys and powers off, but it doesn't close the encrypted drives first.

Unsaved work is lost. Programs using the encrypted drives are killed, not asked to quit. Turning the PC back on takes Wake (from home) and the disk password at the PC.

## When Claude stops

If Claude Code crashes, gets killed when memory runs out, the desktop app quits, or the PC reboots, you can still get Claude back from your phone:

- **Claude RC** runs as its own service, outside the desktop app, and comes back by itself. In the Claude app → Code, look for **Helm · main** on this PC.
- If it isn't there, open Helm → Apps → **Claude RC: restart**. **PC + Claude status** shows everything at once.
- A watchdog checks Helm and Claude RC every 2 minutes and fixes what's down.

[RESCUE.md](RESCUE.md) covers what to tap, what to do if even that fails, and the settings.

## Commands

| | |
|---|---|
| `helm pair` | Show a new pairing code |
| `helm devices` | List paired phones |
| `helm revoke NAME` | Unpair a phone |
| `helm approve` | Show the KDE permission prompt again |
| `helm reset-permission` | Forget the saved permission |
| `helm phone` | Open your phone in a window |
| `helm status` | Show the service status |
| `/usr/local/libexec/helm-killswitch --dry-run` | Show what the killswitch would close (changes nothing) |
| `~/.local/share/helm/helm-rescue status` | Show Claude RC, Helm, the tunnel and the watchdog ([RESCUE.md](RESCUE.md)) |
| `~/.local/share/helm/helm-rescue rc-restart` | Restart Claude RC |
| `journalctl --user -u helm -f` | Watch the logs |

## Your own buttons

Add buttons to the Apps tab in `~/.config/helm/config.json`, under `commands`. Only commands listed here can run, so the phone can never run arbitrary commands.

```json
"commands": [
  {"id": "hytale", "name": "Start Hytale server", "icon": "terminal", "cmd": ["bash", "-lc", "~/servers/bwf/start.sh"]},
  {"id": "temps", "name": "Show sensors", "icon": "info", "cmd": ["sensors"], "wait": true}
]
```

With `"wait": true`, the app shows the command's output. Without it, the command starts and keeps running on its own. Changes apply right away, so there's no need to restart anything.

## Wake the PC

The **Wake PC** button sends a Wake-on-LAN packet. It only works from your home Wi-Fi, and only on a wired connection with WoL turned on in the BIOS. To turn it on in Fedora:

```sh
nmcli connection modify "Wired connection 1" 802-3-ethernet.wake-on-lan magic
```

## Update the PC agent

After pulling new changes, update the running agent without re-pairing:

```bash
cd ~/Helm && git pull && ./pc/update.sh
```

### Screen view after the monitor sleeps or is switched off

Helm 1.0.2 reconnects screen sharing by itself when the monitor comes back,
using the permission you saved. If KDE asks for a click instead, Helm closes
the dialog again and retries later, so dialogs never pile up while you're away.
A monitor that is switched off counts as unplugged on Wayland, so there's no
screen to show until it's on again, unless you run `keep-display.sh` (see the
script's comments), which keeps the output alive while the monitor is off.

## Troubleshooting

- **Mouse/screen don't work:** be at the PC and run `helm approve`, then click Allow in the KDE prompt. If KDE keeps asking every time, run `helm reset-permission` then `helm approve`, and make sure to tick the remember/restore option.
- **The app can't connect away from home:** check Helm → Settings → **Away address** (for example `https://helm.yourdomain.com`). The phone fills it in by itself the first time it connects at home, so a phone that was paired by an older build and has only been away since may not have it yet. Type it in, or connect at home once.
- **The app can't connect at home:** check that `http://PC-IP:8765` opens in your phone's browser and shows "Helm is running".
- **Typing emoji or unusual characters:** they may not come through. Use Phone → PC clipboard instead.
- **Wrong symbols when typing (for example `$` comes out as `4`):** Helm types by key position on a US keyboard. If your PC uses another layout, add `"keyboard": "symbols"` to `~/.config/helm/config.json`.
- **The screen view is laggy away from home:** set quality to Low in the screen view's menu.

## Uninstall

```sh
./helm-pc/uninstall.sh          # keep settings
./helm-pc/uninstall.sh --purge  # remove settings and paired phones
```
