#!/usr/bin/env node
/**
 * tv-proximity LAN Watchdog & Event Trigger Daemon
 *
 * Runs on an always-on Mac/Linux host on the same Wi-Fi as the Android TV.
 * - Polls http://<TV_IP>:8765/status
 * - Records structured JSONL events for state transitions & anomalies
 * - Auto-heals MediaTek/Android TV Lazy HAL freeze (0 cameras) via `adb reboot`
 *   ONLY when the TV is idle (never during active YouTube playback)
 * - Supports optional custom trigger commands via TV_ON_EVENT_CMD env var
 */

import { execFile } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

const TV_IP = process.env.TV_IP || "192.168.1.73";
const TELEMETRY_PORT = Number(process.env.TV_TELEMETRY_PORT || 8765);
const ADB_BIN =
  process.env.ADB_BIN ||
  path.join(os.homedir(), "Library/Android/sdk/platform-tools/adb");
const POLL_INTERVAL_MS = Number(process.env.TV_POLL_INTERVAL_MS || 60_000);
const REBOOT_COOLDOWN_MS = Number(
  process.env.TV_REBOOT_COOLDOWN_MS || 60 * 60 * 1000,
);
const REBOOT_FAIL_BACKOFF_MS = Number(
  process.env.TV_REBOOT_FAIL_BACKOFF_MS || 15 * 60 * 1000,
);
const ZERO_CAM_CONFIRM_POLLS = Number(
  process.env.TV_ZERO_CAM_CONFIRM_POLLS || 2,
);
const AUTO_REBOOT_ENABLED = process.env.TV_AUTO_REBOOT !== "false";
const ON_EVENT_CMD = process.env.TV_ON_EVENT_CMD || "";
const ONCE_MODE = process.argv.includes("--once");

const QUIET_START = process.env.TV_QUIET_START || "";
const QUIET_END = process.env.TV_QUIET_END || "";

const LOG_DIR =
  process.env.TV_LOG_DIR || path.join(os.homedir(), "Library/Logs");
const STATE_FILE = path.join(LOG_DIR, "tv-proximity-watchdog-state.json");
const EVENTS_FILE = path.join(LOG_DIR, "tv-proximity-events.jsonl");

const STATUS_URL = `http://${TV_IP}:${TELEMETRY_PORT}/status`;
const ADB_TARGET = `${TV_IP}:5555`;

function isQuietHour() {
  if (!QUIET_START || !QUIET_END) return false;

  const d = new Date();
  const currentTotalMin = d.getHours() * 60 + d.getMinutes();

  const [startH, startM] = QUIET_START.split(':').map(Number);
  const [endH, endM] = QUIET_END.split(':').map(Number);

  if (isNaN(startH) || isNaN(startM) || isNaN(endH) || isNaN(endM)) return false;

  const startTotalMin = startH * 60 + startM;
  const endTotalMin = endH * 60 + endM;

  if (startTotalMin <= endTotalMin) {
    return currentTotalMin >= startTotalMin && currentTotalMin < endTotalMin;
  } else {
    return currentTotalMin >= startTotalMin || currentTotalMin < endTotalMin;
  }
}

function ensureLogDir() {
  fs.mkdirSync(LOG_DIR, { recursive: true });
}

function loadState() {
  try {
    return JSON.parse(fs.readFileSync(STATE_FILE, "utf8"));
  } catch {
    return {
      consecutiveZeroCam: 0,
      lastRebootAtMs: 0,
      lastCameraCount: null,
      lastReachable: null,
      lastBlackout: false,
    };
  }
}

function saveState(state) {
  ensureLogDir();
  fs.writeFileSync(STATE_FILE, JSON.stringify(state, null, 2));
}

async function emitEvent(eventType, details = {}) {
  ensureLogDir();
  const entry = {
    ts: new Date().toISOString(),
    event: eventType,
    tvIp: TV_IP,
    ...details,
  };
  const line = JSON.stringify(entry);
  fs.appendFileSync(EVENTS_FILE, `${line}\n`);
  console.log(`[${entry.ts}] ${eventType}`, JSON.stringify(details));

  if (ON_EVENT_CMD) {
    try {
      await execFileAsync("/bin/sh", ["-c", ON_EVENT_CMD], {
        env: {
          ...process.env,
          TV_EVENT_TYPE: eventType,
          TV_EVENT_JSON: line,
        },
        timeout: 15_000,
      });
    } catch (err) {
      console.error(`[hook error] ${eventType}:`, err.message);
    }
  }
}

async function fetchStatus() {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 5000);
  try {
    const res = await fetch(STATUS_URL, { signal: controller.signal });
    if (!res.ok) {
      throw new Error(`HTTP ${res.status}`);
    }
    return await res.json();
  } finally {
    clearTimeout(timer);
  }
}

function isSafeToReboot(status) {
  if (status.isMediaPlaying) return false;
  if (status.isYouTubeForeground && status.screenInteractive) return false;
  if (status.shouldMonitor) return false;
  return true;
}

