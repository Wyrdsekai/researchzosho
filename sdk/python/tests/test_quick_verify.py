"""The quick answer and the draft check against a stand-in on the loopback that answers as the library does (LIBRARY_PROTOCOL.md
section 6): at once with its length; after spaces, in chunks, with no length; cut off after it began; spaces alone; a refusal with
its status and its data. The client's own deadline, its stop event and Ctrl-C each close the connection, which the stand-in sees as the
library does: its next write fails. Each wait on another thread is on that thread's own signal, bounded, so that a broken client fails
a test instead of hanging it; the one wait on the clock is the deadline, a second long."""
import json
import signal
import socket
import threading
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from researchzosho import Librarian, LibraryError

BOUND = 20.0

QUICK = {"library_id": "lib_0", "library_name": "lib", "contract": "1.0", "shape": 1, "question": "When was the Brooklyn Bridge opened?",
         "answer": "The Brooklyn Bridge opened on May 24, 1883 [1].",
         "claims": [{"text": "The Brooklyn Bridge opened on May 24, 1883 [1].", "sources": [1], "check": "supported",
                     "quote": "The Brooklyn Bridge opened on May 24, 1883", "quote_source": 1}],
         "sources": [{"n": 1, "url": "https://encyclopedia.example/brooklyn-bridge", "title": "Brooklyn Bridge"}], "open": [],
         "checked": {"claims": 1, "supported": 1, "unsupported": 0, "cannot_tell": 0, "uncited": 0, "not_checked": 0},
         "deeper": {"tool": "library_research", "arguments": {"question": "When was the Brooklyn Bridge opened?"},
                    "said": "A research run reads many more sources and checks every figure."},
         "spent": {"usd": 0.0, "searches": 1, "pages": 8, "model_calls": 4, "tokens_in": 9000, "tokens_out": 400},
         "took_ms": {"total": 7000, "search": 900, "read": 2500, "page_check": 800, "write": 2000, "check": 800}}

BROKE_OFF = "The library's answer broke off before it was complete: the call failed after it had begun. Ask again."
BLANK = "The library sent no answer, only blanks: the call failed after it had begun. Ask again."


