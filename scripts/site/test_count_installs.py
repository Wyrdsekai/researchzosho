#!/usr/bin/env python3
"""Tests of count-installs, with made-up log lines as the web server writes them, addresses from the documentation ranges
(192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24, 2001:db8::/32) and a tiny country file in DB-IP's format.

    python3 scripts/site/test_count_installs.py
"""
import contextlib
import datetime
import gzip
import importlib.machinery
import importlib.util
import io
import json
import os
import re
import sqlite3
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
_loader = importlib.machinery.SourceFileLoader("count_installs", os.path.join(HERE, "count-installs"))
_spec = importlib.util.spec_from_loader("count_installs", _loader)
ci = importlib.util.module_from_spec(_spec)
_loader.exec_module(ci)

COUNTRIES = """192.0.2.0,192.0.2.255,JP
198.51.100.0,198.51.100.255,DE
203.0.113.0,203.0.113.255,BR
2001:db8::,2001:db8:ffff:ffff:ffff:ffff:ffff:ffff,FR
"""
ONE = "0123456789abcdef0123456789abcdef"
TWO = "fedcba9876543210fedcba9876543210"


def at(text):
    return datetime.datetime.fromisoformat(text).replace(tzinfo=datetime.timezone.utc).timestamp()


def entry(when, address, uri, status=200, method="GET"):
    """One access log line as the site's Caddy writes it (site/Caddyfile.snippet): the address shortened to its network, and no port,
    headers or TLS details."""
    return json.dumps({"level": "info", "ts": at(when), "logger": "http.log.access", "msg": "handled request",
                       "request": {"remote_ip": address, "client_ip": address, "proto": "HTTP/1.1",
                                   "method": method, "host": "site.example", "uri": uri},
                       "bytes_read": 0, "duration": 0.0002, "size": 19, "status": status}) + "\n"


def full_entry(when, address, uri):
    """A line as Caddy writes it with no filter: the whole address, the port and the headers. Read all the same."""
    return json.dumps({"level": "info", "ts": at(when), "logger": "http.log.access", "msg": "handled request",
                       "request": {"remote_ip": address, "remote_port": "50000", "client_ip": address, "proto": "HTTP/1.1",
                                   "method": "GET", "host": "site.example", "uri": uri, "headers": {"User-Agent": ["ResearchZosho/0.8.8"]}},
                       "status": 200}) + "\n"


def fetch_entry(when, path, status=200, method="GET"):
    """A fetch of a one-line installer by a command line tool, as the site's Caddy writes it (site/Caddyfile.snippet, the installers'
    logger): no address at all, no header."""
    return json.dumps({"level": "info", "ts": at(when), "logger": "http.log.access.installers", "msg": "handled request",
                       "request": {"proto": "HTTP/1.1", "method": method, "host": "site.example", "uri": path},
                       "bytes_read": 0, "user_id": "", "duration": 0.0003, "size": 4120, "status": status}) + "\n"


def shortened(address):
    """The address as the site's log keeps it: an IPv4 address to its /24, an IPv6 one to its /48."""
    import ipaddress
    ip = ipaddress.ip_address(address)
    return str(ipaddress.ip_network("%s/%d" % (address, 24 if ip.version == 4 else 48), strict=False).network_address)


def check(v="0.8.8", os_="linux", arch="x64", id_=None, why=None):
    return "/v1/latest?v=%s&os=%s&arch=%s" % (v, os_, arch) + ("" if id_ is None else "&id=%s&why=%s" % (id_, why))


