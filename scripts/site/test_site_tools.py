#!/usr/bin/env python3
"""Tests of write-latest and check-latest, with a made-up site folder and a stand-in for the site on the loopback; and, in the
maintainers' tree (the site's files are not in the public one), of the web server's route and log, the log's rolling and the
digest's daily run as the site's files write them.

    python3 scripts/site/test_site_tools.py
"""
import http.server
import importlib.machinery
import importlib.util
import io
import json
import os
import re
import tempfile
import threading
import unittest
from contextlib import redirect_stdout, redirect_stderr

HERE = os.path.dirname(os.path.abspath(__file__))
SITE = os.path.join(HERE, "..", "..", "site")


def load(name):
    loader = importlib.machinery.SourceFileLoader(name.replace("-", "_"), os.path.join(HERE, name))
    module = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
    loader.exec_module(module)
    return module


write_latest = load("write-latest")
check_latest = load("check-latest")


def page(folder, name, text):
    path = os.path.join(folder, name)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def run(main, args):
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err):
        code = main(args)
    return code, out.getvalue() + err.getvalue()


class WriteLatestTest(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.site = self.dir.name
        page(self.site, "index.html", '<a class="btn" href="#install">Install 0.9.1</a>\n<p>Current release: 0.9.1.</p>\n')
        page(self.site, "download/index.html", '<p class="tagline">ResearchZosho 0.9.1, Apache 2.0</p>\n'
             '<a href="https://example.org/releases/download/v0.9.1/researchzosho-0.9.1.tar.gz">researchzosho-0.9.1.tar.gz</a>\n')

    def tearDown(self):
        self.dir.cleanup()

    def latest(self):
        with open(os.path.join(self.site, "v1", "latest"), encoding="utf-8") as f:
            return f.read()

    def test_it_writes_the_version_the_pages_name(self):
        code, said = run(write_latest.main, [self.site, "0.9.1"])
        self.assertEqual(0, code, said)
        self.assertEqual('{"latest":"0.9.1"}\n', self.latest())

    def test_it_refuses_when_a_page_names_another_version_and_writes_nothing(self):
        page(self.site, "download/index.html", '<p class="tagline">ResearchZosho 0.9.0, Apache 2.0</p>\n')
        code, said = run(write_latest.main, [self.site, "0.9.1"])
        self.assertEqual(1, code)
        self.assertIn("download/index.html names 0.9.0", said)
        self.assertFalse(os.path.exists(os.path.join(self.site, "v1", "latest")))

    def test_it_refuses_a_page_that_names_no_version_and_a_version_that_is_not_one(self):
        page(self.site, "index.html", "<p>no number here</p>\n")
        self.assertEqual(1, run(write_latest.main, [self.site, "0.9.1"])[0])
        self.assertEqual(2, run(write_latest.main, [self.site, "0.9"])[0])
        self.assertEqual(2, run(write_latest.main, [self.site])[0])


class StandIn(http.server.BaseHTTPRequestHandler):
    body = b'{"latest":"0.9.1"}\n'
    status = 200
    seen = []

    def do_GET(self):
        StandIn.seen.append(self.path)
        self.send_response(StandIn.status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(StandIn.body)))
        self.end_headers()
        self.wfile.write(StandIn.body)

    def log_message(self, *args):
        pass


class CheckLatestTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.server = http.server.HTTPServer(("127.0.0.1", 0), StandIn)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.address = "http://127.0.0.1:%d/v1/latest" % cls.server.server_address[1]

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def test_it_says_yes_only_for_the_version_just_released(self):
        StandIn.body, StandIn.status = b'{"latest":"0.9.1"}\n', 200
        code, said = run(check_latest.main, ["0.9.1", self.address])
        self.assertEqual(0, code, said)
        self.assertIn("says 0.9.1", said)
        self.assertEqual("/v1/latest", StandIn.seen[-1], "it asks with nothing: no version, no id")
        for body, status in ((b'{"latest":"0.9.0"}', 200), (b"<html>", 200), (b'{"latest":"0.9.1"}', 404), (b'{"latest":"0.9.1","x":1}', 200)):
            StandIn.body, StandIn.status = body, status
            code, said = run(check_latest.main, ["0.9.1", self.address])
            self.assertEqual(1, code, (body, status))
            self.assertIn("deploy site/v1/latest again", said)

    def test_a_site_that_does_not_answer_is_said(self):
        code, said = run(check_latest.main, ["0.9.1", "http://127.0.0.1:9/v1/latest"])
        self.assertEqual(1, code)
        self.assertIn("did not answer", said)


