#!/usr/bin/env python3
"""Integration tests for scripts/tv-watchdog.sh using a local mock server and fake adb."""

import datetime
import http.server
import json
import os
import stat
import subprocess
import tempfile
import threading
import unittest

SCRIPT_PATH = os.path.join(os.path.dirname(__file__), "tv-watchdog.sh")


class MockStatusServer:
    def __init__(self):
        self.payload = {}
        self.http_code = 200
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path != "/status":
                    self.send_response(404)
                    self.end_headers()
                    return
                body = json.dumps(outer.payload).encode("utf-8")
                self.send_response(outer.http_code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class TvWatchdogShTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory()
        self.log_dir = self.tmpdir.name
        self.adb_log = os.path.join(self.log_dir, "adb-calls.log")
        self.hook_log = os.path.join(self.log_dir, "hook-calls.log")
        self.fake_adb = os.path.join(self.log_dir, "fake-adb")
        self.adb_mode = "ok"
        self._write_fake_adb("ok")
        self.srv = MockStatusServer()

    def tearDown(self):
        self.srv.close()
        self.tmpdir.cleanup()

    def _write_fake_adb(self, mode):
        if mode == "connect_fail_exit0":
            body = f"""#!/bin/bash
echo "$@" >> "{self.adb_log}"
if [[ "$1" == "connect" ]]; then
  echo "failed to connect to '127.0.0.1:5555': No route to host"
  exit 0
fi
exit 1
"""
        else:
            body = f"""#!/bin/bash
echo "$@" >> "{self.adb_log}"
if [[ "$1" == "connect" ]]; then
  echo "connected to 127.0.0.1:5555"
fi
exit 0
"""
        with open(self.fake_adb, "w", encoding="utf-8") as f:
            f.write(body)
        os.chmod(self.fake_adb, os.stat(self.fake_adb).st_mode | stat.S_IXUSR)

    def _run_once(self, extra_env=None):
        env = os.environ.copy()
        env.update(
            {
                "TV_IP": "127.0.0.1",
                "TV_TELEMETRY_PORT": str(self.srv.port),
                "ADB_BIN": self.fake_adb,
                "TV_LOG_DIR": self.log_dir,
                "TV_AUTO_REBOOT": "true",
                "TV_QUIET_START": "",
                "TV_QUIET_END": "",
                "TV_ON_EVENT_CMD": f'echo "$TV_EVENT_TYPE|$TV_EVENT_JSON" >> "{self.hook_log}"',
            }
        )
        if extra_env:
            env.update(extra_env)
        proc = subprocess.run(
            ["/bin/bash", SCRIPT_PATH, "--once"],
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=15,
        )
        self.assertEqual(proc.returncode, 0, f"stderr={proc.stderr}\nstdout={proc.stdout}")
        return proc

    def _read_events(self):
        path = os.path.join(self.log_dir, "tv-proximity-events.jsonl")
        if not os.path.exists(path):
            return []
        with open(path, "r", encoding="utf-8") as f:
            return [json.loads(line) for line in f if line.strip()]

    def _read_state(self):
        path = os.path.join(self.log_dir, "tv-proximity-watchdog-state.json")
        if not os.path.exists(path):
            return None
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)

    def _base_status(self, **overrides):
        s = {
            "uptimeSec": 120,
            "cameraManagerIds": ["100"],
            "lastCameraError": None,
            "foregroundPackage": "com.google.android.youtube.tv",
            "isYouTubeForeground": True,
            "screenInteractive": True,
            "isMediaPlaying": True,
            "shouldMonitor": True,
            "isBlackoutActive": False,
            "lastRatio": 0.03,
            "threshold": 0.07,
            "lastFacesCount": 1,
        }
        s.update(overrides)
        return s

    def test_unreachable_and_reachable_transitions_and_hook(self):
        self.srv.http_code = 500
        self._run_once()
        # Repeated unreachable should not emit duplicate event
        self._run_once()
        events = self._read_events()
        self.assertEqual([e["event"] for e in events], ["tv_unreachable"])
        self.assertIn("HTTP 500", events[0]["error"])

        self.srv.http_code = 200
        self.srv.payload = self._base_status()
        self._run_once()
        events = self._read_events()
        self.assertEqual([e["event"] for e in events], ["tv_unreachable", "tv_reachable"])
        with open(self.hook_log, "r", encoding="utf-8") as f:
            hooks = [line.strip() for line in f if line.strip()]
        self.assertEqual(len(hooks), 2)
        self.assertTrue(hooks[1].startswith("tv_reachable|"))

    def test_zero_camera_connect_error_detection_and_backoff(self):
        self._write_fake_adb("connect_fail_exit0")
        self.srv.payload = self._base_status(
            cameraManagerIds=[],
            isMediaPlaying=False,
            screenInteractive=False,
            shouldMonitor=False,
            lastCameraError="No camera device",
        )
        # Poll 1: camera_zero_detected, consecutiveZeroCam=1
        self._run_once()
        # Poll 2: triggers auto_reboot -> adb connect exit 0 error detected -> failed
        self._run_once()
        # Poll 3: suppressed by REBOOT_FAIL_BACKOFF_MS (default 15m)
        self._run_once()

        events = self._read_events()
        names = [e["event"] for e in events]
        self.assertEqual(
            names,
            ["camera_zero_detected", "auto_reboot_triggered", "auto_reboot_failed"],
        )
        self.assertIn("adb connect failed", events[2]["error"])
        self.assertIn("No route to host", events[2]["error"])
        state = self._read_state()
        self.assertGreater(state.get("lastRebootAttemptAtMs", 0), 0)
        self.assertEqual(state.get("lastRebootAtMs", 0), 0)
        self.assertEqual(state["consecutiveZeroCam"], 3)

    def test_safe_to_reboot_blocks_during_playback_and_succeeds_when_idle(self):
        self.srv.payload = self._base_status(
            cameraManagerIds=[],
            isMediaPlaying=True,
            screenInteractive=True,
            shouldMonitor=True,
        )
        self._run_once()
        self._run_once()
        self.assertEqual([e["event"] for e in self._read_events()], ["camera_zero_detected"])

        self.srv.payload = self._base_status(
            cameraManagerIds=[],
            isMediaPlaying=False,
            screenInteractive=False,
            shouldMonitor=False,
        )
        self._run_once()
        self.assertEqual(
            [e["event"] for e in self._read_events()],
            ["camera_zero_detected", "auto_reboot_triggered"],
        )
        state = self._read_state()
        self.assertGreater(state["lastRebootAtMs"], 0)
        self.assertEqual(state["consecutiveZeroCam"], 0)

    def test_camera_recovery_blackout_and_policy_disabled(self):
        self.srv.payload = self._base_status(cameraManagerIds=[])
        self._run_once()
        self.srv.payload = self._base_status(
            cameraManagerIds=["100"],
            isBlackoutActive=True,
            lastRatio=0.09,
            lastCameraError="CAMERA_DISABLED (error=3)",
        )
        self._run_once()
        self.srv.payload = self._base_status(
            cameraManagerIds=["100"],
            isBlackoutActive=False,
            lastRatio=0.01,
            lastCameraError=None,
        )
        self._run_once()
        names = [e["event"] for e in self._read_events()]
        self.assertEqual(
            names,
            [
                "camera_zero_detected",
                "camera_recovered",
                "foreground_refresh_sent",
                "camera_policy_disabled_detected",
                "foreground_refresh_sent",
                "blackout_started",
                "blackout_ended",
            ],
        )

    def test_quiet_hours_skips_polling(self):
        now = datetime.datetime.now()
        start = (now - datetime.timedelta(minutes=5)).strftime("%H:%M")
        end = (now + datetime.timedelta(minutes=5)).strftime("%H:%M")
        self.srv.payload = self._base_status(cameraManagerIds=[])
        self._run_once({"TV_QUIET_START": start, "TV_QUIET_END": end})
        self.assertEqual(self._read_events(), [])
        self.assertIsNone(self._read_state())


if __name__ == "__main__":
    unittest.main()
