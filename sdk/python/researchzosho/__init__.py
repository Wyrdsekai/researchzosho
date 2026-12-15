"""ResearchZosho — client for The Librarian, the library protocol (contract 1.3).

Transport and types only. Every method returns the daemon's JSON as a dict; errors raise
LibraryError with the protocol's stable code.
"""
from __future__ import annotations

import http.client
import json
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Dict, List, Optional, Union

CONTRACT = "1.0"

__all__ = ["Librarian", "LibraryError", "CONTRACT"]

# What a quick answer or a draft check that did not end with an answer says (0.8.7)
_STOPPED = "Stopped: the connection was closed, which stops the call at the library."
_BROKE_OFF = "The library's answer broke off before it was complete: the call failed after it had begun. Ask again."
_BLANK = "The library sent no answer, only blanks: the call failed after it had begun. Ask again."


class LibraryError(Exception):
    """A protocol error: .code is stable (not_found, forbidden, no_sources, invalid_args, unavailable, declined, confirm,
    rate_limited). One code is the client's own: "stopped", a quick answer or a draft check whose stop event was set, which
    closed its connection and so stopped the call at the library."""

    def __init__(self, code: str, message: str, status: int = 0, error: Optional[Dict[str, Any]] = None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status
        # the error as the library sent it: beside code and message, what a refusal carries as data
        # (a confirm for a comic lists under comic_helper what setting the comic helper up fetches)
        self.error = error or {}

    def __str__(self) -> str:  # a sentence a person can read
        return f"{self.message} [{self.code}]"


class Librarian:
    """One library at one URL. Pass the bearer token that proves your did; omit it to be anonymous."""

    def __init__(self, base_url: str = "http://127.0.0.1:4649", token: Optional[str] = None,
                 runtime: str = "python", timeout: float = 60.0):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.runtime = runtime
        self.timeout = timeout

    # ---- the nine calls ----

    def ask(self, question: str, k: int = 6) -> Dict[str, Any]:
        return self._post("ask", {"question": question, "k": k})

    def search(self, query: str, k: int = 10, subject: Optional[str] = None,
               cursor: Optional[str] = None, kind: Optional[str] = None) -> Dict[str, Any]:
        """kind (0.8.5): report, claim, page or article; None for every kind, each kind's best in turn. A hit of a kind carries match."""
        args: Dict[str, Any] = {"query": query, "k": k}
        if subject:
            args["subject"] = subject
        if cursor:
            args["cursor"] = cursor
        if kind:
            args["kind"] = kind
        return self._post("search", args)

    def reports(self, words: Optional[str] = None, since: Optional[str] = None, before: Optional[str] = None,
                k: int = 20, cursor: Optional[str] = None) -> Dict[str, Any]:
        """The library's reports (0.8.5), newest first; with words those that hold every one of them, and under partly those that hold
        only some. since and before: a day (2026-11-20, 2026-11) or a time ago ("7 days"). {reports[], total, next_cursor, partly[]?}."""
        args: Dict[str, Any] = {"k": k}
        for name, value in (("words", words), ("since", since), ("before", before), ("cursor", cursor)):
            if value:
                args[name] = value
        return self._post("reports", args)

    def search_all(self, query: str, subject: Optional[str] = None, page: int = 50) -> List[Dict[str, Any]]:
        """Follow next_cursor to the end."""
        hits: List[Dict[str, Any]] = []
        cursor = None
        while True:
            r = self.search(query, k=page, subject=subject, cursor=cursor)
            hits.extend(r["hits"])
            cursor = r.get("next_cursor")
            if not cursor:
                return hits

    def get(self, entry_id: str, find: Optional[str] = None, allow: Optional[List[str]] = None) -> Dict[str, Any]:
        """find (0.8.5): only the passages that hold these words, each with its section (passages[], found).
        allow: what a research run let in that the library leaves out by default ("explicit", "howto"). What such a run
        filed is given only to a call whose allow names every category it let in; without it the library answers
        not_found, its message saying what the run let in. allow stands for the person's yes, as it does for a run:
        send it only if the person said yes."""
        args: Dict[str, Any] = {"id": entry_id}
        if find:
            args["find"] = find
        if allow:
            args["allow"] = list(allow)
        return self._post("get", args)["entry"]

    def read(self, locator: str, max_chars: int = 20000, allow: Optional[List[str]] = None) -> Dict[str, Any]:
        """A saved page's text. allow: as get takes it."""
        args: Dict[str, Any] = {"locator": locator, "max_chars": max_chars}
        if allow:
            args["allow"] = list(allow)
        return self._post("read", args)

    def established(self, claim: str) -> Dict[str, Any]:
        return self._post("established", {"claim": claim})

    def submit(self, claim: str, sources: List[Union[str, Dict[str, str]]], claim_type: str = "synthesis",
               confidence: str = "medium", title: Optional[str] = None,
               triple: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
        """triple = {"subject", "predicate", "object"} makes the finding an edge of the graph (library_map)."""
        args: Dict[str, Any] = {"claim": claim, "sources": sources, "claim_type": claim_type, "confidence": confidence}
        if title:
            args["title"] = title
        if triple:
            args["triple"] = triple
        return self._post("submit", args)

    def frontier(self) -> List[Dict[str, Any]]:
        return self._post("frontier", {"op": "list"})["questions"]

    def frontier_add(self, question: str) -> Dict[str, Any]:
        return self._post("frontier", {"op": "add", "question": question})

    def subjects(self) -> List[Dict[str, Any]]:
        return self._post("subjects", {})["subjects"]

    def status(self) -> Dict[str, Any]:
        return self._post("status", {})

    def changes(self, since: Union[str, int] = 0, limit: int = 200) -> Dict[str, Any]:
        """Recall notices after a cursor: {changes[], next_cursor, latest, more}. Keep next_cursor between runs."""
        return self._post("changes", {"since": str(since), "limit": limit})

    # ---- resources ----

    def resources(self, cursor: Optional[str] = None) -> Dict[str, Any]:
        return self._get("resources", {"cursor": cursor} if cursor else {})

    def resource(self, uri: str) -> str:
        return self._get("resource", {"uri": uri})["contents"][0]["text"]

    # ---- research and job are contract 1.2; the jobs page and crews/run are the daemon's own ----

    def perspectives(self, question: str, max: int = 5) -> Dict[str, Any]:
        """Who studies this and what each would ask: {perspectives[], sub_questions[]} for research()."""
        return self._post("perspectives", {"question": question, "max": max})

    def map(self, focus: str, depth: int = 1, k: int = 25) -> Dict[str, Any]:
        """The graph around a node name or an entry id: nodes {id, kind, label, also, wikidata}, edges = findings, open questions."""
        return self._post("map", {"focus": focus, "depth": depth, "k": k})

    def research(self, question: str, mode: str = "broad", max_turns: Optional[int] = None,
                 sub_questions: Optional[List[str]] = None, sources: str = "both",
                 collections: Optional[List[str]] = None, max_minutes: Optional[int] = None,
                 field: Optional[str] = None, allow: Optional[List[str]] = None) -> Dict[str, Any]:
        """File an overnight ask. max_turns and max_minutes are ceilings, either, both or neither: the most
        model turns the whole run may spend, the most minutes it may take. With neither the run goes until
        the work is done. sub_questions (≤8) is the plan when you already have one.
        sources: both (shelves first) | shelves (the person's corpus only) | web; collections scope the shelves.
        field: the field the run is to be, one of the library's fields by name. A field that acts only when asked
        for (family history, say) joins the run only this way; without it, a question that looks like one of its
        questions comes back with suggestion {field, why, how} in the result and is researched as ordinary research.
        allow: what this run lets in that the library leaves out by default, for this run only ("explicit", "howto";
        "self-harm" is the person's yes to a question that reads as them asking about harming themselves). Send it only
        if the person said yes."""
        body: Dict[str, Any] = {"question": question, "mode": mode, "sources": sources}
        if allow:
            body["allow"] = list(allow)
        if field:
            body["field"] = field.strip()
        if max_turns:
            body["max_turns"] = int(max_turns)
        if max_minutes:
            body["max_minutes"] = int(max_minutes)
        if sub_questions:
            body["sub_questions"] = list(sub_questions)[:8]
        if collections:
            body["collections"] = list(collections)[:8]
        return self._post("research", body)

    def jobs(self, limit: int = 20, cursor: Optional[str] = None, kind: Optional[str] = None) -> Dict[str, Any]:
        """A page of this patron's jobs: {active[], finished[] (newest first), next_cursor, finished_total, running, queued}; kind (0.8.5) keeps it to one kind."""
        params: Dict[str, Any] = {"limit": limit}
        if cursor:
            params["cursor"] = cursor
        if kind:
            params["kind"] = kind
        return self._get("jobs", params)

    def job(self, job_id: str) -> Dict[str, Any]:
        return self._get(f"jobs/{urllib.parse.quote(job_id, safe='')}", {})

    def wait(self, job_id: str, poll_s: float = 15.0, timeout_s: Optional[float] = None) -> Dict[str, Any]:
        """Block until the job leaves 'running'. Overnight asks take hours; leave timeout_s None."""
        t0 = time.time()
        while True:
            j = self.job(job_id)
            if j["state"] not in ("running", "queued", "offered"):   # offered: it waits for the person's answer to the chat's question
                return j
            if timeout_s is not None and time.time() - t0 > timeout_s:
                raise TimeoutError(f"job {job_id} still running after {timeout_s}s")
            time.sleep(poll_s)

    def run_crews(self) -> Dict[str, Any]:
        return self._post("crews/run", {})

    # ---- a document translated (library_translate) ----

    def translate(self, raw: str, to: str, as_: Optional[str] = None, quality: Optional[str] = None,
                  notes: Optional[str] = None, direction: Optional[str] = None,
                  comic: Optional[bool] = None, setup: bool = False, from_: Optional[str] = None,
                  reads: Optional[str] = None) -> Dict[str, Any]:
        """A document on the shelves (raw, its entry) translated into a language (to: a name or a code) and
        written out, as a job: the plan at once ({job_id, ..., notes, ...}); wait(job_id) follows the run,
        whose result names the file. as_: md | txt | pdf | docx | epub (default: the input's format).
        quality: checked (the default) | quick | reviewed | thorough. notes: where what the checks still
        doubt goes: "end" numbers each such passage in the document and lists them in a last section, "off"
        leaves the document to the translation alone; the note beside it lists them either way. Left out,
        the library's setting translate_notes decides; the result's notes says which the run was filed with.
        A word that is neither is refused (LibraryError, code invalid_args). direction: your own words for the
        translation's voice, tone or wording ("as if you were Shakespeare", "this is a comedy, keep it whimsical"),
        at most 400 characters; the translator, the reviser and the reader are told it, and numbers, dates,
        addresses, citations, names and glossary terms are kept and checked as in any run. A longer one is
        refused (LibraryError, code invalid_args).

        A comic (manga, manhwa, manhua, a web comic's strips, a comic book, a graphic novel) is translated
        too: a CBZ, a CBR or a ZIP of page pictures is one by itself; comic=True says a PDF of page pictures
        is one, comic=False that a file is a document. Its pages are read by the comic helper on the
        library's machine and the translation is set into the speech balloons (as_: cbz | pdf); the
        result's comic says how many pages it has, whether the helper is set up, and the language of its
        lettering (comic["from"], and comic["from_how"]: named, sampled, or at-start when it is found as
        the run starts). Where the helper is not set up, the call is refused (LibraryError, code confirm):
        the message says what a set-up fetches (about a gigabyte), error["comic_helper"] lists each piece
        with its size and licence, and the same call with setup=True is the person's yes: the run sets the
        helper up first.

        from_: the language the document is written in, or the comic is lettered in (a name or a code:
        "Korean", "ko"). Left out, the library finds it, from a document's text or on a sample of a comic's
        pages. A comic is read from Japanese, Chinese, Korean and the languages of the Latin, Cyrillic and
        Greek alphabets, and lettered in the same; a language outside those, and a file already in the
        language asked for, are refused (LibraryError, code invalid_args) with the reason.

        reads: the way a comic's pages are read, when you know it: "right-to-left" (an English, French or
        Korean edition of a manga keeps its pages running from the right) or "left-to-right" ("rtl" and
        "ltr" are taken too). Left out, the library finds it: a Japanese comic from the right, a Chinese
        one from the right when its lettering runs in columns, any other from the left. The result's
        comic["reads"] says the way and comic["reads_how"] how it is known (said, found, at-start).
        comic["second_reading"] says whether the translator reads each balloon's lettering a second
        time: "twice"; "at-start" while that is to be found; or "quick", "blind", "japanese", the comic
        helper alone reading it, and why."""
        body: Dict[str, Any] = {"raw": raw, "to": to}
        if from_:
            body["from"] = from_
        if reads:
            body["reads"] = reads
        if as_:
            body["as"] = as_
        if quality:
            body["quality"] = quality
        if notes:
            body["notes"] = notes
        if direction:
            body["direction"] = direction
        if comic is not None:
            body["comic"] = "on" if comic else "off"
        if setup:
            body["setup"] = True
        return self._post("translate", body)

    # ---- the two calls an agent waits on: a quick answer and a draft check (0.8.7) ----

    #: The most seconds a quick answer or a draft check may ask for: the protocol takes 5 to 300.
    _MOST_SECONDS = 300
    #: How much longer than such a call's own seconds the client waits for its answer: a minute. A test shortens it.
    _beyond = 60.0

    def quick(self, question: str, sources: Optional[int] = None, seconds: Optional[int] = None,
              model: Optional[str] = None, allow: Optional[List[str]] = None, locale: Optional[str] = None,
              stop: Optional[threading.Event] = None) -> Dict[str, Any]:
        """A quick answer from the web, checked (library_quick): up to three searches, up to `sources` pages read
        (1 to 8; the library's own 5 when left out), and a short answer whose every statement was read against the
        page it cites. Nothing is kept on the shelves. Returns the library's JSON as a dict, whose shape is published
        as a JSON Schema (schemas/library_quick.json beside LIBRARY_PROTOCOL.md): "answer" holds only the statements
        that stood, "claims" every statement with its "check", "sources" the pages read, "deeper" the research run to
        file when the answer is thin, and "said", when present, why nothing was answered.

        model: one of the library's models by name, or "auto". allow: ["self-harm"] only when the person said yes
        after being shown the help that the error confirm gave. locale: a language tag such as "es-MX", for that help.
        Each argument is sent as it is given and the library refuses one out of range (LibraryError, invalid_args).

        Waiting: the call answers within its own ceiling, `seconds` (5 to 300) when given, else the library's (50
        seconds on a hosted model and 90 on any other, unless the library's keeper set another). While it works the
        library writes a space every two seconds, so this client's own timeout is not used for it. Instead the
        client waits at most the call's seconds and one minute more, or 300 seconds (the most a call may ask for)
        and one minute more when seconds is left out, counted from the moment it sends the call. When that time has
        passed it closes the connection, which stops the call at the library, and raises LibraryError with the code
        "unavailable", status 0 and a sentence that says so.

        Stopping: pass a threading.Event as `stop` and set it from any other thread: the client closes the
        connection at once (it looks at the event ten times a second), which stops the call at the library within
        seconds, and raises LibraryError with the code "stopped". Ctrl-C works too when the call runs on the main
        thread: KeyboardInterrupt is raised and the connection is closed on its way out. Nothing else stops a call
        that is under way: Future.cancel() of a thread pool's task returns False and leaves it running, and
        cancelling an asyncio task that waits on it in a thread (asyncio.to_thread) leaves the thread waiting, until
        the call ends, its deadline passes or its stop event is set.

        Errors: a refusal is a LibraryError with the library's code, its HTTP status and its data in .error, as for
        every call: forbidden, with error["sign_in"] where a caller with no account signs in; rate_limited (429), with
        error["retry_after"], the seconds to wait; confirm (422), with the help to show the person. An answer that
        breaks off after it has begun, or that holds nothing but blanks, is a call that failed in the library or on
        the way: LibraryError "unavailable" with the status that came (200) and a sentence that says so."""
        body: Dict[str, Any] = {"question": question}
        if sources is not None:
            body["sources"] = sources
        if seconds is not None:
            body["seconds"] = seconds
        if model and model.strip():
            body["model"] = model.strip()
        if allow:
            body["allow"] = list(allow)
        if locale and locale.strip():
            body["locale"] = locale.strip()
        return self._waited("quick", body, seconds, stop)

    def verify(self, text: str, sources: Optional[List[Union[str, Dict[str, Any]]]] = None,
               seconds: Optional[int] = None, model: Optional[str] = None,
               stop: Optional[threading.Event] = None) -> Dict[str, Any]:
        """A draft checked against the pages it cites (library_verify): each statement read against the text of the
        page it cites, by the same check as a quick answer's. Nothing is searched and nothing is kept on the shelves.
        text: the draft with its citations as written ([n] numbers, a source list at its end, an address in round
        brackets, a markdown link). sources: the addresses its [n] refer to, numbered from 1 in their order, or
        {"n", "url"} dicts; left out, the draft's own source list. Returns the library's JSON as a dict, whose shape
        is published as a JSON Schema (schemas/library_verify.json beside LIBRARY_PROTOCOL.md): "claims" every
        statement with its "check" and, for a supported one, "quote", the passage of its page that shows it;
        "sources" each page with whether it was read and why not; "said", when present, why nothing was checked.

        Waiting, stopping and errors are as for quick(): the client waits at most the call's seconds and one minute
        more (300 seconds and one minute more when seconds is left out), then closes the connection; setting `stop`
        closes it at once; either way the library stops the check."""
        body: Dict[str, Any] = {"text": text}
        if sources:
            body["sources"] = list(sources)
        if seconds is not None:
            body["seconds"] = seconds
        if model and model.strip():
            body["model"] = model.strip()
        return self._waited("verify", body, seconds, stop)

    def _waited(self, route: str, args: Dict[str, Any], seconds: Any, stop: Optional[threading.Event]) -> Dict[str, Any]:
        """A call that answers within its own seconds after spaces the library writes while it works: waited for that
        long and a minute more from the moment it is sent, whatever this client's timeout. At that time, and when the
        stop event is set, its connection is shut, which the library sees at its next space and stops the call."""
        body = dict(args)
        body["patron"] = {"runtime": self.runtime}   # the did comes from the token, never asserted here
        req = urllib.request.Request(f"{self.base_url}/v1/{route}", data=json.dumps(body).encode("utf-8"),
                                     headers=self._headers(), method="POST")
        given = seconds if isinstance(seconds, (int, float)) and not isinstance(seconds, bool) and seconds > 0 else None
        within = (given if given is not None else self._MOST_SECONDS) + self._beyond
        call = _Call()
        over = threading.Event()
        threading.Thread(target=call.watch, args=(time.monotonic() + within, stop, over),
                         name="researchzosho-wait", daemon=True).start()
        try:
            handlers = [_Plain(call)] + ([_Secure(call)] if _Secure is not None else [])
            try:
                with urllib.request.build_opener(*handlers).open(req, timeout=max(within, 1)) as res:
                    status = res.status
                    try:
                        data = res.read()
                    except (http.client.HTTPException, OSError, ValueError):
                        raise call.ended(within, given, self._beyond) or LibraryError("unavailable", _BROKE_OFF, status) from None
            except urllib.error.HTTPError as e:
                raise call.ended(within, given, self._beyond) or _refusal(e) from None
            except (http.client.HTTPException, OSError, ValueError):   # URLError among them: no answer came
                raise call.ended(within, given, self._beyond) or LibraryError(
                    "unavailable", f"The library at {self.base_url} did not answer: nothing answers there, "
                                   f"or the connection closed before an answer came.") from None
        finally:
            over.set()
        cut = call.ended(within, given, self._beyond)
        if cut is not None:   # shut as the last bytes came: the call was stopped, whatever was read
            raise cut
        return _parsed(data, status)

    # ---- plumbing ----

    def _headers(self) -> Dict[str, str]:
        h = {"Content-Type": "application/json", "Accept": "application/json"}
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        return h

    def _post(self, route: str, args: Dict[str, Any]) -> Dict[str, Any]:
        body = dict(args)
        body["patron"] = {"runtime": self.runtime}   # the did comes from the token, never asserted here
        req = urllib.request.Request(f"{self.base_url}/v1/{route}", data=json.dumps(body).encode("utf-8"),
                                     headers=self._headers(), method="POST")
        return self._send(req)

    def _get(self, route: str, params: Dict[str, Any]) -> Dict[str, Any]:
        url = f"{self.base_url}/v1/{route}"
        if params:
            url += "?" + urllib.parse.urlencode(params)
        req = urllib.request.Request(url, headers=self._headers(), method="GET")
        return self._send(req)

    def _send(self, req: urllib.request.Request) -> Dict[str, Any]:
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as res:
                return _answer(res)
        except urllib.error.HTTPError as e:
            raise _refusal(e) from None
        except urllib.error.URLError as e:
            raise LibraryError("unavailable", f"The Librarian did not answer at {self.base_url}: {e.reason}") from None
        except (http.client.HTTPException, OSError) as e:
            # the connection closed, or the time limit passed, before the head of an answer came: the client's own error, as above
            raise LibraryError("unavailable", f"The Librarian did not answer at {self.base_url}: {e or type(e).__name__}") from None


def _refusal(e: urllib.error.HTTPError) -> LibraryError:
    """A refusal as the library sent it: its code, its message, its status and its data."""
    try:
        err = json.loads(e.read().decode("utf-8")).get("error", {})
    except Exception:
        err = {}
    return LibraryError(err.get("code", "unavailable"), err.get("message", str(e)), e.code, err)


def _answer(res: http.client.HTTPResponse) -> Dict[str, Any]:
    """An answer read whole and parsed; one that breaks off, or is no JSON, as the client's own error."""
    try:
        data = res.read()
    except (http.client.HTTPException, OSError, ValueError):
        raise LibraryError("unavailable", _BROKE_OFF, res.status) from None
    return _parsed(data, res.status)


def _parsed(data: bytes, status: int) -> Dict[str, Any]:
    text = data.decode("utf-8", errors="replace")
    if not text.strip():   # nothing, or blanks alone: a call that failed after its head went out
        raise LibraryError("unavailable", _BLANK, status)
    try:
        return json.loads(text)
    except ValueError:
        raise LibraryError("unavailable", "The Librarian answered with something that is not JSON.", status) from None


class _Call:
    """One quick answer or draft check under way: the connections it made, and why the client cut it short (its
    deadline, its stop event). Shutting a connection's socket wakes the read that waits on it at once, and the library
    finds the connection gone at its next space."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._socks: List[socket.socket] = []
        self.why: Optional[str] = None

    def made(self, sock: socket.socket) -> None:
        with self._lock:
            self._socks.append(sock)
            cut = self.why is not None
        if cut:
            _shut(sock)

    def cut(self, why: str) -> None:
        with self._lock:
            if self.why is not None:
                return
            self.why = why
            socks = list(self._socks)
        for s in socks:
            _shut(s)

    def watch(self, deadline: float, stop: Optional[threading.Event], over: threading.Event) -> None:
        """The deadline and the stop event, watched until the call is over."""
        while not over.is_set():
            left = deadline - time.monotonic()
            if left <= 0:
                self.cut("deadline")
                return
            if stop is not None and stop.is_set():
                self.cut("stop")
                return
            over.wait(min(left, 0.1) if stop is not None else left)

    def ended(self, within: float, given: Any, beyond: float) -> Optional[LibraryError]:
        """The client's own error when it cut the call short; None when it did not."""
        if self.why == "stop":
            return LibraryError("stopped", _STOPPED, 0)
        if self.why == "deadline":
            said = f"the call's {given:g} seconds" if given is not None else f"the {Librarian._MOST_SECONDS} seconds a call may take at most"
            return LibraryError("unavailable", f"No answer came within {within:g} seconds ({said} and {beyond:g} more), so the connection "
                                               f"was closed, which stops the call at the library.", 0)
        return None


def _shut(sock: socket.socket) -> None:
    try:   # the plain socket's own shutdown, under TLS too: it ends the read that waits on it without unwrapping the TLS
        socket.socket.shutdown(sock, socket.SHUT_RDWR)
    except (OSError, ValueError):
        pass


def _kept(cls: Any, call: _Call) -> Any:
    """The connection class urllib would use, made to hand its socket to the call once it is connected."""
    class Kept(cls):  # type: ignore[misc, valid-type]
        def connect(self) -> None:
            super().connect()
            call.made(self.sock)
    return Kept


class _Plain(urllib.request.HTTPHandler):
    def __init__(self, call: _Call) -> None:
        super().__init__()
        self._call = call

    def do_open(self, http_class: Any, req: Any, **kw: Any) -> Any:
        return super().do_open(_kept(http_class, self._call), req, **kw)


if hasattr(urllib.request, "HTTPSHandler"):
    class _Secure(urllib.request.HTTPSHandler):  # type: ignore[no-redef]
        def __init__(self, call: _Call) -> None:
            super().__init__()
            self._call = call

        def do_open(self, http_class: Any, req: Any, **kw: Any) -> Any:
            return super().do_open(_kept(http_class, self._call), req, **kw)
else:   # a Python built without ssl
    _Secure = None  # type: ignore[assignment, misc]