@unittest.skipUnless(os.path.isdir(SITE), "the site's files are in the maintainers' tree only")
class SiteFilesTest(unittest.TestCase):

    def read(self, name):
        with open(os.path.join(SITE, name), encoding="utf-8") as f:
            return f.read()

    def test_the_route_answers_the_file_uncached_and_only_its_requests_are_logged(self):
        caddy = self.read("Caddyfile.snippet")
        block = caddy[caddy.index("researchzosho.org {"):caddy.index("www.researchzosho.org")]
        self.assertIn("@latest path /v1/latest", block)
        self.assertRegex(block, r'header @latest \{\s*Content-Type "application/json; charset=utf-8"\s*Cache-Control "no-cache"\s*\}')
        # every request is skipped but the checks and the installers fetched by a command line tool (2026-12-16)
        tool = r"path /install /install\.ps1\s*header_regexp tool User-Agent \(\?i\)\^\(curl\|wget\)/\|powershell/"
        self.assertRegex(block, r"@notcounted \{\s*not path /v1/latest\s*not \{\s*" + tool + r"\s*\}\s*\}")
        self.assertRegex(block, r"@installer_fetch \{\s*" + tool + r"\s*\}")
        self.assertIn("log_skip @notcounted", block)
        self.assertIn("log_name @installer_fetch installers", block)
        self.assertRegex(block, r"log \{\s*output file /var/log/caddy/researchzosho-latest\.log \{\s*roll_disabled\s*\}\s*format filter \{\s*wrap json")
        # the checks' address shortened before anything is written, and the port, the headers, the TLS details and the response's headers dropped
        checks = block[block.index("\tlog {"):block.index("\tlog installers {")]
        for field in ("remote_ip", "client_ip"):
            self.assertRegex(checks, r"request>%s ip_mask \{\s*ipv4 24\s*ipv6 48\s*\}" % field)
        for field in ("request>remote_port", "request>headers", "request>tls", "resp_headers"):
            self.assertRegex(checks, r"(?m)^\s*%s delete\s*$" % re.escape(field))
        # the installers' fetches: the same file, no address at all, and no other request (no_hostname)
        fetches = block[block.index("\tlog installers {"):block.index("# The install count's page")]
        self.assertRegex(fetches, r"log installers \{\s*no_hostname\s*output file /var/log/caddy/researchzosho-latest\.log \{\s*roll_disabled\s*\}")
        for field in ("request>remote_ip", "request>client_ip", "request>remote_port", "request>headers", "request>tls", "resp_headers"):
            self.assertRegex(fetches, r"(?m)^\s*%s delete\s*$" % re.escape(field))
        self.assertNotIn("ip_mask", fetches)
        self.assertEqual(1, len(re.findall(r"(?m)^\s*log \{", block)), "one log of the checks")
        self.assertEqual(1, len(re.findall(r"(?m)^\s*log installers \{", block)), "and one of the installers' fetches")
        self.assertEqual('{"latest":"%s"}\n' % re.search(r"Install (\d+\.\d+\.\d+)", self.read("index.html")).group(1), self.read("v1/latest"),
                         "the file says the version the front page does")

    def test_the_log_rolls_daily_and_is_kept_fourteen_days(self):
        rotate = self.read("count/logrotate-researchzosho-latest")
        self.assertIn("/var/log/caddy/researchzosho-latest.log {", rotate)
        for line in ("daily", "maxsize 20M", "rotate 13", "maxage 14", "copytruncate", "delaycompress"):
            self.assertRegex(rotate, r"(?m)^\s*%s\s*$" % line)
        # maxsize needs a run more often than the system's daily one: every hour, with its own state
        service, timer = self.read("count/researchzosho-latest-rotate.service"), self.read("count/researchzosho-latest-rotate.timer")
        self.assertIn("ExecStart=/usr/sbin/logrotate --state /var/lib/logrotate/researchzosho-latest.status /etc/logrotate.d/researchzosho-latest", service)
        self.assertIn("OnCalendar=hourly", timer)

    def test_the_digest_runs_hourly_with_no_network_and_reads_the_log_and_every_rolled_file(self):
        service, timer = self.read("count/researchzosho-count.service"), self.read("count/researchzosho-count.timer")
        start = re.search(r"(?m)^ExecStart=(.*)$", service).group(1)
        self.assertIn("count-installs digest --db /var/lib/researchzosho-count/installs.sqlite", start)
        self.assertEqual(["/var/log/caddy/researchzosho-latest.log"], re.findall(r"--log (\S+)", start), "the rolled files beside it are found by the digest")
        self.assertRegex(start, r"--data /var/www/researchzosho-stats/data\.json --private$", "the page's data, private to start")
        self.assertNotIn("/var/www", re.search(r"--db (\S+)", start).group(1), "the count itself is not in a web folder")
        for line in ("PrivateNetwork=yes", "ProtectSystem=strict", "StateDirectory=researchzosho-count", "ReadOnlyPaths=/var/log/caddy",
                     "ReadWritePaths=-/var/www/researchzosho-stats"):
            self.assertIn(line, service)
        self.assertIn("OnCalendar=*-*-* *:30:00", timer, "every hour, half an hour after the hourly roll")
        self.assertIn("Persistent=true", timer)

    def test_the_page_is_served_from_its_own_folder_behind_the_servers_password(self):
        caddy = self.read("Caddyfile.snippet")
        block = caddy[caddy.index("researchzosho.org {"):caddy.index("www.researchzosho.org")]
        stats = block[block.index("handle_path /stats/* {"):]
        self.assertRegex(stats, r"root \* /var/www/researchzosho-stats\n")
        self.assertRegex(stats, r"basic_auth \{\s*stats REPLACE_WITH_THE_HASH_FROM_CADDY_HASH-PASSWORD\s*\}", "a placeholder, never a hash")
        self.assertNotRegex(caddy, r"\$2[aby]?\$", "no real hash in the repository")
        self.assertRegex(stats, r'header \{\s*Cache-Control "max-age=600"\s*X-Robots-Tag "noindex"\s*\}')
        self.assertIn("file_server", stats)
        self.assertIn("encode gzip", block[:block.index("handle_path /stats/*")], "compressed by the site's encode")
        self.assertIn("redir /stats /stats/", block)
        self.assertNotIn("stats", self.read("sitemap.xml"))
        self.assertNotIn("stats", self.read("robots.txt"))
        for folder, _, names in os.walk(SITE):
            for name in names:
                if name.endswith(".html") and os.path.join(folder, name) != os.path.join(SITE, "stats", "index.html"):
                    with open(os.path.join(folder, name), encoding="utf-8") as f:
                        self.assertNotIn("/stats", f.read(), "linked from no page: " + name)

    def test_the_page_names_no_other_site_and_loads_nothing_but_its_data(self):
        page = self.read("stats/index.html")
        self.assertLess(len(page.encode("utf-8")), 40000, "light: under 40 KB")
        self.assertEqual([], re.findall(r"(?i)(?:https?:)?//[a-z0-9.-]+", page.replace("</", "")), "no address of a site, not even this one")
        self.assertEqual([], re.findall(r"(?i)\b[a-z0-9-]+\.(?:org|com|net|io|dev|app|jp|co|example)\b", page), "no site named")
        self.assertEqual(["data.json"], re.findall(r"fetch\(\s*\"([^\"]*)\"", page), "one request, for its data beside it")
        self.assertEqual(1, page.count("fetch("))
        for way in ("<img", "<iframe", "<object", "<embed", "<audio", "<video", "<source", "srcset", "@import", "url(", "@font-face",
                    "<script src", "XMLHttpRequest", "WebSocket", "EventSource", "sendBeacon", "import(", "new Image", "Worker(", "<base"):
            self.assertNotIn(way, page, way)
        self.assertEqual(['<link rel="icon" href="data:,">'], re.findall(r"<link[^>]*>", page), "no icon is fetched either")
        self.assertEqual({"/", "/privacy.html", "data:,"}, set(re.findall(r'href="([^"]*)"', page)))
        self.assertIn("No personal data is on this page", page)
        self.assertIn("attribution", page, "the country data's attribution, from the data file, at its foot")

    def test_the_privacy_page_carries_the_attribution_and_the_sheet_every_step(self):
        privacy = self.read("privacy.html")
        self.assertIn('<a href="https://db-ip.com">IP Geolocation by DB-IP</a>', privacy)
        sheet = self.read("README-count.md")
        for heading in ("## 0.", "## 1.", "## 2.", "## 3.", "## 4.", "## 5. The digest, every hour", "## 6.", "## 7. The page of graphs",
                        "## 8. Making the page public", "## 9. Undo all of it"):
            self.assertIn(heading, sheet)
        for name in ("site/Caddyfile.snippet", "site/count/", "scripts/site/count-installs", "check-latest", "installs.sqlite", "dbip-country-lite",
                     "site/stats/index.html", "/var/www/researchzosho-stats", "caddy hash-password", "researchzosho-stats.password"):
            self.assertIn(name, sheet)
        # caddy validate as the server's own user: as root it makes the log file root's, which the server cannot write
        self.assertNotRegex(sheet, r"sudo caddy validate")
        self.assertEqual(6, sheet.count("sudo runuser -u caddy -- caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile"))
        public = sheet[sheet.index("## 8. Making the page public"):sheet.index("## 9.")]
        self.assertLess(public.index('delete " --private"'), public.index("basic_auth"), "the public form is written before the password goes")


if __name__ == "__main__":
    unittest.main()
