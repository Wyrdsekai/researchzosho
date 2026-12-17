#!/usr/bin/env python3
"""Tests of write-notice: the key pair and its files, the signed message and what the program would refuse, the message taken down; that
openssl's forms are the standard's (RFC 8032's first test vector); and that its files and Java's agree both ways: a key and a notice made by
Java (testdata/notice-by-java, made once with the JDK's own Ed25519) read here, and signed again here to the same bytes. The Java side
(ProjectNoticeFormsTest) reads a key and a notice this tool made. Needs openssl 3.x on PATH.

    python3 scripts/site/test_write_notice.py
"""
import base64
import datetime
import importlib.machinery
import importlib.util
import io
import json
import os
import shutil
import stat
import tempfile
import unittest
from contextlib import redirect_stdout, redirect_stderr

HERE = os.path.dirname(os.path.abspath(__file__))
JAVA_MADE = os.path.join(HERE, "testdata", "notice-by-java")


def load(name):
    loader = importlib.machinery.SourceFileLoader(name.replace("-", "_"), os.path.join(HERE, name))
    module = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
    loader.exec_module(module)
    return module


wn = load("write-notice")
REAL_TODAY = wn.today


def run(args):
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err):
        code = wn.main(args)
    return code, out.getvalue() + err.getvalue()


JAVA_FILE = '''final class ProjectNotice {
    static final String PUBLIC_KEY = "PLACEHOLDER-NO-KEY-YET";
}
'''


