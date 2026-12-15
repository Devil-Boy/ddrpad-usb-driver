#!/usr/bin/env bash
set -euo pipefail

if [[ "${EUID}" -eq 0 ]]; then
  echo "Error: Please run install.sh as your regular user (e.g., 'deck'), not as root." >&2
  echo "The script will invoke sudo only when installing /etc/udev rules." >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

INSTALL_DIR="${HOME}/.local/share/ddrpad-usb-driver"
SYSTEMD_USER_DIR="${HOME}/.config/systemd/user"
CONFIG_DIR="${HOME}/.config/ddrpad-usb-driver"
UDEV_RULE_DEST="/etc/udev/rules.d/99-ddrpad-usb-driver.rules"
MODULES_LOAD_DEST="/etc/modules-load.d/ddrpad-uinput.conf"

DIST_SOURCE=""
if [[ -x "${ROOT_DIR}/bin/ddrpad-usb-driver" && -d "${ROOT_DIR}/lib" ]]; then
  # Running from a prebuilt release tarball
  DIST_SOURCE="${ROOT_DIR}"
elif [[ -x "${ROOT_DIR}/gradlew" ]]; then
  echo "==> Building self-contained DDRPad USB driver distribution..."
  "${ROOT_DIR}/gradlew" -p "${ROOT_DIR}" installStandaloneDist --console=plain
  DIST_SOURCE="${ROOT_DIR}/build/standalone/ddrpad-usb-driver"
else
  echo "Error: Could not find prebuilt binaries or ./gradlew in ${ROOT_DIR}." >&2
  exit 1
fi

echo "==> Installing driver files to ${INSTALL_DIR}..."
rm -rf "${INSTALL_DIR}"
mkdir -p "${INSTALL_DIR}"
cp -a "${DIST_SOURCE}/bin" "${DIST_SOURCE}/lib" "${INSTALL_DIR}/"
if [[ -d "${DIST_SOURCE}/runtime" ]]; then
  cp -a "${DIST_SOURCE}/runtime" "${INSTALL_DIR}/"
fi
chmod +x "${INSTALL_DIR}/bin/ddrpad-usb-driver"

mkdir -p "${CONFIG_DIR}"
if [[ ! -f "${CONFIG_DIR}/config.env" ]]; then
  cat << 'EOF' > "${CONFIG_DIR}/config.env"
# Optional extra flags passed to ddrpad-usb-driver (e.g. --debug, --dump-raw, --claim-all-ps3)
DDRPAD_EXTRA_ARGS=
EOF
fi

echo "==> Installing uinput module auto-load and udev rules (requires sudo)..."
echo "uinput" | sudo tee "${MODULES_LOAD_DEST}" > /dev/null
sudo modprobe uinput || true
sudo install -m 0644 "${ROOT_DIR}/linux/99-ddrpad-usb-driver.rules" "${UDEV_RULE_DEST}"
sudo udevadm control --reload-rules
sudo udevadm trigger --subsystem-match=misc --subsystem-match=usb || true

echo "==> Installing and enabling systemd user service..."
mkdir -p "${SYSTEMD_USER_DIR}"
install -m 0644 "${ROOT_DIR}/linux/ddrpad-usb-driver.service" "${SYSTEMD_USER_DIR}/ddrpad-usb-driver.service"
systemctl --user daemon-reload
systemctl --user enable --now ddrpad-usb-driver.service

echo ""
echo "DDRPad USB driver installed and running!"
echo "  Check status: journalctl --user -u ddrpad-usb-driver.service -f"
echo "  Config file:  ${CONFIG_DIR}/config.env"
