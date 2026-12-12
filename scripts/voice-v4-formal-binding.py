#!/usr/bin/env python3
"""Android formal PWA capability binding. The CLI has no approval or fixture override.

The shared freeze verifier is the authority. Its current version rejects the v2
manifest, so a v2 capability cannot enter a formal artifact until that separately
reviewed verifier is updated and pinned by the shared gate owner.
"""
import argparse
import hashlib
import io
import json
import pathlib
import re
import subprocess
import sys
import zipfile

V4_CAPABILITY = "voice.v4.native-answer-generation"
NEW_SCHEMA = "beamio-pwa-freeze-v2"
OLD_KEYS = {"status", "not_frozen", "freeze_kind", "version", "zip_name",
            "zip_sha256", "commit", "main_bundle", "file_count", "void"}
NEW_KEYS = OLD_KEYS | {"schema", "capabilities"}
SHA = re.compile(r"^[0-9a-f]{64}$")
VER = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$")
CAP = re.compile(r"^[a-z0-9][a-z0-9.-]{0,63}$")
NON_LISTED_TEST_INPUTS = frozenset({
    "pwaFreezeManifest", "chatSdkLocalRepo", "otaManifestUrl", "remotePwaUpdate",
    "pwaApprovedVer", "pwaApprovedSha", "pwaApproval",
})
CAMEL_NAME = re.compile(r"[A-Za-z][A-Za-z0-9]*")


def _listed_test_inputs():
    """Camel-case SWITCH and GATE names of the shared identifier list (scripts/qa-identifier-list.json)."""
    path = pathlib.Path(__file__).with_name("qa-identifier-list.json")
    with open(path, encoding="utf-8") as fh:
        entries = json.load(fh)["literal"]
    return frozenset(e["token"] for e in entries
                     if e["class"].rsplit("-", 1)[-1] in ("SWITCH", "GATE") and CAMEL_NAME.fullmatch(e["token"]))


FORMAL_TEST_INPUTS = _listed_test_inputs() | NON_LISTED_TEST_INPUTS


class Refuse(ValueError):
    pass


class Binding:
    def __init__(self, capabilities, manifest_sha256, zip_sha256, status="PASS"):
        self.capabilities = tuple(capabilities)
        self.manifest_sha256 = manifest_sha256
        self.zip_sha256 = zip_sha256
        self.status = status


def digest(data):
    return hashlib.sha256(data).hexdigest()


def _unique(pairs):
    out = {}
    for key, value in pairs:
        if key in out:
            raise Refuse("duplicate JSON key: " + key)
        out[key] = value
    return out


def strict_json(raw, label):
    try:
        value = json.loads(raw, object_pairs_hook=_unique)
    except (ValueError, UnicodeError) as exc:
        raise Refuse(f"{label}: invalid JSON: {exc}") from exc
    if not isinstance(value, dict):
        raise Refuse(f"{label}: expected object")
    return value


def parse_manifest(raw):
    manifest = strict_json(raw, "freeze manifest")
    keys = set(manifest)
    if "schema" not in manifest:
        if keys != OLD_KEYS:
            raise Refuse("legacy freeze manifest has non-legacy fields")
        capabilities = ()
    elif manifest["schema"] == NEW_SCHEMA and keys == NEW_KEYS:
        values = manifest["capabilities"]
        if not isinstance(values, list) or len(values) > 32 or any(
            not isinstance(v, str) or CAP.fullmatch(v) is None or v != V4_CAPABILITY for v in values
        ) or len(set(values)) != len(values):
            raise Refuse("v2 capabilities must be a bounded array of unique names")
        capabilities = tuple(values)
    else:
        raise Refuse("unknown or malformed freeze manifest schema")
    if (manifest["status"] != "frozen" or manifest["not_frozen"] is not False or
            manifest["freeze_kind"] != "pm-delegated-freeze" or
            not isinstance(manifest["version"], str) or not VER.fullmatch(manifest["version"]) or
            manifest["zip_name"] != "SilentPassUI-" + manifest["version"] + ".zip" or
            not isinstance(manifest["zip_sha256"], str) or not SHA.fullmatch(manifest["zip_sha256"]) or
            not isinstance(manifest["commit"], str) or not re.fullmatch(r"[0-9a-f]{40}", manifest["commit"]) or
            not isinstance(manifest["main_bundle"], str) or
            not re.fullmatch(r"static/js/main\.[A-Za-z0-9]+\.js", manifest["main_bundle"]) or
            not isinstance(manifest["file_count"], int) or isinstance(manifest["file_count"], bool) or
            manifest["file_count"] < 1 or
            not isinstance(manifest["void"], list) or any(not isinstance(v, str) or not SHA.fullmatch(v) for v in manifest["void"])):
        raise Refuse("invalid freeze manifest fields")
    return manifest, capabilities