class Base(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.d = self.dir.name
        self.java = os.path.join(self.d, "ProjectNotice.java")
        with open(self.java, "w", encoding="utf-8") as f:
            f.write(JAVA_FILE)
        self.key = os.path.join(self.d, "keys", "notice.key")
        os.makedirs(os.path.dirname(self.key))
        self.site = os.path.join(self.d, "site")
        wn.today = REAL_TODAY

    def tearDown(self):
        wn.today = REAL_TODAY
        self.dir.cleanup()

    def made_key(self):
        code, said = run(["key", self.key, "--java", self.java])
        self.assertEqual(0, code, said)
        return said

    def notice(self):
        with open(os.path.join(self.site, "v1", "notice"), "rb") as f:
            return f.read()

    def public(self):
        return base64.b64decode(wn.java_key(self.java))


class StandardFormsTest(unittest.TestCase):
    """openssl, by the forms this tool writes, signs as RFC 8032 says: its second test vector, the one-byte message 0x72 (openssl will not
    sign the first vector's empty message, which no notice is)."""

    def test_rfc8032_second_vector(self):
        seed = bytes.fromhex("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb")
        public = bytes.fromhex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        signature = bytes.fromhex("92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00")
        private_der = wn.PKCS8_HEAD + seed
        self.assertEqual(wn.X509_HEAD + public, wn.public_of(private_der), "the public half, in the 44-byte X.509 form Java reads")
        self.assertEqual(signature, wn.sign(private_der, b"\x72"), "the signature the standard gives")
        self.assertTrue(wn.verified(wn.X509_HEAD + public, b"\x72", signature))
        self.assertFalse(wn.verified(wn.X509_HEAD + public, b"\x73", signature), "another message does not pass")


class KeyTest(Base):
    def test_the_pair_is_made_once_the_private_key_is_never_shown_and_the_java_constant_takes_the_public_key(self):
        said = self.made_key()
        mode = stat.S_IMODE(os.stat(self.key).st_mode)
        self.assertEqual(0o600, mode, "the private key's file is its owner's alone")
        with open(self.key) as f:
            private_b64 = f.read().strip()
        der = base64.b64decode(private_b64)
        self.assertEqual(48, len(der))
        self.assertTrue(der.startswith(wn.PKCS8_HEAD), "PKCS#8, as Java's own encoding of an Ed25519 key")
        self.assertNotIn(private_b64, said, "never printed")
        self.assertNotIn(base64.b64encode(der[16:]).decode(), said, "nor its seed")
        carried = wn.java_key(self.java)
        self.assertIsNotNone(carried, "the Java constant holds the public key")
        self.assertEqual(wn.public_of(der), base64.b64decode(carried))
        self.assertIn(carried, said, "the public key is said")
        code, again = run(["key", self.key, "--java", self.java])
        self.assertEqual(1, code)
        self.assertIn("exists already", again)

    def test_the_private_key_is_never_made_inside_the_repository(self):
        inside = os.path.join(wn.REPO, "notice-test.key")
        code, said = run(["key", inside, "--java", self.java])
        self.assertEqual(1, code)
        self.assertIn("inside this repository", said)
        self.assertFalse(os.path.exists(inside))
        with open(self.java) as f:
            self.assertIn("PLACEHOLDER-NO-KEY-YET", f.read(), "nothing written into the Java file either")

    def test_a_java_file_without_exactly_one_constant_is_refused(self):
        with open(self.java, "w") as f:
            f.write(JAVA_FILE + JAVA_FILE)
        code, said = run(["key", self.key, "--java", self.java])
        self.assertEqual(1, code)
        self.assertIn("exactly one", said)

    def test_a_key_others_can_read_is_not_used(self):
        self.made_key()
        os.chmod(self.key, 0o644)
        code, said = run(["sign", self.site, "--key", self.key, "--id", "a", "--until", str(REAL_TODAY() + datetime.timedelta(days=5)),
                          "--text", "en=words", "--java", self.java])
        self.assertEqual(1, code)
        self.assertIn("chmod 600", said)

    def test_public_writes_the_same_key_into_another_programs_file(self):
        self.made_key()
        other = os.path.join(self.d, "Other.java")
        with open(other, "w") as f:
            f.write(JAVA_FILE)
        code, said = run(["public", self.key, "--java", other])
        self.assertEqual(0, code, said)
        self.assertEqual(wn.java_key(self.java), wn.java_key(other), "one key for both programs")


class SignTest(Base):
    def sign(self, *extra, until=30, program=None):
        args = ["sign", self.site, "--key", self.key, "--until", str(REAL_TODAY() + datetime.timedelta(days=until)), "--java", self.java]
        if program:
            args += ["--program", program]
        return run(args + list(extra))

    def test_the_message_is_signed_over_the_form_the_program_and_its_bytes_and_shown(self):
        self.made_key()
        code, said = self.sign("--id", "2026-12-a", "--text", "en=Please update once: researchzosho update now.", "--text", "ja=一度だけ更新してください。",
                               "--from", "0.8.8", "--to", "0.8.10", "--link", "https://researchzosho.org/#install")
        self.assertEqual(0, code, said)
        body = self.notice()
        self.assertLessEqual(len(body), wn.MOST_BYTES)
        outer = json.loads(body)
        self.assertEqual({"message", "signature"}, set(outer))
        message = base64.b64decode(outer["message"])
        m = json.loads(message)
        self.assertEqual({"id": "2026-12-a", "until": str(REAL_TODAY() + datetime.timedelta(days=30)), "from": "0.8.8", "to": "0.8.10",
                          "text": {"en": "Please update once: researchzosho update now.", "ja": "一度だけ更新してください。"},
                          "link": "https://researchzosho.org/#install"}, m)
        signature = base64.b64decode(outer["signature"])
        self.assertTrue(wn.verified(self.public(), b"notice-v1\nresearchzosho\n" + message, signature), "over the head and the message's exact bytes")
        self.assertFalse(wn.verified(self.public(), message, signature), "not over the message alone")
        self.assertIn("From the ResearchZosho project: Please update once: researchzosho update now. https://researchzosho.org/#install", said)
        code, shown = run(["show", self.site, "--java", self.java])
        self.assertEqual(0, code, shown)
        self.assertIn("From the ResearchZosho project: Please update once", shown)

    def test_what_the_program_would_refuse_is_refused_and_nothing_is_written(self):
        self.made_key()
        cases = [
            (["--id", "a", "--text", "ja=日本語だけ"], "en"),
            (["--id", "a", "--text", "en=" + "x" * 401], "401 characters"),
            (["--id", "Upper", "--text", "en=w"], "id must be"),
            (["--id", "a", "--text", "en=w", "--link", "https://example.org/"], "link must begin with https://researchzosho.org/"),
            (["--id", "a", "--text", "en=w", "--link", "https://researchzosho.org.example.org/"], "link must begin"),
            (["--id", "a", "--text", "en=w", "--link", "https://researchzosho.org/a b"], "characters of an address"),
            (["--id", "a", "--text", "en=w", "--from", "0.9.0", "--to", "0.8.0"], "no version would show it"),
            (["--id", "a", "--text", "en=w", "--from", "0.9"], "from must be a version"),
            (["--id", "a", "--text", "en=   "], "empty"),
            (["--id", "a", "--text", "en=w", "--text", "en=v"], "given twice"),
            (["--id", "a", "--text", "english=w", "--text", "en=v"], "not a language code"),
        ]
        for extra, why in cases:
            code, said = self.sign(*extra)
            self.assertEqual(1, code, extra)
            self.assertIn(why, said, extra)
        for until, why in ((-1, "is over"), (91, "91 days ahead")):
            code, said = self.sign("--id", "a", "--text", "en=w", until=until)
            self.assertEqual(1, code)
            self.assertIn(why, said)
        self.assertFalse(os.path.exists(os.path.join(self.site, "v1", "notice")), "nothing was written")
        code, said = self.sign("--id", "a", "--text", "en=" + "x" * 400, until=90)
        self.assertEqual(0, code, "400 characters and 90 days ahead are taken: " + said)

    def test_a_message_for_codezaiku_is_not_one_for_researchzosho(self):
        self.made_key()
        code, said = self.sign("--id", "cz", "--text", "en=w", "--link", "https://researchzosho.org/", program="codezaiku")
        self.assertEqual(1, code, "CodeZaiku's link is its own site")
        code, said = self.sign("--id", "cz", "--text", "en=w", "--link", "https://codezaiku.org/#install", program="codezaiku")
        self.assertEqual(0, code, said)
        self.assertIn("From the CodeZaiku project", said)
        m, why = wn.read_file(self.notice(), self.public(), "researchzosho", REAL_TODAY())
        self.assertIsNone(m)
        self.assertIn("does not pass", why)
        m, why = wn.read_file(self.notice(), self.public(), "codezaiku", REAL_TODAY())
        self.assertIsNotNone(m, why)

    def test_a_changed_byte_a_duplicated_key_and_trailing_words_read_as_no_message(self):
        self.made_key()
        self.assertEqual(0, self.sign("--id", "a", "--text", "en=words")[0])
        body = self.notice()
        outer = json.loads(body)
        message = bytearray(base64.b64decode(outer["message"]))
        message[message.index(b"words")] = ord("W")
        changed = json.dumps({"message": base64.b64encode(bytes(message)).decode(), "signature": outer["signature"]}).encode()
        self.assertIsNone(wn.read_file(changed, self.public(), "researchzosho", REAL_TODAY())[0], "a changed byte")
        self.assertIsNone(wn.read_file(body[:-2] + b',"message":"e30="}', self.public(), "researchzosho", REAL_TODAY())[0], "a duplicated key")
        self.assertIsNone(wn.read_file(body.strip() + b" {}", self.public(), "researchzosho", REAL_TODAY())[0], "anything after the object")
        self.assertIsNotNone(wn.read_file(body, self.public(), "researchzosho", REAL_TODAY())[0], "the control: the file as signed")
        self.assertIsNone(wn.read_file(body, None, "researchzosho", REAL_TODAY())[0], "a program with the placeholder shows nothing")

    def test_characters_that_are_not_shown_as_themselves_are_shown_as_their_codes(self):
        self.made_key()
        code, said = self.sign("--id", "a", "--text", "en=one\u001b[31mred‮two\U000E0041")
        self.assertEqual(0, code, said)
        self.assertIn("one\\u001B[31mred\\u202Etwo\\u{E0041}", said)
        self.assertIn("NOTE: the words hold characters", said)

    def test_down_takes_it_down(self):
        self.made_key()
        self.assertEqual(0, self.sign("--id", "a", "--text", "en=words")[0])
        code, said = run(["down", self.site])
        self.assertEqual(0, code, said)
        self.assertEqual(b"{}\n", self.notice())
        code, shown = run(["show", self.site, "--java", self.java])
        self.assertEqual(1, code)
        self.assertIn("holds no message", shown)


class JavaFormsTest(Base):
    """A key pair the JDK made and a notice it signed (testdata/notice-by-java): read here, and signed again here to the same bytes."""

    def test_javas_key_and_signature_agree_with_this_tools(self):
        private = os.path.join(self.d, "java.key")
        shutil.copy(os.path.join(JAVA_MADE, "private-key-for-tests-only"), private)
        os.chmod(private, 0o600)
        der = wn.read_private(private)
        with open(os.path.join(JAVA_MADE, "public")) as f:
            public = base64.b64decode(f.read().strip())
        self.assertEqual(public, wn.public_of(der), "Java's PKCS#8 file gives Java's X.509 public key")
        with open(os.path.join(JAVA_MADE, "notice"), "rb") as f:
            body = f.read()
        m, why = wn.read_file(body, public, "researchzosho", datetime.date(2027, 1, 1))
        self.assertIsNotNone(m, why)
        self.assertEqual("made-by-java", m["id"])
        outer = json.loads(body)
        message = base64.b64decode(outer["message"])
        self.assertEqual(base64.b64decode(outer["signature"]), wn.sign(der, wn.signed_bytes("researchzosho", message)),
                         "Ed25519 signs the same bytes to the same signature: Java's and openssl's are one")
        self.assertIsNone(wn.read_file(body, public, "researchzosho", datetime.date(2027, 2, 1))[0], "a day after until: nothing")
        self.assertIsNone(wn.read_file(body, public, "researchzosho", datetime.date(2026, 11, 1))[0], "more than 90 days before until: nothing")


if __name__ == "__main__":
    unittest.main()
