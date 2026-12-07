# researchzosho (Python)

**ResearchZosho** — 研究蔵書, the research holdings. The Research Harness For The Rest Of Us.

A thin client for The Librarian over HTTP — the library protocol, contract 1.0
(`docs/LIBRARY_PROTOCOL.md`). Transport and types only; the library's one implementation lives
in the daemon. No dependencies beyond the standard library.

```python
from researchzosho import Librarian, LibraryError

lib = Librarian("http://127.0.0.1:4649", token="…")   # token from `researchzosho reader token <did>`
pkg = lib.ask("How do subtitlers handle keigo?")
if pkg["holds_nothing"]:
    print("nothing held")
for e in pkg["entries"]:
    print(e["id"], e["kind"], e["state"], e["title"])

v = lib.established("Keigo has no direct English equivalent")
print(v["verdict"], [a["id"] for a in v["accepted"]], [d["id"] for d in v["unreviewed"]])

text = lib.read("https://example.org/paper.pdf", max_chars=4000)["text"]

# the reports that hold these words, the ones whose question holds them first, each with the passage and its section
for r in lib.reports(words="keigo subtitles")["reports"]:
    print(r["day"], r["id"], r["title"], r.get("section"), r.get("passage"))

job = lib.research("What did Japanese sources say about keigo in subtitles after 2020?")
result = lib.wait(job["job_id"])          # an overnight ask; poll or wait

# a document on the shelves translated, with what the checks still doubt listed at its end
plan = lib.translate("2026-11-10-clock.md", "Japanese", notes="end")
# the same in a voice of your own, in your own words
plan = lib.translate("2026-11-10-clock.md", "English", direction="as if you were Shakespeare")
print(plan["estimate"], plan["notes"])
done = lib.wait(plan["job_id"])

# a comic on the shelves: its pages are read and the translation is set into the balloons
try:
    plan = lib.translate("2026-11-13-volume.md", "English")
except LibraryError as e:
    if e.code != "confirm":
        raise
    # the comic helper is not set up on the library's machine: e.message says what a set-up fetches,
    # e.error["comic_helper"] lists each piece; show it to the person, and on their yes:
    plan = lib.translate("2026-11-13-volume.md", "English", setup=True)
# the library finds the language a comic is lettered in (plan["comic"]["from"]); from_ names it when it is another
plan = lib.translate("2026-11-13-volume.md", "English", from_="Korean")
# an English edition of a manga keeps its pages running from the right: say so
plan = lib.translate("2026-11-13-volume.md", "German", reads="right-to-left")
```

## A quick answer, and a draft checked

`quick` asks the web and answers in seconds, every statement read against the page it cites.
`verify` checks a draft you wrote against the pages it cites. Nothing is kept on the shelves.
The shape of each result is published as a JSON Schema: `schemas/library_quick.json` and
`schemas/library_verify.json` beside `LIBRARY_PROTOCOL.md`.

```python
q = lib.quick("When was the Brooklyn Bridge opened?")
print(q["answer"])                      # only the statements that stood, each with its [n]
for c in q["claims"]:                   # every statement, with what the check found
    print(c["check"], c["text"])
if not q["answer"]:
    job = lib.research(q["deeper"]["arguments"]["question"])   # the research run it offers instead

v = lib.verify("The bridge opened in 1883 [1].", sources=["https://encyclopedia.example/brooklyn-bridge"])
for c in v["claims"]:
    print(c["check"], c["text"], c.get("quote", ""))
```

The call answers within its own `seconds` (5 to 300; left out, 50 on a hosted model and 90 on any
other). The client waits that long and one minute more, or 300 seconds and one minute more when
`seconds` is left out, then closes the connection and raises `LibraryError` (`unavailable`).
Closing the connection stops the call at the library. To stop a call sooner, pass a
`threading.Event` as `stop` and set it from another thread; the call raises `LibraryError`
(`stopped`). Ctrl-C works when the call runs on the main thread. Cancelling a thread pool's
future or an asyncio task that waits on the call does not stop it.

Every result carries `library_id`, `library_name`, `contract`. Errors raise `LibraryError` with
`.code` in `not_found | forbidden | no_sources | invalid_args | unavailable | declined | confirm |
rate_limited` (and `stopped`, for a call you stopped) and a message you can show to a person. A
call that breaks off after the library began to answer raises `unavailable` too.

`pip install researchzosho`. The CLI is `researchzosho` (`zosho` for short).