class Base(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.db = os.path.join(self.dir.name, "installs.sqlite")
        self.log = os.path.join(self.dir.name, "latest.log")
        self.countries = os.path.join(self.dir.name, "dbip-country-lite-2026-12.csv.gz")
        with gzip.open(self.countries, "wt", encoding="utf-8") as f:
            f.write(COUNTRIES)

    def tearDown(self):
        self.dir.cleanup()

    def write(self, *lines, path=None):
        with open(path or self.log, "a", encoding="utf-8") as f:
            f.writelines(lines)

    def digest(self, now="2026-12-10T04:00:00", countries="default", logs=None):
        out = io.StringIO()
        ci.digest(self.db, logs or [self.log], self.countries if countries == "default" else countries, datetime.datetime.fromisoformat(now), out)
        return out.getvalue()

    def rows(self):
        con = sqlite3.connect(self.db)
        try:
            return {r[0]: r[1:] for r in con.execute("SELECT id, version, os, arch, country, first_month, last_month, why FROM installs")}
        finally:
            con.close()

    def checks(self):
        con = sqlite3.connect(self.db)
        try:
            return {(r[0], r[1]): r[2] for r in con.execute("SELECT day, version, count FROM checks")}
        finally:
            con.close()

    def assert_no_time_of_day(self):
        return CountInstallsTest.assert_no_time_of_day(self)

    def roll(self):
        return HistoryTest.roll(self)

    def live(self, *a, **k):
        return HistoryTest.live(self, *a, **k)

    def table(self, name, cols):
        return HistoryTest.table(self, name, cols)


class CountInstallsTest(Base):

    def test_one_row_per_id_with_the_country_and_months_and_the_address_written_nowhere(self):
        self.write(entry("2026-10-03T08:00:00", shortened("192.0.2.17"), check(id_=ONE, why="install")),
                   entry("2026-11-03T08:00:00", shortened("192.0.2.17"), check(id_=ONE, why="month")),
                   entry("2026-12-01T08:00:00", shortened("2001:db8:1:2::5"), check("0.8.9", "macos", "arm64", ONE, "update")))
        said = self.digest()
        self.assertEqual({ONE: ("0.8.9", "macos", "arm64", "FR", "2026-10", "2026-12", "update")}, self.rows())
        self.assertIn("Read 3 new check(s) with an id (1 install(s) seen for the first time)", said)
        with open(self.db, "rb") as f:
            raw = f.read()
        for address in (b"192.0.2.", b"2001:db8", b"2001:0db8"):
            self.assertNotIn(address, raw, "the address is written nowhere")
        self.assert_no_time_of_day()

    def assert_no_time_of_day(self):
        """Every value the count's file holds, read back: ids, hashes, versions, words, codes, months, days and small counts. No time of
        day, no address, no float, and no number as large as a moment's (seconds since 1970)."""
        shapes = [r"[0-9a-f]{32}", r"[0-9a-f]{64}", r"\d{1,4}\.\d{1,4}\.\d{1,4}", r"linux|macos|windows|other|x64|arm64",
                  r"install|update|month", r"[A-Z]{2}", r"\d{4}", r"\d{4}-\d{2}", r"\d{4}-\d{2}-\d{2}",
                  r"", r"version|system|country", r"(linux|macos|windows|other)/(x64|arm64|other)", r"open_month|history_since", r"sh|ps1"]
        con = sqlite3.connect(self.db)
        try:
            tables = [r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type = 'table'")]
            self.assertEqual({"installs", "checks", "positions", "days", "months", "years", "state", "fetches"}, set(tables))
            ids_only_in = {"installs"}
            n = 0
            for t in tables:
                for row in con.execute("SELECT * FROM %s" % t):
                    for v in row:
                        n += 1
                        if v is None:
                            continue
                        self.assertNotIsInstance(v, float, "%s holds a float: %r" % (t, v))
                        if isinstance(v, int):
                            self.assertLess(v, 10 ** 9, "%s holds a number as large as a moment: %r" % (t, v))
                        else:
                            self.assertTrue(any(re.fullmatch(p, v) for p in shapes), "%s holds %r" % (t, v))
                            if t not in ids_only_in:
                                self.assertIsNone(re.fullmatch(r"[0-9a-f]{32}", v), "an id in the totals of %s" % t)
            self.assertGreater(n, 0, "the instrument: values were read")
        finally:
            con.close()

    def test_the_same_id_from_two_countries_keeps_the_latest(self):
        self.write(entry("2026-12-01T08:00:00", "192.0.2.17", check(id_=ONE, why="install")),
                   entry("2026-12-09T08:00:00", "198.51.100.4", check(id_=ONE, why="month")))
        self.digest()
        self.assertEqual("DE", self.rows()[ONE][3])
        self.assertEqual(1, len(self.rows()))

    def test_lines_that_are_not_ours_and_forged_ids_are_not_counted(self):
        self.write("not json at all\n",
                   entry("2026-12-01T08:00:00", "192.0.2.1", "/index.html"),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(id_=ONE, why="install"), method="POST"),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(id_=ONE, why="install"), status=404),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(id_=ONE, why="install") + "&name=someone"),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(os_="beos")),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(v="0.8.8.1")),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check() + "&v=0.8.9"),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(id_=ONE.upper(), why="install")),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(id_=ONE[:31], why="install")),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(id_="g" * 32, why="install")),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check(id_=ONE, why="because")),
                   entry("2026-12-01T08:00:00", "192.0.2.1", check() + "&id=" + ONE))
        said = self.digest()
        self.assertEqual({}, self.rows(), "no row from any of them")
        self.assertEqual({}, self.checks(), "nor a count")
        self.assertIn("8 line(s) were not checks of the program, and 5 carried an id the program does not make", said)

    def test_checks_without_an_id_are_counted_per_day_and_version_and_never_twice(self):
        self.write(entry("2026-12-01T08:00:00", "192.0.2.1", check()),
                   entry("2026-12-01T09:00:00", "198.51.100.1", check()),
                   entry("2026-12-01T10:00:00", "203.0.113.1", check("0.8.7")),
                   entry("2026-12-02T08:00:00", "192.0.2.1", check()))
        self.digest()
        want = {("2026-12-01", "0.8.8"): 2, ("2026-12-01", "0.8.7"): 1, ("2026-12-02", "0.8.8"): 1}
        self.assertEqual(want, self.checks())
        said = self.digest()
        self.assertEqual(want, self.checks(), "the same log read again counts nothing again")
        self.assertIn("Read 0 new check(s) with an id (0 install(s) seen for the first time) and 0 without", said)
        self.write(entry("2026-12-02T09:00:00", "192.0.2.1", check()))
        self.digest()
        self.assertEqual(2, self.checks()[("2026-12-02", "0.8.8")], "a new line is counted")
        # a line the server wrote after the digest read the file, timed a little before the last line read (L4): counted all the same
        self.write(entry("2026-12-02T08:59:59", "192.0.2.1", check(id_=TWO, why="install")))
        self.digest()
        self.assertIn(TWO, self.rows(), "a late line is not lost")
        with open(self.db, "rb") as f:
            self.assertNotIn(b"198.51.100.1", f.read())
        self.assert_no_time_of_day()

    def test_a_roll_by_copy_and_truncate_counts_every_line_once(self):
        self.write(entry("2026-12-01T08:00:00", "192.0.2.0", check()), entry("2026-12-01T09:00:00", "192.0.2.0", check()))
        self.digest()
        self.write(entry("2026-12-01T10:00:00", "192.0.2.0", check()))          # written after the digest, before the roll
        rolled = self.log + ".1"
        with open(self.log, "rb") as f, open(rolled, "wb") as g:              # logrotate's copytruncate: copied, then emptied in place
            g.write(f.read())
        open(self.log, "w").close()
        self.write(entry("2026-12-01T11:00:00", "192.0.2.0", check()))
        self.digest(logs=[self.log, rolled])
        self.assertEqual({("2026-12-01", "0.8.8"): 4}, self.checks(), "each of the four lines once")
        with gzip.open(rolled + ".gz", "wb") as g, open(rolled, "rb") as f:      # the next roll packs it, under another name
            g.write(f.read())
        os.remove(rolled)
        self.digest(logs=[self.log, rolled + ".gz"])
        self.assertEqual({("2026-12-01", "0.8.8"): 4}, self.checks(), "a rolled file under its new name is known by its first line")

    def test_the_whole_address_of_a_log_without_the_filter_is_read_too_and_written_nowhere(self):
        self.write(full_entry("2026-12-01T08:00:00", "203.0.113.77", check(id_=ONE, why="install")))
        self.digest()
        self.assertEqual("BR", self.rows()[ONE][3])
        with open(self.db, "rb") as f:
            self.assertNotIn(b"203.0.113", f.read())

    def test_the_rolled_file_gzipped_is_read_beside_the_current_one_in_order(self):
        rolled = os.path.join(self.dir.name, "latest.log.1.gz")
        with gzip.open(rolled, "wt", encoding="utf-8") as f:
            f.write(entry("2026-11-20T08:00:00", "192.0.2.9", check(id_=TWO, why="install")))
        self.write(entry("2026-12-05T08:00:00", "203.0.113.9", check("0.8.9", id_=TWO, why="update")))
        self.digest(logs=[self.log, rolled])
        self.assertEqual(("0.8.9", "linux", "x64", "BR", "2026-11", "2026-12", "update"), self.rows()[TWO])

    def test_a_row_not_seen_for_twelve_whole_months_is_removed(self):
        self.write(entry("2025-11-15T08:00:00", "192.0.2.1", check(id_=ONE, why="install")),
                   entry("2025-12-15T08:00:00", "192.0.2.2", check(id_=TWO, why="install")))
        self.digest(now="2026-11-30T04:00:00")
        self.assertEqual({ONE, TWO}, set(self.rows()), "twelve months after November 2025: both kept")
        said = self.digest(now="2026-12-01T04:00:00")
        self.assertEqual({TWO}, set(self.rows()), "December 2026: November 2025's is gone, December 2025's stays")
        self.assertIn("1 install(s) not seen for 12 months were removed", said)
        with open(self.db, "rb") as f:
            self.assertNotIn(ONE.encode(), f.read(), "and nothing of it is left in the file")
        self.digest(now="2027-01-01T04:00:00")
        self.assertEqual({}, self.rows())

    def test_without_the_country_file_nothing_is_lost_and_an_old_one_is_said(self):
        self.write(entry("2026-12-01T08:00:00", "192.0.2.1", check(id_=ONE, why="install")))
        said = self.digest(countries=os.path.join(self.dir.name, "missing.csv.gz"))
        self.assertIn("is missing", said)
        self.assertIsNone(self.rows()[ONE][3], "the row is kept with the country unknown")
        self.write(entry("2026-12-09T08:00:00", "192.0.2.1", check(id_=ONE, why="month")))
        self.digest()
        self.assertEqual("JP", self.rows()[ONE][3], "filled in when the install is next seen")
        self.write(entry("2026-12-10T08:00:00", "192.0.2.77", check(id_=ONE, why="month")))
        self.digest(countries=None)
        self.assertEqual("JP", self.rows()[ONE][3], "an unknown country never overwrites a known one")
        said = self.digest(now="2027-04-10T04:00:00")
        self.assertIn("more than three months ago", said)
        self.assertNotIn("more than three months ago", self.digest(now="2027-03-10T04:00:00"))

    def test_the_report_counts_by_version_system_and_country_with_the_few_as_other(self):
        lines = []
        n = 0
        for country_net, how_many in (("192.0.2.", 6), ("198.51.100.", 2), ("203.0.113.", 1)):
            for i in range(how_many):
                n += 1
                id_ = "%032x" % n
                lines.append(entry("2026-12-0%dT08:00:00" % (1 + i % 9), country_net + str(i + 1),
                                   check("0.8.8" if n % 3 else "0.8.10", "windows" if n % 2 else "linux", "x64", id_, "install")))
        lines.append(entry("2026-12-03T08:00:00", "2001:db8::1", check(id_=ONE, why="install")))
        lines.append(entry("2026-12-03T08:00:00", "192.0.2.200", check()))
        self.write(*lines)
        self.digest()
        out = io.StringIO()
        ci.report(self.db, datetime.datetime.fromisoformat("2026-12-10T05:00:00"), out)
        text = out.getvalue()
        self.assertIn("Installs seen in the last 12 months: 10", text)
        self.assertRegex(text, r"(?m)^  JP +6$")
        self.assertRegex(text, r"(?m)^  other \(3 countries with fewer than 5 each\) +4$")
        self.assertNotIn("DE", text, "a country with fewer than 5 installs is never named")
        self.assertLess(text.index("0.8.10"), text.index("0.8.8 "), "versions newest first, by number")
        self.assertIn("Windows on x64", text)
        self.assertIn("Checks without an id in the last 30 days, by version", text)
        self.assertEqual(ci.ATTRIBUTION, text.strip().splitlines()[-1], "the attribution is the last line")