async function ensureAdbConnected() {
  const { stdout, stderr } = await execFileAsync(
    ADB_BIN,
    ["connect", ADB_TARGET],
    { timeout: 10_000 },
  );
  const output = `${stdout || ""}\n${stderr || ""}`.trim();
  if (/failed to connect|cannot connect|unable to connect/i.test(output)) {
    throw new Error(`adb connect failed: ${output}`);
  }
}

async function triggerAdbReboot() {
  await ensureAdbConnected();
  await execFileAsync(ADB_BIN, ["-s", ADB_TARGET, "reboot"], {
    timeout: 10_000,
  });
}

async function triggerForegroundRefresh() {
  await ensureAdbConnected();
  await execFileAsync(
    ADB_BIN,
    [
      "-s",
      ADB_TARGET,
      "shell",
      "am",
      "start",
      "-n",
      "com.example.tvproximity/.MainActivity",
    ],
    { timeout: 10_000 },
  );
}

async function checkOnce() {
  if (isQuietHour()) {
    return;
  }

  const state = loadState();
  const nowMs = Date.now();

  let status;
  try {
    status = await fetchStatus();
  } catch (err) {
    if (state.lastReachable !== false) {
      state.lastReachable = false;
      saveState(state);
      await emitEvent("tv_unreachable", { error: err.message });
    }
    return;
  }

  if (state.lastReachable === false) {
    await emitEvent("tv_reachable", { uptimeSec: status.uptimeSec });
  }
  state.lastReachable = true;

  const camIds = Array.isArray(status.cameraManagerIds)
    ? status.cameraManagerIds
    : [];
  const camCount = camIds.length;

  if (state.lastCameraCount !== null && state.lastCameraCount === 0 && camCount > 0) {
    await emitEvent("camera_recovered", { cameraIds: camIds });
    try {
      await triggerForegroundRefresh();
      await emitEvent("foreground_refresh_sent", { reason: "post_recovery" });
    } catch (err) {
      await emitEvent("foreground_refresh_failed", { error: err.message });
    }
  } else if (state.lastCameraCount !== 0 && camCount === 0) {
    await emitEvent("camera_zero_detected", {
      fg: status.foregroundPackage,
      screen: status.screenInteractive,
      playing: status.isMediaPlaying,
      lastError: status.lastCameraError,
    });
  }
  state.lastCameraCount = camCount;

  const errText = String(status.lastCameraError || "");
  if (
    (errText.includes("DISABLED") || errText.includes("error=3")) &&
    nowMs - (state.lastFgRefreshAtMs || 0) >= 60_000
  ) {
    state.lastFgRefreshAtMs = nowMs;
    await emitEvent("camera_policy_disabled_detected", { error: errText });
    try {
      await triggerForegroundRefresh();
      await emitEvent("foreground_refresh_sent", { reason: "camera_disabled_policy" });
    } catch (err) {
      await emitEvent("foreground_refresh_failed", { error: err.message });
    }
  }

  if (status.isBlackoutActive && !state.lastBlackout) {
    await emitEvent("blackout_started", {
      ratio: status.lastRatio,
      threshold: status.threshold,
      faces: status.lastFacesCount,
    });
  } else if (!status.isBlackoutActive && state.lastBlackout) {
    await emitEvent("blackout_ended", {
      ratio: status.lastRatio,
    });
  }
  state.lastBlackout = Boolean(status.isBlackoutActive);

  if (camCount === 0) {
    state.consecutiveZeroCam = (state.consecutiveZeroCam || 0) + 1;

    const cooldownElapsed = nowMs - (state.lastRebootAtMs || 0) >= REBOOT_COOLDOWN_MS;
    const retryBackoffElapsed =
      nowMs - (state.lastRebootAttemptAtMs || 0) >= REBOOT_FAIL_BACKOFF_MS;
    if (
      AUTO_REBOOT_ENABLED &&
      state.consecutiveZeroCam >= ZERO_CAM_CONFIRM_POLLS &&
      cooldownElapsed &&
      retryBackoffElapsed &&
      isSafeToReboot(status)
    ) {
      state.lastRebootAttemptAtMs = nowMs;
      await emitEvent("auto_reboot_triggered", {
        reason: "camera_zero_hal_freeze",
        consecutiveZeroCam: state.consecutiveZeroCam,
        fg: status.foregroundPackage,
        screen: status.screenInteractive,
      });
      try {
        await triggerAdbReboot();
        state.lastRebootAtMs = nowMs;
        state.consecutiveZeroCam = 0;
      } catch (err) {
        await emitEvent("auto_reboot_failed", { error: err.message });
      }
    }
  } else {
    state.consecutiveZeroCam = 0;
  }

  saveState(state);
}

async function main() {
  const quietHours = (QUIET_START && QUIET_END) ? `${QUIET_START}-${QUIET_END}` : "none";
  console.log(
    `[tv-proximity-watchdog] target=${STATUS_URL} autoReboot=${AUTO_REBOOT_ENABLED} pollMs=${POLL_INTERVAL_MS} quietHours=${quietHours}`,
  );
  if (ONCE_MODE) {
    await checkOnce();
    return;
  }
  await checkOnce();
  setInterval(() => {
    checkOnce().catch((err) => console.error("[checkOnce error]", err));
  }, POLL_INTERVAL_MS);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
