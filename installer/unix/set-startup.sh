#!/usr/bin/env bash
# Sets Drivebay startup on macOS and Linux: off, sign-in, or a boot service.
# Service install and removal need administrator rights: osascript
# "with administrator privileges" on macOS, pkexec then sudo on Linux.
# Login-only changes do not. Bash 3.2 (macOS /bin/bash) is enough.
#
#   bash set-startup.sh --mode service --home "..." --install-dir "..."
#   bash set-startup.sh --mode status
set -euo pipefail

MODE=""
HOME_DIR="${DRIVEBAY_HOME:-}"
INSTALL_DIR="${DRIVEBAY_PROGRAM:-}"
BIN_DIR="${DRIVEBAY_BIN_DIR:-}"
USER_NAME="${DRIVEBAY_STARTUP_USER:-}"
USER_HOME="${DRIVEBAY_STARTUP_USER_HOME:-}"
ELEVATED=0
UNINSTALL=0
SKIP_SYSTEMD=0
AGENT_DIR="${DRIVEBAY_STARTUP_AGENT:-}"
DAEMON_DIR="${DRIVEBAY_STARTUP_DAEMON:-}"
USER_UNIT_DIR="${DRIVEBAY_STARTUP_USER_UNIT:-}"
SYSTEM_UNIT_DIR="${DRIVEBAY_STARTUP_ETC:-}"
AUTOSTART_DIR="${DRIVEBAY_STARTUP_AUTOSTART:-}"

MAC_AGENT_LABEL="com.mesaandmoon.drivebay"
MAC_DAEMON_LABEL="com.mesaandmoon.drivebay.daemon"
LINUX_UNIT="drivebay.service"
RESULT_PREFIX="DRIVEBAY_STARTUP_RESULT:"

usage() {
  printf '%s\n' "Usage: set-startup.sh --mode off|login|service|status|start-service|stop-service --home DIR --install-dir DIR"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode|-Mode) MODE="${2:-}"; shift 2 ;;
    --home|--home-dir|-HomeDir) HOME_DIR="${2:-}"; shift 2 ;;
    --install-dir|-InstallDir) INSTALL_DIR="${2:-}"; shift 2 ;;
    --bin-dir) BIN_DIR="${2:-}"; shift 2 ;;
    --user) USER_NAME="${2:-}"; shift 2 ;;
    --user-home) USER_HOME="${2:-}"; shift 2 ;;
    --agent-dir) AGENT_DIR="${2:-}"; shift 2 ;;
    --daemon-dir) DAEMON_DIR="${2:-}"; shift 2 ;;
    --user-unit-dir) USER_UNIT_DIR="${2:-}"; shift 2 ;;
    --etc-dir|--system-unit-dir) SYSTEM_UNIT_DIR="${2:-}"; shift 2 ;;
    --autostart-dir) AUTOSTART_DIR="${2:-}"; shift 2 ;;
    --elevated|-Elevated) ELEVATED=1; shift ;;
    --uninstall|-Uninstall) UNINSTALL=1; shift ;;
    --skip-systemd) SKIP_SYSTEMD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *)
      printf '%s\n' "Unknown argument: $1" >&2
      usage
      exit 2
      ;;
  esac
done

json_escape() {
  printf '%s' "$1" | python3 -c 'import json,sys; print(json.dumps(sys.stdin.read()), end="")'
}

write_result() {
  # $1 = raw JSON object body already formatted
  printf '%s%s\n' "$RESULT_PREFIX" "$1"
}

os_name="$(uname -s)"
is_darwin=0
is_linux=0
if [[ "$os_name" == "Darwin" ]]; then is_darwin=1; fi
if [[ "$os_name" == "Linux" ]]; then is_linux=1; fi

is_root() {
  [[ "$(id -u)" -eq 0 ]]
}

if [[ -z "$USER_NAME" ]]; then
  USER_NAME="$(id -un)"
fi
if [[ -z "$USER_HOME" ]]; then
  USER_HOME="${HOME:-$(eval printf '%s' "~$USER_NAME")}"
fi
if [[ -z "$HOME_DIR" ]]; then
  HOME_DIR="${DRIVEBAY_HOME:-$USER_HOME/.local/share/drivebay}"
