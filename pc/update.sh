#!/usr/bin/env bash
# Updates an installed Helm PC agent in place. Keeps your pairing and permission.
# Usage: cd ~/Helm && git pull && ./pc/update.sh
set -euo pipefail
cd "$(dirname "$0")"

if [[ ! -f ~/.local/share/helm/helm_agent.py ]]; then
  echo "Helm isn't installed yet. Run ./pc/install.sh instead."
  exit 1
fi

old=$(python3 ~/.local/share/helm/helm_agent.py version 2>/dev/null || echo "?")
install -m 755 helm_agent.py ~/.local/share/helm/helm_agent.py
install -m 644 helm.service ~/.config/systemd/user/helm.service
./install-rescue.sh --no-restart-helm
systemctl --user daemon-reload
systemctl --user restart helm.service
sleep 2

if ! systemctl --user is-active --quiet helm.service; then
  echo "The service didn't start. Logs:"
  journalctl --user -u helm -n 30 --no-pager
  exit 1
fi
new=$(python3 ~/.local/share/helm/helm_agent.py version 2>/dev/null || echo "?")
echo "Helm updated: $old -> $new (pairing kept)."
