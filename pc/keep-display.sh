#!/bin/bash
# Make the PC keep the monitor "plugged in" even when the monitor is switched off,
# so KDE keeps the screen and Helm's screen view keeps working.
# Run with the monitor ON:   bash ~/Helm/keep-display.sh      (asks for your password)
# Undo:                      bash ~/Helm/keep-display.sh undo
set -e
FW=/usr/lib/firmware/edid/helm-monitor.bin

if [ "$1" = undo ]; then
  sudo grubby --update-kernel=ALL --remove-args="drm.edid_firmware video"
  sudo rm -f "$FW" /etc/dracut.conf.d/helm-edid.conf
  sudo dracut -f
  echo "Undone. Reboot to finish."
  exit 0
fi

conn=""
for s in /sys/class/drm/card*-*/status; do
  d=$(dirname "$s"); n=$(basename "$d")
  case "$n" in *DP*|*HDMI*) [ "$(cat "$s")" = connected ] && conn=$n && break ;; esac
done
[ -n "$conn" ] || { echo "No monitor found. Turn the monitor on, then run this again."; exit 1; }
name=${conn#card*-}            # card1-DP-1 -> DP-1
size=$(stat -c %s "/sys/class/drm/$conn/edid")
[ "$size" -ge 128 ] || { echo "Couldn't read the monitor's info (EDID). Is it on?"; exit 1; }
echo "Monitor is on $name ($size-byte EDID). Locking it in..."

sudo mkdir -p /usr/lib/firmware/edid
sudo cp "/sys/class/drm/$conn/edid" "$FW"
echo "install_items+=\" $FW \"" | sudo tee /etc/dracut.conf.d/helm-edid.conf >/dev/null
sudo dracut -f
sudo grubby --update-kernel=ALL --remove-args="drm.edid_firmware video"
sudo grubby --update-kernel=ALL --args="drm.edid_firmware=$name:edid/helm-monitor.bin video=$name:e"
echo
echo "Done. Reboot now. After that, switching the monitor off won't make KDE drop the screen."
echo "If anything looks wrong after reboot, run:  bash ~/Helm/keep-display.sh undo"