class _StandIn(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"   # chunks, as the library sends an answer after spaces
    seen = []
    scene = None

    def _any(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b""
        _StandIn.seen.append((self.path, json.loads(raw) if raw else {}, self.headers.get("Authorization")))
        _StandIn.scene(self)

    do_POST = _any
    do_GET = _any

    def log_message(self, *args):
        pass


class _Server(ThreadingHTTPServer):
    daemon_threads = True

    def handle_error(self, request, client_address):   # a scene that cuts its connection is no fault of the stand-in's
        pass


# ---- the ways the library answers ----

def whole(h, status, body, headers=()):
    data = (body if isinstance(body, str) else json.dumps(body)).encode("utf-8")
    h.send_response(status)
    h.send_header("Content-Type", "application/json; charset=utf-8")
    h.send_header("Content-Length", str(len(data)))
    for k, v in headers:
        h.send_header(k, v)
    h.end_headers()
    h.wfile.write(data)


def chunk(h, data):
    h.wfile.write(b"%x\r\n%s\r\n" % (len(data), data))
    h.wfile.flush()


def spaces(h, n):
    """The head with the status 200 and no length, then n spaces, each sent by itself, as the library writes one every two seconds."""
    h.send_response(200)
    h.send_header("Content-Type", "application/json; charset=utf-8")
    h.send_header("Transfer-Encoding", "chunked")
    h.end_headers()
    for _ in range(n):
        chunk(h, b" ")


def end(h):
    h.wfile.write(b"0\r\n\r\n")
    h.wfile.flush()


def cut(h):
    """The connection closed with the answer half sent: a fault in the library after its first space."""
    h.close_connection = True
    h.connection.shutdown(socket.SHUT_RDWR)


def until_gone(h, gone):
    """Spaces until one cannot be written: the library's own way of learning that its caller has closed the connection."""
    try:
        for _ in range(1_000_000):
            chunk(h, b" ")
    except OSError:
        gone.set()
    h.close_connection = True


@pytest.fixture
def stand_in():
    server = _Server(("127.0.0.1", 0), _StandIn)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    _StandIn.seen.clear()
    try:
        yield f"http://127.0.0.1:{server.server_port}"
    finally:
        server.shutdown()
        server.server_close()


# ---- what reaches the wire, and the answer ----

def test_the_arguments_reach_the_wire_as_given_and_the_answer_is_the_librarys_json(stand_in):
    _StandIn.scene = lambda h: whole(h, 200, QUICK)
    lib = Librarian(stand_in, token="a-token")
    assert lib.quick("When was the Brooklyn Bridge opened?", sources=3, seconds=30, model=" homebox ", allow=["self-harm"], locale="es-MX") == QUICK
    path, body, bearer = _StandIn.seen[-1]
    assert path == "/v1/quick" and bearer == "Bearer a-token"
    assert body == {"question": "When was the Brooklyn Bridge opened?", "sources": 3, "seconds": 30, "model": "homebox",
                    "allow": ["self-harm"], "locale": "es-MX", "patron": {"runtime": "python"}}
    lib.quick("When was the Brooklyn Bridge opened?")
    assert _StandIn.seen[-1][1] == {"question": "When was the Brooklyn Bridge opened?", "patron": {"runtime": "python"}}
    # a number out of range goes on as it was given, 0 among them: the library refuses it
    lib.quick("When was the Brooklyn Bridge opened?", sources=0, seconds=4)
    assert _StandIn.seen[-1][1]["sources"] == 0 and _StandIn.seen[-1][1]["seconds"] == 4
    _StandIn.scene = lambda h: whole(h, 200, {"shape": 1, "claims": []})
    given = ["https://encyclopedia.example/brooklyn-bridge", {"n": 2, "url": "https://paint.example/green"}]
    assert lib.verify("The bridge opened in 1883 [1]. It was painted green [2].", sources=given, seconds=20, model="homebox")["shape"] == 1
    path, body, _ = _StandIn.seen[-1]
    assert path == "/v1/verify"
    assert body == {"text": "The bridge opened in 1883 [1]. It was painted green [2].", "sources": given, "seconds": 20,
                    "model": "homebox", "patron": {"runtime": "python"}}
    lib.verify("The bridge opened in 1883 [1].\n\n[1] https://encyclopedia.example/brooklyn-bridge")
    assert _StandIn.seen[-1][1] == {"text": "The bridge opened in 1883 [1].\n\n[1] https://encyclopedia.example/brooklyn-bridge", "patron": {"runtime": "python"}}
    Librarian(stand_in).quick("When was the Brooklyn Bridge opened?")
    assert _StandIn.seen[-1][2] is None, "no token, no bearer"


def test_an_answer_after_spaces_in_chunks_with_no_length_is_the_same_json(stand_in):
    text = json.dumps(QUICK).encode("utf-8")

    def after_spaces(h):
        spaces(h, 5)
        chunk(h, text[:len(text) // 2])
        chunk(h, text[len(text) // 2:])
        end(h)
    _StandIn.scene = after_spaces
    assert Librarian(stand_in).quick("When was the Brooklyn Bridge opened?") == QUICK

    def verified(h):
        spaces(h, 3)
        chunk(h, b'{"shape": 1, "claims": []}')
        end(h)
    _StandIn.scene = verified
    assert Librarian(stand_in).verify("A draft [1].", sources=["https://a.example/"]) == {"shape": 1, "claims": []}


# ---- a call that failed: the client's own error, never IncompleteRead or JSONDecodeError ----

def test_an_answer_cut_off_after_it_began_is_the_clients_own_error_with_the_status_that_came(stand_in):
    def half(h):
        spaces(h, 2)
        chunk(h, json.dumps(QUICK).encode("utf-8")[:40])
        cut(h)
    _StandIn.scene = half
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).quick("When was the Brooklyn Bridge opened?")
    assert e.value.code == "unavailable" and e.value.status == 200 and e.value.message == BROKE_OFF and e.value.error == {}
    assert e.value.__cause__ is None and e.value.__suppress_context__, "the raw IncompleteRead is not what the caller is handed"

    def short(h):   # with its length said and fewer bytes sent
        h.send_response(200)
        h.send_header("Content-Length", "500")
        h.end_headers()
        h.wfile.write(json.dumps(QUICK).encode("utf-8")[:40])
        h.wfile.flush()
        cut(h)
    _StandIn.scene = short
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).verify("A draft [1].", sources=["https://a.example/"])
    assert e.value.code == "unavailable" and e.value.status == 200 and e.value.message == BROKE_OFF
    _StandIn.scene = cut   # closed before any answer came
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).quick("When was the Brooklyn Bridge opened?")
    assert e.value.code == "unavailable" and e.value.status == 0
    assert e.value.message.endswith(" did not answer: nothing answers there, or the connection closed before an answer came.")


def test_spaces_alone_are_a_failed_call_and_so_is_an_empty_answer_to_any_call(stand_in):
    def blanks(h):   # through an account service a fault can end the answer after its spaces with nothing more (section 6)
        spaces(h, 4)
        end(h)
    _StandIn.scene = blanks
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).quick("When was the Brooklyn Bridge opened?")
    assert e.value.code == "unavailable" and e.value.status == 200 and e.value.message == BLANK
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).verify("A draft [1].", sources=["https://a.example/"])
    assert e.value.message == BLANK
    # the same line reads every call's answer: a blank one was a raw JSONDecodeError before, a cut one a raw IncompleteRead
    _StandIn.scene = lambda h: whole(h, 200, "  ")
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).status()
    assert e.value.message == BLANK
    _StandIn.scene = half_status
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).status()
    assert e.value.message == BROKE_OFF and e.value.status == 200
    _StandIn.scene = lambda h: whole(h, 200, "<html>a proxy's page</html>")
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).status()
    assert e.value.message == "The Librarian answered with something that is not JSON."
    _StandIn.scene = lambda h: whole(h, 200, {"library_id": "lib_0", "contract": "1.0"})
    assert Librarian(stand_in).status()["library_id"] == "lib_0", "an answer is read as before"


