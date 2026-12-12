#!/usr/bin/env python3
"""Frozen-source QA identifier check for the Beamio Android shell (strip-qa/android-20261205, stage 1 draft).

Scans the text content of one git commit (or of a directory tree, for negative controls) against
scripts/qa-identifier-list.json. Gated files that hit any pattern make the check FAIL in --gate mode.
Docs and IDE files are reported as INFO only (see the list's scope section). A file is skipped as a binary
blob only when its extension is registered in BINARY_SIGNATURES and its leading bytes match the signature;
any other file containing a NUL byte is scanned as text and the NUL itself is recorded as a gated failure.
ELF shared objects (.so) are a special case: they skip the text scan only when the path is under
app/src/main/jniLibs/<abi>/, the sha256 is listed in native/opus/expected-libbeamio-opus.sha256, and that
pin matches the file bytes. An unregistered or mismatched ELF .so is a gated failure (UNREGISTERED-ELF /
ELF-PIN-MISMATCH) and is not text-scanned. Self-exemptions (the checker and the identifier list) are pinned
by sha256 in scripts/detector-pins.sha256.

Usage:
  python3 scripts/qa-freeze-check.py --commit <rev> [--repo DIR] [--list FILE] [--out FILE] [--gate]
  python3 scripts/qa-freeze-check.py --tree DIR [--list FILE] [--out FILE] [--gate]

Exit codes: 0 = scan completed (and, with --gate, zero gated hits); 1 = --gate and gated hits > 0;
2 = usage or tool error (missing tool, unreadable list, bad revision, unreadable tree).
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys

DEFAULT_LIST = "scripts/qa-identifier-list.json"
# Policy A allowlist (decision record): detector scripts, negative-assertion tests, shared tri-platform
# vectors, and detection-only gradle that loads the identifier list. Widening requires a reviewed checker change
# (checker sha256 is recorded in every report); the list's own scope may only narrow this set.
DETECTOR_SCOPE = frozenset([
    # detector scripts (D29)
    "scripts/verify-android-no-qa-hooks.sh",
    "scripts/voice-v4-formal-binding.py",
    "scripts/test-android-gate-decision.sh",
    "scripts/test-voice-v4-formal-binding.py",
    "scripts/verify-android-ota-formal.sh",
    "scripts/gen-detector-exemptions.py",
    # negative-assertion tests
    "app/src/test/java/com/beamio/app/BeamioNfcSunBlockTest.kt",
    "app/src/test/java/com/beamio/app/BuildTypeShapeTest.kt",
    "app/src/test/java/com/beamio/app/ChatSdkLockTest.kt",
    "app/src/test/java/com/beamio/app/embedded/EmbeddedPwaBundleStoreTest.kt",
    "app/src/testRelease/java/com/beamio/app/ReleaseBuildShapeTest.kt",
    # shared tri-platform voice-v4 vector generator (bytes frozen)
    "app/src/test/resources/voice-v4/generate.mjs",
    # shared tri-platform voice-v4 capability vector: whole-file sha pin plus per-line registration, file sha pinned
    "app/src/test/resources/voice-v4/vectors/hello/capability.json",
    # SDK 同步的三端 voice-v4 lifecycle 向量，逐行登记、整文件 sha 钉住
    "app/src/test/resources/voice-v4/vectors/lifecycle/native-bridge-r5.json",
    # shared voice-v4 fixture, whole-file sha pin plus per-line registration
    "app/src/test/resources/voice-v4/fixtures/native-accept-inner.json",
    # shared tri-platform voice-v4 vectors (r16); refPatchPath is frozen test metadata
    "app/src/test/resources/voice-v4/media-codec-vectors.mjs",
    "app/src/test/resources/voice-v4/vectors/media/opus-boundary.json",
    "app/src/test/resources/voice-v4/vectors/media/opus-params.json",
    # shared opus decode vector params (bytes frozen; path names reference the ref decoder tree)
    "native/opus/vectors/opus-params.json",
    # detection gradle: loads GATE tokens to refuse QA -P inputs (baseline 6033eda)
    "app/build.gradle.kts",
])
# Back-compat alias used by negative-control fixtures and docs.
POLICY_A_SCOPE = DETECTOR_SCOPE
# Self-exemptions are pinned, not whole-file: a file is exempt only while its sha256 equals the pin recorded under the
# neutral id in PIN_FILE. Any change to the checker or the list leaves its hits gated until the pin is re-recorded.
PIN_FILE = "scripts/detector-pins.sha256"
PINNED_SELF = {
    "freeze-checker": "scripts/qa-freeze-check.py",
    "identifier-registry": DEFAULT_LIST,
}
# A file with a NUL byte is skipped as a binary blob only under an extension listed here AND with a matching
# leading signature. Anything else containing NUL is scanned as text and records one gated failure.
# .so / ELF is listed for signature recognition; skip-as-binary also requires a jniLibs path + pin match
# (see JNILIBS_PIN_FILE / classify_elf_so). Unpinned ELF .so files FAIL instead of being text-scanned.
BINARY_SIGNATURES = {
    ".png": (b"\x89PNG\r\n\x1a\n",),
    ".jpg": (b"\xff\xd8\xff",),
    ".jpeg": (b"\xff\xd8\xff",),
    ".zip": (b"PK\x03\x04", b"PK\x05\x06"),
    ".jar": (b"PK\x03\x04",),
    ".aar": (b"PK\x03\x04",),
    ".so": (b"\x7fELF",),
}
ELF_MAGIC = b"\x7fELF"
# Single source of truth shared with the libopus Android recipe (native/opus/). Do not duplicate digests.
JNILIBS_PIN_FILE = "native/opus/expected-libbeamio-opus.sha256"
JNILIBS_PATH_RE = re.compile(
    r"^app/src/main/jniLibs/(?:arm64-v8a|armeabi-v7a|x86_64)/[^/]+\.so$"
)


def fail_tool(message):
    sys.stderr.write("qa-freeze-check: " + message + "\n")
    sys.exit(2)


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def load_list(path):
    try:
        with open(path, "rb") as handle:
            raw = handle.read()
    except OSError as exc:
        fail_tool("cannot read identifier list %s: %s" % (path, exc))
    return load_list_bytes(raw, path)


def load_list_bytes(raw, label):
    try:
        data = json.loads(raw.decode("utf-8"))
    except ValueError as exc:
        fail_tool("identifier list %s is not valid JSON: %s" % (label, exc))
    if not isinstance(data, dict):
        fail_tool("identifier list %s is not an object" % label)
    for key in ("literal", "regex", "exemptions", "scope", "classes"):
        if key not in data:
            fail_tool("identifier list %s lacks section %r" % (label, key))
    return data, sha256_bytes(raw)


def compile_patterns(data):
    compiled = []
    seen = set()
    for item in data["literal"]:
        token = item["token"]
        if item["id"] in seen or not token:
            fail_tool("bad literal entry %r" % item.get("id"))
        seen.add(item["id"])
        compiled.append((item["id"], item["class"], re.compile(re.escape(token))))
    for item in data["regex"]:
        if item["id"] in seen:
            fail_tool("duplicate pattern id %r" % item["id"])
        seen.add(item["id"])
        compiled.append((item["id"], item["class"], re.compile(item["pattern"])))
    return compiled


def category_of(path):
    """Formal-scope category of a gated path. Each category gates the same way; the split is for the report."""
    if path.startswith("app/src/main/"):
        return "MAIN-FORMAL"
    if path.startswith("app/src/s25AccTest/"):
        return "TEST-ACC"
    if path.startswith(("app/src/test", "app/src/androidTest", "app/src/sharedTest")):
        return "TEST"
    if path.startswith(("app/src/debug/", "app/src/qaHooks", "app/src/qaReadFault", "app/src/qaHooksDebug",
                        "app/src/qaCleartextNsc", "app/src/otaLocalStub")):
        return "QA-SOURCE-SET"
    if path.startswith(("app/src/ota/", "app/src/noota/", "app/src/qaGuardStub/", "app/src/nativekey",
                        "app/src/otaDefaultNsc/")):
        return "FLAVOR-SOURCE-SET"
    if path.startswith("scripts/"):
        return "SCRIPTS"
    if path.endswith((".gradle.kts", ".gradle", ".pro", ".properties", ".toml")) or path.startswith("gradle/"):
        return "GRADLE"
    if path.startswith("app/") and path.endswith((".lock", ".json", ".txt", ".example")):
        return "LOCK-JSON"
    return "OTHER"


def in_info_scope(path, scope):
    for prefix in scope.get("exclude_prefixes", []):
        if path.startswith(prefix):
            return True
    for suffix in scope.get("exclude_suffixes", []):
        if path.endswith(suffix):
            return True
    return False


def list_commit_blobs(repo, rev):
    try:
        commit = subprocess.check_output(["git", "-C", repo, "rev-parse", "--verify", rev + "^{commit}"],
                                         stderr=subprocess.STDOUT).decode("ascii").strip()
        tree = subprocess.check_output(["git", "-C", repo, "rev-parse", "--verify", commit + "^{tree}"],
                                       stderr=subprocess.STDOUT).decode("ascii").strip()
        listing = subprocess.check_output(["git", "-C", repo, "ls-tree", "-r", "-z", "--full-tree", commit])
    except (subprocess.CalledProcessError, OSError) as exc:
        fail_tool("git plumbing failed for %s: %s" % (rev, exc))
    entries = []
    for record in listing.split(b"\x00"):
        if not record:
            continue
        meta, _, path = record.partition(b"\t")
        mode, kind, sha = meta.decode("ascii").split()
        if kind != "blob":
            continue
        entries.append((path.decode("utf-8", "surrogateescape"), sha))
    proc = subprocess.Popen(["git", "-C", repo, "cat-file", "--batch"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE)
    results = []
    for path, sha in entries:
        proc.stdin.write((sha + "\n").encode("ascii"))
        proc.stdin.flush()
        header = proc.stdout.readline().decode("ascii").split()
        if len(header) != 3:
            fail_tool("unexpected cat-file header for %s" % path)
        size = int(header[2])
        body = proc.stdout.read(size)
        proc.stdout.read(1)
        results.append((path, body))
    proc.stdin.close()
    proc.wait()
    return commit, tree, results


def list_tree_blobs(root):
    results = []
    if not os.path.isdir(root):
        fail_tool("tree directory not found: %s" % root)
    for base, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d != ".git"]
        for name in files:
            if name == ".git":
                continue  # VCS pointer file (worktree gitdir); not source
            full = os.path.join(base, name)
            if os.path.islink(full):
                continue
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            with open(full, "rb") as handle:
                results.append((rel, handle.read()))
    results.sort(key=lambda item: item[0])
    return results


def merged_components(spans):
    """Count connected components of overlapping (start, end, ids) spans on one line."""
    spans.sort(key=lambda item: (item[0], -item[1]))
    components = []
    for start, end, pattern_id, klass in spans:
        if components and start < components[-1]["end"]:
            current = components[-1]
            current["end"] = max(current["end"], end)
            current["ids"].add(pattern_id)
            if klass not in current["classes"]:
                current["classes"].append(klass)
        else:
            components.append({"start": start, "end": end, "ids": {pattern_id}, "classes": [klass]})
    return components


def line_spans(line, patterns):
    """(pattern id, matched text) for every non-empty match on one line; one entry per match."""
    spans = []
    for pattern_id, _klass, regex in patterns:
        for match in regex.finditer(line):
            if match.end() > match.start():
                spans.append((pattern_id, match.group(0)))
    return spans


def registry_failure(path, line_no, pattern_id, message):
    return {
        "path": path,
        "line": line_no,
        "category": "DETECTOR-REGISTRY",
        "class": "REGISTRY",
        "ids": [pattern_id] if pattern_id else [],
        "text": message[:200],
    }


def is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def load_registry(data, patterns):
    """Parse the registry; any malformed shape is a tool error (exit 2), never an uncaught exception (exit 1)."""
    try:
        return _load_registry(data, patterns)
    except (AttributeError, TypeError, KeyError, ValueError) as exc:
        fail_tool("malformed detector_exemptions section: %s" % exc)


def _load_registry(data, patterns):
    """Policy A exemption registry: section detector_exemptions of the identifier list.

    Exact files only, each inside the checker POLICY_A / DETECTOR_SCOPE allowlist. A file is exempt only while its
    sha256 equals the pin and every (line, pattern id, matched text) count equals its registration (hit count must
    equal registration count; one extra hit fails). A scope, shape or reason error is a tool error (exit 2). A sha
    or count mismatch keeps the file's hits gated and invalidates that file's exemption.
    """
    block = data.get("detector_exemptions")
    if block is None:
        return {}, set()
    if not isinstance(block, dict) or not isinstance(block.get("scope"), list):
        fail_tool("detector_exemptions must be an object with a scope list")
    scope = set()
    for path in block["scope"]:
        if not isinstance(path, str) or not path or path.startswith("/") or ".." in path.split("/"):
            fail_tool("detector scope entry must be a relative repo path: %r" % (path,))
        if path not in DETECTOR_SCOPE:
            fail_tool("detector scope entry is not in the Policy A allowlist: %r" % (path,))
        scope.add(path)
    pattern_ids = set(pattern_id for pattern_id, _klass, _regex in patterns)
    hex64 = re.compile(r"^[0-9a-f]{64}$")
    registry = {}
    for item in block.get("files", []):
        path = item.get("path")
        if path not in scope:
            fail_tool("detector exemption outside the detector scope: %r" % (path,))
        if path in registry:
            fail_tool("duplicate detector exemption file: %r" % (path,))
        pin = item.get("sha256")
        if not isinstance(pin, str) or not hex64.match(pin):
            fail_tool("detector exemption %s lacks a valid sha256 pin" % path)
        if not isinstance(item.get("reason"), str) or not item["reason"].strip():
            fail_tool("detector exemption %s lacks a file reason" % path)
        keys = {}
        for entry in item.get("entries", []):
            pattern_id = entry.get("pattern")
            line_no = entry.get("line")
            matched = entry.get("match")
            count = entry.get("count")
            if pattern_id not in pattern_ids:
                fail_tool("detector exemption %s names an unknown pattern: %r" % (path, pattern_id))
            if not is_int(line_no) or line_no < 1:
                fail_tool("detector exemption %s has a bad line: %r" % (path, line_no))
            if not isinstance(matched, str) or not matched:
                fail_tool("detector exemption %s has an empty match text" % path)
            if not is_int(count) or count < 1:
                fail_tool("detector exemption %s has a bad count: %r" % (path, count))
            if not isinstance(entry.get("reason"), str) or not entry["reason"].strip():
                fail_tool("detector exemption %s line %s lacks a reason" % (path, line_no))
            key = (line_no, pattern_id, matched)
            if key in keys:
                fail_tool("duplicate detector exemption key in %s: %r" % (path, key))
            keys[key] = count
        registry[path] = {"sha256": pin, "keys": keys}
    return registry, scope


def apply_registry(files, gated_hits, registry, patterns):
    """Exempt registered detector hits only while the file matches its pin and every count matches its registration.

    Sha changed: the exemption is invalid, the file's hits stay gated and a failure is added.
    Count differs: the file's hits stay gated (one extra hit fails the gate); a registered hit that is missing adds a failure.
    """
    bodies = dict(files)
    failures = []
    statuses = []
    exempt_files = set()
    exempt_spans = 0
    for path in sorted(registry):
        pinned = registry[path]
        body = bodies.get(path)
        if body is None:
            failures.append(registry_failure(path, 0, None, "registered detector file is absent from the scanned source"))
            statuses.append({"path": path, "status": "ABSENT"})
            continue
        actual_sha = sha256_bytes(body)
        if actual_sha != pinned["sha256"]:
            failures.append(registry_failure(path, 0, None, "detector exemption invalid: sha256 differs from the registered pin"))
            statuses.append({"path": path, "status": "INVALID-SHA", "sha256": actual_sha, "pinned_sha256": pinned["sha256"]})
            continue
        actual = {}
        for line_no, line in enumerate(body.decode("utf-8", "replace").splitlines(), start=1):
            for pattern_id, matched in line_spans(line, patterns):
                key = (line_no, pattern_id, matched)
                actual[key] = actual.get(key, 0) + 1
        mismatches = [(key, pinned["keys"].get(key, 0), actual.get(key, 0))
                      for key in sorted(set(actual) | set(pinned["keys"]))
                      if pinned["keys"].get(key, 0) != actual.get(key, 0)]
        if mismatches:
            for key, want, got in mismatches:
                if got < want:
                    failures.append(registry_failure(path, key[0], key[1],
                                                     "registered hit missing: %r registered %d, found %d" % (key[2], want, got)))
            statuses.append({"path": path, "status": "MISMATCH", "keys_off": len(mismatches)})
            continue
        exempt_files.add(path)
        spans = sum(actual.values())
        exempt_spans += spans
        statuses.append({"path": path, "status": "EXEMPT", "sha256": actual_sha,
                         "keys": len(pinned["keys"]), "spans": spans})
    kept = [hit for hit in gated_hits if hit["path"] not in exempt_files]
    return kept + failures, exempt_files, exempt_spans, statuses


def is_registered_binary(path, body):
    signatures = BINARY_SIGNATURES.get(os.path.splitext(path)[1].lower(), ())
    return any(body.startswith(signature) for signature in signatures)


def is_elf_so(path, body):
    return os.path.splitext(path)[1].lower() == ".so" and body.startswith(ELF_MAGIC)


def load_jnilibs_pins(files):
    """Load path→sha256 pins from JNILIBS_PIN_FILE (shared with native/opus recipe).

    Malformed lines are a tool error. An absent file means no ELF .so can be skipped.
    """
    bodies = dict(files)
    raw = bodies.get(JNILIBS_PIN_FILE)
    pins = {}
    if raw is None:
        return pins
    hex64 = re.compile(r"^[0-9a-f]{64}$")
    for number, line in enumerate(raw.decode("utf-8", "replace").splitlines(), start=1):
        text = line.strip()
        if not text or text.startswith("#"):
            continue
        parts = text.split()
        if len(parts) != 2 or not hex64.match(parts[0]):
            fail_tool("%s line %d is not '<sha256> <path>'" % (JNILIBS_PIN_FILE, number))
        path = parts[1]
        if not JNILIBS_PATH_RE.match(path):
            fail_tool("%s line %d path is not under app/src/main/jniLibs/<abi>/: %r"
                      % (JNILIBS_PIN_FILE, number, path))
        if path in pins:
            fail_tool("%s names path %r more than once" % (JNILIBS_PIN_FILE, path))
        pins[path] = parts[0]
    return pins


def classify_elf_so(path, body, jnilibs_pins):
    """Return (kind, record) for an ELF .so: 'skip' with binary record, or 'fail' with gated hit.

    Skip only when path is under jniLibs/<abi>/, the path is pinned, and the pin equals the body sha256.
    Otherwise FAIL with UNREGISTERED-ELF or ELF-PIN-MISMATCH (stricter than the previous text-scan path).
    """
    digest = sha256_bytes(body)
    record_base = {"path": path, "bytes": len(body), "sha256": digest}
    if JNILIBS_PATH_RE.match(path) and jnilibs_pins.get(path) == digest:
        return "skip", record_base
    if path in jnilibs_pins and jnilibs_pins[path] != digest:
        klass = "ELF-PIN-MISMATCH"
        detail = "ELF .so sha256 differs from pin in %s (registered %s, found %s)" % (
            JNILIBS_PIN_FILE, jnilibs_pins[path], digest)
    else:
        klass = "UNREGISTERED-ELF"
        detail = "ELF .so not registered (path must be app/src/main/jniLibs/<abi>/… and sha256 in %s)" % (
            JNILIBS_PIN_FILE,)
    failure = {
        "path": path,
        "line": 0,
        "category": klass,
        "class": klass,
        "ids": [],
        "text": detail,
    }
    return "fail", failure


def scan(files, data, patterns, exempt_paths, jnilibs_pins=None):
    gated_hits = []
    info_hits = []
    binaries = []
    nul_failures = []
    elf_failures = []
    exempt_seen = []
    scanned = 0
    scanned_bytes = 0
    info_scope = data["scope"]
    if jnilibs_pins is None:
        jnilibs_pins = {}
    for path, body in files:
        if path in exempt_paths:
            exempt_seen.append({"path": path, "sha256": sha256_bytes(body), "bytes": len(body)})
            continue
        # ELF .so: pin-gated skip or dedicated FAIL (even when the file has no NUL bytes).
        if is_elf_so(path, body):
            kind, record = classify_elf_so(path, body, jnilibs_pins)
            if kind == "skip":
                binaries.append(record)
            else:
                elf_failures.append(record)
            continue
        if b"\x00" in body:
            if is_registered_binary(path, body):
                binaries.append({"path": path, "bytes": len(body), "sha256": sha256_bytes(body)})
                continue
            # I-2: a NUL byte never lets a text-extension file skip the scan; the NUL itself is one failure.
            nul_failures.append({
                "path": path,
                "line": 0,
                "category": "NUL-BYTE",
                "class": "NUL-BYTE",
                "ids": [],
                "text": "NUL byte in a file not registered as binary (extension and signature): scanned as text",
            })
        info = in_info_scope(path, info_scope)
        category = "INFO-" + category_of(path) if info else category_of(path)
        text = body.decode("utf-8", "replace")
        scanned += 1
        scanned_bytes += len(body)
        for line_no, line in enumerate(text.splitlines(), start=1):
            spans = []
            for pattern_id, klass, regex in patterns:
                for match in regex.finditer(line):
                    if match.end() > match.start():
                        spans.append((match.start(), match.end(), pattern_id, klass))
            if not spans:
                continue
            for component in merged_components(spans):
                record = {
                    "path": path,
                    "line": line_no,
                    "category": category,
                    "class": component["classes"][0],
                    "ids": sorted(component["ids"]),
                    "text": line.strip()[:200],
                }
                (info_hits if info else gated_hits).append(record)
    return gated_hits, info_hits, binaries, exempt_seen, scanned, scanned_bytes, nul_failures, elf_failures


def load_pins(files):
    """Read PIN_FILE (scripts/detector-pins.sha256): '<sha256> <neutral id>' lines; '#' starts a comment.

    A malformed line, an unknown id or a duplicate id is a tool error. An absent file means no pins.
    """
    bodies = dict(files)
    raw = bodies.get(PIN_FILE)
    pins = {}
    if raw is None:
        return pins
    hex64 = re.compile(r"^[0-9a-f]{64}$")
    for number, line in enumerate(raw.decode("utf-8", "replace").splitlines(), start=1):
        text = line.strip()
        if not text or text.startswith("#"):
            continue
        parts = text.split()
        if len(parts) != 2 or not hex64.match(parts[0]):
            fail_tool("%s line %d is not '<sha256> <id>'" % (PIN_FILE, number))
        if parts[1] not in PINNED_SELF:
            fail_tool("%s line %d names an unknown pin id %r" % (PIN_FILE, number, parts[1]))
        if parts[1] in pins:
            fail_tool("%s names pin id %r more than once" % (PIN_FILE, parts[1]))
        pins[parts[1]] = parts[0]
    return pins


def apply_self_pins(files, pins, list_sha):
    """Resolve the pinned self-exemptions before scanning.

    The identifier registry is pinned by the bytes of the list actually used for the scan (list_sha), the checker by
    its scanned bytes. Returns (exempt paths, failures, statuses). A file whose sha256 matches its pin is exempt; a
    mismatch or a missing pin leaves the file gated and adds a failure, so editing the checker or the list cannot pass
    silently.
    """
    bodies = dict(files)
    exempt = set()
    failures = []
    statuses = []
    for pin_id in sorted(PINNED_SELF):
        path = PINNED_SELF[pin_id]
        body = bodies.get(path)
        if body is None:
            # Nothing to exempt when the file is not among the scanned files (no hits can come from it either).
            statuses.append({"id": pin_id, "path": path, "status": "NOT-SCANNED"})
            continue
        actual = sha256_bytes(body)
        if pin_id == "identifier-registry" and actual != list_sha:
            # The copy at DEFAULT_LIST is not the list this scan used (tree mode with --list): it must not be exempted.
            failures.append(registry_failure(path, 0, None, "self-exemption invalid: scanned list differs from the list in use"))
            statuses.append({"id": pin_id, "path": path, "status": "LIST-IN-USE-DIFFERS", "sha256": actual})
            continue
        if pin_id not in pins:
            failures.append(registry_failure(path, 0, None, "no sha256 pin recorded for self-exemption %s" % pin_id))
            statuses.append({"id": pin_id, "path": path, "status": "NO-PIN", "sha256": actual})
            continue
        if actual != pins[pin_id]:
            failures.append(registry_failure(path, 0, None, "self-exemption invalid: sha256 differs from pin %s" % pin_id))
            statuses.append({"id": pin_id, "path": path, "status": "INVALID-SHA", "sha256": actual,
                             "pinned_sha256": pins[pin_id]})
            continue
        exempt.add(path)
        statuses.append({"id": pin_id, "path": path, "status": "EXEMPT", "sha256": actual})
    return exempt, failures, statuses


def summarize(gated_hits, info_hits):
    by_category = {}
    by_class = {}
    by_file = {}
    by_id = {}
    for hit in gated_hits:
        by_category[hit["category"]] = by_category.get(hit["category"], 0) + 1
        by_class[hit["class"]] = by_class.get(hit["class"], 0) + 1
        by_file[hit["path"]] = by_file.get(hit["path"], 0) + 1
        for pattern_id in hit["ids"]:
            by_id[pattern_id] = by_id.get(pattern_id, 0) + 1
    info_by_category = {}
    for hit in info_hits:
        info_by_category[hit["category"]] = info_by_category.get(hit["category"], 0) + 1
    return {
        "by_category": dict(sorted(by_category.items())),
        "by_class": dict(sorted(by_class.items())),
        "by_pattern_id": dict(sorted(by_id.items())),
        "by_file": dict(sorted(by_file.items(), key=lambda kv: (-kv[1], kv[0]))),
        "info_by_category": dict(sorted(info_by_category.items())),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[1])
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--commit", help="git revision to scan (committed content only)")
    source.add_argument("--tree", help="directory tree to scan (negative controls)")
    parser.add_argument("--repo", default=".", help="git repository for --commit (default: current directory)")
    parser.add_argument("--list", default=None, help="identifier list (default: %s under --repo or --tree)" % DEFAULT_LIST)
    parser.add_argument("--out", default=None, help="write the full JSON report here (hits are not printed in full)")
    parser.add_argument("--gate", action="store_true", help="exit 1 when any gated hit exists")
    parser.add_argument("--show", type=int, default=0, help="print the first N gated hits")
    args = parser.parse_args()

    if args.commit:
        commit, tree, files = list_commit_blobs(args.repo, args.commit)
        source_label = {"kind": "commit", "rev": args.commit, "commit": commit, "tree": tree}
        committed = dict(files).get(DEFAULT_LIST)
        if committed is None:
            fail_tool("%s has no committed identifier list at %s" % (args.commit, DEFAULT_LIST))
        if args.list is None:
            # The gate's authority is the committed list: the registry must be the one the scanned commit carries.
            data, list_sha = load_list_bytes(committed, "committed at " + args.commit)
        else:
            data, list_sha = load_list(args.list)
            if sha256_bytes(committed) != list_sha:
                fail_tool("--list differs from the identifier list committed at %s" % args.commit)
    else:
        list_path = args.list if args.list is not None else os.path.join(args.tree, DEFAULT_LIST)
        data, list_sha = load_list(list_path)
        files = list_tree_blobs(args.tree)
        source_label = {"kind": "tree", "root": os.path.abspath(args.tree)}
    patterns = compile_patterns(data)
    pins = load_pins(files)
    jnilibs_pins = load_jnilibs_pins(files)
    pinned_exempt, self_failures, self_statuses = apply_self_pins(files, pins, list_sha)
    exempt_paths = set(item["path"] for item in data["exemptions"]) | pinned_exempt
    registry, detector_scope = load_registry(data, patterns)

    gated_hits, info_hits, binaries, exempt_seen, scanned, scanned_bytes, nul_failures, elf_failures = scan(
        files, data, patterns, exempt_paths, jnilibs_pins)
    gated_hits, detector_exempt_files, detector_exempt_spans, detector_status = apply_registry(
        files, gated_hits, registry, patterns)
    gated_hits = gated_hits + nul_failures + elf_failures + self_failures
    with open(os.path.abspath(__file__), "rb") as handle:
        checker_sha = sha256_bytes(handle.read())
    summary = summarize(gated_hits, info_hits)
    report = {
        "checker": {"path": "scripts/qa-freeze-check.py", "sha256": checker_sha},
        "list": {"version": data.get("version"), "sha256": list_sha, "patterns": len(patterns)},
        "source": source_label,
        "files_gated_scanned": scanned,
        "bytes_gated_scanned": scanned_bytes,
        "files_listed_total": len(files),
        "binary_blobs": binaries,
        "exempt_files": exempt_seen,
        "detector_exemptions": {
            "scope": sorted(detector_scope),
            "exempt_files": sorted(detector_exempt_files),
            "exempt_spans": detector_exempt_spans,
            "status": detector_status,
        },
        "self_pins": {"file": PIN_FILE, "ids": sorted(pins), "status": self_statuses},
        "jnilibs_pins": {"file": JNILIBS_PIN_FILE, "paths": sorted(jnilibs_pins)},
        "gated_total": len(gated_hits),
        "info_total": len(info_hits),
        "summary": summary,
        "gated_hits": gated_hits,
        "info_hits": info_hits,
    }
    if args.out:
        with open(args.out, "w", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=1, sort_keys=True)
            handle.write("\n")

    print("checker sha256: %s" % checker_sha)
    print("list %s sha256: %s (%d patterns)" % (data.get("version"), list_sha, len(patterns)))
    print("source: %s" % json.dumps(source_label, ensure_ascii=False))
    print("gated files scanned: %d (%d bytes); binary blobs skipped: %d; exempt: %d"
          % (scanned, scanned_bytes, len(binaries), len(exempt_seen)))
    print("detector exemptions: %d spans exempt in %d registered files; not EXEMPT: %s" % (
        detector_exempt_spans, len(detector_exempt_files),
        json.dumps([s for s in detector_status if s["status"] != "EXEMPT"], ensure_ascii=False, sort_keys=True)))
    print("self pins (%s): %s" % (PIN_FILE, json.dumps([s["status"] + ":" + s["id"] for s in self_statuses])))
    print("GATED HITS: %d   INFO HITS (docs/IDE, not gated): %d" % (len(gated_hits), len(info_hits)))
    print("by category: %s" % json.dumps(summary["by_category"], ensure_ascii=False, sort_keys=True))
    print("by class: %s" % json.dumps(summary["by_class"], ensure_ascii=False, sort_keys=True))
    print("info by category: %s" % json.dumps(summary["info_by_category"], ensure_ascii=False, sort_keys=True))
    for hit in gated_hits[: max(0, args.show)]:
        print("  %s:%d [%s] %s" % (hit["path"], hit["line"], ",".join(hit["ids"]), hit["text"]))
    if args.gate and gated_hits:
        print("RESULT: FAIL (gated hits present)")
        return 1
    print("RESULT: %s" % ("PASS" if args.gate else "SCAN-ONLY"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
