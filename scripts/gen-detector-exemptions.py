#!/usr/bin/env python3
"""Regenerate the pinned detector registration metadata from current repository bytes."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
AUTHORIZED_ZERO_HIT_REMOVALS = {
    "app/src/test/resources/voice-v4/fixtures/native-accept-inner.json": 3,
    "app/src/test/resources/voice-v4/vectors/lifecycle/native-bridge-r5.json": 85,
}
NEW_SHARED_FILES = {
    "app/src/test/resources/voice-v4/media-codec-vectors.mjs",
    "app/src/test/resources/voice-v4/vectors/media/opus-boundary.json",
    "app/src/test/resources/voice-v4/vectors/media/opus-params.json",
}
NEW_SHARED_COUNTS = {
    "app/src/test/resources/voice-v4/media-codec-vectors.mjs": 4,
    "app/src/test/resources/voice-v4/vectors/media/opus-boundary.json": 2,
    "app/src/test/resources/voice-v4/vectors/media/opus-params.json": 2,
}


def stop(message: str) -> None:
    print("GEN_DETECTOR_STOP " + message, file=sys.stderr)
    raise SystemExit(2)


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def locate_inputs() -> tuple[Path, dict, Path, Path]:
    registry_path = ROOT / "scripts/qa-identifier-list.json"
    checker_path = ROOT / "scripts/qa-freeze-check.py"
    pin_path = ROOT / "scripts/detector-pins.sha256"
    for path in (registry_path, checker_path, pin_path):
        if not path.is_file():
            stop("required fixed input is missing: %s" % path.relative_to(ROOT))
    try:
        registry = json.loads(registry_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        stop("cannot read fixed registration JSON: %s" % error)
    if not isinstance(registry, dict) or not isinstance(registry.get("detector_exemptions"), dict):
        stop("fixed registration JSON has no detector section")
    return registry_path, registry, checker_path, pin_path


def compile_patterns(registry: dict):
    patterns = []
    for item in registry["literal"]:
        patterns.append((item["id"], re.compile(re.escape(item["token"]))))
    for item in registry["regex"]:
        patterns.append((item["id"], re.compile(item["pattern"])))
    return patterns


def scan(path: Path, patterns):
    try:
        raw = path.read_bytes()
        lines = raw.decode("utf-8", "replace").splitlines()
    except OSError as error:
        stop("cannot read registered file %s: %s" % (path, error))
    hits = []
    for number, line in enumerate(lines, 1):
        for pattern_id, regex in patterns:
            for match in regex.finditer(line):
                if match.end() > match.start():
                    hits.append((number, pattern_id, match.group(0)))
    return raw, hits


def remove_authorized_zero_hits(files: list[dict], patterns) -> tuple[list[dict], int]:
    remaining = []
    removed = 0
    expected_patterns = {"R-GENERIC-01", "R-GENERIC-02"}
    for item in files:
        path = item.get("path")
        if path not in AUTHORIZED_ZERO_HIT_REMOVALS:
            remaining.append(item)
            continue
        raw, hits = scan(ROOT / path, patterns)
        registered = item.get("entries", [])
        lines = {entry.get("line") for entry in registered}
        ids = {entry.get("pattern") for entry in registered}
        if len(registered) != 2 or lines != {AUTHORIZED_ZERO_HIT_REMOVALS[path]} or ids != expected_patterns:
            stop("authorized removal rows differ from the named stale entries: %s" % path)
        if hits:
            stop("named zero-hit file now contains detector matches: %s" % path)
        if not raw:
            stop("named stale file is empty: %s" % path)
        removed += len(registered)
    return remaining, removed


def update_registered_files(files: list[dict], patterns) -> tuple[list[dict], int]:
    updated = []
    additions = 0
    seen_paths = set()
    for item in files:
        path = item.get("path")
        if path in seen_paths:
            stop("duplicate registered path: %s" % path)
        seen_paths.add(path)
        full_path = ROOT / path
        raw, hits = scan(full_path, patterns)
        new_item = dict(item)

        if "source_literal" in item:
            if path not in NEW_SHARED_FILES or item.get("category") != "shared tri-platform voice-v4 vector (r16)":
                stop("unexpected new registration metadata: %s" % path)
            literal = item["source_literal"]
            skeleton = item.get("entries", [])
            target = [(number, pattern, match) for number, pattern, match in hits
                      if pattern == "R-GENERIC-01" and literal in full_path.read_text(encoding="utf-8").splitlines()[number - 1]]
            if len(target) != len(skeleton) or len(target) != NEW_SHARED_COUNTS[path]:
                stop("new registration count mismatch: %s" % path)
            if any(entry.get("pattern") != "R-GENERIC-01" for entry in skeleton):
                stop("new registration names an unexpected detector pattern: %s" % path)
            for number, pattern, match in target:
                if match not in literal:
                    stop("new registration match is outside its stated literal: %s" % path)
            reasons = [entry.get("reason") for entry in skeleton]
            if any(not isinstance(reason, str) or not reason.strip() for reason in reasons):
                stop("new registration reason missing: %s" % path)
            new_item["sha256"] = sha(raw)
            new_item["entries"] = [
                {"pattern": pattern, "line": number, "match": match, "count": 1, "reason": reason}
                for (number, pattern, match), reason in zip(target, reasons)
            ]
            additions += len(target)
        else:
            entries = item.get("entries", [])
            registered_counts = {}
            for entry in entries:
                key = (entry.get("pattern"), entry.get("match"))
                registered_counts[key] = registered_counts.get(key, 0) + entry.get("count", 0)
            actual_counts = {}
            actual_by_line = {}
            for number, pattern, match in hits:
                key = (pattern, match)
                actual_counts[key] = actual_counts.get(key, 0) + 1
                actual_by_line.setdefault(key, {})[number] = actual_by_line.setdefault(key, {}).get(number, 0) + 1
            if actual_counts != registered_counts:
                stop("registered hit count differs (zero or extra hit): %s registered=%s current=%s"
                     % (path, registered_counts, actual_counts))
            actual_groups = {key: sorted(lines.items()) for key, lines in actual_by_line.items()}
            registered_by_key = {}
            for entry in entries:
                registered_by_key.setdefault((entry["pattern"], entry["match"]), []).append(entry)
            for key, key_entries in registered_by_key.items():
                current_groups = actual_groups[key]
                if [entry["count"] for entry in key_entries] != [count for _line, count in current_groups]:
                    stop("per-line registration count differs: %s" % path)
            group_indices = {key: 0 for key in registered_by_key}
            new_entries = []
            for entry in entries:
                key = (entry["pattern"], entry["match"])
                index = group_indices[key]
                number, _count = actual_groups[key][index]
                group_indices[key] = index + 1
                refreshed = dict(entry)
                refreshed["line"] = number
                new_entries.append(refreshed)
            new_item["sha256"] = sha(raw)
            new_item["entries"] = new_entries
        updated.append(new_item)
    if NEW_SHARED_FILES != {item.get("path") for item in files if "source_literal" in item}:
        stop("new registration input set differs from the three authorized paths")
    return updated, additions


def main() -> None:
    registry_path, current_registry, checker_path, pin_path = locate_inputs()
    baseline = subprocess.run(
        ["git", "show", "HEAD:" + registry_path.relative_to(ROOT).as_posix()],
        cwd=ROOT, text=False, capture_output=True, check=False,
    )
    if baseline.returncode != 0:
        stop("cannot read committed detector registration baseline: %s" % baseline.stderr.decode("utf-8", "replace"))
    try:
        registry = json.loads(baseline.stdout.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as error:
        stop("committed detector registration baseline is invalid: %s" % error)
    block = registry["detector_exemptions"]
    current_block = current_registry["detector_exemptions"]
    special_paths = NEW_SHARED_FILES | {Path(__file__).relative_to(ROOT).as_posix()}
    current_special = [item for item in current_block.get("files", []) if item.get("path") in special_paths]
    if {item.get("path") for item in current_special} != special_paths:
        stop("new registration input set differs from the authorized paths")
    if set(current_block.get("scope", [])) != set(block.get("scope", [])) | special_paths:
        stop("registration scope differs from the authorized path additions")
    block["scope"] = current_block["scope"]
    files = [item for item in block.get("files", []) if item.get("path") not in special_paths]
    files.extend(current_special)
    patterns = compile_patterns(registry)
    files, removed = remove_authorized_zero_hits(files, patterns)
    files, added = update_registered_files(files, patterns)
    block["files"] = files
    output = (json.dumps(registry, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    registry_path.write_bytes(output)

    pin_lines = pin_path.read_text(encoding="utf-8").splitlines()
    updated_ids = {"freeze-checker": sha(checker_path.read_bytes()),
                   "identifier-registry": sha(output)}
    found = set()
    new_lines = []
    for line in pin_lines:
        stripped = line.strip()
        parts = stripped.split()
        if len(parts) == 2 and parts[1] in updated_ids:
            new_lines.append(updated_ids[parts[1]] + "  " + parts[1])
            found.add(parts[1])
        else:
            new_lines.append(line)
    if found != set(updated_ids):
        stop("self-pin identifiers missing or duplicated")
    pin_path.write_text("\n".join(new_lines) + "\n", encoding="utf-8")
    print("DETECTOR_REGISTRY_OK removed=%d added=%d registered_files=%d list_sha256=%s checker_sha256=%s"
          % (removed, added, len(files), sha(output), updated_ids["freeze-checker"]))


if __name__ == "__main__":
    main()
