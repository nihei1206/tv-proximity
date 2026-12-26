#!/bin/bash
# tv-proximity LAN Watchdog & Event Trigger Daemon (system binaries only)
#
# Uses Apple-signed system binaries (/bin/bash, /usr/bin/curl, /usr/bin/python3)
# so mise/Homebrew Node upgrades do not break macOS Local Network privacy (NECP).
# Preserves full feature parity with scripts/tv-watchdog.mjs.

set -euo pipefail

export TV_IP="${TV_IP:-192.168.1.73}"
export TV_TELEMETRY_PORT="${TV_TELEMETRY_PORT:-8765}"
export ADB_BIN="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
export CURL_BIN="${CURL_BIN:-/usr/bin/curl}"
export PYTHON_BIN="${PYTHON_BIN:-/usr/bin/python3}"
export TV_POLL_INTERVAL_MS="${TV_POLL_INTERVAL_MS:-60000}"
export TV_REBOOT_COOLDOWN_MS="${TV_REBOOT_COOLDOWN_MS:-3600000}"
export TV_REBOOT_FAIL_BACKOFF_MS="${TV_REBOOT_FAIL_BACKOFF_MS:-900000}"
export TV_ZERO_CAM_CONFIRM_POLLS="${TV_ZERO_CAM_CONFIRM_POLLS:-2}"
export TV_AUTO_REBOOT="${TV_AUTO_REBOOT:-true}"
export TV_ON_EVENT_CMD="${TV_ON_EVENT_CMD:-}"
export TV_QUIET_START="${TV_QUIET_START:-}"
export TV_QUIET_END="${TV_QUIET_END:-}"
export TV_LOG_DIR="${TV_LOG_DIR:-$HOME/Library/Logs}"

STATUS_URL="http://${TV_IP}:${TV_TELEMETRY_PORT}/status"
ONCE_MODE="false"
for arg in "$@"; do
  if [[ "$arg" == "--once" ]]; then
    ONCE_MODE="true"
  fi
done

QUIET_LABEL="none"
if [[ -n "$TV_QUIET_START" && -n "$TV_QUIET_END" ]]; then
  QUIET_LABEL="${TV_QUIET_START}-${TV_QUIET_END}"
fi

echo "[tv-proximity-watchdog] target=${STATUS_URL} autoReboot=${TV_AUTO_REBOOT} pollMs=${TV_POLL_INTERVAL_MS} quietHours=${QUIET_LABEL} runtime=bash+curl+python3"

is_quiet_hour() {
  if [[ -z "$TV_QUIET_START" || -z "$TV_QUIET_END" ]]; then
    return 1
  fi
  "$PYTHON_BIN" - "$TV_QUIET_START" "$TV_QUIET_END" <<'PY'
import datetime
import sys

start_raw, end_raw = sys.argv[1], sys.argv[2]
try:
    sh, sm = (int(x) for x in start_raw.split(":"))
    eh, em = (int(x) for x in end_raw.split(":"))
except Exception:
    sys.exit(1)

now = datetime.datetime.now()
cur = now.hour * 60 + now.minute
start = sh * 60 + sm
end = eh * 60 + em

if start <= end:
    in_quiet = start <= cur < end
else:
    in_quiet = cur >= start or cur < end

sys.exit(0 if in_quiet else 1)
PY
}