def _same(actual, expected, label):
    if actual != expected:
        raise Refuse(label + " mismatch")


def _check_zip(zip_bytes, manifest):
    try:
        with zipfile.ZipFile(io.BytesIO(zip_bytes)) as z:
            all_names = z.namelist()
            names = [i.filename for i in z.infolist() if not i.is_dir()]
            if len(all_names) != len(set(all_names)) or len(names) != manifest["file_count"]:
                raise Refuse("ZIP duplicate entries or file count mismatch")
            if ("index.html" not in names or "update.json" not in names or
                    manifest["main_bundle"] not in names or
                    any(n.startswith("/") or ".." in pathlib.PurePosixPath(n).parts or
                        n.lower().endswith(".zip") for n in names)):
                raise Refuse("ZIP structure is not a single embedded PWA")
            update = strict_json(z.read("update.json"), "ZIP update.json")
            _same(update.get("ver"), manifest["version"], "ZIP version")
    except (OSError, zipfile.BadZipFile, KeyError) as exc:
        raise Refuse(f"unreadable ZIP: {exc}") from exc


def assess(manifest_bytes, approval, lock, zip_bytes, sdk_lock, aar_sha256, test_inputs):
    """Pure decision. `approval` is injectable only here; the CLI obtains it from the pinned verifier."""
    forbidden = FORMAL_TEST_INPUTS.intersection(test_inputs)
    if forbidden:
        raise Refuse("formal variant has test input: " + ",".join(sorted(forbidden)))
    manifest, capabilities = parse_manifest(manifest_bytes)
    msha, zsha = digest(manifest_bytes), digest(zip_bytes)
    if not isinstance(approval, dict) or any(approval.get(k) != v for k, v in {
        "result": "PASS", "scope": "shared-zip-formal-freeze", "shell": "android",
        "manifest_sha256": msha, "zip_sha256": zsha,
        "version": manifest["version"], "approved_by": "conet-top-pm",
    }.items()):
        raise Refuse("trusted delegated approval does not bind full manifest and ZIP")
    approval_sha = approval.get("approval_txt_sha256")
    if not isinstance(approval_sha, str) or not SHA.fullmatch(approval_sha):
        raise Refuse("approval digest absent or invalid")
    for field, expected in {
        "classification": "delegated-freeze", "zip_sha256": zsha,
        "zip_ver": manifest["version"], "freeze_manifest_sha256": msha,
        "freeze_ver": manifest["version"], "freeze_zip_sha256": zsha,
        "delegated_approval_txt_sha256": approval_sha,
    }.items():
        _same(lock.get(field), expected, "PWA lock " + field)
    _same(manifest["zip_sha256"], zsha, "manifest ZIP SHA256")
    if zsha in manifest["void"]:
        raise Refuse("ZIP is void")
    _check_zip(zip_bytes, manifest)
    # L-SWITCH-10: refuse whenever the cancelled non-formal lock key is present (any value).
    # Formal locks omit the key entirely.
    if ("chat_sdk_qa" in sdk_lock or
            not isinstance(sdk_lock.get("chat_sdk_version"), str) or
            not VER.fullmatch(sdk_lock["chat_sdk_version"]) or
            any(not isinstance(sdk_lock.get(k), str) or not re.fullmatch(r"[0-9a-f]{40}", sdk_lock[k])
                for k in ("chat_sdk_source_commit", "chat_sdk_code_commit")) or
            not isinstance(sdk_lock.get("chat_sdk_aar_sha256"), str) or
            not SHA.fullmatch(sdk_lock["chat_sdk_aar_sha256"])):
        raise Refuse("formal SDK lock missing or QA")
    _same(aar_sha256, sdk_lock["chat_sdk_aar_sha256"], "resolved AAR SHA256")
    return Binding(capabilities, msha, zsha)