def test_a_connection_closed_before_any_answer_is_the_clients_own_error_for_every_call(stand_in):
    # before 2026-12-05 an ordinary call raised a raw http.client.RemoteDisconnected here, and a raw TimeoutError at its time limit
    _StandIn.scene = cut
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).status()
    assert e.value.code == "unavailable" and e.value.status == 0
    assert e.value.message.startswith("The Librarian did not answer at " + stand_in + ": ")
    waiting = threading.Event()

    def never(h):
        waiting.wait(30)
    _StandIn.scene = never
    try:
        with pytest.raises(LibraryError) as e:
            Librarian(stand_in, timeout=0.05).status()
        assert e.value.code == "unavailable" and e.value.status == 0
    finally:
        waiting.set()


def half_status(h):
    h.send_response(200)
    h.send_header("Content-Length", "100")
    h.end_headers()
    h.wfile.write(b'{"library_id": "lib_0"')
    h.wfile.flush()
    cut(h)


def test_a_refusal_comes_with_its_code_its_status_and_its_data(stand_in):
    _StandIn.scene = lambda h: whole(h, 429, {"error": {"code": "rate_limited", "message": "This account asked more often than the service allows. Ask again in 30 seconds.",
                                                        "retry_after": 30}}, headers=[("Retry-After", "30")])
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).quick("When was the Brooklyn Bridge opened?")
    assert e.value.code == "rate_limited" and e.value.status == 429 and e.value.error["retry_after"] == 30
    assert e.value.message.endswith("Ask again in 30 seconds.")
    _StandIn.scene = lambda h: whole(h, 403, {"error": {"code": "forbidden", "message": "Without an account the service's own model answers. Sign in at https://accounts.example/login to choose another.",
                                                        "sign_in": "https://accounts.example/login"}})
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).quick("When was the Brooklyn Bridge opened?", model="another")
    assert e.value.code == "forbidden" and e.value.status == 403 and e.value.error["sign_in"] == "https://accounts.example/login"
    _StandIn.scene = lambda h: whole(h, 422, {"error": {"code": "confirm", "message": "If you are thinking about harming yourself, help is there.", "language": "en",
                                                        "helplines": [{"countries": ["*"], "name": "A directory", "contact": "directory.example", "hours": "",
                                                                       "free": True, "url": "https://directory.example", "text": "Helplines in every country."}]}})
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).quick("a question")
    assert e.value.code == "confirm" and e.value.status == 422 and len(e.value.error["helplines"]) == 1
    _StandIn.scene = lambda h: whole(h, 400, {"error": {"code": "invalid_args", "message": "text is empty: give the draft to check."}})
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).verify(" ")
    assert e.value.code == "invalid_args" and e.value.status == 400 and str(e.value) == "text is empty: give the draft to check. [invalid_args]"


# ---- how long the client waits, and the stop ----

