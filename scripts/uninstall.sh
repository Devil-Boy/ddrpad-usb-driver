#!/usr/bin/env bash
set -euo pipefail

if [[ "${EUID}" -eq 0 ]]; then
  echo "Error: Please run uninstall.sh as your regular user (e.g., 'deck'), not as root." >&2
  exit 1
fi

INSTALL_DIR="${HOME}/.local/share/ddrpad-usb-driver"
SERVICE_FILE="${HOME}/.config/systemd/user/ddrpad-usb-driver.service"
UDEV_RULE_DEST="/etc/udev/rules.d/99-ddrpad-usb-driver.rules"
MODULES_LOAD_DEST="/etc/modules-load.d/ddrpad-uinput.conf"

echo "==> Stopping and disabling systemd user service..."
systemctl --user disable --now ddrpad-usb-driver.service 2>/dev/null || true
rm -f "${SERVICE_FILE}"
systemctl --user daemon-reload || true

echo "==> Removing installed driver files from ${INSTALL_DIR}..."
rm -rf "${INSTALL_DIR}"

echo "==> Removing udev rules and modules-load config (requires sudo)..."
sudo rm -f "${UDEV_RULE_DEST}" "${MODULES_LOAD_DEST}"
sudo udevadm control --reload-rules
sudo udevadm trigger --subsystem-match=misc --subsystem-match=usb || true

echo "DDRPad USB driver uninstalled."
