#!/usr/bin/env node
/**
 * tv-proximity Study Recorder (Mac-side, LAN-only)
 *
 * Connects to http://<TV_IP>:8765/events (SSE) to record exact-second blackout
 * sessions to JSONL, and optionally saves short MP4 clips (pre-buffer + event +
 * post-buffer) ONLY when throttling rules allow.
 *
 * TV APK changes are NOT required. Frame polling only runs while TV status
 * reports `shouldMonitor === true` (active YouTube playback), keeping TV load
 * near zero when idle.
 *
 * Usage:
 *   TV_IP=192.168.1.73 node scripts/tv-study-recorder.mjs --record
 *   TV_IP=192.168.1.73 node scripts/tv-study-recorder.mjs --help
 */

import { execFile } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

export function createClipPolicy(options = {}) {
  const cooldownMs = Number(options.cooldownMs ?? 10 * 60 * 1000);
  const maxDailyNormal = Number(options.maxDailyNormal ?? 6);
  const maxDailyPriority = Number(options.maxDailyPriority ?? 2);
  const longBlackoutSec = Number(options.longBlackoutSec ?? 10);

  return {
    evaluate({ nowMs, dayKey, durationSec, state }) {
      const daily = state.dailyCounts[dayKey] || { normal: 0, priority: 0 };
      const isLong = durationSec >= longBlackoutSec;

      if (isLong && daily.priority < maxDailyPriority) {
        return {
          shouldSave: true,
          reason: "long_blackout",
          bucket: "priority",
        };
      }

      if (daily.normal >= maxDailyNormal) {
        return {
          shouldSave: false,
          reason: "daily_limit_reached",
          bucket: null,
        };
      }

      if (state.lastClipAtMs > 0 && nowMs - state.lastClipAtMs < cooldownMs) {
        return {
          shouldSave: false,
          reason: "cooldown",
          bucket: null,
        };
      }

      return {
        shouldSave: true,
        reason: "sampled_blackout",
        bucket: "normal",
      };
    },
    recordSaved({ nowMs, dayKey, bucket, state }) {
      if (!state.dailyCounts[dayKey]) {
        state.dailyCounts[dayKey] = { normal: 0, priority: 0 };
      }
      if (bucket === "priority") {
        state.dailyCounts[dayKey].priority += 1;
      } else {
        state.dailyCounts[dayKey].normal += 1;
      }
      state.lastClipAtMs = nowMs;
    },
  };
}

export function formatLocalDayKey(date = new Date()) {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, "0");
  const d = String(date.getDate()).padStart(2, "0");
  return `${y}-${m}-${d}`;
}

export function formatFileStamp(date = new Date()) {
  const day = formatLocalDayKey(date);
  const hh = String(date.getHours()).padStart(2, "0");
  const mm = String(date.getMinutes()).padStart(2, "0");
  const ss = String(date.getSeconds()).padStart(2, "0");
  return `${day}_${hh}${mm}${ss}`;
}

function printHelp() {
  console.log(`tv-proximity Study Recorder

Usage:
  node scripts/tv-study-recorder.mjs [options]

Options:
  --record              Enable conditional MP4 clip saving (default: log-only unless TV_STUDY_RECORD=1)
  --help                Show this help

Environment variables:
  TV_IP                 Android TV LAN IP (default: 192.168.1.73)
  TV_TELEMETRY_PORT     Telemetry port (default: 8765)
  TV_STUDY_DIR          Output directory (default: ~/Library/Logs/tv-proximity-study)
  TV_STUDY_RECORD       "1" or "true" to enable clip saving
  TV_STUDY_PRE_SEC      Pre-event buffer seconds (default: 8)
  TV_STUDY_POST_SEC     Post-event tail seconds (default: 5)
  TV_STUDY_MAX_SEC      Max clip duration seconds (default: 30)
  TV_STUDY_FRAME_MS     Frame polling interval while monitoring (default: 700)
  TV_STUDY_COOLDOWN_MIN Cooldown minutes between normal clips (default: 10)
  TV_STUDY_MAX_DAILY    Max normal clips per day (default: 6)
  TV_STUDY_MAX_PRIORITY Max extra priority clips (>=10s blackout) per day (default: 2)
  TV_STUDY_LONG_SEC     Blackout duration threshold for priority clip (default: 10)
  FFMPEG_BIN            ffmpeg binary path (default: ffmpeg)
`);
}