# ── the history ──────────────────────────────────────────────────────────────────────────────────────────────────

DAY = datetime.timedelta(days=1)
COUNTRY_OF = {"192.0.2.": "JP", "198.51.100.": "DE", "203.0.113.": "BR", "2001:db8:": "FR"}


def country_of(address):
    return next(c for net, c in COUNTRY_OF.items() if address.startswith(net))


class Install:
    """A made-up install: where it is, its system, the versions it ran from which day, and the days it was in use. It checks once a day
    while in use, and sends its id as the program does: at its first check, at the first check on another version, and once 30 days
    have passed since it last sent it. One that has the count turned off never sends it."""

    def __init__(self, id_, address, os_, arch, versions, spans, counted=True):
        self.id, self.address, self.os, self.arch = id_, address, os_, arch
        self.versions = [(datetime.date.fromisoformat(d), v) for d, v in versions]
        self.spans = [(datetime.date.fromisoformat(a), datetime.date.fromisoformat(b)) for a, b in spans]
        self.counted = counted
        self.sent, self.ran = None, None

    def check(self, day):
        """The day's line as (version, why), why None for a check without the id; None when it is not in use that day."""
        if not any(a <= day <= b for a, b in self.spans):
            return None
        version = [v for d, v in self.versions if d <= day][-1]
        why = None
        if self.counted:
            if self.ran is None:
                why = "install"
            elif version != self.ran:
                why = "update"
            elif (day - self.sent).days >= 30:
                why = "month"
            if why:
                self.sent = day
        self.ran = version
        return version, why


def two_years():
    """Four installs over 2025 and 2026, and one with the count turned off. A goes quiet in May and June 2025 and comes back; B goes
    for good after May 2025; C comes at the end of 2025; D never sends an id."""
    return [Install("a" * 32, "192.0.2.0", "linux", "x64", [("2025-01-10", "0.8.8"), ("2025-03-20", "0.8.9"), ("2026-02-01", "0.9.0")],
                    [("2025-01-10", "2025-04-30"), ("2025-07-05", "2026-12-31")]),
            Install("b" * 32, "198.51.100.0", "macos", "arm64", [("2025-02-03", "0.8.8")], [("2025-02-03", "2025-05-31")]),
            Install("c" * 32, "203.0.113.0", "windows", "x64", [("2025-12-30", "0.8.9"), ("2026-03-15", "0.9.0")], [("2025-12-30", "2026-12-31")]),
            Install("d" * 32, "2001:db8:5::", "linux", "arm64", [("2025-06-01", "0.8.9")], [("2025-06-01", "2025-06-30")], counted=False)]


def month_after(m):
    return ci.add_months(m, 1)


