#!/usr/bin/env bash
# Installs the root half of Helm's killswitch (needs your password once):
#   /usr/local/libexec/helm-killswitch       wipes keys, powers off
#   /etc/systemd/system/helm-killswitch.service
#   /etc/polkit-1/rules.d/49-helm-killswitch.rules   lets Helm start it, nothing else
# Safe to run again. Check what it would do (changes nothing):
#   /usr/local/libexec/helm-killswitch --dry-run
set -euo pipefail
cd "$(dirname "$0")"
if [[ $EUID -eq 0 ]]; then
  echo "Run this as your normal user, not with sudo."; exit 1
fi
rules=$(mktemp); trap 'rm -f "$rules"' EXIT
sed "s/@USER@/$USER/g" 49-helm-killswitch.rules > "$rules"
echo "==> Installing the killswitch (needs your password)"
sudo install -D -m 755 -o root -g root helm-killswitch /usr/local/libexec/helm-killswitch
sudo install -m 644 -o root -g root helm-killswitch.service /etc/systemd/system/helm-killswitch.service
sudo install -m 644 -o root -g root "$rules" /etc/polkit-1/rules.d/49-helm-killswitch.rules
sudo restorecon -F /usr/local/libexec/helm-killswitch /etc/systemd/system/helm-killswitch.service \
  /etc/polkit-1/rules.d/49-helm-killswitch.rules 2>/dev/null || true
sudo systemctl daemon-reload
echo "Killswitch installed. What it would do right now:"
/usr/local/libexec/helm-killswitch --dry-run