fi
if [[ -z "$INSTALL_DIR" ]]; then
  here="$(cd "$(dirname "$0")" && pwd)"
  if [[ -f "$here/../launcher.mjs" ]]; then
    INSTALL_DIR="$(cd "$here/.." && pwd)"
  elif [[ -f "$here/launcher.mjs" ]]; then
    INSTALL_DIR="$here"
  else
    INSTALL_DIR="${HOME_DIR}/program"
  fi
fi
if [[ -z "$BIN_DIR" ]]; then
  if [[ -x "${DRIVEBAY_BIN_DIR:-}/drivebay" ]]; then
    BIN_DIR="$DRIVEBAY_BIN_DIR"
  elif [[ -x "$USER_HOME/.local/bin/drivebay" ]]; then
    BIN_DIR="$USER_HOME/.local/bin"
  else
    BIN_DIR="$USER_HOME/.local/bin"
  fi
fi

if [[ -z "$AGENT_DIR" ]]; then AGENT_DIR="$USER_HOME/Library/LaunchAgents"; fi
if [[ -z "$DAEMON_DIR" ]]; then DAEMON_DIR="/Library/LaunchDaemons"; fi
if [[ -z "$USER_UNIT_DIR" ]]; then USER_UNIT_DIR="${XDG_CONFIG_HOME:-$USER_HOME/.config}/systemd/user"; fi
if [[ -z "$SYSTEM_UNIT_DIR" ]]; then SYSTEM_UNIT_DIR="/etc/systemd/system"; fi
if [[ -z "$AUTOSTART_DIR" ]]; then AUTOSTART_DIR="${XDG_CONFIG_HOME:-$USER_HOME/.config}/autostart"; fi

AGENT_PLIST="$AGENT_DIR/${MAC_AGENT_LABEL}.plist"
DAEMON_PLIST="$DAEMON_DIR/${MAC_DAEMON_LABEL}.plist"
USER_UNIT="$USER_UNIT_DIR/$LINUX_UNIT"
SYSTEM_UNIT="$SYSTEM_UNIT_DIR/$LINUX_UNIT"
XDG_DESKTOP="$AUTOSTART_DIR/drivebay.desktop"

BIN_PATH="$BIN_DIR/drivebay"
NODE_PATH="$INSTALL_DIR/runtime/bin/node"
if [[ ! -x "$NODE_PATH" && -x "$INSTALL_DIR/runtime/node" ]]; then
  NODE_PATH="$INSTALL_DIR/runtime/node"
fi
if [[ ! -x "$NODE_PATH" ]]; then
  NODE_PATH="$(command -v node || true)"
fi
LAUNCHER_PATH="$INSTALL_DIR/launcher.mjs"

xml_escape() {
  printf '%s' "$1" | python3 -c 'import sys; t=sys.stdin.read(); print(t.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;"), end="")'
}

write_mac_agent() {
  mkdir -p "$AGENT_DIR"
  local log="$HOME_DIR/drivebay.log"
  local bin="$BIN_PATH"
  if [[ ! -x "$bin" ]]; then
    bin="$NODE_PATH"
  fi
  cat > "$AGENT_PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>${MAC_AGENT_LABEL}</string>
  <key>ProgramArguments</key>
  <array>
    <string>$(xml_escape "$BIN_PATH")</string>
  </array>
  <key>EnvironmentVariables</key>
  <dict>
    <key>DRIVEBAY_HOME</key><string>$(xml_escape "$HOME_DIR")</string>
    <key>DRIVEBAY_NO_BROWSER</key><string>1</string>
  </dict>
  <key>WorkingDirectory</key><string>$(xml_escape "$INSTALL_DIR")</string>
  <key>StandardOutPath</key><string>$(xml_escape "$log")</string>
  <key>StandardErrorPath</key><string>$(xml_escape "$log")</string>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><false/>
</dict></plist>
EOF
}