class HistoryTest(Base):
    """The totals kept for good: per day, per month at the first digest of the next, per year at the first digest of January."""

    def roll(self):
        """logrotate's copytruncate with delaycompress: the rolled files shift up, the first one is packed, the log is copied and emptied."""
        for n in range(12, 1, -1):
            if os.path.exists("%s.%d.gz" % (self.log, n)):
                os.replace("%s.%d.gz" % (self.log, n), "%s.%d.gz" % (self.log, n + 1))
        if os.path.exists(self.log + ".1"):
            with open(self.log + ".1", "rb") as f, gzip.open(self.log + ".2.gz", "wb") as g:
                g.write(f.read())
            os.remove(self.log + ".1")
        if os.path.exists(self.log):
            with open(self.log, "rb") as f, open(self.log + ".1", "wb") as g:
                g.write(f.read())
            open(self.log, "w").close()

    def live(self, installs, first, last, digest_every=5, roll_every=9):
        """Every day from first to last: each install's line written, the log rolled now and then, the digest run every few days at 01:00
        the next morning (so a run reads the days since the last one, and a month's first run often already reads the new month's
        lines). Returns the lines as (day, version, os, arch, country, why, id)."""
        lines = []
        day, n = first, 0
        while day <= last:
            for i, inst in enumerate(installs):
                c = inst.check(day)
                if c is None:
                    continue
                version, why = c
                when = "%sT%02d:%02d:00" % (day.isoformat(), 6 + i, n % 60)
                self.write(entry(when, inst.address, check(version, inst.os, inst.arch, inst.id if why else None, why)))
                lines.append((day.isoformat(), version, inst.os, inst.arch, country_of(inst.address), why, inst.id))
            n += 1
            if n % roll_every == 0:
                self.roll()
            if n % digest_every == 0 or day == last:
                self.digest(now=(day + DAY).isoformat() + "T01:00:00")
            day += DAY
        return lines

    def table(self, name, cols):
        con = sqlite3.connect(self.db)
        try:
            return {r[:-len(cols)]: r[-len(cols):] for r in con.execute("SELECT * FROM %s" % name)}
        finally:
            con.close()

    def test_two_years_of_days_months_and_years(self):
        installs = two_years()
        lines = self.live(installs, datetime.date(2025, 1, 10), datetime.date(2026, 12, 31))
        self.digest(now="2027-01-01T01:00:00")

        # every day, as the lines say: each line counts once in the day's whole and once by version, by system and by country
        want = {}
        for day, v, o, a, c, why, _ in lines:
            for kind, key in (("", ""), ("version", v), ("system", o + "/" + a), ("country", c)):
                t = want.setdefault((day, kind, key), [0, 0, 0])
                t[0] += 1
                t[1] += why == "install"
                t[2] += why == "update"
        got = {k: list(v) for k, v in self.table("days", ("checks", "new", "updates")).items()}
        self.assertEqual(len(lines), sum(t[0] for (d, k, key), t in got.items() if k == ""), "the instrument: every line is in a day")
        self.assertEqual(want, got)
        self.assertEqual([2, 0, 1], got[("2025-03-20", "", "")], "A updates while B checks without its id")
        self.assertEqual([1, 0, 0], got[("2025-06-15", "country", "FR")], "an install with the count off is in use all the same")

        # every month, from the ids' lines: seen in it, first seen in it, seen the month before and not in it, each split by the
        # install's version, system and country as of the month's end
        sent = [(day[:7], day, i, v, o, a, c) for day, v, o, a, c, why, i in lines if why]
        months = sorted({s[0] for s in sent} | {"2026-12"})
        m = months[0]
        every = []
        while m <= "2026-12":
            every.append(m)
            m = month_after(m)

        def as_of(i, month):
            v, o, a, c = [s[3:] for s in sent if s[2] == i and s[0] <= month][-1]
            return {("", ""), ("version", v), ("system", o + "/" + a), ("country", c)}

        def tally(ids, month):
            out = {}
            for i in ids:
                for k in as_of(i, month):
                    out[k] = out.get(k, 0) + 1
            return out

        seen = {m: {s[2] for s in sent if s[0] == m} for m in every}
        firsts = {}
        for s in sent:
            firsts.setdefault(s[2], s[0])
        got = self.table("months", ("seen", "new", "gone"))
        for m in every:
            prev = seen.get(ci.add_months(m, -1), set())
            s, n, g = tally(seen[m], m), tally({i for i, f in firsts.items() if f == m}, m), tally(prev - seen[m], ci.add_months(m, -1))
            for k in set(s) | set(n) | set(g) | {("", "")}:
                self.assertEqual((s.get(k, 0), n.get(k, 0), g.get(k, 0)), got.get((m,) + k), "%s %s" % (m, k))
        self.assertEqual(len(every), sum(1 for k in got if k[1] == ""), "one snapshot per month, from the first to the last")
        self.assertEqual((1, 0, 1), got[("2025-05", "", "")], "May 2025: B seen; A, seen in April, quiet")
        self.assertEqual((1, 0, 0), got[("2025-05", "country", "DE")], "B, in Germany, seen in May")
        self.assertEqual((0, 0, 1), got[("2025-06", "", "")], "June 2025: none seen, B gone")
        self.assertEqual((0, 0, 1), got[("2025-05", "country", "JP")], "the one gone in May is A, in Japan")
        self.assertEqual((1, 0, 0), got[("2025-07", "", "")], "A is back in July, not new")
        self.assertEqual((2, 1, 0), got[("2025-12", "", "")], "C is new in December")

        # every year: the installs seen in it
        years = self.table("years", ("seen", "new"))
        self.assertEqual((3, 3), years[("2025", "", "")], "A, B and C were seen in 2025")
        self.assertEqual((2, 0), years[("2026", "", "")], "A and C in 2026")
        self.assertEqual((1, 0), years[("2026", "country", "BR")], "C, in Brazil, seen in 2026")
        self.assertEqual({"2025", "2026"}, {k[0] for k in years})

        # B, not seen since May 2025, is gone from the rows of the ids, and the totals that counted it are not
        self.assertNotIn("b" * 32, self.rows())
        self.assertEqual((2, 1, 0), got[("2025-02", "", "")])
        self.assert_no_time_of_day()

    def test_a_late_line_still_adds_to_its_day(self):
        self.write(entry("2026-12-01T08:00:00", "192.0.2.0", check()), entry("2026-12-01T09:00:00", "198.51.100.0", check("0.8.7")),
                   entry("2026-12-02T08:00:00", "192.0.2.0", check()))
        self.digest(now="2026-12-03T01:00:00")
        self.assertEqual((2, 0, 0), self.table("days", ("checks", "new", "updates"))[("2026-12-01", "", "")])
        # written after the digest read the file, timed on a day it had already counted
        self.write(entry("2026-12-01T23:59:00", "203.0.113.0", check(id_=ONE, why="install")))
        self.digest(now="2026-12-03T02:00:00")
        days = self.table("days", ("checks", "new", "updates"))
        self.assertEqual((3, 1, 0), days[("2026-12-01", "", "")])
        self.assertEqual((1, 1, 0), days[("2026-12-01", "country", "BR")])
        self.assertEqual((1, 0, 0), days[("2026-12-02", "", "")], "and nothing to the day after")
        # a late line of an earlier month: its day counts it, and the install's latest stays the latest
        self.write(entry("2026-12-02T09:00:00", "203.0.113.0", check("0.9.0", id_=ONE, why="update")))
        self.digest(now="2026-12-03T03:00:00")
        self.write(entry("2026-11-30T23:00:00", "198.51.100.0", check("0.8.7", id_=ONE, why="month")))
        self.digest(now="2026-12-03T04:00:00")
        self.assertEqual(("0.9.0", "linux", "x64", "BR", "2026-11", "2026-12", "update"), self.rows()[ONE])
        self.assertEqual((1, 0, 0), self.table("days", ("checks", "new", "updates"))[("2026-11-30", "country", "DE")])

    def test_a_run_that_finds_nothing_new_reads_no_country_file_and_leaves_the_data_file(self):
        self.write(entry("2026-12-01T08:00:00", "192.0.2.0", check(id_=ONE, why="install")))
        data = os.path.join(self.dir.name, "data.json")
        loads = []
        real = ci.Countries.load
        ci.Countries.load = lambda c: loads.append(1) or real(c)
        try:
            out = io.StringIO()
            ci.digest(self.db, [self.log], self.countries, datetime.datetime(2026, 12, 2, 5), out, data)
            self.assertEqual(1, len(loads))
            self.assertIn("Wrote the page's data, in its public form", out.getvalue())
            out = io.StringIO()
            ci.digest(self.db, [self.log], self.countries, datetime.datetime(2026, 12, 2, 6), out, data)
            self.assertEqual(1, len(loads), "nothing to look up: the country file is not read")
            self.assertNotIn("Wrote the page's data", out.getvalue())
            with open(data, encoding="utf-8") as f:
                self.assertEqual("2026-12-02T05:00Z", json.load(f)["written"], "the file as it was")
            out = io.StringIO()
            ci.digest(self.db, [self.log], self.countries, datetime.datetime(2026, 12, 2, 7), out, data, True)
            self.assertIn("Wrote the page's data, in its private form", out.getvalue(), "another form is written at once")
            out = io.StringIO()
            ci.digest(self.db, [self.log], self.countries, datetime.datetime(2026, 12, 3, 0, 30), out, data, True)
            self.assertIn("Wrote the page's data", out.getvalue(), "a new day: yesterday is another day")
        finally:
            ci.Countries.load = real

    def test_a_months_totals_are_written_once_at_the_first_digest_of_the_next_month(self):
        self.write(entry("2026-11-10T08:00:00", "192.0.2.0", check(id_=ONE, why="install")))
        self.digest(now="2026-11-30T01:00:00")
        self.assertEqual({}, self.table("months", ("seen", "new", "gone")), "November is not over")
        said = self.digest(now="2026-12-01T00:30:00")
        self.assertIn("Wrote the totals of 1 month(s) that ended.", said, "the first run of December, with no line of it yet")
        months = self.table("months", ("seen", "new", "gone"))
        self.assertEqual((1, 1, 0), months[("2026-11", "", "")])
        # a late line of November, a new install, and a line of December
        self.write(entry("2026-11-30T23:59:00", "198.51.100.0", check(id_=TWO, why="install")),
                   entry("2026-12-01T08:00:00", "192.0.2.0", check(id_=ONE, why="month")))
        said = self.digest(now="2026-12-01T02:00:00")
        self.assertNotIn("Wrote the totals", said)
        self.assertEqual(months, self.table("months", ("seen", "new", "gone")), "November's totals stay as written")
        self.assertEqual("2026-11", self.rows()[TWO][4], "the late install is kept with the month it came in")
        self.assertEqual((1, 1, 0), self.table("days", ("checks", "new", "updates"))[("2026-11-30", "", "")], "and in its day")
        self.digest(now="2026-12-20T02:00:00")
        self.assertEqual(months, self.table("months", ("seen", "new", "gone")))

    def test_a_month_s_lines_and_the_next_month_s_in_one_run(self):
        """A month's first run that reads the last lines of the month before and the first of its own: the month before is written from
        the rows as they stood before the new month's first line."""
        self.write(entry("2026-11-10T08:00:00", "192.0.2.0", check(id_=ONE, why="install")),
                   entry("2026-11-20T08:00:00", "198.51.100.0", check(id_=TWO, why="install")))
        self.digest(now="2026-11-21T01:00:00")
        self.write(entry("2026-11-30T08:00:00", "192.0.2.0", check("0.8.9", id_=ONE, why="update")),
                   entry("2026-12-02T08:00:00", "192.0.2.0", check("0.9.0", id_=ONE, why="update")),
                   entry("2026-12-03T08:00:00", "203.0.113.0", check(id_="%032x" % 3, why="install")))
        self.digest(now="2026-12-04T01:00:00")
        months = self.table("months", ("seen", "new", "gone"))
        self.assertEqual((2, 2, 0), months[("2026-11", "", "")], "the install of December 3 is not November's")
        self.assertEqual((1, 1, 0), months[("2026-11", "version", "0.8.9")], "ONE, new in November, as it was at November's end")
        self.assertNotIn(("2026-11", "version", "0.9.0"), months)
        self.assertNotIn(("2026-11", "country", "BR"), months)

    def test_every_rolled_file_is_read_once_whatever_their_order(self):
        def lines(day, n, first=0):
            return [entry("2026-12-%02dT%02d:00:00" % (day, 8 + i), "192.0.2.0", check()) for i in range(first, first + n)]
        files = {self.log + ".4.gz": [entry("2026-12-01T07:00:00", "192.0.2.0", check(id_=ONE, why="install"))] + lines(1, 3),
                 self.log + ".3.gz": lines(2, 4), self.log + ".2.gz": lines(3, 5), self.log + ".1": lines(4, 6),
                 self.log: lines(5, 7) + [entry("2026-12-05T20:00:00", "198.51.100.0", check("0.8.9", id_=ONE, why="update"))]}
        for path, content in files.items():
            if path.endswith(".gz"):
                with gzip.open(path, "wt", encoding="utf-8") as f:
                    f.writelines(content)
            else:
                self.write(*content, path=path)
        said = self.digest()   # the log named alone: the rolled files beside it are found, and read oldest first
        self.assertIn("Read 2 new check(s) with an id (1 install(s) seen for the first time) and 25 without", said)
        self.assertEqual({("2026-12-0%d" % d, "0.8.8"): n for d, n in ((1, 3), (2, 4), (3, 5), (4, 6), (5, 7))}, self.checks())
        self.assertEqual(("0.8.9", "linux", "x64", "DE", "2026-12", "2026-12", "update"), self.rows()[ONE],
                         "the update in the newest file is the install's latest, though the newest file is met first")

        opened = []
        real = ci.open_log
        ci.open_log = lambda path: opened.append(os.path.basename(path)) or real(path)
        try:
            said = self.digest(logs=[self.log + ".2.gz", self.log, self.log + ".4.gz"])
        finally:
            ci.open_log = real
        self.assertIn("Read 0 new check(s) with an id (0 install(s) seen for the first time) and 0 without", said)
        self.assertEqual(sorted(os.path.basename(p) for p in files), sorted(opened), "each file opened once, for its first line, and no more")

        self.write(*lines(5, 2, first=7))   # written before the roll, after the last digest
        self.roll()
        self.write(*lines(6, 1))
        said = self.digest()
        self.assertIn("and 3 without", said, "the two lines at the old file's end, now rolled, and the new file's one")
        self.assertEqual(9, self.checks()[("2026-12-05", "0.8.8")])
        self.assertEqual(1, self.checks()[("2026-12-06", "0.8.8")])
        total = sum(v[0] for k, v in self.table("days", ("checks", "new", "updates")).items() if k[1] == "")
        self.assertEqual(4 + 4 + 5 + 6 + 8 + 2 + 1, total, "every line once")

    def test_the_history_starts_from_what_the_count_held(self):
        """A count made before the history: its checks without an id become the days', and its ids' first and last months the months'."""
        con = sqlite3.connect(self.db)
        con.executescript("""CREATE TABLE installs (id TEXT PRIMARY KEY, version TEXT NOT NULL, os TEXT NOT NULL, arch TEXT NOT NULL,
                             country TEXT, first_month TEXT NOT NULL, last_month TEXT NOT NULL, why TEXT NOT NULL);
                             CREATE TABLE checks (day TEXT NOT NULL, version TEXT NOT NULL, count INTEGER NOT NULL, PRIMARY KEY (day, version));
                             CREATE TABLE positions (file TEXT PRIMARY KEY, offset INTEGER NOT NULL);""")
        con.executemany("INSERT INTO installs VALUES (?, ?, 'linux', 'x64', ?, ?, ?, 'month')",
                        [(ONE, "0.8.8", "JP", "2026-09", "2026-11"), (TWO, "0.8.9", None, "2026-10", "2026-10")])
        con.executemany("INSERT INTO checks VALUES (?, ?, ?)", [("2026-11-30", "0.8.8", 4), ("2026-11-30", "0.8.9", 2), ("2026-12-01", "0.8.8", 5)])
        con.commit()
        con.close()
        said = self.digest(now="2026-12-02T01:00:00")
        self.assertIn("The history starts with what the count held: 2 day(s) of checks without an id, and 3 month(s)", said)
        days = self.table("days", ("checks", "new", "updates"))
        self.assertEqual((6, 0, 0), days[("2026-11-30", "", "")])
        self.assertEqual((2, 0, 0), days[("2026-11-30", "version", "0.8.9")])
        self.assertNotIn(("2026-11-30", "country", ""), days, "the countries of those days are not known, and not made up")
        months = self.table("months", ("seen", "new", "gone"))
        self.assertEqual((1, 1, 0), months[("2026-09", "", "")])
        self.assertEqual((2, 1, 0), months[("2026-10", "", "")])
        self.assertEqual((1, 0, 1), months[("2026-11", "", "")], "TWO last seen in October")
        self.assertEqual((0, 0, 1), months[("2026-11", "country", "")], "an install whose country is not known is counted under ''")
        self.assertNotIn(("2026-12", "", ""), months, "December is not over")
        self.assertNotIn("The history starts", self.digest(now="2026-12-02T02:00:00"), "once")
        self.assertEqual(months, self.table("months", ("seen", "new", "gone")))
        self.assert_no_time_of_day()


