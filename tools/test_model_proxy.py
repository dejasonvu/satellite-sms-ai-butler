"""Contract tests for the AI proxy; no network and no API key needed.

Run: python3 -m unittest discover -s tools -p 'test_*.py'
"""

import json
import sys
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import model_proxy  # noqa: E402

REQUEST = {"sentences": ["工作群組：週三聚餐改到19:00。", "記得帶傘。"], "channel": "CHAT", "atSec": 120,
           "watched": False, "hasAttachment": False}
GOOD = {"class": "DIGEST", "reason": "INFO", "confidence": 0.9, "sentence": 1}


class ProxyTest(unittest.TestCase):
    def serve(self, provider):
        server = model_proxy.make_server(provider, "test-model", port=0)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return f"http://127.0.0.1:{server.server_address[1]}"

    def post(self, base, payload):
        data = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
        request = urllib.request.Request(base + "/v1/decide", data=data, method="POST",
                                         headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return response.status, json.load(response)
        except urllib.error.HTTPError as error:
            return error.code, json.load(error)

    def test_health(self):
        base = self.serve(lambda request: GOOD)
        with urllib.request.urlopen(base + "/health", timeout=5) as response:
            body = json.load(response)
        self.assertEqual(body["status"], "ok")
        self.assertEqual(body["promptVersion"], model_proxy.PROMPT_VERSION)

    def test_valid_decision(self):
        seen = []
        base = self.serve(lambda request: seen.append(request) or GOOD)
        status, body = self.post(base, REQUEST)
        self.assertEqual(status, 200)
        self.assertEqual(body["output"], GOOD)
        self.assertEqual(body["modelId"], "test-model")
        self.assertEqual(seen, [REQUEST])

    def test_bad_requests_are_400_and_never_reach_the_model(self):
        calls = []
        base = self.serve(lambda request: calls.append(1) or GOOD)
        for payload in (b"not json", {**REQUEST, "sentences": []}, {**REQUEST, "channel": "FAX"},
                        {**REQUEST, "watched": "yes"}, {**REQUEST, "atSec": True}):
            with self.subTest(payload=payload):
                self.assertEqual(self.post(base, payload)[0], 400)
        self.assertEqual(calls, [])

    def test_output_breaking_the_contract_is_502(self):
        for output in ({**GOOD, "sentence": 2}, {**GOOD, "confidence": 1.5}, {**GOOD, "class": "LATER"},
                       {**GOOD, "reason": "SPAM"}, {**GOOD, "extra": 1}, {**GOOD, "sentence": True}, "DIGEST"):
            with self.subTest(output=output):
                base = self.serve(lambda request, output=output: output)
                status, body = self.post(base, REQUEST)
                self.assertEqual(status, 502)
                self.assertNotIn("聚餐", json.dumps(body, ensure_ascii=False))

    def test_upstream_errors_map_to_503_and_504(self):
        for error, status in ((model_proxy.Unavailable("upstream HTTP 429: RESOURCE_EXHAUSTED"), 503),
                              (model_proxy.UpstreamTimeout("upstream timeout"), 504)):
            def provider(request, error=error):
                raise error
            with self.subTest(status=status):
                self.assertEqual(self.post(self.serve(provider), REQUEST)[0], status)

    def test_prompt_numbers_sentences_and_sends_only_contract_fields(self):
        text = model_proxy.user_prompt({**REQUEST})
        message = json.loads(text.split("\n", 1)[1])
        self.assertEqual([s["index"] for s in message["sentences"]], [0, 1])
        self.assertEqual(set(message), {"channel", "relativeTimeSec", "watchedContact", "hasAttachment", "sentences"})

    def test_settings_file_is_read_and_environment_wins(self):
        import os
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            env = Path(directory) / ".env"
            env.write_text("# comment\nLLM_API_KEY='from-file'\nLLM_MODEL=file-model\n", encoding="utf-8")
            old = os.environ.pop("LLM_MODEL", None)
            os.environ["LLM_MODEL"] = "env-model"
            try:
                settings = model_proxy.load_settings(env)
            finally:
                os.environ.pop("LLM_MODEL")
                if old is not None:
                    os.environ["LLM_MODEL"] = old
        self.assertEqual(settings["LLM_API_KEY"], "from-file")
        self.assertEqual(settings["LLM_MODEL"], "env-model")


if __name__ == "__main__":
    unittest.main()
