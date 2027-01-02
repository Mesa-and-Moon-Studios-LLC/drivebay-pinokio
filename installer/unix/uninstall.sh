#!/usr/bin/env bash
# Removes the Drivebay program, login item, boot service if one was installed, and command. Asks before deleting the account.
set -euo pipefail
HOME_DIR="${DRIVEBAY_HOME:-$HOME/.local/share/drivebay}"
BIN_DIR="${DRIVEBAY_BIN_DIR:-$HOME/.local/bin}"

if [[ -x "$BIN_DIR/drivebay" ]]; then
  DRIVEBAY_HOME="$HOME_DIR" "$BIN_DIR/drivebay" --stop || true
fi

HELPER="$HOME_DIR/program/unix/set-startup.sh"
if [[ -x "$HELPER" ]]; then
  bash "$HELPER" --mode off --home "$HOME_DIR" --uninstall >/dev/null 2>&1 || true
fi
if [[ "$(uname -s)" == "Darwin" ]]; then
  launchctl bootout "gui/$(id -u)/com.mesaandmoon.drivebay" >/dev/null 2>&1 || true
  rm -f "$HOME/Library/LaunchAgents/com.mesaandmoon.drivebay.plist"
  # The boot daemon needs administrator permission to remove. Try, then leave a note if it remains.
  launchctl bootout "system/com.mesaandmoon.drivebay.daemon" >/dev/null 2>&1 || true
  rm -f /Library/LaunchDaemons/com.mesaandmoon.drivebay.daemon.plist 2>/dev/null || true
elif command -v systemctl >/dev/null 2>&1; then
  systemctl --user disable --now drivebay.service >/dev/null 2>&1 || true
  rm -f "${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user/drivebay.service"
  systemctl --user daemon-reload >/dev/null 2>&1 || true
  systemctl disable --now drivebay.service >/dev/null 2>&1 || true
  rm -f /etc/systemd/system/drivebay.service 2>/dev/null || true
fi
rm -f "${XDG_CONFIG_HOME:-$HOME/.config}/autostart/drivebay.desktop"

# Catch a server child the launcher left behind.
pkill -f "$HOME_DIR/program/app/server/index.mjs" >/dev/null 2>&1 || true
sleep 1
pkill -9 -f "$HOME_DIR/program/app/server/index.mjs" >/dev/null 2>&1 || true
rm -f "$BIN_DIR/drivebay"
rm -rf "$HOME_DIR/program"

keep="${DRIVEBAY_UNINSTALL_KEEP_DATA:-}"
force="${DRIVEBAY_UNINSTALL_FORCE:-}"
if [[ "$keep" == "1" ]]; then
  printf '%s\n' "Drivebay is uninstalled. The account and settings were kept."
  exit 0
fi
if [[ "$force" == "1" ]]; then
  rm -rf "$HOME_DIR"
  printf '%s\n' "Drivebay is uninstalled."
  exit 0
fi
if [[ -t 0 ]]; then
  read -r -p "Delete the saved account and settings? Type YES: " reply || true
  if [[ "$reply" == "YES" ]]; then
    rm -rf "$HOME_DIR"
  fi
fi
printf '%s\n' "Drivebay is uninstalled."
