#!/usr/bin/env bash
# Installs Helm's rescue path, so the phone can always bring Claude back:
#   - Helm starts at boot (no login needed) and restarts whenever it stops
#   - Claude RC runs as its own service, apart from the Claude desktop app
#   - a watchdog checks both every 2 minutes and fixes what's down or stuck
#   - phone buttons (Helm → Apps, or the "PC: my buttons" widget)
# Safe to run again. Usage: ./pc/install-rescue.sh [--no-restart-helm]
# See RESCUE.md.
set -euo pipefail
cd "$(dirname "$0")"
U=~/.config/systemd/user
mkdir -p "$U" ~/.local/share/helm ~/.config/helm ~/.local/state/helm

install -m 755 helm-rescue ~/.local/share/helm/helm-rescue
for f in helm.service helm-login.service claude-rc.service helm-watchdog.service helm-watchdog.timer; do
  install -m 644 "$f" "$U/$f"
done

ENV=~/.config/helm/claude-rc.env
if [[ ! -f $ENV ]]; then
  # Units that forward Helm's port (a tunnel to your VPS): keep them started too.
  rcdir=$HOME/Helm; [[ -d $rcdir ]] || rcdir=$HOME
  tunnels=$(grep -l ':8765' "$U"/*.service 2>/dev/null | xargs -r -n1 basename | grep -vx 'helm.*' | tr '\n' ' ' || true)
  cat > "$ENV" <<EOF
# Settings for Helm's Claude RC and watchdog (see ~/Helm/RESCUE.md).
# KEY=value, one per line, no spaces around =. Changes apply at the next check;
# for RC_DIR, tap "Claude RC: restart" afterwards.

# Folder Claude RC starts its sessions in. Claude must already trust it
# (run  claude  there once at the PC if it doesn't).
RC_DIR=$rcdir

# Other services the watchdog starts again if they stop (space-separated),
# such as the tunnel that makes Helm reachable away from home.
KEEP_UNITS="${tunnels% }"
EOF
  echo "Wrote $ENV"
fi

if ! loginctl show-user "$USER" -p Linger --value 2>/dev/null | grep -qx yes; then
  loginctl enable-linger "$USER" 2>/dev/null \
    || echo "WARNING: couldn't turn on lingering. Run: sudo loginctl enable-linger $USER  (without it nothing starts until you log in)"
fi

systemctl --user daemon-reload
systemctl --user reenable helm.service >/dev/null 2>&1   # moves it from login to boot
systemctl --user enable helm-login.service >/dev/null 2>&1
systemctl --user enable --now helm-watchdog.timer >/dev/null 2>&1
have_claude=0
PATH="$HOME/.local/bin:$PATH" command -v claude >/dev/null && PATH="$HOME/.local/bin:$PATH" command -v tmux >/dev/null && have_claude=1
if (( have_claude )); then
  systemctl --user enable claude-rc.service >/dev/null 2>&1
else
  echo "Claude Code or tmux isn't installed, so Claude RC stays off. Install them, then run this again."
fi

# Phone buttons: replace ours by id (keeps widget buttons working), add missing ones at the top.
python3 - <<'PY'
import json, os
p = os.path.expanduser("~/.config/helm/config.json")
r = os.path.expanduser("~/.local/share/helm/helm-rescue")
ours = [
    {"id": "rc_start", "name": "Claude RC: restart", "icon": "terminal", "cmd": [r, "rc-restart"], "wait": True, "timeout": 34},
    {"id": "rc_show", "name": "Claude RC: status + screen", "icon": "info", "cmd": [r, "rc-status"], "wait": True, "timeout": 15},
    {"id": "pc_status", "name": "PC + Claude status", "icon": "info", "cmd": [r, "status"], "wait": True, "timeout": 15},
    {"id": "claude_app", "name": "Start Claude desktop app", "icon": "screen", "cmd": [r, "desktop"], "wait": True, "timeout": 25},
    {"id": "rc_enter", "name": "Claude RC: press Enter", "icon": "terminal", "cmd": [r, "rc-enter"], "wait": True, "timeout": 15},
]
try:
    cfg = json.load(open(p))
except FileNotFoundError:
    cfg = {"commands": [
        {"id": "terminal", "name": "Open Konsole", "icon": "terminal", "cmd": ["konsole"]},
        {"id": "uptime", "name": "Show uptime", "icon": "info", "cmd": ["uptime", "-p"], "wait": True}]}
cmds = cfg.setdefault("commands", [])
by_id = {c.get("id"): i for i, c in enumerate(cmds)}
new = [c for c in ours if c["id"] not in by_id]
for c in ours:
    if c["id"] in by_id:
        cmds[by_id[c["id"]]] = c
cfg["commands"] = new + cmds
tmp = p + ".tmp"
fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w") as f:
    json.dump(cfg, f, indent=2)
os.replace(tmp, p)
print("Phone buttons:", ", ".join(c["name"] for c in ours))
PY

# Claude RC: (re)start unless it's already connected (a restart ends sessions in use).
h=$(~/.local/share/helm/helm-rescue rc-health || true)
if (( ! have_claude )); then
  :
elif [[ $h == connected ]]; then
  echo "Claude RC is connected; left running. To pick up changes: ~/.local/share/helm/helm-rescue rc-restart"
else
  ~/.local/share/helm/helm-rescue rc-restart | head -n 3 || true
fi

if [[ ${1:-} != --no-restart-helm ]]; then
  # Last step: restarting Helm ends a phone command that ran this script.
  echo "Restarting Helm to apply its new service settings..."
  systemctl --user restart --no-block helm.service
fi
echo "Rescue path installed. Status: ~/.local/share/helm/helm-rescue status"
