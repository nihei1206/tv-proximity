import assert from "node:assert/strict";
import test from "node:test";
import { createClipPolicy } from "./tv-study-recorder.mjs";
import {
  aggregateStudyReport,
  normalizeBlackoutSessions,
} from "./tv-study-report.mjs";

test("clip policy enforces cooldown, daily cap, and priority long blackout override", () => {
  const policy = createClipPolicy({
    cooldownMs: 10 * 60 * 1000,
    maxDailyNormal: 2,
    maxDailyPriority: 1,
    longBlackoutSec: 10,
  });
  const state = { lastClipAtMs: 0, dailyCounts: {} };
  const dayKey = "2026-12-03";
  const baseMs = Date.parse("2026-12-03T10:00:00Z");

  // 1st normal blackout -> save
  const d1 = policy.evaluate({ nowMs: baseMs, dayKey, durationSec: 4.2, state });
  assert.equal(d1.shouldSave, true);
  assert.equal(d1.bucket, "normal");
  policy.recordSaved({ nowMs: baseMs, dayKey, bucket: d1.bucket, state });

  // 2 minutes later (within cooldown) -> skip
  const d2 = policy.evaluate({
    nowMs: baseMs + 2 * 60 * 1000,
    dayKey,
    durationSec: 5.0,
    state,
  });
  assert.equal(d2.shouldSave, false);
  assert.equal(d2.reason, "cooldown");

  // 3 minutes later, but >=10s long blackout -> priority save overrides cooldown
  const d3 = policy.evaluate({
    nowMs: baseMs + 3 * 60 * 1000,
    dayKey,
    durationSec: 12.5,
    state,
  });
  assert.equal(d3.shouldSave, true);
  assert.equal(d3.bucket, "priority");
  assert.equal(d3.reason, "long_blackout");
  policy.recordSaved({
    nowMs: baseMs + 3 * 60 * 1000,
    dayKey,
    bucket: d3.bucket,
    state,
  });

  // 15 minutes later -> 2nd normal save
  const d4 = policy.evaluate({
    nowMs: baseMs + 15 * 60 * 1000,
    dayKey,
    durationSec: 3.1,
    state,
  });
  assert.equal(d4.shouldSave, true);
  assert.equal(d4.bucket, "normal");
  policy.recordSaved({
    nowMs: baseMs + 15 * 60 * 1000,
    dayKey,
    bucket: d4.bucket,
    state,
  });

  // 30 minutes later -> daily normal limit (2) reached
  const d5 = policy.evaluate({
    nowMs: baseMs + 30 * 60 * 1000,
    dayKey,
    durationSec: 4.0,
    state,
  });
  assert.equal(d5.shouldSave, false);
  assert.equal(d5.reason, "daily_limit_reached");
});

test("report aggregates study-recorder and watchdog logs accurately", () => {
  const rows = [
    {
      startedAt: "2026-12-03T09:00:00.000Z",
      endedAt: "2026-12-03T09:00:04.000Z",
      dayKey: "2026-12-03",
      durationSec: 4.0,
      peakRatio: 0.08,
      maxFaces: 1,
      clipSaved: true,
      clipFile: "2026-12-03_160000_sampled_blackout_4s.mp4",
      clipReason: "sampled_blackout",
    },
    {
      startedAt: "2026-12-03T09:20:00.000Z",
      endedAt: "2026-12-03T09:20:14.000Z",
      dayKey: "2026-12-03",
      durationSec: 14.0,
      peakRatio: 0.11,
      maxFaces: 2,
      clipSaved: false,
      clipFile: null,
      clipReason: "cooldown",
    },
    {
      ts: "2026-12-04T10:00:00.000Z",
      event: "blackout_started",
      ratio: 0.09,
      faces: 1,
    },
    {
      ts: "2026-12-04T10:00:07.000Z",
      event: "blackout_ended",
      ratio: 0.04,
    },
  ];

  const sessions = normalizeBlackoutSessions(rows);
  assert.equal(sessions.length, 3);

  const report = aggregateStudyReport(sessions);
  assert.equal(report.totalBlackouts, 3);
  assert.equal(report.avgDurationSec, 8.3);
  assert.equal(report.totalClipsSaved, 1);
  assert.equal(report.durationBuckets.under5s, 1);
  assert.equal(report.durationBuckets.sec5to10, 1);
  assert.equal(report.durationBuckets.over10s, 1);
  assert.equal(report.daily.length, 2);
  assert.equal(report.daily[0].count, 2);
  assert.equal(report.daily[0].avgDurationSec, 9.0);
  assert.equal(report.daily[1].count, 1);
  assert.equal(report.daily[1].avgDurationSec, 7.0);
});
