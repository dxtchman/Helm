#!/usr/bin/env bash
# Removes the Helm PC agent. Keeps ~/.config/helm unless you pass --purge.
set -u
systemctl --user disable --now helm-watchdog.timer helm.service helm-login.service claude-rc.service 2>/dev/null
rm -f ~/.config/systemd/user/{helm,helm-login,claude-rc,helm-watchdog}.service ~/.config/systemd/user/helm-watchdog.timer ~/.local/bin/helm
rm -rf ~/.local/share/helm
rm -f ~/.local/share/applications/helm-phone.desktop ~/.local/share/icons/hicolor/scalable/apps/helm-phone.svg
systemctl --user daemon-reload
if [[ "${1:-}" == "--purge" ]]; then rm -rf ~/.config/helm; fi
if systemctl is-active --quiet firewalld; then
  sudo firewall-cmd --permanent --remove-port=8765/tcp >/dev/null 2>&1 && sudo firewall-cmd --reload >/dev/null
fi
if [[ -e /etc/systemd/system/helm-killswitch.service ]]; then
  sudo rm -f /usr/local/libexec/helm-killswitch /etc/systemd/system/helm-killswitch.service \
    /etc/polkit-1/rules.d/49-helm-killswitch.rules && sudo systemctl daemon-reload
fi
echo "Helm removed."