write_mac_daemon() {
  mkdir -p "$DAEMON_DIR"
  local log="$HOME_DIR/drivebay.log"
  local arg1="$NODE_PATH"
  local arg2="$LAUNCHER_PATH"
  if [[ ! -x "$arg1" ]]; then
    arg1="$BIN_PATH"
    arg2=""
  fi
  {
    printf '%s\n' '<?xml version="1.0" encoding="UTF-8"?>'
    printf '%s\n' '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">'
    printf '%s\n' '<plist version="1.0"><dict>'
    printf '%s\n' "  <key>Label</key><string>${MAC_DAEMON_LABEL}</string>"
    printf '%s\n' "  <key>ProgramArguments</key>"
    printf '%s\n' "  <array>"
    printf '%s\n' "    <string>$(xml_escape "$arg1")</string>"
    if [[ -n "$arg2" ]]; then
      printf '%s\n' "    <string>$(xml_escape "$arg2")</string>"
    fi
    printf '%s\n' "  </array>"
    printf '%s\n' "  <key>EnvironmentVariables</key>"
    printf '%s\n' "  <dict>"
    printf '%s\n' "    <key>DRIVEBAY_HOME</key><string>$(xml_escape "$HOME_DIR")</string>"
    printf '%s\n' "    <key>DRIVEBAY_NO_BROWSER</key><string>1</string>"
    printf '%s\n' "    <key>DRIVEBAY_SERVICE</key><string>1</string>"
    printf '%s\n' "    <key>DRIVEBAY_PROGRAM</key><string>$(xml_escape "$INSTALL_DIR")</string>"
    printf '%s\n' "  </dict>"
    printf '%s\n' "  <key>UserName</key><string>$(xml_escape "$USER_NAME")</string>"
    printf '%s\n' "  <key>WorkingDirectory</key><string>$(xml_escape "$INSTALL_DIR")</string>"
    printf '%s\n' "  <key>StandardOutPath</key><string>$(xml_escape "$log")</string>"
    printf '%s\n' "  <key>StandardErrorPath</key><string>$(xml_escape "$log")</string>"
    printf '%s\n' "  <key>RunAtLoad</key><true/>"
    printf '%s\n' "  <key>KeepAlive</key><true/>"
    printf '%s\n' "</dict></plist>"
  } > "$DAEMON_PLIST"
}

quote_env() {
  python3 -c 'import sys; v=sys.argv[1];
print(v if v and all(c not in v for c in " \t\"\\\\") else "\"%s\"" % v.replace("\\\\","\\\\\\\\").replace("\"","\\\\\""))' "$1"
}

write_linux_user_unit() {
  mkdir -p "$USER_UNIT_DIR"
  cat > "$USER_UNIT" <<EOF
[Unit]
Description=Drivebay file server
After=network-online.target

[Service]
Type=simple
WorkingDirectory=$INSTALL_DIR
Environment=DRIVEBAY_HOME=$(quote_env "$HOME_DIR")
Environment=DRIVEBAY_NO_BROWSER=1
ExecStart=$BIN_PATH
Restart=on-failure
RestartSec=3

[Install]
WantedBy=default.target
EOF
}

write_linux_system_unit() {
  mkdir -p "$SYSTEM_UNIT_DIR"
  local exec
  if [[ -x "$NODE_PATH" && -f "$LAUNCHER_PATH" ]]; then
    exec="$(quote_env "$NODE_PATH") $(quote_env "$LAUNCHER_PATH")"
  else
    exec="$(quote_env "$BIN_PATH")"
  fi
  cat > "$SYSTEM_UNIT" <<EOF
[Unit]
Description=Drivebay file server
After=network-online.target

[Service]
Type=simple
User=$USER_NAME
WorkingDirectory=$INSTALL_DIR
Environment=DRIVEBAY_HOME=$(quote_env "$HOME_DIR")
Environment=DRIVEBAY_NO_BROWSER=1
Environment=DRIVEBAY_SERVICE=1
Environment=DRIVEBAY_PROGRAM=$(quote_env "$INSTALL_DIR")
Environment=HOME=$(quote_env "$USER_HOME")
ExecStart=$exec
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF
}

write_xdg_desktop() {
  mkdir -p "$AUTOSTART_DIR"
  cat > "$XDG_DESKTOP" <<EOF
[Desktop Entry]
Type=Application
Name=Drivebay
Comment=Start Drivebay when I sign in
Exec=$BIN_PATH
Terminal=false
Hidden=false
X-GNOME-Autostart-enabled=true
EOF
}

