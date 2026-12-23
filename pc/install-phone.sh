#!/usr/bin/env bash
# Installs Helm Phone: the window that shows and controls your phone. No root needed unless a package is missing.
set -euo pipefail
cd "$(dirname "$0")"

VERSION=5.2  # keep in step with SERVER_VERSION in helm_phone.py
SHA256=24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56
dest=~/.local/share/helm
server="$dest/scrcpy-server-v$VERSION"

need=()
command -v adb >/dev/null || [[ -x ~/Android/Sdk/platform-tools/adb ]] || need+=(android-tools)
/usr/bin/python3 -c "import PySide6.QtWidgets, PySide6.QtNetwork" 2>/dev/null || need+=(python3-pyside6)
gst-inspect-1.0 --exists avdec_h264 || gst-inspect-1.0 --exists vah264dec || gst-inspect-1.0 --exists openh264dec \
  || need+=(gstreamer1-plugin-openh264)
gst-inspect-1.0 --exists opusdec || need+=(gstreamer1-plugins-base)
if ((${#need[@]})); then
  echo "Helm Phone needs: ${need[*]} (asks for your password)"
  sudo dnf install -y "${need[@]}"
fi

mkdir -p "$dest" ~/.local/share/applications ~/.local/share/icons/hicolor/scalable/apps
if ! echo "$SHA256  $server" | sha256sum -c --quiet 2>/dev/null; then
  echo "Downloading scrcpy's phone part $VERSION (0.7 MB, from its official GitHub releases)"
  curl -fL --retry 3 -sS -o "$server.part" \
    "https://github.com/Genymobile/scrcpy/releases/download/v$VERSION/scrcpy-server-v$VERSION"
  if ! echo "$SHA256  $server.part" | sha256sum -c --quiet; then
    rm -f "$server.part"
    echo "The download isn't the file it should be, so it was thrown away."
    exit 1
  fi
  mv "$server.part" "$server"
fi

install -m 755 helm_phone.py "$dest/helm_phone.py"
install -m 644 helm-phone.svg ~/.local/share/icons/hicolor/scalable/apps/helm-phone.svg
cat > ~/.local/share/applications/helm-phone.desktop <<DESKTOP
[Desktop Entry]
Type=Application
Name=Helm Phone
Comment=See and use your phone from this PC
Exec=/usr/bin/python3 $dest/helm_phone.py
Icon=helm-phone
Terminal=false
Categories=Utility;
Keywords=phone;android;mirror;scrcpy;
DESKTOP
echo "Helm Phone is installed. Open it from the app menu."