function createRuntimeConfig() {
  const tvIp = process.env.TV_IP || "192.168.1.73";
  const port = Number(process.env.TV_TELEMETRY_PORT || 8765);
  const baseUrl = `http://${tvIp}:${port}`;
  const studyDir =
    process.env.TV_STUDY_DIR ||
    path.join(os.homedir(), "Library/Logs/tv-proximity-study");
  const recordEnabled =
    process.argv.includes("--record") ||
    process.env.TV_STUDY_RECORD === "1" ||
    process.env.TV_STUDY_RECORD === "true";

  return {
    tvIp,
    port,
    baseUrl,
    studyDir,
    clipsDir: path.join(studyDir, "clips"),
    eventsFile: path.join(studyDir, "study-blackouts.jsonl"),
    stateFile: path.join(studyDir, "recorder-state.json"),
    recordEnabled,
    preSec: Number(process.env.TV_STUDY_PRE_SEC || 8),
    postSec: Number(process.env.TV_STUDY_POST_SEC || 5),
    maxClipSec: Number(process.env.TV_STUDY_MAX_SEC || 30),
    frameIntervalMs: Number(process.env.TV_STUDY_FRAME_MS || 700),
    cooldownMs: Number(process.env.TV_STUDY_COOLDOWN_MIN || 10) * 60 * 1000,
    maxDailyNormal: Number(process.env.TV_STUDY_MAX_DAILY || 6),
    maxDailyPriority: Number(process.env.TV_STUDY_MAX_PRIORITY || 2),
    longBlackoutSec: Number(process.env.TV_STUDY_LONG_SEC || 10),
    ffmpegBin: process.env.FFMPEG_BIN || "ffmpeg",
  };
}

function loadState(stateFile) {
  try {
    const parsed = JSON.parse(fs.readFileSync(stateFile, "utf8"));
    return {
      lastClipAtMs: Number(parsed.lastClipAtMs || 0),
      dailyCounts: parsed.dailyCounts || {},
    };
  } catch {
    return {
      lastClipAtMs: 0,
      dailyCounts: {},
    };
  }
}

function saveState(stateFile, state) {
  fs.mkdirSync(path.dirname(stateFile), { recursive: true });
  fs.writeFileSync(stateFile, JSON.stringify(state, null, 2));
}