systemd_pid1() {
  [[ "$SKIP_SYSTEMD" -eq 0 ]] || return 1
  command -v systemctl >/dev/null 2>&1 || return 1
  if systemctl is-system-running >/dev/null 2>&1; then
    return 0
  fi
  local out
  out="$(systemctl is-system-running 2>&1 || true)"
  if printf '%s\n' "$out" | grep -qiE 'not been booted with systemd|Failed to connect to .* bus|Host is down'; then
    return 1
  fi
  # "offline" or "degraded" still means systemd is PID 1.
  if printf '%s\n' "$out" | grep -qiE '^(running|degraded|maintenance|offline)$'; then
    # "offline" from systemctl on a host where PID 1 is not systemd still
    # prints the "not been booted" error first. If we only got "offline"
    # without that error, treat as available.
    if [[ "$out" == "offline" ]]; then
      if [[ "$(ps -p 1 -o comm= 2>/dev/null || true)" == "systemd" ]]; then
        return 0
      fi
      return 1
    fi
    return 0
  fi
  if [[ "$(ps -p 1 -o comm= 2>/dev/null || true)" == "systemd" ]]; then
    return 0
  fi
  return 1
}

user_systemd_available() {
  [[ "$SKIP_SYSTEMD" -eq 0 ]] || return 1
  command -v systemctl >/dev/null 2>&1 || return 1
  systemctl --user is-system-running >/dev/null 2>&1 || systemctl --user status >/dev/null 2>&1
}

login_enabled() {
  if [[ "$is_darwin" -eq 1 ]]; then
    [[ -f "$AGENT_PLIST" ]] && return 0
    return 1
  fi
  if [[ -f "$USER_UNIT" ]] || [[ -f "$XDG_DESKTOP" ]]; then
    return 0
  fi
  return 1
}

service_file_present() {
  if [[ "$is_darwin" -eq 1 ]]; then
    [[ -f "$DAEMON_PLIST" ]] && return 0
    return 1
  fi
  [[ -f "$SYSTEM_UNIT" ]] && return 0
  return 1
}

# Prints: installed|state|systemd_available  (state: absent|running|starting|stopping|stopped|unmanaged)
query_service() {
  if [[ "$is_darwin" -eq 1 ]]; then
    if ! [[ -f "$DAEMON_PLIST" ]]; then
      printf '%s\n' "0|absent|1"
      return
    fi
    local out=""
    out="$(launchctl print "system/${MAC_DAEMON_LABEL}" 2>&1 || true)"
    if printf '%s\n' "$out" | grep -qiE 'Could not find service|Could not find domain|service is not loaded'; then
      printf '%s\n' "1|stopped|1"
      return
    fi
    if printf '%s\n' "$out" | grep -qiE 'state = running|pid = [1-9]'; then
      printf '%s\n' "1|running|1"
      return
    fi
    printf '%s\n' "1|stopped|1"
    return
  fi
  if ! systemd_pid1; then
    if [[ -f "$SYSTEM_UNIT" ]]; then
      printf '%s\n' "1|unmanaged|0"
    else
      printf '%s\n' "0|unmanaged|0"
    fi
    return
  fi
  if ! [[ -f "$SYSTEM_UNIT" ]]; then
    local show
    show="$(systemctl show "$LINUX_UNIT" -p LoadState -p ActiveState -p SubState 2>&1 || true)"
    if printf '%s\n' "$show" | grep -q 'LoadState=not-found'; then
      printf '%s\n' "0|absent|1"
      return
    fi
  fi
  local show
  show="$(systemctl show "$LINUX_UNIT" -p LoadState -p ActiveState -p SubState 2>&1 || true)"
  if printf '%s\n' "$show" | grep -qiE 'not been booted with systemd|Failed to connect to .* bus'; then
    if [[ -f "$SYSTEM_UNIT" ]]; then
      printf '%s\n' "1|unmanaged|0"
    else
      printf '%s\n' "0|unmanaged|0"
    fi
    return
  fi
  if printf '%s\n' "$show" | grep -q 'LoadState=not-found'; then
    printf '%s\n' "0|absent|1"
    return
  fi
  local active
  active="$(printf '%s\n' "$show" | awk -F= '/^ActiveState=/{print $2}')"
  case "$active" in
    active) printf '%s\n' "1|running|1" ;;
    activating) printf '%s\n' "1|starting|1" ;;
    deactivating) printf '%s\n' "1|stopping|1" ;;
    inactive|failed) printf '%s\n' "1|stopped|1" ;;
    *)
      if [[ -f "$SYSTEM_UNIT" ]]; then
        printf '%s\n' "1|stopped|1"
      else
        printf '%s\n' "0|absent|1"
      fi
      ;;
  esac
}