process_poll() {
  local fetch_ok="$1"
  local payload="$2"
  local fetch_err="$3"

  "$PYTHON_BIN" - "$fetch_ok" "$payload" "$fetch_err" <<'PY'
import datetime
import json
import os
import re
import subprocess
import sys

fetch_ok = sys.argv[1] == "true"
payload = sys.argv[2]
fetch_err = sys.argv[3]

tv_ip = os.environ.get("TV_IP", "192.168.1.73")
adb_bin = os.environ.get("ADB_BIN") or os.path.join(
    os.path.expanduser("~"), "Library/Android/sdk/platform-tools/adb"
)
reboot_cooldown_ms = int(float(os.environ.get("TV_REBOOT_COOLDOWN_MS", "3600000")))
reboot_fail_backoff_ms = int(float(os.environ.get("TV_REBOOT_FAIL_BACKOFF_MS", "900000")))
zero_cam_confirm_polls = int(float(os.environ.get("TV_ZERO_CAM_CONFIRM_POLLS", "2")))
auto_reboot_enabled = os.environ.get("TV_AUTO_REBOOT", "true") != "false"
on_event_cmd = os.environ.get("TV_ON_EVENT_CMD", "")

log_dir = os.environ.get("TV_LOG_DIR") or os.path.join(
    os.path.expanduser("~"), "Library/Logs"
)
state_file = os.path.join(log_dir, "tv-proximity-watchdog-state.json")
events_file = os.path.join(log_dir, "tv-proximity-events.jsonl")
adb_target = f"{tv_ip}:5555"

ADB_CONNECT_FAIL_RE = re.compile(
    r"failed to connect|cannot connect|unable to connect", re.IGNORECASE
)


def now_ms() -> int:
    return int(datetime.datetime.now(datetime.timezone.utc).timestamp() * 1000)


def iso_utc() -> str:
    dt = datetime.datetime.now(datetime.timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%S.") + f"{dt.microsecond // 1000:03d}Z"


def ensure_log_dir() -> None:
    os.makedirs(log_dir, exist_ok=True)


def load_state() -> dict:
    try:
        with open(state_file, "r", encoding="utf-8") as f:
            data = json.load(f)
            if isinstance(data, dict):
                return data
    except Exception:
        pass
    return {
        "consecutiveZeroCam": 0,
        "lastRebootAtMs": 0,
        "lastCameraCount": None,
        "lastReachable": None,
        "lastBlackout": False,
    }


def save_state(state: dict) -> None:
    ensure_log_dir()
    tmp_path = f"{state_file}.tmp.{os.getpid()}"
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2)
    os.replace(tmp_path, state_file)


def emit_event(event_type: str, details: dict = None) -> None:
    if details is None:
        details = {}
    ensure_log_dir()
    entry = {"ts": iso_utc(), "event": event_type, "tvIp": tv_ip}
    entry.update(details)
    line = json.dumps(entry, separators=(",", ":"), ensure_ascii=False)
    with open(events_file, "a", encoding="utf-8") as f:
        f.write(line + "\n")
    print(f"[{entry['ts']}] {event_type} {json.dumps(details, separators=(',', ':'), ensure_ascii=False)}", flush=True)

    if on_event_cmd:
        env = os.environ.copy()
        env["TV_EVENT_TYPE"] = event_type
        env["TV_EVENT_JSON"] = line
        try:
            subprocess.run(
                ["/bin/sh", "-c", on_event_cmd],
                env=env,
                timeout=15,
                check=True,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
        except Exception as err:
            print(f"[hook error] {event_type}: {err}", file=sys.stderr, flush=True)


def is_safe_to_reboot(status: dict) -> bool:
    if status.get("isMediaPlaying"):
        return False
    if status.get("isYouTubeForeground") and status.get("screenInteractive"):
        return False
    if status.get("shouldMonitor"):
        return False
    return True


def run_adb(args: list) -> subprocess.CompletedProcess:
    proc = subprocess.run(
        [adb_bin] + args,
        timeout=10,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if proc.returncode != 0:
        detail = ((proc.stdout or "") + "\n" + (proc.stderr or "")).strip()
        cmd_str = " ".join([adb_bin] + args)
        raise RuntimeError(f"Command failed: {cmd_str}\n{detail}".strip())
    return proc


def ensure_adb_connected() -> None:
    proc = run_adb(["connect", adb_target])
    output = ((proc.stdout or "") + "\n" + (proc.stderr or "")).strip()
    if ADB_CONNECT_FAIL_RE.search(output):
        raise RuntimeError(f"adb connect failed: {output}")


def trigger_adb_reboot() -> None:
    ensure_adb_connected()
    run_adb(["-s", adb_target, "reboot"])


def trigger_foreground_refresh() -> None:
    ensure_adb_connected()
    run_adb(
        [
            "-s",
            adb_target,
            "shell",
            "am",
            "start",
            "-n",
            "com.example.tvproximity/.MainActivity",
        ]
    )


state = load_state()
ts_ms = now_ms()

if not fetch_ok:
    if state.get("lastReachable") is not False:
        state["lastReachable"] = False
        save_state(state)
        emit_event("tv_unreachable", {"error": fetch_err})
    sys.exit(0)

try:
    status = json.loads(payload)
    if not isinstance(status, dict):
        raise ValueError("status payload is not a JSON object")
except Exception as err:
    if state.get("lastReachable") is not False:
        state["lastReachable"] = False
        save_state(state)
        emit_event("tv_unreachable", {"error": f"invalid JSON: {err}"})
    sys.exit(0)

if state.get("lastReachable") is False:
    emit_event("tv_reachable", {"uptimeSec": status.get("uptimeSec")})
state["lastReachable"] = True

cam_ids = status.get("cameraManagerIds")
if not isinstance(cam_ids, list):
    cam_ids = []
cam_count = len(cam_ids)

last_cam_count = state.get("lastCameraCount")
if last_cam_count is not None and last_cam_count == 0 and cam_count > 0:
    emit_event("camera_recovered", {"cameraIds": cam_ids})
    try:
        trigger_foreground_refresh()
        emit_event("foreground_refresh_sent", {"reason": "post_recovery"})
    except Exception as err:
        emit_event("foreground_refresh_failed", {"error": str(err)})
elif last_cam_count != 0 and cam_count == 0:
    emit_event(
        "camera_zero_detected",
        {
            "fg": status.get("foregroundPackage"),
            "screen": status.get("screenInteractive"),
            "playing": status.get("isMediaPlaying"),
            "lastError": status.get("lastCameraError"),
        },
    )
state["lastCameraCount"] = cam_count

err_text = str(status.get("lastCameraError") or "")
if (
    ("DISABLED" in err_text or "error=3" in err_text)
    and ts_ms - int(state.get("lastFgRefreshAtMs") or 0) >= 60_000
):
    state["lastFgRefreshAtMs"] = ts_ms
    emit_event("camera_policy_disabled_detected", {"error": err_text})
    try:
        trigger_foreground_refresh()
        emit_event("foreground_refresh_sent", {"reason": "camera_disabled_policy"})
    except Exception as err:
        emit_event("foreground_refresh_failed", {"error": str(err)})

is_blackout = bool(status.get("isBlackoutActive"))
last_blackout = bool(state.get("lastBlackout"))
if is_blackout and not last_blackout:
    emit_event(
        "blackout_started",
        {
            "ratio": status.get("lastRatio"),
            "threshold": status.get("threshold"),
            "faces": status.get("lastFacesCount"),
        },
    )
elif not is_blackout and last_blackout:
    emit_event("blackout_ended", {"ratio": status.get("lastRatio")})
state["lastBlackout"] = is_blackout

if cam_count == 0:
    state["consecutiveZeroCam"] = int(state.get("consecutiveZeroCam") or 0) + 1
    cooldown_elapsed = ts_ms - int(state.get("lastRebootAtMs") or 0) >= reboot_cooldown_ms
    retry_backoff_elapsed = (
        ts_ms - int(state.get("lastRebootAttemptAtMs") or 0) >= reboot_fail_backoff_ms
    )
    if (
        auto_reboot_enabled
        and state["consecutiveZeroCam"] >= zero_cam_confirm_polls
        and cooldown_elapsed
        and retry_backoff_elapsed
        and is_safe_to_reboot(status)
    ):
        state["lastRebootAttemptAtMs"] = ts_ms
        emit_event(
            "auto_reboot_triggered",
            {
                "reason": "camera_zero_hal_freeze",
                "consecutiveZeroCam": state["consecutiveZeroCam"],
                "fg": status.get("foregroundPackage"),
                "screen": status.get("screenInteractive"),
            },
        )
        try:
            trigger_adb_reboot()
            state["lastRebootAtMs"] = ts_ms
            state["consecutiveZeroCam"] = 0
        except Exception as err:
            emit_event("auto_reboot_failed", {"error": str(err)})
else:
    state["consecutiveZeroCam"] = 0

save_state(state)
PY
}

check_once() {
  if is_quiet_hour; then
    return 0
  fi

  local tmp_body tmp_err http_code curl_rc body err_msg
  tmp_body=$(mktemp)
  tmp_err=$(mktemp)

  set +e
  http_code=$("$CURL_BIN" -sS -m 5 -o "$tmp_body" -w "%{http_code}" "$STATUS_URL" 2>"$tmp_err")
  curl_rc=$?
  set -e

  if [[ "$curl_rc" -ne 0 ]]; then
    err_msg=$(cat "$tmp_err")
    rm -f "$tmp_body" "$tmp_err"
    process_poll "false" "" "${err_msg:-curl exit $curl_rc}"
    return 0
  fi

  if [[ ! "$http_code" =~ ^2[0-9][0-9]$ ]]; then
    rm -f "$tmp_body" "$tmp_err"
    process_poll "false" "" "HTTP ${http_code}"
    return 0
  fi

  body=$(cat "$tmp_body")
  rm -f "$tmp_body" "$tmp_err"
  process_poll "true" "$body" ""
}

sleep_interval() {
  "$PYTHON_BIN" -c 'import sys, time; time.sleep(max(0.1, float(sys.argv[1]) / 1000.0))' "$TV_POLL_INTERVAL_MS"
}

if [[ "$ONCE_MODE" == "true" ]]; then
  check_once
  exit 0
fi

while true; do
  check_once || echo "[checkOnce error] rc=$?" >&2
  sleep_interval
done