async function encodeFramesToMp4(frames, outputPath, ffmpegBin) {
  if (!frames || frames.length < 2) {
    return false;
  }
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "tv-study-clip-"));
  try {
    const concatLines = [];
    for (let i = 0; i < frames.length; i += 1) {
      const framePath = path.join(tmpDir, `f_${String(i).padStart(4, "0")}.jpg`);
      fs.writeFileSync(framePath, frames[i].buf);
      const nextTs = frames[i + 1]?.tsMs ?? frames[i].tsMs + 700;
      const durSec = Math.max(0.15, Math.min(2.0, (nextTs - frames[i].tsMs) / 1000));
      concatLines.push(`file '${framePath.replace(/'/g, "'\\''")}'`);
      concatLines.push(`duration ${durSec.toFixed(3)}`);
    }
    const lastPath = path.join(
      tmpDir,
      `f_${String(frames.length - 1).padStart(4, "0")}.jpg`,
    );
    concatLines.push(`file '${lastPath.replace(/'/g, "'\\''")}'`);

    const listPath = path.join(tmpDir, "frames.txt");
    fs.writeFileSync(listPath, `${concatLines.join("\n")}\n`);

    fs.mkdirSync(path.dirname(outputPath), { recursive: true });
    await execFileAsync(
      ffmpegBin,
      [
        "-y",
        "-f",
        "concat",
        "-safe",
        "0",
        "-i",
        listPath,
        "-vsync",
        "vfr",
        "-pix_fmt",
        "yuv420p",
        "-c:v",
        "libx264",
        "-preset",
        "veryfast",
        "-crf",
        "26",
        "-movflags",
        "+faststart",
        outputPath,
      ],
      { timeout: 30_000 },
    );
    return true;
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

async function runRecorder() {
  if (process.argv.includes("--help") || process.argv.includes("-h")) {
    printHelp();
    return;
  }

  const cfg = createRuntimeConfig();
  fs.mkdirSync(cfg.studyDir, { recursive: true });
  if (cfg.recordEnabled) {
    fs.mkdirSync(cfg.clipsDir, { recursive: true });
  }

  const policy = createClipPolicy({
    cooldownMs: cfg.cooldownMs,
    maxDailyNormal: cfg.maxDailyNormal,
    maxDailyPriority: cfg.maxDailyPriority,
    longBlackoutSec: cfg.longBlackoutSec,
  });
  const state = loadState(cfg.stateFile);

  let shouldMonitor = false;
  let activeSession = null;
  let pendingFinalize = null;
  const ringBuffer = [];

  function pruneRing(nowMs) {
    const keepAfter = nowMs - (cfg.preSec + 2) * 1000;
    while (ringBuffer.length > 0 && ringBuffer[0].tsMs < keepAfter) {
      ringBuffer.shift();
    }
  }

  async function finalizeSession(session, endReason) {
    const endMs = session.endedAtMs || Date.now();
    const durationSec = Number(((endMs - session.startedAtMs) / 1000).toFixed(1));
    const dayKey = formatLocalDayKey(new Date(session.startedAtMs));

    let clipSaved = false;
    let clipFile = null;
    let clipReason = cfg.recordEnabled ? "no_frames" : "recording_disabled";

    if (cfg.recordEnabled) {
      const decision = policy.evaluate({
        nowMs: endMs,
        dayKey,
        durationSec,
        state,
      });
      clipReason = decision.reason;

      if (decision.shouldSave && session.frames.length >= 2) {
        const stamp = formatFileStamp(new Date(session.startedAtMs));
        const durTag = Math.round(durationSec);
        const filename = `${stamp}_${decision.reason}_${durTag}s.mp4`;
        const outPath = path.join(cfg.clipsDir, filename);
        try {
          clipSaved = await encodeFramesToMp4(session.frames, outPath, cfg.ffmpegBin);
          if (clipSaved) {
            clipFile = filename;
            policy.recordSaved({
              nowMs: endMs,
              dayKey,
              bucket: decision.bucket,
              state,
            });
            saveState(cfg.stateFile, state);
          } else {
            clipReason = "insufficient_frames";
          }
        } catch (err) {
          clipReason = `encode_error:${err.message}`;
          console.error("[clip encode error]", err.message);
        }
      }
    }

    const record = {
      startedAt: new Date(session.startedAtMs).toISOString(),
      endedAt: new Date(endMs).toISOString(),
      dayKey,
      durationSec,
      peakRatio: Number(session.peakRatio.toFixed(4)),
      maxFaces: session.maxFaces,
      threshold: session.threshold,
      endReason,
      clipSaved,
      clipFile,
      clipReason,
    };

    fs.appendFileSync(cfg.eventsFile, `${JSON.stringify(record)}\n`);
    console.log(
      `[blackout] ${record.startedAt} dur=${durationSec}s peak=${record.peakRatio} clip=${clipSaved ? clipFile : `skip(${clipReason})`}`,
    );
  }

  function startBlackout(nowMs, meta = {}) {
    if (activeSession) return;
    if (pendingFinalize) {
      clearTimeout(pendingFinalize.timer);
      const prev = pendingFinalize.session;
      pendingFinalize = null;
      finalizeSession(prev, "superseded_by_next").catch((err) =>
        console.error("[finalize error]", err.message),
      );
    }

    const preCutoff = nowMs - cfg.preSec * 1000;
    const preFrames = ringBuffer.filter((f) => f.tsMs >= preCutoff);

    activeSession = {
      startedAtMs: nowMs,
      endedAtMs: null,
      peakRatio: Number(meta.ratio || 0),
      maxFaces: Number(meta.faces || 0),
      threshold: meta.threshold ?? null,
      frames: [...preFrames],
      maxDeadlineMs: nowMs + cfg.maxClipSec * 1000,
    };
    console.log(
      `[blackout_started] ts=${new Date(nowMs).toISOString()} preFrames=${preFrames.length}`,
    );
  }

  function endBlackout(nowMs, endReason = "cleared") {
    if (!activeSession) return;
    const finished = activeSession;
    finished.endedAtMs = nowMs;
    activeSession = null;

    if (!cfg.recordEnabled) {
      finalizeSession(finished, endReason).catch((err) =>
        console.error("[finalize error]", err.message),
      );
      return;
    }

    const remainingClipMs = Math.max(0, finished.maxDeadlineMs - nowMs);
    const postWaitMs = Math.min(cfg.postSec * 1000, remainingClipMs);
    const timer = setTimeout(() => {
      if (pendingFinalize?.session === finished) {
        pendingFinalize = null;
      }
      finalizeSession(finished, endReason).catch((err) =>
        console.error("[finalize error]", err.message),
      );
    }, postWaitMs);

    pendingFinalize = { session: finished, timer };
  }

  async function pollFrameLoop() {
    while (true) {
      const waitMs = shouldMonitor || activeSession || pendingFinalize
        ? cfg.frameIntervalMs
        : 2000;

      if (cfg.recordEnabled && (shouldMonitor || activeSession || pendingFinalize)) {
        try {
          const controller = new AbortController();
          const timeout = setTimeout(() => controller.abort(), 3000);
          try {
            const res = await fetch(`${cfg.baseUrl}/debug/frame.jpg?t=${Date.now()}`, {
              signal: controller.signal,
            });
            if (res.ok) {
              const buf = Buffer.from(await res.arrayBuffer());
              const tsMs = Date.now();
              const frame = { tsMs, buf };
              ringBuffer.push(frame);
              pruneRing(tsMs);

              if (activeSession && tsMs <= activeSession.maxDeadlineMs) {
                activeSession.frames.push(frame);
              }
              if (pendingFinalize && tsMs <= pendingFinalize.session.maxDeadlineMs) {
                pendingFinalize.session.frames.push(frame);
              }
            }
          } finally {
            clearTimeout(timeout);
          }
        } catch {
          // Transient frame fetch errors are expected during TV sleep/reconnect
        }
      }

      await new Promise((r) => setTimeout(r, waitMs));
    }
  }

  async function syncInitialStatus() {
    try {
      const res = await fetch(`${cfg.baseUrl}/status`, {
        signal: AbortSignal.timeout(4000),
      });
      if (!res.ok) return;
      const status = await res.json();
      shouldMonitor = Boolean(status.shouldMonitor);
      if (status.isBlackoutActive && !activeSession) {
        startBlackout(Date.now(), {
          ratio: status.lastRatio,
          faces: status.lastFacesCount,
          threshold: status.threshold,
        });
      }
    } catch {
      // Ignored; SSE loop will retry
    }
  }

  function handleSseMessage(eventName, rawData) {
    let payload;
    try {
      payload = JSON.parse(rawData);
    } catch {
      return;
    }

    const nowMs = Date.now();

    if (eventName === "status") {
      shouldMonitor = Boolean(payload.shouldMonitor);
      if (payload.isBlackoutActive && !activeSession) {
        startBlackout(nowMs, {
          ratio: payload.lastRatio,
          faces: payload.lastFacesCount,
          threshold: payload.threshold,
        });
      } else if (!payload.isBlackoutActive && activeSession) {
        endBlackout(nowMs, "status_cleared");
      }
      return;
    }

    if (eventName === "log") {
      const data = payload.data || {};
      if (payload.type === "blackout") {
        if (data.visible === true) {
          startBlackout(nowMs, data);
        } else if (data.visible === false) {
          endBlackout(nowMs, "overlay_gone");
        }
        return;
      }

      if (typeof data.blackout === "boolean") {
        shouldMonitor = true;
        if (data.blackout) {
          if (!activeSession) {
            startBlackout(nowMs, data);
          } else {
            activeSession.peakRatio = Math.max(
              activeSession.peakRatio,
              Number(data.ratio || 0),
            );
            activeSession.maxFaces = Math.max(
              activeSession.maxFaces,
              Number(data.faces || 0),
            );
            if (activeSession.threshold == null && data.threshold != null) {
              activeSession.threshold = data.threshold;
            }
          }
        } else if (activeSession) {
          endBlackout(nowMs, "detection_cleared");
        }
      }
    }
  }

  async function sseLoop() {
    let backoffMs = 2000;
    while (true) {
      await syncInitialStatus();
      try {
        console.log(`[sse] connecting to ${cfg.baseUrl}/events ...`);
        const res = await fetch(`${cfg.baseUrl}/events`, {
          headers: { Accept: "text/event-stream" },
        });
        if (!res.ok || !res.body) {
          throw new Error(`HTTP ${res.status}`);
        }
        console.log(`[sse] connected`);
        backoffMs = 2000;

        const decoder = new TextDecoder();
        let buffer = "";
        let currentEvent = "message";
        let dataLines = [];

        for await (const chunk of res.body) {
          buffer += decoder.decode(chunk, { stream: true });
          const lines = buffer.split(/\r?\n/);
          buffer = lines.pop() || "";

          for (const line of lines) {
            if (line === "") {
              if (dataLines.length > 0) {
                handleSseMessage(currentEvent, dataLines.join("\n"));
                dataLines = [];
              }
              currentEvent = "message";
            } else if (line.startsWith("event:")) {
              currentEvent = line.slice(6).trim();
            } else if (line.startsWith("data:")) {
              dataLines.push(line.slice(5).trim());
            }
          }
        }
      } catch (err) {
        console.warn(`[sse] disconnected (${err.message}), retrying in ${backoffMs}ms`);
        if (activeSession) {
          endBlackout(Date.now(), "sse_disconnected");
        }
        shouldMonitor = false;
      }

      await new Promise((r) => setTimeout(r, backoffMs));
      backoffMs = Math.min(30_000, backoffMs * 2);
    }
  }

  console.log(
    `[tv-study-recorder] target=${cfg.baseUrl} record=${cfg.recordEnabled} dir=${cfg.studyDir}`,
  );
  console.log(
    `[policy] pre=${cfg.preSec}s post=${cfg.postSec}s max=${cfg.maxClipSec}s cooldown=${cfg.cooldownMs / 60000}m daily=${cfg.maxDailyNormal}+${cfg.maxDailyPriority}(>=${cfg.longBlackoutSec}s)`,
  );

  await Promise.all([sseLoop(), pollFrameLoop()]);
}

const isMain =
  process.argv[1] &&
  path.resolve(process.argv[1]) === path.resolve(new URL(import.meta.url).pathname);

if (isMain) {
  runRecorder().catch((err) => {
    console.error(err);
    process.exit(1);
  });
}
