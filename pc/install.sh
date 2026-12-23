#!/usr/bin/env bash
# Installs the Helm PC agent for the current user on Fedora KDE.
set -euo pipefail
cd "$(dirname "$0")"

if [[ $EUID -eq 0 ]]; then
  echo "Run this as your normal user, not with sudo. It will ask for your password when needed."
  exit 1
fi

echo "==> Installing packages (needs your password)"
sudo dnf install -y python3-aiohttp python3-gobject gstreamer1-plugins-base \
  gstreamer1-plugins-good pipewire-gstreamer wireplumber tmux attr curl

echo "==> Installing Helm"
mkdir -p ~/.local/share/helm ~/.local/bin ~/.config/systemd/user
install -m 755 helm_agent.py ~/.local/share/helm/helm_agent.py
cat > ~/.local/bin/helm <<'EOF'
#!/bin/sh
exec /usr/bin/python3 "$HOME/.local/share/helm/helm_agent.py" "$@"
EOF
chmod 755 ~/.local/bin/helm
install -m 644 helm.service ~/.config/systemd/user/helm.service

echo "==> Setting up the killswitch (wipe keys + power off, from the phone)"
./install-killswitch.sh

echo "==> Setting up the rescue path (Claude RC + watchdog, see RESCUE.md)"
./install-rescue.sh --no-restart-helm

echo "==> Installing Helm Phone (your phone in a window)"
./install-phone.sh

if systemctl is-active --quiet firewalld; then
  echo "==> Opening port 8765 in the firewall"
  sudo firewall-cmd --permanent --add-port=8765/tcp >/dev/null
  sudo firewall-cmd --reload >/dev/null
fi

systemctl --user daemon-reload
systemctl --user enable helm.service >/dev/null
systemctl --user restart helm.service
sleep 2

if ! systemctl --user is-active --quiet helm.service; then
  echo "The service didn't start. Logs:"
  journalctl --user -u helm -n 30 --no-pager
  exit 1
fi

HELM="$HOME/.local/bin/helm"
echo
echo "==> Grant permission (look at your screen)"
"$HELM" approve || true
echo
echo "==> Pair your phone"
"$HELM" pair
echo
echo "All set. Useful commands: helm pair | helm devices | helm revoke NAME | helm status"
echo "(If 'helm' isn't found, open a new terminal.)"