def _lock(path):
    out = {}
    for line in path.read_text().splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            raise Refuse(f"malformed lock line in {path.name}")
        key, value = line.split("=", 1)
        if key in out:
            raise Refuse(f"duplicate lock key {key}")
        out[key] = value
    return out


def formal_cli(app_dir, aar, test_inputs):
    # Test inputs are refused first, whatever the manifest format (legacy or v2) and whether a manifest exists.
    forbidden = FORMAL_TEST_INPUTS.intersection(test_inputs)
    if forbidden:
        raise Refuse("formal variant has test input: " + ",".join(sorted(forbidden)))
    app = pathlib.Path(app_dir).resolve(strict=True)
    root = app.parent
    manifest_file = app / "pwa-freeze-manifest.json"
    zip_file = app / "src/main/assets/SilentPassUI.zip"
    # Legacy/released inputs retain the existing shell version gate. They never
    # gain a V4 bit from this checker. Only an explicit v2 manifest enters the
    # new delegated approval chain below.
    if not manifest_file.is_file():
        return Binding((), "", "", "NO_V4")
    manifest_bytes = manifest_file.read_bytes()
    if strict_json(manifest_bytes, "freeze manifest") == {"status": "none"}:
        return Binding((), digest(manifest_bytes), "", "NO_V4")
    manifest, _ = parse_manifest(manifest_bytes)
    if "schema" not in manifest:
        return Binding((), digest(manifest_bytes), "", "NO_V4")
    gate = root / "scripts/verify-delegated-freeze.py"
    pins = (root / "scripts/gate-pins.sha256").read_text()
    pinned = [line.split()[0] for line in pins.splitlines() if line.strip() and not line.startswith("#")
              and line.split()[-1] == "verify-delegated-freeze.py"]
    if len(pinned) != 1 or digest(gate.read_bytes()) != pinned[0]:
        raise Refuse("shared freeze verifier pin mismatch")
    zips = list((app / "src/main/assets").rglob("*.zip"))
    if zips != [zip_file]:
        raise Refuse("Android main assets must contain exactly the fixed UI ZIP")
    check = subprocess.run([sys.executable, "-I", str(gate), "--shell", "android",
                            "--shell-root", str(root), "--zip", str(zip_file)],
                           capture_output=True, text=True)
    if check.returncode != 0:
        raise Refuse("shared freeze verifier refused (rc=" + str(check.returncode) + ")")
    approval = strict_json(check.stdout, "shared freeze verdict")
    return assess(manifest_file.read_bytes(), approval, _lock(app / "pwa-embed.lock"),
                  zip_file.read_bytes(), _lock(app / "chat-sdk.lock"),
                  digest(pathlib.Path(aar).read_bytes()), set(test_inputs))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--app-dir", required=True)
    parser.add_argument("--resolved-aar", required=True)
    parser.add_argument("--test-input", action="append", default=[])
    args = parser.parse_args()
    try:
        binding = formal_cli(args.app_dir, args.resolved_aar, args.test_input)
    except (Refuse, OSError, UnicodeError) as exc:
        print("REFUSED: " + str(exc), file=sys.stderr)
        return 1
    print(json.dumps({"result": binding.status, "capabilities": binding.capabilities,
                      "manifest_sha256": binding.manifest_sha256,
                      "zip_sha256": binding.zip_sha256}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
