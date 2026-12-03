#!/usr/bin/env node
/**
 * tv-proximity Study Log Aggregator & Chart Data Generator
 *
 * Reads exact-second blackout logs (study-blackouts.jsonl) OR legacy watchdog
 * polling logs (tv-proximity-events.jsonl) and outputs:
 *  - Daily blackout counts & average duration (Day 1 -> Day N)
 *  - Hourly distribution (00:00 - 23:00 local time)
 *  - Duration buckets (<5s / 5-10s / >=10s)
 *  - Saved clip index
 *
 * Usage:
 *   node scripts/tv-study-report.mjs
 *   node scripts/tv-study-report.mjs --input ~/Library/Logs/tv-proximity-events.jsonl
 *   node scripts/tv-study-report.mjs --json > study-chart-data.json
 */

import fs from "node:fs";
import os from "node:os";
import path from "node:path";

function localDayKey(date) {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, "0");
  const d = String(date.getDate()).padStart(2, "0");
  return `${y}-${m}-${d}`;
}

export function parseJsonlLines(text) {
  const rows = [];
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line) continue;
    try {
      rows.push(JSON.parse(line));
    } catch {
      // Skip malformed line
    }
  }
  return rows;
}

export function normalizeBlackoutSessions(rows) {
  const sessions = [];
  let openWatchdog = null;

  for (const row of rows) {
    // Format A: tv-study-recorder.mjs output
    if (row.startedAt && typeof row.durationSec === "number") {
      const startDate = new Date(row.startedAt);
      if (Number.isNaN(startDate.getTime())) continue;
      sessions.push({
        startedAt: row.startedAt,
        endedAt: row.endedAt || row.startedAt,
        dayKey: row.dayKey || localDayKey(startDate),
        hour: startDate.getHours(),
        durationSec: Number(row.durationSec),
        peakRatio: Number(row.peakRatio || 0),
        maxFaces: Number(row.maxFaces || 0),
        clipSaved: Boolean(row.clipSaved),
        clipFile: row.clipFile || null,
        clipReason: row.clipReason || null,
        source: "study_recorder",
      });
      continue;
    }

    // Format B: legacy tv-watchdog.mjs output (blackout_started / blackout_ended)
    if (row.event === "blackout_started" && row.ts) {
      openWatchdog = row;
    } else if (row.event === "blackout_ended" && row.ts && openWatchdog) {
      const startMs = Date.parse(openWatchdog.ts);
      const endMs = Date.parse(row.ts);
      if (!Number.isNaN(startMs) && !Number.isNaN(endMs) && endMs >= startMs) {
        const startDate = new Date(startMs);
        sessions.push({
          startedAt: openWatchdog.ts,
          endedAt: row.ts,
          dayKey: localDayKey(startDate),
          hour: startDate.getHours(),
          durationSec: Number(((endMs - startMs) / 1000).toFixed(1)),
          peakRatio: Number(openWatchdog.ratio || 0),
          maxFaces: Number(openWatchdog.faces || 0),
          clipSaved: false,
          clipFile: null,
          clipReason: null,
          source: "watchdog_polling",
        });
      }
      openWatchdog = null;
    }
  }

  return sessions;
}

export function aggregateStudyReport(sessions) {
  const byDayMap = new Map();
  const hourlyCounts = Array.from({ length: 24 }, (_, hour) => ({
    hour,
    label: `${String(hour).padStart(2, "0")}:00`,
    count: 0,
  }));
  const buckets = {
    under5s: 0,
    sec5to10: 0,
    over10s: 0,
  };
  const clips = [];

  let totalDurationSec = 0;

  for (const s of sessions) {
    totalDurationSec += s.durationSec;

    if (!byDayMap.has(s.dayKey)) {
      byDayMap.set(s.dayKey, {
        dayKey: s.dayKey,
        count: 0,
        totalDurationSec: 0,
        longCount: 0,
        clipsSaved: 0,
      });
    }
    const dayEntry = byDayMap.get(s.dayKey);
    dayEntry.count += 1;
    dayEntry.totalDurationSec += s.durationSec;
    if (s.durationSec >= 10) dayEntry.longCount += 1;
    if (s.clipSaved) dayEntry.clipsSaved += 1;

    if (s.hour >= 0 && s.hour < 24) {
      hourlyCounts[s.hour].count += 1;
    }

    if (s.durationSec < 5) {
      buckets.under5s += 1;
    } else if (s.durationSec < 10) {
      buckets.sec5to10 += 1;
    } else {
      buckets.over10s += 1;
    }

    if (s.clipSaved && s.clipFile) {
      clips.push({
        startedAt: s.startedAt,
        durationSec: s.durationSec,
        peakRatio: s.peakRatio,
        reason: s.clipReason,
        file: s.clipFile,
      });
    }
  }

  const daily = Array.from(byDayMap.values())
    .sort((a, b) => a.dayKey.localeCompare(b.dayKey))
    .map((d) => ({
      dayKey: d.dayKey,
      count: d.count,
      avgDurationSec: Number((d.totalDurationSec / d.count).toFixed(1)),
      longCount: d.longCount,
      clipsSaved: d.clipsSaved,
    }));

  const avgDurationSec =
    sessions.length > 0
      ? Number((totalDurationSec / sessions.length).toFixed(1))
      : 0;

  return {
    totalBlackouts: sessions.length,
    avgDurationSec,
    totalClipsSaved: clips.length,
    daily,
    hourly: hourlyCounts,
    durationBuckets: buckets,
    clips,
  };
}

