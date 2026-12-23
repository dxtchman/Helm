#!/usr/bin/env bash
# What the tests need on GitHub's Ubuntu machines.
set -euo pipefail
sudo apt-get update -qq
sudo apt-get install -y -qq python3-gi gir1.2-gstreamer-1.0 gir1.2-glib-2.0 gstreamer1.0-libav gstreamer1.0-plugins-base \
  gstreamer1.0-plugins-good gstreamer1.0-plugins-bad gstreamer1.0-tools ffmpeg python3-aiohttp python3-pip \
  libegl1 libxkbcommon0 libdbus-1-3 dbus >/dev/null
/usr/bin/python3 -m pip install -q --break-system-packages PySide6-Essentials
v=$(grep -oP '^VERSION=\K\S+' pc/install-phone.sh)
sum=$(grep -oP '^SHA256=\K\S+' pc/install-phone.sh)
mkdir -p ~/.local/share/helm
curl -fsSL -o ~/.local/share/helm/scrcpy-server-v$v \
  "https://github.com/Genymobile/scrcpy/releases/download/v$v/scrcpy-server-v$v"
echo "$sum  $HOME/.local/share/helm/scrcpy-server-v$v" | sha256sum -c