# ── the page's data file ─────────────────────────────────────────────────────────────────────────────────────────

class DataFileTest(Base):

    def data(self, now, private=False):
        con = sqlite3.connect(self.db)
        try:
            return ci.data_file(con, datetime.datetime.fromisoformat(now), private)
        finally:
            con.close()

    def values(self, doc, path=""):
        """Every value of the document with where it is: (path, value)."""
        if isinstance(doc, dict):
            for k, v in doc.items():
                yield from self.values(v, path + "/" + k)
        elif isinstance(doc, list):
            for v in doc:
                yield from self.values(v, path + "/")
        else:
            yield path, doc

    def assert_totals_only(self, doc):
        shapes = [r"\d{4}", r"\d{4}-\d{2}", r"\d{4}-\d{2}-\d{2}", r"\d{4}-W\d{2}", r"\d{1,4}\.\d{1,4}\.\d{1,4}", r"[A-Z]{2}",
                  r"(linux|macos|windows|other)/(x64|arm64|other)", r"other|unknown|public|private"]
        n = 0
        for path, v in self.values(doc):
            n += 1
            if v is None or isinstance(v, bool):
                continue
            if isinstance(v, int):
                self.assertTrue(0 <= v < 10 ** 9, "%s: %r" % (path, v))
            elif path == "/written":
                self.assertRegex(v, r"^\d{4}-\d{2}-\d{2}T\d{2}:00Z$", "the hour it was written, and no finer")
            elif path == "/attribution":
                self.assertEqual(ci.ATTRIBUTION, v)
            else:
                self.assertIsInstance(v, str, "%s: %r" % (path, v))
                self.assertTrue(any(re.fullmatch(p, v) for p in shapes), "%s holds %r" % (path, v))
        self.assertGreater(n, 100, "the instrument: values were read")
        text = json.dumps(doc)
        for inst in two_years():
            self.assertNotIn(inst.id, text)
        for net in COUNTRY_OF:
            self.assertNotIn(net, text)

    def test_neither_form_holds_an_id_an_address_or_a_time_of_day(self):
        self.live(two_years(), datetime.date(2025, 1, 10), datetime.date(2026, 6, 30))
        for private in (True, False):
            doc = self.data("2026-07-01T05:00:00", private)
            self.assert_totals_only(doc)
            self.assertEqual("2026-07-01T05:00Z", doc["written"])
        path = os.path.join(self.dir.name, "data.json")
        out = io.StringIO()
        ci.digest(self.db, [self.log], self.countries, datetime.datetime.fromisoformat("2026-07-01T05:00:00"), out, path, True)
        self.assertIn("Wrote the page's data, in its private form", out.getvalue())
        with open(path, encoding="utf-8") as f:
            self.assert_totals_only(json.load(f))
        self.assertEqual(0o644, os.stat(path).st_mode & 0o777, "the web server reads it")
        self.assertEqual(["data.json"], [n for n in os.listdir(self.dir.name) if n.startswith("data")], "nothing left beside it")

    def test_without_the_page_s_folder_the_count_is_kept_and_the_run_says_so(self):
        self.write(entry("2026-12-01T08:00:00", "192.0.2.0", check(id_=ONE, why="install")))
        out = io.StringIO()
        ok = ci.digest(self.db, [self.log], self.countries, datetime.datetime(2026, 12, 2, 5), out,
                       os.path.join(self.dir.name, "no-such-folder", "data.json"), True)
        self.assertFalse(ok, "the service fails, so the failure shows")
        self.assertIn("The page's data could not be written to", out.getvalue())
        self.assertIn("The count itself is kept", out.getvalue())
        self.assertIn(ONE, self.rows())
        with contextlib.redirect_stdout(io.StringIO()) as said:
            self.assertEqual(1, ci.main(["digest", "--db", self.db, "--log", self.log, "--data", os.path.join(self.dir.name, "no-such-folder", "d.json")]))
        self.assertIn("could not be written", said.getvalue())

    def test_what_the_page_shows(self):
        self.live(two_years(), datetime.date(2025, 1, 10), datetime.date(2026, 6, 30))
        doc = self.data("2026-07-01T05:00:00", True)
        self.assertEqual({"yesterday": "2026-06-30", "in_use": 2, "month": "2026-07", "unique": 0, "new": 0, "all_time": 3}, doc["numbers"])
        day = doc["use"]["day"]
        self.assertEqual(120, len(day["t"]))
        self.assertEqual(("2026-03-03", "2026-06-30"), (day["t"][0], day["t"][-1]))
        self.assertEqual(1, day["updates"][day["t"].index("2026-03-15")], "C updates to 0.9.0")
        version = dict(zip(day["version"]["keys"], day["version"]["rows"]))
        self.assertEqual(2, version["0.9.0"][-1])
        self.assertEqual(1, version["0.8.9"][day["t"].index("2026-03-14")])
        week = doc["use"]["week"]
        self.assertEqual(("2025-W02", 78), (week["t"][0], len(week["t"])), "the weeks since the first day counted")
        self.assertEqual("2026-W27", week["t"][-1], "the week of June 30, 2026, a Tuesday: not over")
        self.assertTrue(week["partial"])
        i = week["t"].index("2025-W23")   # June 2 to 8, 2025: D alone in use, every day
        self.assertEqual((1, 0, 0), (week["in_use"][i], week["new"][i], week["updates"][i]))
        month = doc["use"]["month"]
        self.assertEqual("2025-01", month["t"][0])
        self.assertFalse(month["partial"], "June is over")
        self.assertEqual(2, month["in_use"][month["t"].index("2025-03")], "A and B every day of March 2025")
        self.assertEqual(1, month["updates"][month["t"].index("2025-03")])
        self.assertEqual(["2025", "2026"], doc["use"]["year"]["t"])
        self.assertTrue(doc["use"]["year"]["partial"])
        unique = doc["unique"]
        self.assertEqual("2025-01", unique["month"]["t"][0])
        self.assertEqual("2026-07", unique["month"]["t"][-1])
        self.assertEqual(None, unique["month"]["gone"][-1], "July has no gone yet")
        i = unique["month"]["t"].index("2025-06")
        self.assertEqual((0, 0, 1), (unique["month"]["seen"][i], unique["month"]["new"][i], unique["month"]["gone"][i]))
        self.assertEqual({"t": ["2025", "2026"], "partial": True, "seen": [3, 2], "new": [3, 0]}, unique["year"])
        self.assertEqual("2026-06", unique["countries"]["month"])
        self.assertEqual(sorted(unique["countries"]["keys"]), sorted(k for k, v in zip(unique["countries"]["keys"], unique["countries"]["seen"]) if v))

    def test_the_public_form_sums_a_country_with_fewer_than_five_into_other(self):
        lines = []
        n = 0
        for net, how_many in (("192.0.2.", 6), ("198.51.100.", 2), ("203.0.113.", 1)):
            for i in range(how_many):
                n += 1
                lines.append(entry("2026-11-05T%02d:00:00" % (i + 1), net + "0", check(id_="%032x" % n, why="install")))
                lines.append(entry("2026-11-06T%02d:00:00" % (i + 1), net + "0", check()))
        self.write(*lines)
        self.digest(now="2026-12-01T01:00:00")
        private = self.data("2026-12-01T05:00:00", True)
        bars = dict(zip(private["unique"]["countries"]["keys"], private["unique"]["countries"]["seen"]))
        self.assertEqual({"JP": 6, "DE": 2, "BR": 1}, bars, "the private form: every country as counted")
        public = self.data("2026-12-01T05:00:00", False)
        bars = dict(zip(public["unique"]["countries"]["keys"], public["unique"]["countries"]["seen"]))
        self.assertEqual({"JP": 6, "other": 3}, bars)
        text = json.dumps(public)
        self.assertNotIn('"DE"', text, "a country with fewer than 5 is never named")
        self.assertNotIn('"BR"', text)
        for block in public["use"].values():
            keys, rows = block["country"]["keys"], block["country"]["rows"]
            for k, row in zip(keys, rows):
                if re.fullmatch(r"[A-Z]{2}", k):
                    self.assertTrue(all(v == 0 or v >= 5 for v in row), "%s: %r" % (k, row))
            self.assertEqual(block["in_use"], [sum(col) for col in zip(*rows)] if rows else block["in_use"], "nothing lost: the rest is other")
        day = public["use"]["day"]
        i = day["t"].index("2026-11-06")
        self.assertEqual({"JP": 6, "other": 3}, {k: r[i] for k, r in zip(day["country"]["keys"], day["country"]["rows"])})
        self.assertEqual("2026-11-05", day["t"][0], "the days since the first counted")
        self.assertEqual(0, day["in_use"][day["t"].index("2026-11-07")])

    def test_its_size_does_not_grow_with_the_installs(self):
        """Five years of made-up totals, once with a few installs and once with a thousand times as many, more versions and more
        countries: the same number of values, and bytes that grow only with the numbers' digits."""
        sizes, counts = [], []
        for scale, versions, nations in ((3, 14, 14), (3000, 40, 120), (3000000, 60, 200)):
            self.dir.cleanup()
            self.dir = tempfile.TemporaryDirectory()
            self.db = os.path.join(self.dir.name, "installs.sqlite")
            con = sqlite3.connect(self.db)
            con.executescript(ci.SCHEMA)
            first, rows, months = datetime.date(2022, 1, 1), [], set()
            d = first
            while d < datetime.date(2027, 1, 1):
                k = (d - first).days
                rows.append((d.isoformat(), "", "", scale * versions, scale, scale // 2))
                rows += [(d.isoformat(), "version", "0.%d.%d" % (v // 10, v % 10), scale, 0, 0) for v in range(versions) if (v + k) % 3]
                rows += [(d.isoformat(), "system", s, scale, 0, 0) for s in ("linux/x64", "linux/arm64", "macos/arm64", "windows/x64")]
                rows += [(d.isoformat(), "country", "%s%s" % (chr(65 + c // 26), chr(65 + c % 26)), scale + c, 0, 0) for c in range(nations)]
                months.add(d.isoformat()[:7])
                d += DAY
            con.executemany("INSERT INTO days VALUES (?, ?, ?, ?, ?, ?)", rows)
            con.executemany("INSERT INTO months VALUES (?, '', '', ?, ?, ?)", [(m, scale * 9, scale, scale // 3) for m in sorted(months)])
            con.executemany("INSERT INTO years VALUES (?, '', '', ?, ?)", [(str(y), scale * 20, scale * 5) for y in range(2022, 2026)])
            con.executemany("INSERT INTO months VALUES ('2026-12', 'country', ?, ?, 0, 0)", [("%s%s" % (chr(65 + c // 26), chr(65 + c % 26)), scale + c) for c in range(nations)])
            con.commit()
            doc = ci.data_file(con, datetime.datetime(2027, 1, 1, 5), True)
            con.close()
            sizes.append(len(json.dumps(doc, separators=(",", ":"))))
            counts.append(sum(1 for _ in self.values(doc)))
            for block in doc["use"].values():
                for kind in ("version", "country"):
                    self.assertLessEqual(len(block[kind]["keys"]), 13)
            self.assertEqual((120, 104, 60, 5), tuple(len(doc["use"][g]["t"]) for g in ("day", "week", "month", "year")))
        self.assertEqual(counts[0], counts[1], "the same values at any number of installs")
        self.assertEqual(counts[1], counts[2])
        self.assertLess(sizes[2], 130000, "five years at a million installs and more: %d bytes" % sizes[2])
        self.assertLess(sizes[2] / sizes[0], 3.5, "%r: the bytes grow with the digits only" % sizes)


class InstallerFetchTest(Base):
    """The fetches of the one-line installers (2026-12-16): a number per day and script, never a check or an install."""

    def fetches(self):
        con = sqlite3.connect(self.db)
        try:
            return {(r[0], r[1]): r[2] for r in con.execute("SELECT day, script, count FROM fetches")}
        finally:
            con.close()

    def test_fetches_are_counted_per_day_and_script_and_never_as_a_check_or_an_install(self):
        self.write(fetch_entry("2026-12-01T08:00:00", "/install"),
                   fetch_entry("2026-12-01T09:00:00", "/install"),
                   fetch_entry("2026-12-01T10:00:00", "/install.ps1"),
                   entry("2026-12-01T11:00:00", "192.0.2.0", check(id_=ONE, why="install")),
                   entry("2026-12-01T12:00:00", "192.0.2.0", "/install"),       # a line of a log written with the address: counted, the address not read
                   fetch_entry("2026-12-02T07:00:00", "/install"),
                   fetch_entry("2026-12-02T07:00:00", "/install", method="HEAD"),
                   fetch_entry("2026-12-02T07:00:00", "/install.ps1", status=404),
                   fetch_entry("2026-12-02T07:00:00", "/install.sh"))
        said = self.digest("2026-12-03T04:00:00")
        self.assertEqual({("2026-12-01", "sh"): 3, ("2026-12-01", "ps1"): 1, ("2026-12-02", "sh"): 1}, self.fetches())
        self.assertEqual({ONE: ("0.8.8", "linux", "x64", "JP", "2026-12", "2026-12", "install")}, self.rows(), "one install, from its check")
        self.assertEqual((1, 1, 0), self.table("days", ("checks", "new", "updates"))[("2026-12-01", "", "")], "the day's checks: the check alone")
        self.assertNotIn(("2026-12-02", "", ""), self.table("days", ("checks", "new", "updates")), "a day of fetches only has no checks")
        self.assertIn("Read 5 new fetch(es) of an installer.", said)
        self.assertIn("3 line(s) were not checks of the program", said, "a HEAD, a 404 and another path")
        self.assert_no_time_of_day()

    def test_a_fetch_is_counted_once_however_often_the_log_is_read_and_rolled(self):
        self.write(*[fetch_entry("2026-12-01T0%d:00:00" % h, "/install") for h in range(3)])
        self.digest("2026-12-01T04:00:00")
        self.digest("2026-12-01T05:00:00")
        self.write(fetch_entry("2026-12-01T06:00:00", "/install.ps1"), fetch_entry("2026-12-01T07:00:00", "/install"))
        self.roll()
        self.write(fetch_entry("2026-12-01T08:00:00", "/install"))
        self.digest("2026-12-01T09:00:00")
        self.roll()
        self.digest("2026-12-01T10:00:00")
        self.assertEqual({("2026-12-01", "sh"): 5, ("2026-12-01", "ps1"): 1}, self.fetches(), "each line once")

    def test_a_database_and_a_log_from_before_take_the_fetches_and_keep_what_they_held(self):
        # the log as the configuration before wrote it (the checks alone), read by the digest before: its database had no fetches table
        self.write(entry("2026-11-30T08:00:00", "192.0.2.0", check(id_=ONE, why="install")),
                   entry("2026-12-01T08:00:00", "192.0.2.0", check()),
                   entry("2026-12-01T09:00:00", "198.51.100.0", check("0.8.9", id_=TWO, why="install")))
        self.digest("2026-12-02T04:00:00")
        con = sqlite3.connect(self.db)
        con.execute("DROP TABLE fetches")
        con.commit()
        before = {t: set(con.execute("SELECT * FROM %s" % t).fetchall()) for t in ("installs", "checks", "days", "months", "years", "state")}
        con.close()
        self.write(fetch_entry("2026-12-02T08:00:00", "/install"), entry("2026-12-02T09:00:00", "192.0.2.0", check()))
        said = self.digest("2026-12-03T04:00:00")
        con = sqlite3.connect(self.db)
        try:
            for t, rows in before.items():
                after = set(con.execute("SELECT * FROM %s" % t).fetchall())
                self.assertTrue(rows <= after, "%s kept every row it held: %s" % (t, rows - after))
        finally:
            con.close()
        self.assertEqual({("2026-12-02", "sh"): 1}, self.fetches(), "the table made by itself, and the new line in it")
        self.assertEqual(2, len(self.rows()))
        self.assertIn("Read 0 new check(s) with an id (0 install(s) seen for the first time) and 1 without", said, "the lines read before, not again")

    def test_the_page_s_data_holds_the_fetches_by_day_week_month_and_year(self):
        self.write(entry("2026-11-28T08:00:00", "192.0.2.0", check(id_=ONE, why="install")))
        for day, sh, ps1 in (("2026-11-29", 2, 0), ("2026-11-30", 1, 1), ("2026-12-01", 0, 3), ("2026-12-02", 4, 0), ("2026-12-03", 9, 9)):
            self.write(*([fetch_entry(day + "T08:00:00", "/install")] * sh + [fetch_entry(day + "T09:00:00", "/install.ps1")] * ps1))
        self.digest("2026-12-03T05:00:00")
        doc = self.data("2026-12-03T05:00:00", True)
        f = doc["fetched"]
        self.assertEqual({"t": ["2026-11-29", "2026-11-30", "2026-12-01", "2026-12-02"], "partial": False, "sh": [2, 1, 0, 4], "ps1": [0, 1, 3, 0]},
                         f["day"], "to yesterday, as the other graphs")
        self.assertEqual({"t": ["2026-W48", "2026-W49"], "partial": True, "sh": [2, 5], "ps1": [0, 4]}, f["week"], "summed per week")
        self.assertEqual({"t": ["2026-11", "2026-12"], "partial": True, "sh": [3, 4], "ps1": [1, 3]}, f["month"])
        self.assertEqual({"t": ["2026"], "partial": True, "sh": [7], "ps1": [4]}, f["year"])
        self.assertEqual(doc["fetched"], self.data("2026-12-03T05:00:00", False)["fetched"], "the same in both forms: no country in it")
        DataFileTest.assert_totals_only(self, doc)
        self.dir.cleanup(); self.setUp()
        self.write(entry("2026-11-28T08:00:00", "192.0.2.0", check(id_=ONE, why="install")))
        self.digest("2026-12-03T05:00:00")
        self.assertEqual({}, self.data("2026-12-03T05:00:00")["fetched"], "no fetch counted: none in the data")

    def data(self, now, private=False):
        return DataFileTest.data(self, now, private)

    def values(self, doc, path=""):
        return DataFileTest.values(self, doc, path)


if __name__ == "__main__":
    unittest.main()