function formatMarkdownReport(report, inputPath) {
  const lines = [];
  lines.push(`# tv-proximity 検証レポート`);
  lines.push(`- 入力ログ: \`${inputPath}\``);
  lines.push(`- 総暗転回数: **${report.totalBlackouts}回**`);
  lines.push(`- 平均継続時間: **${report.avgDurationSec}秒**`);
  lines.push(`- 保存クリップ数: **${report.totalClipsSaved}本**`);
  lines.push("");

  lines.push(`## 1. 日別の暗転回数・平均継続秒数`);
  if (report.daily.length === 0) {
    lines.push(`(データなし)`);
  } else {
    lines.push(`| 日付 | 暗転回数 | 平均秒数 | 10秒以上 | 保存クリップ |`);
    lines.push(`|---|---:|---:|---:|---:|`);
    for (const d of report.daily) {
      lines.push(
        `| ${d.dayKey} | ${d.count} | ${d.avgDurationSec}s | ${d.longCount} | ${d.clipsSaved} |`,
      );
    }
  }
  lines.push("");

  lines.push(`## 2. 時間帯別の発生回数（発生があった時間帯）`);
  const activeHours = report.hourly.filter((h) => h.count > 0);
  if (activeHours.length === 0) {
    lines.push(`(データなし)`);
  } else {
    for (const h of activeHours) {
      const bar = "#".repeat(Math.min(30, h.count));
      lines.push(`- ${h.label}: ${String(h.count).padStart(3, " ")}回 ${bar}`);
    }
  }
  lines.push("");

  lines.push(`## 3. 継続秒数の内訳`);
  lines.push(`- 5秒未満（すぐ下がった）: ${report.durationBuckets.under5s}回`);
  lines.push(`- 5〜10秒: ${report.durationBuckets.sec5to10}回`);
  lines.push(`- 10秒以上（粘った・要確認）: ${report.durationBuckets.over10s}回`);

  if (report.clips.length > 0) {
    lines.push("");
    lines.push(`## 4. 保存クリップ一覧`);
    for (const c of report.clips) {
      lines.push(`- \`${c.file}\` (${c.durationSec}s / peak=${c.peakRatio} / ${c.reason})`);
    }
  }

  return lines.join("\n");
}

function resolveDefaultInput() {
  const studyLog = path.join(
    os.homedir(),
    "Library/Logs/tv-proximity-study/study-blackouts.jsonl",
  );
  if (fs.existsSync(studyLog)) {
    return studyLog;
  }
  return path.join(os.homedir(), "Library/Logs/tv-proximity-events.jsonl");
}

function main() {
  const args = process.argv.slice(2);
  if (args.includes("--help") || args.includes("-h")) {
    console.log(`Usage: node scripts/tv-study-report.mjs [--input PATH] [--json]`);
    return;
  }

  const inputIdx = args.indexOf("--input");
  const inputPath =
    inputIdx >= 0 && args[inputIdx + 1]
      ? path.resolve(args[inputIdx + 1])
      : resolveDefaultInput();
  const asJson = args.includes("--json");

  if (!fs.existsSync(inputPath)) {
    console.error(`Log file not found: ${inputPath}`);
    process.exit(1);
  }

  const rows = parseJsonlLines(fs.readFileSync(inputPath, "utf8"));
  const sessions = normalizeBlackoutSessions(rows);
  const report = aggregateStudyReport(sessions);

  if (asJson) {
    console.log(JSON.stringify(report, null, 2));
  } else {
    console.log(formatMarkdownReport(report, inputPath));
  }
}

const isMain =
  process.argv[1] &&
  path.resolve(process.argv[1]) === path.resolve(new URL(import.meta.url).pathname);

if (isMain) {
  main();
}
