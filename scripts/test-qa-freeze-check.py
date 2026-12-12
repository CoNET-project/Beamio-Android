#!/usr/bin/env python3
"""Negative controls for the detector exemption registry of the frozen-source checker.

Tree cases build a temporary tree and a temporary identifier list and run the checker as the gate does (tree mode,
--gate). The commit case builds a temporary git repository and runs --commit. Identifier tokens are read from the
shared list at run time, so this file carries none. Fixture paths are real detector scope names; fixture content is
synthetic.
"""
import hashlib
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

HERE = pathlib.Path(__file__).resolve().parent
CHECKER = next(p for p in HERE.glob("*freeze-check.py") if not p.name.startswith("test-"))
REAL_LIST = next(HERE.glob("*identifier-list.json"))
FIXTURE = "scripts/verify-android-ota-formal.sh"
OTHER_PATH = "scripts/other-detector.sh"
EXTRA_ID = "F-EXTRA-01"


def literal_field(pattern_id, field):
    for item in json.loads(REAL_LIST.read_text(encoding="utf-8"))["literal"]:
        if item["id"] == pattern_id:
            return item[field]
    raise KeyError(pattern_id)


def literal_token(pattern_id):
    return literal_field(pattern_id, "token")


def sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


def body_of(lines):
    return ("\n".join(lines) + "\n").encode("utf-8")


TOKEN = literal_token("L-SWITCH-18")
DETECTOR_LINES = ["# fixture detector", "echo " + TOKEN, "echo " + TOKEN]
PRODUCT_LINES = ["class Product {", "  val x = \"" + TOKEN + "\"", "}"]


def entry(line_no, pattern_id="L-SWITCH-18", match=TOKEN, count=1, reason="fixture registration"):
    return {"pattern": pattern_id, "line": line_no, "match": match, "count": count, "reason": reason}


def registered(pin, entries, path=FIXTURE):
    return {"path": path, "sha256": pin, "reason": "fixture detector", "entries": entries}


def real_list_data():
    return json.loads(REAL_LIST.read_text(encoding="utf-8"))


class Tree:
    def __init__(self, root):
        self.root = pathlib.Path(root)
        self.tree = self.root / "tree"
        self.list_path = self.root / "list.json"
        self.out = self.root / "report.json"

    def write_file(self, rel, data):
        path = self.tree / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)

    def write_block(self, block, extra_literal=None):
        data = real_list_data()
        if extra_literal is not None:
            data["literal"].append({"id": EXTRA_ID, "class": literal_field("L-NAME-01", "class"),
                                    "token": extra_literal})
        data["detector_exemptions"] = block
        self.list_path.write_text(json.dumps(data), encoding="utf-8")

    def write_list(self, files, scope=None, extra_literal=None):
        self.write_block({"policy": "fixture", "scope": scope if scope is not None else [FIXTURE], "files": files},
                         extra_literal=extra_literal)

    def run(self):
        proc = subprocess.run([sys.executable, "-I", str(CHECKER), "--tree", str(self.tree),
                               "--list", str(self.list_path), "--out", str(self.out), "--gate"],
                              capture_output=True, text=True)
        report = json.loads(self.out.read_text(encoding="utf-8")) if self.out.exists() else None
        return proc.returncode, proc.stdout + proc.stderr, report


def git(repo, *args):
    subprocess.run(["git", "-C", str(repo), "-c", "user.name=fixture", "-c", "user.email=fixture@example.invalid",
                    *args], check=True, capture_output=True, text=True)


def run_commit(repo, out, extra=()):
    proc = subprocess.run([sys.executable, "-I", str(CHECKER), "--repo", str(repo), "--commit", "HEAD",
                           "--out", str(out), "--gate", *extra], capture_output=True, text=True)
    report = json.loads(out.read_text(encoding="utf-8")) if out.exists() else None
    return proc.returncode, proc.stdout + proc.stderr, report