disable_login() {
  if [[ "$is_darwin" -eq 1 ]]; then
    launchctl bootout "gui/$(id -u)/${MAC_AGENT_LABEL}" >/dev/null 2>&1 || true
    launchctl unload "$AGENT_PLIST" >/dev/null 2>&1 || true
    rm -f "$AGENT_PLIST"
    return 0
  fi
  if user_systemd_available; then
    systemctl --user disable --now "$LINUX_UNIT" >/dev/null 2>&1 || true
    systemctl --user daemon-reload >/dev/null 2>&1 || true
  fi
  rm -f "$USER_UNIT"
  rm -f "$XDG_DESKTOP"
}

enable_login() {
  if [[ "$is_darwin" -eq 1 ]]; then
    write_mac_agent
    launchctl bootout "gui/$(id -u)/${MAC_AGENT_LABEL}" >/dev/null 2>&1 || true
    launchctl bootstrap "gui/$(id -u)" "$AGENT_PLIST" >/dev/null 2>&1 || launchctl load "$AGENT_PLIST" >/dev/null 2>&1 || true
    return 0
  fi
  if user_systemd_available; then
    write_linux_user_unit
    systemctl --user daemon-reload >/dev/null 2>&1 || true
    systemctl --user enable --now "$LINUX_UNIT" >/dev/null 2>&1 || systemctl --user enable "$LINUX_UNIT" >/dev/null 2>&1 || true
    rm -f "$XDG_DESKTOP"
    return 0
  fi
  write_xdg_desktop
  rm -f "$USER_UNIT"
}

disable_service() {
  if [[ "$is_darwin" -eq 1 ]]; then
    launchctl bootout "system/${MAC_DAEMON_LABEL}" >/dev/null 2>&1 || true
    launchctl unload "$DAEMON_PLIST" >/dev/null 2>&1 || true
    rm -f "$DAEMON_PLIST"
    return 0
  fi
  if systemd_pid1; then
    systemctl disable --now "$LINUX_UNIT" >/dev/null 2>&1 || true
    systemctl daemon-reload >/dev/null 2>&1 || true
  fi
  rm -f "$SYSTEM_UNIT"
}

enable_service() {
  if [[ "$is_darwin" -eq 1 ]]; then
    write_mac_daemon
    launchctl bootout "system/${MAC_DAEMON_LABEL}" >/dev/null 2>&1 || true
    launchctl bootstrap system "$DAEMON_PLIST" >/dev/null 2>&1 || launchctl load "$DAEMON_PLIST" >/dev/null 2>&1 || true
    launchctl kickstart -k "system/${MAC_DAEMON_LABEL}" >/dev/null 2>&1 || true
    return 0
  fi
  write_linux_system_unit
  if systemd_pid1; then
    systemctl daemon-reload >/dev/null 2>&1 || true
    systemctl enable --now "$LINUX_UNIT" >/dev/null 2>&1 || systemctl enable "$LINUX_UNIT" >/dev/null 2>&1 || true
    systemctl start "$LINUX_UNIT" >/dev/null 2>&1 || true
  fi
}

self_path() {
  local here
  here="$(cd "$(dirname "$0")" && pwd)"
  printf '%s/%s' "$here" "$(basename "$0")"
}

# Escape a string for inclusion in an AppleScript quoted string.
as_escape() {
  printf '%s' "$1" | python3 -c 'import sys; print(sys.stdin.read().replace("\\\\","\\\\\\\\").replace("\"","\\\\\""), end="")'
}

