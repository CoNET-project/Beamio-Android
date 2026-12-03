import hashlib
from io import BytesIO
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZIP_DEFLATED, ZipFile


ROOT = Path(__file__).resolve().parent
CHECKER = ROOT / "verify-android-formal-packaging-input.py"


def write_zip(destination, entries):
    with ZipFile(destination, "w", compression=ZIP_DEFLATED) as archive:
        for name, data in entries.items():
            archive.writestr(name, data)


def pwa_zip(html):
    buffer = BytesIO()
    write_zip(buffer, {"index.html": html, "update.json": b'{"ver":"0.53.75"}'})
    return buffer.getvalue()


class PackagingInputTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.approved = pwa_zip(b"approved")
        self.stale = pwa_zip(b"earlier")
        self.digest = hashlib.sha256(self.approved).hexdigest()
        self.compressed = self.root / "compressed" / "assets"
        self.compressed.mkdir(parents=True)
        self.bundle = self.root / "intermediary.aab"

    def check(self, mode, path, expected_exit, message):
        result = subprocess.run(
            [sys.executable, "-I", str(CHECKER), mode, str(path), "--sha256", self.digest],
            capture_output=True,
            text=True,
            check=False,
        )
        output = (result.stdout + result.stderr).strip()
        self.assertEqual(result.returncode, expected_exit, output)
        self.assertIn(message, output)
        print(f"{self._testMethodName}: RC={result.returncode} {output}")

    def legacy_asset_gate_passes(self):
        app = self.root / "app"
        merged = app / "src/main/assets/SilentPassUI.zip"
        merged.parent.mkdir(parents=True)
        merged.write_bytes(self.approved)
        result = subprocess.run(
            ["bash", str(ROOT / "verify-android-single-zip.sh"), "prebuild",
             "--app-dir", str(app), "--sha256", self.digest, "--ver", "0.53.75"],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("RESULT: PASS", result.stdout)
        print(f"{self._testMethodName}: baseline source asset gate RC=0 RESULT: PASS")

    def test_apk_consumes_approved_wrapper(self):
        write_zip(self.compressed / "SilentPassUI.zip.jar", {"assets/SilentPassUI.zip": self.approved})
        write_zip(self.compressed / "notice.txt.jar", {"assets/notice.txt": b"notice"})
        self.check("apk-compressed-assets", self.compressed.parent, 0, "PASS")

    def test_apk_rejects_stale_wrapper_with_matching_merged_zip(self):
        self.legacy_asset_gate_passes()
        write_zip(self.compressed / "SilentPassUI.zip.jar", {"assets/SilentPassUI.zip": self.stale})
        self.check("apk-compressed-assets", self.compressed.parent, 1, "does not match the locked SHA-256")

    def test_apk_rejects_extra_zip_under_another_extension(self):
        write_zip(self.compressed / "SilentPassUI.zip.jar", {"assets/SilentPassUI.zip": self.approved})
        write_zip(self.compressed / "backup.dat.jar", {"assets/backup.dat": self.stale})
        self.check("apk-compressed-assets", self.compressed.parent, 1, "expected exactly one PWA ZIP")

    def test_apk_rejects_missing_wrapper_or_incorrect_entry(self):
        self.check("apk-compressed-assets", self.compressed.parent, 1, "expected exactly one PWA ZIP")
        write_zip(self.compressed / "SilentPassUI.zip.jar", {"assets/wrong.zip": self.approved})
        self.check("apk-compressed-assets", self.compressed.parent, 1, "does not match its entry")

    def test_aab_consumes_approved_base_asset(self):
        write_zip(self.bundle, {"base/assets/SilentPassUI.zip": self.approved, "base/manifest/AndroidManifest.xml": b"manifest"})
        self.check("aab-intermediary", self.bundle, 0, "PASS")

    def test_aab_rejects_stale_intermediary_with_matching_merged_zip(self):
        self.legacy_asset_gate_passes()
        write_zip(self.bundle, {"base/assets/SilentPassUI.zip": self.stale})
        self.check("aab-intermediary", self.bundle, 1, "does not match the locked SHA-256")

    def test_aab_rejects_missing_input(self):
        self.check("aab-intermediary", self.bundle, 1, "REFUSED")

    def test_aab_rejects_wrong_module_or_additional_zip(self):
        write_zip(self.bundle, {"feature/assets/SilentPassUI.zip": self.approved})
        self.check("aab-intermediary", self.bundle, 1, "expected exactly one PWA ZIP")
        write_zip(self.bundle, {
            "base/assets/SilentPassUI.zip": self.approved,
            "feature/assets/backup.dat": self.stale,
        })
        self.check("aab-intermediary", self.bundle, 1, "expected exactly one PWA ZIP")


if __name__ == "__main__":
    unittest.main()
