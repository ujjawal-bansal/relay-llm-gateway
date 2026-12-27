"""Exercise the strict live check without contacting external providers."""
import io
import json
import os
import runpy
import subprocess
import sys
import unittest
import urllib.error
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

from scripts import check_private_release, smoke


def response(body, mode="live", cache="bypass"):
    reply = io.BytesIO(body)
    reply.headers = {"X-Relay-Mode": mode, "X-Relay-Model": "example", "X-Relay-Cache": cache}
    return reply


def catalog(mode="live"):
    data = {"data": [{"id": "example", "owned_by": "Ollama"}]}
    return response(json.dumps(data).encode(), mode)


def completion(estimated=False, cache="bypass"):
    frames = [
        {"model": "example", "choices": [{"delta": {"content": "Paris"}}]},
        {"model": "example", "usage": {"total_tokens": 12}, "relay": {"estimated": estimated}},
    ]
    data = "".join(f"data: {json.dumps(frame)}\n\n" for frame in frames) + "data: [DONE]\n\n"
    return response(data.encode(), cache=cache)


class LiveCheck(unittest.TestCase):
    def setUp(self):
        opener = patch("urllib.request.build_opener")
        self.open = opener.start().return_value.open
        self.addCleanup(opener.stop)

    def check(self, *extra):
        argv = ["smoke.py", "--require-live", "--model", "example", *extra]
        with patch.object(sys, "argv", argv), patch.dict(os.environ, RELAY_KEY="example-key"):
            with redirect_stdout(io.StringIO()) as output:
                smoke.main()
            return output.getvalue()

    def test_stops_before_sending_prompt_in_demo(self):
        self.open.side_effect = [catalog("demo")]
        with self.assertRaisesRegex(SystemExit, "live gateway"):
            self.check()
        self.open.assert_called_once()

    def test_checks_all_routes_before_first_completion(self):
        self.open.side_effect = [catalog()]
        with self.assertRaisesRegex(SystemExit, "unavailable"):
            self.check("--model", "missing")
        self.open.assert_called_once()

    def test_rejects_estimated_usage(self):
        self.open.side_effect = [catalog(), completion(estimated=True)]
        with self.assertRaisesRegex(SystemExit, "provider-reported"):
            self.check()

    def test_rejects_cached_response(self):
        self.open.side_effect = [catalog(), completion(cache="hit")]
        with self.assertRaisesRegex(SystemExit, "uncached"):
            self.check()

    def test_ci_summary_omits_response_and_sends_bounded_request(self):
        self.open.side_effect = [catalog(), completion()]
        summary = self.check("--summary-only", "--max-tokens", "512")
        self.assertNotIn("Paris", summary)
        self.assertIn("12 tokens", summary)
        self.assertEqual(512, json.loads(self.open.call_args.args[0].data)["max_tokens"])
        self.assertEqual(2, self.open.call_count)

    def test_error_reports_only_known_categories(self):
        def report(message):
            body = json.dumps({"error": {"message": message}}).encode()
            error = urllib.error.HTTPError("http://localhost", 429, "", {}, io.BytesIO(body))
            return smoke.http_failure(error)
        self.assertEqual("Relay returned HTTP 429 (insufficient_quota)",
                         report("Provider returned 429 (insufficient_quota)"))
        self.assertEqual("Relay returned HTTP 429", report("private message"))
        self.assertEqual("Relay returned HTTP 429", report("Provider returned 429 (private)"))

    def test_disables_fallback_and_cache(self):
        self.open.side_effect = [catalog(), completion()]
        self.check()
        request = self.open.call_args.args[0]
        self.assertEqual("false", request.get_header("X-relay-cache"))
        self.assertEqual("false", request.get_header("X-relay-fallback"))
        self.assertTrue(json.loads(request.data)["stream_options"]["include_usage"])


class PrivateDeploymentCheck(unittest.TestCase):
    def setUp(self):
        self.verify = runpy.run_path(str(Path(__file__).resolve().parents[1] / "self-host"))["verify"]
        self.services = {
            "gateway": {
                "environment": {
                    "RELAY_MODELS": '[{"id":"local"}]',
                    "RELAY_TEAMS": '[{"key":"example-team"}]',
                },
                "ports": [{"published": "3300"}],
            },
            "grafana": {"ports": [{"published": "3100"}]},
        }

    @patch("subprocess.run")
    def test_checks_live_before_cache_and_keeps_key_out_of_command(self, run):
        with redirect_stdout(io.StringIO()) as output:
            self.verify(self.services)
        self.assertEqual(["--require-live", "--cache"], [call.args[0][-1] for call in run.call_args_list])
        for call in run.call_args_list:
            self.assertTrue(call.kwargs["check"])
            self.assertIn("http://127.0.0.1:3300", call.args[0])
            self.assertEqual("example-team", call.kwargs["env"]["RELAY_KEY"])
            self.assertNotIn("example-team", " ".join(call.args[0]))
        self.assertNotIn("example-team", output.getvalue())

    @patch("subprocess.run")
    def test_stops_if_generation_fails_even_when_the_cache_is_warm(self, run):
        run.side_effect = subprocess.CalledProcessError(1, "smoke.py")
        with self.assertRaises(subprocess.CalledProcessError):
            self.verify(self.services)
        run.assert_called_once()
        self.assertIn("--require-live", run.call_args.args[0])


class ReleaseAcceptance(unittest.TestCase):
    def check_restart(self, first_id="a", last_cache="hit"):
        rows = [
            {"id": key, "status": 200, "model": "smollm2:135m-instruct-q4_K_M", "cost": 0,
             "cache": cache, "estimated": cache == "hit"}
            for key, cache in zip([first_id, "b", "c", "d", "e", "f"],
                                  ["bypass", "miss", "hit", "bypass", "hit", last_cache])
        ]
        replies = [(None, {"Set-Cookie": "session=local; HttpOnly"}),
                   ({"demo": False, "role": "OPERATOR"}, {}), (rows, {}), (None, {})]
        with patch.object(check_private_release, "request", side_effect=replies) as send, \
                patch.object(check_private_release, "wait_for", side_effect=lambda check: check()):
            try:
                return check_private_release.check_history(3000, "example", ["a", "b", "c"])
            finally:
                self.assertEqual("/console/logout", send.call_args.args[1])

    def test_accepts_preserved_logs_and_cache(self):
        with redirect_stdout(io.StringIO()):
            self.assertEqual(list("abcdef"), self.check_restart())

    def test_rejects_lost_log_even_with_matching_count(self):
        with self.assertRaisesRegex(RuntimeError, "lost"):
            self.check_restart(first_id="other")

    def test_rejects_cache_loss_after_restart(self):
        with self.assertRaisesRegex(RuntimeError, "cache outcomes"):
            self.check_restart(last_cache="miss")


if __name__ == "__main__":
    unittest.main()