elevate() {
  local self args status out
  self="$(self_path)"
  args=(
    --elevated --mode "$MODE"
    --home "$HOME_DIR"
    --install-dir "$INSTALL_DIR"
    --bin-dir "$BIN_DIR"
    --user "$USER_NAME"
    --user-home "$USER_HOME"
    --agent-dir "$AGENT_DIR"
    --daemon-dir "$DAEMON_DIR"
    --user-unit-dir "$USER_UNIT_DIR"
    --etc-dir "$SYSTEM_UNIT_DIR"
    --autostart-dir "$AUTOSTART_DIR"
  )
  if [[ "$UNINSTALL" -eq 1 ]]; then args+=(--uninstall); fi
  if [[ "$SKIP_SYSTEMD" -eq 1 ]]; then args+=(--skip-systemd); fi

  if [[ "$is_darwin" -eq 1 ]]; then
    local cmd quoted
    cmd="$(printf '%q ' bash "$self" "${args[@]}")"
    quoted="$(as_escape "$cmd")"
    set +e
    out="$(osascript -e "do shell script \"$quoted\" with administrator privileges" 2>&1)"
    status=$?
    set -e
    printf '%s\n' "$out"
    return "$status"
  fi

  if command -v pkexec >/dev/null 2>&1; then
    set +e
    pkexec "$self" "${args[@]}"
    status=$?
    set -e
    # 126/127 often mean the prompt was dismissed or pkexec refused the helper.
    return "$status"
  fi
  if command -v sudo >/dev/null 2>&1; then
    set +e
    if sudo -n true >/dev/null 2>&1; then
      sudo -n "$self" "${args[@]}"
      status=$?
    else
      sudo "$self" "${args[@]}"
      status=$?
    fi
    set -e
    return "$status"
  fi
  printf '%s\n' "No administrator helper was found (pkexec or sudo)." >&2
  return 1
}

status_json() {
  local login=0
  local svc_installed=0
  local svc_state="absent"
  local systemd_avail=1
  local login_method="off"
  if login_enabled; then login=1; fi
  local q
  q="$(query_service)"
  svc_installed="$(printf '%s' "$q" | awk -F'|' '{print $1}')"
  svc_state="$(printf '%s' "$q" | awk -F'|' '{print $2}')"
  systemd_avail="$(printf '%s' "$q" | awk -F'|' '{print $3}')"
  if [[ "$is_darwin" -eq 1 ]]; then
    login_method="launchagent"
  elif user_systemd_available && [[ -f "$USER_UNIT" ]]; then
    login_method="systemd-user"
  elif [[ -f "$XDG_DESKTOP" ]]; then
    login_method="xdg-autostart"
  elif user_systemd_available; then
    login_method="systemd-user"
  else
    login_method="xdg-autostart"
  fi
  local mode="off"
  if [[ "$svc_installed" -eq 1 ]]; then
    mode="service"
  elif [[ "$login" -eq 1 ]]; then
    mode="login"
  fi
  local running=false
  if [[ "$svc_state" == "running" ]]; then running=true; fi
  local login_json=false
  if [[ "$login" -eq 1 ]]; then login_json=true; fi
  local inst_json=false
  if [[ "$svc_installed" -eq 1 ]]; then inst_json=true; fi
  local sys_json=true
  if [[ "$systemd_avail" -eq 0 ]]; then sys_json=false; fi
  printf '{"ok":true,"mode":"%s","loginEnabled":%s,"serviceInstalled":%s,"serviceRunning":%s,"serviceState":"%s","systemdAvailable":%s,"loginMethod":"%s","cancelled":false,"error":""}' \
    "$mode" "$login_json" "$inst_json" "$running" "$svc_state" "$sys_json" "$login_method"
}

needs_admin_for() {
  local next="$1"
  if [[ "$next" == "service" ]]; then return 0; fi
  # Removing an existing service also needs administrator permission.
  if service_file_present; then return 0; fi
  return 1
}

