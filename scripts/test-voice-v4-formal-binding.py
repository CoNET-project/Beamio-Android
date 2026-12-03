#!/usr/bin/env python3
"""Synthetic inputs only. No production approval records or PWA assets are read."""
import hashlib
import importlib.util
import io
import json
import pathlib
import tempfile
import unittest
import zipfile

MODULE = pathlib.Path(__file__).with_name("voice-v4-formal-binding.py")
spec = importlib.util.spec_from_file_location("voice_v4_formal_binding", MODULE)
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)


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
    sdk = {"chat_sdk_qa": "false", "chat_sdk_version": "0.99.1",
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

    def test_qa_local_repository_and_test_flags_rejected(self):
        for name in ("chatSdkLocalRepo", "pwaUnreleasedTest", "pwaQaManifest", "pwaFreezeManifest"):
            f = fixture(); f[6] = {name}
            with self.assertRaises(gate.Refuse): self.decide(f)
        f = fixture(); f[4]["chat_sdk_qa"] = "true"
        with self.assertRaises(gate.Refuse): self.decide(f)

    def test_aar_mismatch_rejected(self):
        f = fixture(); f[5] = "0" * 64
        with self.assertRaises(gate.Refuse): self.decide(f)

    def test_qa_version_cannot_be_relabelled_formal(self):
        f = fixture(); f[4]["chat_sdk_version"] = "0.99.1-v4-qa"
        with self.assertRaises(gate.Refuse): self.decide(f)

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