class DetectorRegistryControls(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.tree = Tree(self.root)
        self.tree.tree.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        self._tmp.cleanup()

    def fixture(self, lines):
        body = body_of(lines)
        self.tree.write_file(FIXTURE, body)
        return sha256_hex(body)

    def status(self, report, path=FIXTURE):
        return [s["status"] for s in report["detector_exemptions"]["status"] if s["path"] == path]

    def test_registered_detector_with_matching_pin_and_counts_is_exempt(self):
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2), entry(3)])])
        rc, text, report = self.tree.run()
        self.assertEqual(0, rc, text)
        self.assertEqual(0, report["gated_total"], text)
        self.assertEqual(["EXEMPT"], self.status(report))
        self.assertEqual(2, report["detector_exemptions"]["exempt_spans"])

    def test_script_changed_into_product_code_loses_its_exemption_and_keeps_hits_gated(self):
        original = sha256_hex(body_of(DETECTOR_LINES))
        self.fixture(PRODUCT_LINES)
        self.tree.write_list([registered(original, [entry(2), entry(3)])])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["INVALID-SHA"], self.status(report))
        self.assertEqual(0, report["detector_exemptions"]["exempt_spans"])
        self.assertTrue(any("L-SWITCH-18" in hit["ids"] for hit in report["gated_hits"]), text)
        self.assertTrue(any(hit["category"] == "DETECTOR-REGISTRY" for hit in report["gated_hits"]), text)

    def test_one_extra_hit_fails_even_with_matching_pin(self):
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2), entry(3)])], extra_literal="# fixture")
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["MISMATCH"], self.status(report))
        self.assertTrue(any(EXTRA_ID in hit["ids"] for hit in report["gated_hits"]), text)

    def test_second_occurrence_on_a_registered_line_fails(self):
        pin = self.fixture(["# fixture detector", "echo " + TOKEN + " " + TOKEN, "echo " + TOKEN])
        self.tree.write_list([registered(pin, [entry(2, count=1), entry(3)])])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["MISMATCH"], self.status(report))

    def test_registered_count_above_actual_fails_as_missing_hit(self):
        pin = self.fixture(["# fixture detector", "echo " + TOKEN, "echo " + TOKEN])
        self.tree.write_list([registered(pin, [entry(2, count=2), entry(3)])])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertTrue(any("registered hit missing" in hit["text"] for hit in report["gated_hits"]), text)

    def test_moved_hit_with_unchanged_total_fails(self):
        pin = self.fixture(["# fixture detector", "echo " + TOKEN, "# moved", "echo " + TOKEN])
        self.tree.write_list([registered(pin, [entry(2), entry(3)])])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["MISMATCH"], self.status(report))

    def test_registered_hit_missing_fails(self):
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2), entry(3), entry(4)])])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["MISMATCH"], self.status(report))
        self.assertTrue(any("registered hit missing" in hit["text"] for hit in report["gated_hits"]), text)

    def test_registered_file_absent_from_source_fails(self):
        self.tree.write_file("scripts/unrelated.txt", b"nothing\n")
        self.tree.write_list([registered(sha256_hex(body_of(DETECTOR_LINES)), [entry(2), entry(3)])])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["ABSENT"], self.status(report))
        self.assertTrue(any("absent" in hit["text"] for hit in report["gated_hits"]), text)

    def test_file_outside_detector_scope_is_a_tool_error(self):
        pin = sha256_hex(body_of(DETECTOR_LINES))
        self.tree.write_list([registered(pin, [entry(2), entry(3)], path=OTHER_PATH)])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("outside the detector scope", text)

    def test_scope_entry_outside_policy_a_allowlist_is_refused(self):
        # Product main sources are not Policy A exemptable (decision record).
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2), entry(3)])],
                             scope=[FIXTURE, "app/src/main/java/com/beamio/app/Product.kt"])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("Policy A allowlist", text)

    def test_subdirectory_scope_entry_outside_allowlist_is_refused(self):
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2), entry(3)])], scope=["scripts/sub/x.sh"])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("Policy A allowlist", text)

    def test_scope_entry_not_in_checker_constant_is_refused(self):
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2), entry(3)])], scope=[FIXTURE, "scripts/new-tool.py"])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("Policy A allowlist", text)

    def test_registration_without_entry_reason_or_valid_pin_is_refused(self):
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2, reason=" "), entry(3)])])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("lacks a reason", text)
        self.tree.write_list([registered("not-a-sha", [entry(2), entry(3)])])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("valid sha256 pin", text)

    def test_blank_file_reason_is_refused(self):
        pin = self.fixture(DETECTOR_LINES)
        item = registered(pin, [entry(2), entry(3)])
        item["reason"] = ""
        self.tree.write_list([item])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("lacks a file reason", text)

    def test_duplicate_key_and_duplicate_file_are_refused(self):
        pin = self.fixture(DETECTOR_LINES)
        self.tree.write_list([registered(pin, [entry(2), entry(2)])])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("duplicate detector exemption key", text)
        self.tree.write_list([registered(pin, [entry(2), entry(3)]), registered(pin, [entry(2), entry(3)])])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("duplicate detector exemption file", text)

    def test_bad_count_and_unknown_pattern_are_refused(self):
        pin = self.fixture(DETECTOR_LINES)
        for bad in (entry(2, count=0), entry(2, count="1")):
            self.tree.write_list([registered(pin, [bad, entry(3)])])
            rc, text, _report = self.tree.run()
            self.assertEqual(2, rc, text)
            self.assertIn("bad count", text)
        self.tree.write_list([registered(pin, [entry(2, pattern_id="L-NOPE-99"), entry(3)])])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("unknown pattern", text)

    def test_malformed_shapes_are_tool_errors_not_crashes(self):
        pin = self.fixture(DETECTOR_LINES)
        malformed = {
            "block-is-string": "not an object",
            "files-is-dict": {"scope": [FIXTURE], "files": {"a": 1}},
            "files-of-strings": {"scope": [FIXTURE], "files": ["x"]},
            "path-is-list": {"scope": [FIXTURE], "files": [{"path": [FIXTURE], "sha256": pin, "reason": "r",
                                                            "entries": []}]},
            "entries-is-null": {"scope": [FIXTURE], "files": [{"path": FIXTURE, "sha256": pin, "reason": "r",
                                                               "entries": None}]},
            "entries-is-string": {"scope": [FIXTURE], "files": [{"path": FIXTURE, "sha256": pin, "reason": "r",
                                                                 "entries": "x"}]},
            "entry-is-string": {"scope": [FIXTURE], "files": [{"path": FIXTURE, "sha256": pin, "reason": "r",
                                                               "entries": ["x"]}]},
        }
        for name, block in malformed.items():
            with self.subTest(name):
                self.tree.write_block(block)
                rc, text, _report = self.tree.run()
                self.assertEqual(2, rc, text)


