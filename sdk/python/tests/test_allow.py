"""allow on the reading calls and on a research run (2026-12-15), against a stand-in on the loopback that records what reaches the
wire: an array of names as the library takes it, and left out when the caller gives none, so a call without it is the call it was."""
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from researchzosho import Librarian


class _Recorder(BaseHTTPRequestHandler):
    seen = []

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b""
        _Recorder.seen.append((self.path, json.loads(raw) if raw else {}))
        answer = {"entry": {"id": "I-0002-a-report-about-garden-tools"}} if self.path.endswith("/get") else \
            {"job_id": "J-0001", "state": "queued"} if self.path.endswith("/research") else {"locator": "https://tools.example/handles", "text": "Garden tools."}
        body = json.dumps(answer).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


@pytest.fixture
def recorder():
    server = ThreadingHTTPServer(("127.0.0.1", 0), _Recorder)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    _Recorder.seen.clear()
    try:
        yield f"http://127.0.0.1:{server.server_port}"
    finally:
        server.shutdown()
        server.server_close()


def test_get_and_read_carry_allow_and_leave_it_out_without(recorder):
    lib = Librarian(recorder)
    assert lib.get("I-0002-a-report-about-garden-tools", allow=["explicit"])["id"] == "I-0002-a-report-about-garden-tools"
    assert _Recorder.seen[-1][0].endswith("/get") and _Recorder.seen[-1][1]["allow"] == ["explicit"]
    lib.get("I-0002-a-report-about-garden-tools")
    assert "allow" not in _Recorder.seen[-1][1], "without it the call is the call it was"
    lib.read("https://tools.example/handles", allow=["explicit", "howto"])
    assert _Recorder.seen[-1][0].endswith("/read") and _Recorder.seen[-1][1]["allow"] == ["explicit", "howto"]
    lib.read("https://tools.example/handles")
    assert "allow" not in _Recorder.seen[-1][1]


def test_a_research_run_carries_allow_when_given(recorder):
    lib = Librarian(recorder)
    lib.research("Which garden tools last longest?", allow=["explicit"])
    assert _Recorder.seen[-1][1]["allow"] == ["explicit"]
    lib.research("Which garden tools last longest?")
    assert "allow" not in _Recorder.seen[-1][1]
