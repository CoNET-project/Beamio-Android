#!/usr/bin/env python3
"""Synthetic inputs only. No production approval records or PWA assets are read."""
import hashlib
import importlib.util
import io
import json
import pathlib
import re
import tempfile
import unittest
import zipfile

MODULE = pathlib.Path(__file__).with_name("voice-v4-formal-binding.py")
spec = importlib.util.spec_from_file_location("voice_v4_formal_binding", MODULE)
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)

LIST_ENTRIES = json.loads(MODULE.with_name("qa-identifier-list.json").read_text(encoding="utf-8"))["literal"]


def listed(classes, accept=lambda token: True):
    return [e["token"] for e in LIST_ENTRIES if e["class"].rsplit("-", 1)[-1] in classes and accept(e["token"])]


SDK_FLAG_KEY = listed(("SWITCH",), lambda t: t.startswith("chat_sdk_"))[0]
VERSION_MARKER = listed(("GATE",), lambda t: "-" in t and t.lower().startswith("qa"))[0]


def digest(data):
    return hashlib.sha256(data).hexdigest()


def fixture(new=True, capabilities=None):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as z:
        z.writestr("index.html", "<html></html>")
        z.writestr("update.json", '{"ver":"0.99.1"}')
        z.writestr("static/js/main.test.js", "test")
    zip_bytes = output.getvalue()
    manifest = {
        "status": "frozen", "not_frozen": False, "freeze_kind": "pm-delegated-freeze",
        "version": "0.99.1", "zip_name": "SilentPassUI-0.99.1.zip",
        "zip_sha256": digest(zip_bytes), "commit": "a" * 40,
        "main_bundle": "static/js/main.test.js", "file_count": 3, "void": [],
    }
    if new:
        manifest["schema"] = "beamio-pwa-freeze-v2"
        manifest["capabilities"] = [gate.V4_CAPABILITY] if capabilities is None else capabilities
    raw = json.dumps(manifest, separators=(",", ":")).encode()
    approval = {
        "result": "PASS", "scope": "shared-zip-formal-freeze", "shell": "android",
        "manifest_sha256": digest(raw), "zip_sha256": digest(zip_bytes),
        "version": "0.99.1", "approved_by": "conet-top-pm",
        "approval_txt_sha256": "b" * 64,
    }
    lock = {
        "classification": "delegated-freeze", "zip_sha256": digest(zip_bytes),
        "zip_ver": "0.99.1", "freeze_manifest_sha256": digest(raw),
        "freeze_ver": "0.99.1", "freeze_zip_sha256": digest(zip_bytes),
        "delegated_approval_txt_sha256": "b" * 64,
    }
    # The formal SDK lock omits chat_sdk_qa entirely.
    sdk = {"chat_sdk_version": "0.99.1",
           "chat_sdk_aar_sha256": "c" * 64,
           "chat_sdk_source_commit": "d" * 40, "chat_sdk_code_commit": "d" * 40}
    return [raw, approval, lock, zip_bytes, sdk, "c" * 64, set()]