class CommitBinding(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def test_commit_mode_uses_the_committed_list_and_refuses_a_different_one(self):
        repo = self.root / "repo"
        (repo / "scripts").mkdir(parents=True)
        git(repo, "init", "-q")
        body = body_of(DETECTOR_LINES)
        (repo / FIXTURE).write_bytes(body)
        committed = real_list_data()
        committed["detector_exemptions"] = {"policy": "fixture", "scope": [FIXTURE], "files": [
            registered(sha256_hex(body), [entry(2), entry(3)])]}
        list_path = repo / "scripts" / REAL_LIST.name
        list_path.write_text(json.dumps(committed), encoding="utf-8")
        (repo / "scripts" / "detector-pins.sha256").write_text(
            "%s  identifier-registry\n" % sha256_hex(list_path.read_bytes()), encoding="utf-8")
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", "fixture")
        out = self.root / "report.json"

        rc, text, report = run_commit(repo, out)
        self.assertEqual(0, rc, text)
        self.assertEqual(0, report["gated_total"], text)

        stripped = real_list_data()
        stripped["detector_exemptions"] = {"policy": "fixture", "scope": [FIXTURE], "files": []}
        list_path.write_text(json.dumps(stripped), encoding="utf-8")
        rc, text, report = run_commit(repo, out)
        self.assertEqual(0, rc, text)
        self.assertEqual(0, report["gated_total"], text)

        rc, text, _report = run_commit(repo, out, ["--list", str(list_path)])
        self.assertEqual(2, rc, text)
        self.assertIn("differs from the identifier list committed", text)


CHECKER_PATH = "scripts/" + CHECKER.name
LIST_PATH = "scripts/" + REAL_LIST.name
PIN_FILE = "scripts/detector-pins.sha256"
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
PROBE_TOKEN = literal_token("L-CODE-01")
PROBE_LINES = ["class Probe {", "  val x = \"" + PROBE_TOKEN + "\"", "}"]


class NulAndPinControls(unittest.TestCase):
    """I-2: a NUL byte never skips a text file; self-exemptions need a sha256 pin (negative controls)."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.tree = Tree(self.root)
        self.tree.tree.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        self._tmp.cleanup()

    def write_pins(self, lines):
        self.tree.write_file(PIN_FILE, ("\n".join(lines) + "\n").encode("utf-8"))

    def statuses(self, report, pin_id):
        return [s["status"] for s in report["self_pins"]["status"] if s["id"] == pin_id]

    def test_nul_byte_text_file_with_identifier_is_scanned_not_skipped(self):
        self.tree.write_file("app/src/main/java/Probe.kt", b"\x00" + body_of(PROBE_LINES))
        self.tree.write_list([])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual([], report["binary_blobs"])
        probe_hits = [h for h in report["gated_hits"] if h["path"] == "app/src/main/java/Probe.kt"]
        self.assertTrue(any("L-CODE-01" in h["ids"] for h in probe_hits), text)
        nul = [h for h in report["gated_hits"] if h["class"] == "NUL-BYTE"]
        self.assertEqual(["app/src/main/java/Probe.kt"], [h["path"] for h in nul], text)

    def test_png_signature_with_nul_is_a_registered_binary_blob(self):
        body = PNG_SIGNATURE + b"\x00\x00\x00\rIHDR\x00" + body_of(PROBE_LINES)
        self.tree.write_file("app/src/main/res/probe.png", body)
        self.tree.write_list([])
        rc, text, report = self.tree.run()
        self.assertEqual(0, rc, text)
        self.assertEqual(["app/src/main/res/probe.png"], [b["path"] for b in report["binary_blobs"]])
        self.assertEqual(0, report["gated_total"], text)

    def test_nul_in_file_with_binary_extension_but_no_signature_is_scanned(self):
        self.tree.write_file("app/src/main/res/fake.png", b"\x00" + body_of(PROBE_LINES))
        self.tree.write_list([])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual([], report["binary_blobs"])
        self.assertTrue(any(h["class"] == "NUL-BYTE" and h["path"] == "app/src/main/res/fake.png"
                            for h in report["gated_hits"]), text)
        self.assertTrue(any("L-CODE-01" in h["ids"] for h in report["gated_hits"]), text)

    def test_checker_with_matching_pin_is_exempt(self):
        checker_bytes = CHECKER.read_bytes()
        self.tree.write_file(CHECKER_PATH, checker_bytes)
        self.write_pins(["%s  freeze-checker" % sha256_hex(checker_bytes)])
        self.tree.write_list([])
        rc, text, report = self.tree.run()
        self.assertEqual(0, rc, text)
        self.assertEqual(["EXEMPT"], self.statuses(report, "freeze-checker"), text)
        self.assertEqual(0, report["gated_total"], text)

    def test_checker_edited_loses_its_pin_and_its_hits_stay_gated(self):
        original = CHECKER.read_bytes()
        self.tree.write_file(CHECKER_PATH, original + b"\n# edited after pinning\n")
        self.write_pins(["%s  freeze-checker" % sha256_hex(original)])
        self.tree.write_list([])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["INVALID-SHA"], self.statuses(report, "freeze-checker"), text)
        self.assertTrue(any(h["class"] == "REGISTRY" and "self-exemption invalid" in h["text"]
                            for h in report["gated_hits"]), text)
        self.assertTrue(any(h["path"] == CHECKER_PATH for h in report["gated_hits"]), text)

    def test_present_checker_without_a_pin_is_gated(self):
        self.tree.write_file(CHECKER_PATH, CHECKER.read_bytes())
        self.tree.write_list([])
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["NO-PIN"], self.statuses(report, "freeze-checker"), text)
        self.assertTrue(any(h["class"] == "REGISTRY" and "no sha256 pin recorded" in h["text"]
                            for h in report["gated_hits"]), text)

    def test_identifier_list_copy_must_be_the_list_in_use(self):
        copy = REAL_LIST.read_bytes()
        self.tree.write_file(LIST_PATH, copy)
        self.write_pins(["%s  identifier-registry" % sha256_hex(copy)])
        self.tree.write_list([])  # the list in use is a different file outside the tree
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["LIST-IN-USE-DIFFERS"], self.statuses(report, "identifier-registry"), text)

    def test_malformed_pin_line_is_a_tool_error(self):
        self.write_pins(["not-a-sha256  freeze-checker"])
        self.tree.write_list([])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("is not '<sha256> <id>'", text)

    def test_unknown_and_duplicate_pin_ids_are_tool_errors(self):
        self.write_pins(["%s  other-id" % ("a" * 64)])
        self.tree.write_list([])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("unknown pin id", text)
        self.write_pins(["%s  freeze-checker" % ("a" * 64), "%s  freeze-checker" % ("b" * 64)])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("more than once", text)

    def test_removed_prep_script_is_no_longer_a_registrable_detector(self):
        prep = "scripts/prepare-voice-v4-local-sdk.py"
        self.tree.write_list([registered("0" * 64, [entry(2)], path=prep)], scope=[prep])
        rc, text, _report = self.tree.run()
        self.assertEqual(2, rc, text)
        self.assertIn("Policy A allowlist", text)


class R02Controls(unittest.TestCase):
    """R-GENERIC-02 (list r5): an inner word still hits before a capitalised word; an all-caps run does not."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.tree = Tree(self.root)
        self.tree.tree.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        self._tmp.cleanup()

    def test_camel_case_inner_word_still_hits_and_all_caps_run_does_not(self):
        inner = "".join(["Q", "A"])  # spelled in pieces so this file carries no such standalone token
        probe = "app/src/main/java/Probe2.kt"
        self.tree.write_file(probe, body_of([
            "val a = \"" + literal_token("L-SWITCH-01") + "\"",
            "val b = \"" + literal_token("L-SWITCH-12") + "\"",
            "val c = \"CashTrees" + inner + "WriteGuard\"",
        ]))
        self.tree.write_file("app/src/main/java/Probe3.kt", body_of(["val d = \"k" + inner + "AIP\""]))
        self.tree.write_list([])
        rc, text, report = self.tree.run()
        hit_lines = {h["line"] for h in report["gated_hits"] if h["path"] == probe and "R-GENERIC-02" in h["ids"]}
        self.assertEqual({1, 2, 3}, hit_lines, text)
        self.assertFalse(any("R-GENERIC-02" in h["ids"] for h in report["gated_hits"]
                             if h["path"] == "app/src/main/java/Probe3.kt"), text)


CAPABILITY_PATH = "app/src/test/resources/voice-v4/vectors/hello/capability.json"


class CapabilitySegmentControls(unittest.TestCase):
    """The shared capability vector is exempt only per registered hit; a changed byte in it fails the gate."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.tree = Tree(self.root)
        self.tree.tree.mkdir(parents=True, exist_ok=True)
        self.real = (HERE.parent / CAPABILITY_PATH).read_bytes()
        self.item = next(f for f in real_list_data()["detector_exemptions"]["files"] if f["path"] == CAPABILITY_PATH)

    def tearDown(self):
        self._tmp.cleanup()

    def statuses(self, report):
        return [s["status"] for s in report["detector_exemptions"]["status"] if s["path"] == CAPABILITY_PATH]

    def test_registered_hits_of_the_vector_are_exempt_when_unchanged(self):
        self.tree.write_file(CAPABILITY_PATH, self.real)
        self.tree.write_block({"policy": "fixture", "scope": [CAPABILITY_PATH], "files": [self.item]})
        rc, text, report = self.tree.run()
        self.assertEqual(0, rc, text)
        self.assertEqual(0, report["gated_total"], text)
        self.assertEqual(["EXEMPT"], self.statuses(report), text)

    def test_changed_byte_in_a_registered_segment_fails_the_gate(self):
        lines = self.real.split(b"\n")
        hits = [index for index, line in enumerate(lines) if b"0.2.3-" in line]
        self.assertEqual(1, len(hits), "capability.json: expected exactly one line containing 0.2.3-, found %d" % len(hits))
        index = hits[0]
        lines[index] = lines[index].replace(b"0.2.3-", b"0.2.4-", 1)
        self.tree.write_file(CAPABILITY_PATH, b"\n".join(lines))
        self.tree.write_block({"policy": "fixture", "scope": [CAPABILITY_PATH], "files": [self.item]})
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual(["INVALID-SHA"], self.statuses(report), text)
        self.assertTrue(any(h["path"] == CAPABILITY_PATH for h in report["gated_hits"]), text)


def registered_match(pattern_id):
    for item in real_list_data()["detector_exemptions"]["files"]:
        for entry_item in item["entries"]:
            if entry_item["pattern"] == pattern_id:
                return entry_item["match"]
    raise KeyError(pattern_id)


class TestSeamControls(unittest.TestCase):
    """Test seams are gated in product and test code and not in docs. Every sample is read from the identifier list at runtime."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tree = Tree(self._tmp.name)
        self.tree.tree.mkdir(parents=True, exist_ok=True)
        self.tree.write_list([])
        self.for_seam = registered_match("R-TSEAM-01")
        self.hook_seam = registered_match("R-TSEAM-03")
        self.visible_seam = literal_token("L-TSEAM-02")

    def tearDown(self):
        self._tmp.cleanup()

    def scan(self, rel, text):
        self.tree.write_file(rel, text.encode("utf-8"))
        return self.tree.run()

    def test_c1_product_for_seam_name_is_gated(self):
        rc, text, report = self.scan("app/src/main/java/com/beamio/app/ZcSeam1.kt",
                                     "class Zc1 { val s = \"%s\" }\n" % self.for_seam)
        self.assertEqual(1, rc, text)
        self.assertEqual(1, report["gated_total"], text)

    def test_c2_visible_seam_annotation_is_gated(self):
        rc, text, report = self.scan("app/src/main/java/com/beamio/app/ZcSeam2.kt",
                                     "@%s\nclass Zc2\n" % self.visible_seam)
        self.assertEqual(1, rc, text)
        self.assertEqual(1, report["gated_total"], text)

    def test_c3_hook_seam_names_are_gated_twice(self):
        rc, text, report = self.scan("app/src/main/java/com/beamio/app/ZcSeam3.kt",
                                     "class Zc3%s\nval %sHooks = 1\n" % (self.hook_seam, "test"))
        self.assertEqual(1, rc, text)
        self.assertEqual(2, report["gated_total"], text)

    def test_c4_near_miss_name_is_not_gated(self):
        rc, text, report = self.scan("app/src/main/java/com/beamio/app/ZcSeam4.kt",
                                     "fun resetFor%s() {}\n" % "Testing")
        self.assertEqual(0, rc, text)
        self.assertEqual(0, report["gated_total"], text)

    def test_c5_test_code_for_seam_name_is_gated_when_unregistered(self):
        rc, text, report = self.scan("app/src/test/java/com/beamio/app/ZcSeam5Test.kt",
                                     "class Zc5 { val s = \"%s\" }\n" % self.for_seam)
        self.assertEqual(1, rc, text)
        self.assertEqual(1, report["gated_total"], text)

    def test_c6_docs_are_not_gated(self):
        rc, text, report = self.scan("docs/zc6.md", "seam name in a note: %s\n" % self.for_seam)
        self.assertEqual(0, rc, text)
        self.assertEqual(0, report["gated_total"], text)

    def test_c7_clean_product_code_is_not_gated(self):
        rc, text, report = self.scan("app/src/main/java/com/beamio/app/ZcSeam7.kt", "class Zc7 { val ok = 1 }\n")
        self.assertEqual(0, rc, text)
        self.assertEqual(0, report["gated_total"], text)


JNILIBS_PIN_FILE = "native/opus/expected-libbeamio-opus.sha256"
ELF_SO_PATH = "app/src/main/jniLibs/arm64-v8a/libbeamio_opus.so"
# Minimal ELF with NULs so the binary branch is taken (not a runnable object).
ELF_SO_BODY = b"\x7fELF\x00\x01\x02\x03" + b"\x00" * 32 + b"clean-fixture"


class ElfSoControls(unittest.TestCase):
    """Pinned jniLibs ELF .so skips text scan; unregistered or mismatched ELF fails gated."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.tree = Tree(self.root)
        self.tree.tree.mkdir(parents=True, exist_ok=True)
        self.tree.write_list([])

    def tearDown(self):
        self._tmp.cleanup()

    def write_pin(self, path, body):
        line = "%s  %s\n" % (sha256_hex(body), path)
        self.tree.write_file(JNILIBS_PIN_FILE, line.encode("utf-8"))

    def test_pinned_jnilibs_elf_so_is_skipped_as_binary(self):
        self.write_pin(ELF_SO_PATH, ELF_SO_BODY)
        self.tree.write_file(ELF_SO_PATH, ELF_SO_BODY)
        rc, text, report = self.tree.run()
        self.assertEqual(0, rc, text)
        self.assertEqual([ELF_SO_PATH], [b["path"] for b in report["binary_blobs"]], text)
        self.assertEqual(0, report["gated_total"], text)
        self.assertFalse(any(h["class"] in ("UNREGISTERED-ELF", "ELF-PIN-MISMATCH", "NUL-BYTE")
                             for h in report["gated_hits"]), text)

    def test_unregistered_elf_so_fails_without_text_scan(self):
        self.tree.write_file(ELF_SO_PATH, ELF_SO_BODY)
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual([], report["binary_blobs"], text)
        hits = [h for h in report["gated_hits"] if h["path"] == ELF_SO_PATH]
        self.assertEqual(1, len(hits), text)
        self.assertEqual("UNREGISTERED-ELF", hits[0]["class"], text)

    def test_mismatched_jnilibs_elf_so_pin_fails(self):
        self.write_pin(ELF_SO_PATH, ELF_SO_BODY)
        altered = ELF_SO_BODY[:-1] + b"X"
        self.tree.write_file(ELF_SO_PATH, altered)
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        self.assertEqual([], report["binary_blobs"], text)
        hits = [h for h in report["gated_hits"] if h["path"] == ELF_SO_PATH]
        self.assertEqual(1, len(hits), text)
        self.assertEqual("ELF-PIN-MISMATCH", hits[0]["class"], text)

    def test_elf_so_outside_jnilibs_is_unregistered(self):
        outsider = "app/src/main/cpp/libbeamio_opus.so"
        self.write_pin(ELF_SO_PATH, ELF_SO_BODY)
        self.tree.write_file(outsider, ELF_SO_BODY)
        rc, text, report = self.tree.run()
        self.assertEqual(1, rc, text)
        hits = [h for h in report["gated_hits"] if h["path"] == outsider]
        self.assertEqual(1, len(hits), text)
        self.assertEqual("UNREGISTERED-ELF", hits[0]["class"], text)


if __name__ == "__main__":
    unittest.main()