def _held(begun, raised, gone):
    def scene(h):
        spaces(h, 1)
        begun.set()
        if raised.wait(BOUND):
            until_gone(h, gone)
    return scene


def test_at_its_deadline_the_client_closes_the_connection_which_the_library_sees_and_says_so(stand_in):
    begun, raised, gone = threading.Event(), threading.Event(), threading.Event()
    _StandIn.scene = _held(begun, raised, gone)
    lib = Librarian(stand_in)
    lib._beyond = 0   # the call's own second and nothing more: the one wait on the clock here
    with pytest.raises(LibraryError) as e:
        lib.quick("When was the Brooklyn Bridge opened?", seconds=1)
    raised.set()
    assert e.value.code == "unavailable" and e.value.status == 0
    assert e.value.message == "No answer came within 1 seconds (the call's 1 seconds and 0 more), so the connection was closed, which stops the call at the library."
    assert begun.is_set(), "the instrument: the answer had begun with its first space"
    assert gone.wait(BOUND), "the library's next space found the connection closed"


def test_the_clients_own_timeout_is_not_used_for_these_two_calls_their_own_seconds_are(stand_in, monkeypatch):
    """The rule itself, read off each connection as it is made: every read of it may wait as long as the whole call may take, the
    call's seconds and a minute more (300 seconds and a minute more when none are given), never the client's own timeout."""
    import researchzosho
    timeouts = []
    made = researchzosho._Call.made
    monkeypatch.setattr(researchzosho._Call, "made", lambda self, sock: (timeouts.append(sock.gettimeout()), made(self, sock))[-1])
    text = json.dumps(QUICK).encode("utf-8")

    def after_spaces(h):
        spaces(h, 2)
        chunk(h, text)
        end(h)
    _StandIn.scene = after_spaces
    hasty = Librarian(stand_in, timeout=0.2)
    assert hasty.quick("When was the Brooklyn Bridge opened?") == QUICK
    assert hasty.quick("When was the Brooklyn Bridge opened?", seconds=30) == QUICK
    assert hasty.verify("A draft [1].", sources=["https://a.example/"], seconds=5) == QUICK
    assert timeouts == [360.0, 90.0, 65.0], timeouts


def test_setting_the_stop_event_from_another_thread_stops_the_call_and_closes_the_connection(stand_in):
    begun, raised, gone = threading.Event(), threading.Event(), threading.Event()
    _StandIn.scene = _held(begun, raised, gone)
    stop = threading.Event()
    with ThreadPoolExecutor(1) as pool:
        f = pool.submit(Librarian(stand_in).verify, "The bridge opened in 1883 [1].", ["https://encyclopedia.example/brooklyn-bridge"], None, None, stop)
        assert begun.wait(BOUND), "the answer had begun"
        assert not f.cancel(), "a running call is not cancelled by its future: the stop event is the way"
        stop.set()
        with pytest.raises(LibraryError) as e:
            f.result(BOUND)
    raised.set()
    assert e.value.code == "stopped" and e.value.status == 0
    assert e.value.message == "Stopped: the connection was closed, which stops the call at the library."
    assert gone.wait(BOUND), "the library's next space found the connection closed"


def test_a_stop_set_before_the_call_stops_it_as_soon_as_it_is_connected(stand_in):
    _StandIn.scene = lambda h: whole(h, 200, QUICK)
    stop = threading.Event()
    stop.set()
    with pytest.raises(LibraryError) as e:
        Librarian(stand_in).quick("When was the Brooklyn Bridge opened?", stop=stop)
    assert e.value.code == "stopped"


@pytest.mark.skipif(not hasattr(signal, "pthread_kill"), reason="Ctrl-C is sent as a signal to the main thread")
def test_ctrl_c_on_the_main_thread_closes_the_connection(stand_in):
    if threading.current_thread() is not threading.main_thread():
        pytest.skip("the test runs on the main thread, where Ctrl-C arrives")
    begun, raised, gone = threading.Event(), threading.Event(), threading.Event()
    _StandIn.scene = _held(begun, raised, gone)
    main = threading.main_thread().ident

    def press():
        if begun.wait(BOUND):
            signal.pthread_kill(main, signal.SIGINT)
    threading.Thread(target=press, daemon=True).start()
    with pytest.raises(KeyboardInterrupt):
        Librarian(stand_in).quick("When was the Brooklyn Bridge opened?")
    raised.set()
    assert gone.wait(BOUND), "the library's next space found the connection closed"