class FormalBindingTest(unittest.TestCase):
    def decide(self, inputs):
        return gate.assess(*inputs)

    def test_new_approved_binding(self):
        self.assertEqual((gate.V4_CAPABILITY,), self.decide(fixture()).capabilities)

    def test_old_manifest_stays_empty(self):
        self.assertEqual((), self.decide(fixture(new=False)).capabilities)

    def test_new_empty_capabilities_stays_empty(self):
        self.assertEqual((), self.decide(fixture(capabilities=[])).capabilities)

    def test_old_manifest_with_capability_rejected(self):
        f = fixture(new=False)
        m = json.loads(f[0]); m["capabilities"] = [gate.V4_CAPABILITY]
        f[0] = json.dumps(m).encode()
        with self.assertRaises(gate.Refuse): self.decide(f)

    def test_unknown_schema_and_duplicate_key_rejected(self):
        for raw in (b'{"schema":"future"}', fixture()[0].replace(b'"schema":', b'"schema":"bad","schema":')):
            f = fixture(); f[0] = raw
            with self.assertRaises(gate.Refuse): self.decide(f)

    def test_no_approval_and_modified_manifest_rejected(self):
        f = fixture(); f[1] = None
        with self.assertRaises(gate.Refuse): self.decide(f)
        f = fixture(); m = json.loads(f[0]); m["capabilities"] = []
        f[0] = json.dumps(m).encode()
        with self.assertRaises(gate.Refuse): self.decide(f)

    def test_zip_and_lock_mismatch_rejected(self):
        f = fixture(); f[3] += b"other"
        with self.assertRaises(gate.Refuse): self.decide(f)
        f = fixture(); f[2]["freeze_manifest_sha256"] = "0" * 64
        with self.assertRaises(gate.Refuse): self.decide(f)

    def test_formal_refuses_every_test_input_and_sdk_flag(self):
        for name in sorted(gate.FORMAL_TEST_INPUTS):
            f = fixture(); f[6] = {name}
            with self.assertRaises(gate.Refuse): self.decide(f)
        f = fixture(); f[4][SDK_FLAG_KEY] = "true"
        with self.assertRaisesRegex(gate.Refuse, r"formal SDK lock missing or QA"): self.decide(f)

    def test_sdk_flag_false_also_refused(self):
        # L-SWITCH-10: key presence refuses, including chat_sdk_qa="false".
        f = fixture()
        self.assertNotIn(SDK_FLAG_KEY, f[4])
        f[4][SDK_FLAG_KEY] = "false"
        with self.assertRaisesRegex(gate.Refuse, r"formal SDK lock missing or QA"): self.decide(f)

    def test_every_listed_switch_and_gate_name_is_refused(self):
        for name in listed(("SWITCH", "GATE"), lambda t: re.fullmatch(r"[A-Za-z][A-Za-z0-9]*", t)):
            self.assertIn(name, gate.FORMAL_TEST_INPUTS)

    def test_aar_mismatch_rejected(self):
        # Must reach _same(aar…) after the formal SDK lock check (not short-circuited by chat_sdk_qa).
        f = fixture()
        self.assertNotIn(SDK_FLAG_KEY, f[4])
        f[5] = "0" * 64
        with self.assertRaisesRegex(gate.Refuse, r"resolved AAR SHA256 mismatch"): self.decide(f)

    def test_version_label_cannot_be_formal(self):
        # Fixture has no chat_sdk_qa key; refusal is the semver gate inside the same assess block.
        f = fixture()
        self.assertNotIn(SDK_FLAG_KEY, f[4])
        f[4]["chat_sdk_version"] = "0.99.1-" + VERSION_MARKER
        with self.assertRaisesRegex(gate.Refuse, r"formal SDK lock missing or QA"): self.decide(f)

    def test_legacy_manifest_refuses_every_test_input(self):
        # Test inputs are refused before any manifest format is read: a legacy manifest cannot let them through.
        with tempfile.TemporaryDirectory() as temp:
            app = pathlib.Path(temp, "app"); app.mkdir()
            (app / "pwa-freeze-manifest.json").write_bytes(fixture(new=False)[0])
            for name in sorted(gate.FORMAL_TEST_INPUTS):
                with self.assertRaises(gate.Refuse): gate.formal_cli(app, "/nonexistent", {name})

    def test_positive_result_is_not_cached_after_input_change(self):
        f = fixture()
        self.assertEqual((gate.V4_CAPABILITY,), self.decide(f).capabilities)
        f[2]["zip_sha256"] = "0" * 64
        with self.assertRaises(gate.Refuse): self.decide(f)

    def test_production_entry_never_accepts_fixture_as_approval(self):
        with tempfile.TemporaryDirectory() as temp:
            app = pathlib.Path(temp, "app"); app.mkdir()
            (app / "pwa-freeze-manifest.json").write_bytes(fixture(new=False)[0])
            self.assertEqual("NO_V4", gate.formal_cli(app, "/nonexistent", set()).status)
            (app / "pwa-freeze-manifest.json").write_bytes(fixture()[0])
            with self.assertRaises((OSError, gate.Refuse)):
                gate.formal_cli(app, "/nonexistent", set())


if __name__ == "__main__":
    unittest.main()