# If this is a sandboxed service directory (not /etc or /Library), skip elevation.
service_dir_needs_admin() {
  if [[ "$is_darwin" -eq 1 ]]; then
    [[ "$DAEMON_DIR" == /Library/* ]] && return 0
    return 1
  fi
  [[ "$SYSTEM_UNIT_DIR" == /etc/* ]] && return 0
  return 1
}

apply_mode() {
  local next="$1"
  case "$next" in
    off|login|service) ;;
    *)
      write_result '{"ok":false,"cancelled":false,"error":"Mode must be off, login, or service."}'
      return 1
      ;;
  esac

  if [[ "$next" != "service" ]]; then
    if [[ "$ELEVATED" -eq 0 ]]; then
      disable_login
      if [[ "$next" == "login" ]]; then
        enable_login
      fi
    fi
  else
    if [[ "$ELEVATED" -eq 0 ]]; then
      disable_login
    fi
  fi

  if needs_admin_for "$next" && service_dir_needs_admin && ! is_root && [[ "$ELEVATED" -eq 0 ]]; then
    local out status
    set +e
    out="$(elevate)"
    status=$?
    set -e
    if printf '%s\n' "$out" | grep -q "$RESULT_PREFIX"; then
      printf '%s\n' "$out"
      return 0
    fi
    if [[ "$status" -eq 1223 || "$status" -eq 126 || "$status" -eq -128 || "$status" -eq 1 ]]; then
      if printf '%s\n' "$out" | grep -qiE 'cancel|User cancelled|not allowed|-128|a password is required'; then
        write_result '{"ok":false,"cancelled":true,"error":"The administrator prompt was cancelled. The startup setting was not changed."}'
        return 0
      fi
    fi
    if [[ "$status" -ne 0 ]]; then
      local err
      err="$(printf '%s' "$out" | tr '\n' ' ' | cut -c1-400)"
      if [[ -z "$err" ]]; then err="The administrator prompt was cancelled or failed."; fi
      write_result "$(printf '{"ok":false,"cancelled":true,"error":%s}' "$(json_escape "$err")")"
      return 0
    fi
  fi

  if is_root || [[ "$ELEVATED" -eq 1 ]] || ! service_dir_needs_admin || ! needs_admin_for "$next"; then
    if [[ "$next" == "service" ]]; then
      enable_service
    else
      if service_file_present || is_root || [[ "$ELEVATED" -eq 1 ]]; then
        disable_service
      fi
    fi
  fi

  write_result "$(status_json | python3 -c 'import json,sys; d=json.load(sys.stdin); print(json.dumps(d,separators=(",",":")))')"
}

start_or_stop_service() {
  local action="$1"
  if [[ "$is_darwin" -eq 1 ]]; then
    if [[ "$action" == "start" ]]; then
      launchctl kickstart -k "system/${MAC_DAEMON_LABEL}" >/dev/null 2>&1 || launchctl start "$MAC_DAEMON_LABEL" >/dev/null 2>&1 || true
    else
      launchctl kill SIGTERM "system/${MAC_DAEMON_LABEL}" >/dev/null 2>&1 || launchctl stop "$MAC_DAEMON_LABEL" >/dev/null 2>&1 || true
    fi
    write_result "$(status_json)"
    return 0
  fi
  if ! systemd_pid1; then
    write_result "$(status_json | python3 -c 'import json,sys; d=json.load(sys.stdin); d["ok"]=False; d["error"]="systemd is not PID 1, so the boot service cannot be started or stopped here."; print(json.dumps(d,separators=(",",":")))')"
    return 0
  fi
  if [[ "$action" == "start" ]]; then
    systemctl start "$LINUX_UNIT"
  else
    systemctl stop "$LINUX_UNIT"
  fi
  write_result "$(status_json)"
}

if [[ -z "$MODE" ]]; then
  if [[ "$UNINSTALL" -eq 1 ]]; then MODE="off"; else MODE="status"; fi
fi

case "$MODE" in
  status)
    write_result "$(status_json)"
    ;;
  off|login|service)
    apply_mode "$MODE"
    ;;
  start-service)
    start_or_stop_service start
    ;;
  stop-service)
    start_or_stop_service stop
    ;;
  *)
    write_result '{"ok":false,"cancelled":false,"error":"Unknown mode."}'
    exit 2
    ;;
esac
