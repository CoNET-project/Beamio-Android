#!/usr/bin/env bash
# Fail-closed check that an APK carries no test-only hook. Usage: verify-android-no-qa-hooks.sh APK
# Exit 0 only when every check passes. Exit 1 on any hit, a missing tool (unzip, python3), a missing identifier list,
# a missing or unreadable APK, a non-APK file, or a usage error. Read-only; not wired into Gradle (wiring into
# release/store preBuild is a follow-up).
# Identifiers come from scripts/qa-identifier-list.json, the list shared with the frozen-source checker.
# Only the three retired manifest names passed to the check in (c) are written here, because the list does not carry them.
# Checks:
#  (a) no zip entry name matches the list's regular expressions;
#  (b) no code identifier of the list in any classes*.dex;
#  (c) the binary AndroidManifest.xml has no code or name identifier of the list, as UTF-8 or UTF-16LE strings,
#      and none of the three retired names.
set -uo pipefail
fail() { echo "FAIL: $1" >&2; exit 1; }
[[ $# -eq 1 ]] || fail "usage: verify-android-no-qa-hooks.sh APK"
APK="$1"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LIST="$HERE/qa-identifier-list.json"
for tool in unzip python3; do command -v "$tool" >/dev/null 2>&1 || fail "missing tool: $tool"; done
[[ -f "$LIST" ]] || fail "identifier list missing: $LIST"
[[ -f "$APK" ]] || fail "APK not found: $APK"
unzip -tq "$APK" >/dev/null 2>&1 || fail "not a readable zip/APK: $APK"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/no-qa-hooks.XXXXXX")" || fail "cannot create temp dir"
trap 'rm -rf "$TMP"' EXIT

# One line per literal entry: "<group><TAB><token>", where group is the last part of the list class in lower case
# (code, name, switch, gate, log, probe). One line per regular expression: "regex<TAB><pattern>".
python3 -I - "$LIST" > "$TMP/tokens.tsv" <<'PY' || fail "cannot read identifier list: $LIST"
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
for e in d["literal"]:
    print(e["class"].split("-")[-1].lower() + "\t" + e["token"])
for r in d["regex"]:
    print("regex\t" + r["pattern"])
PY

ENTRIES="$(unzip -Z1 "$APK")" || fail "cannot list $APK"
printf '%s\n' "$ENTRIES" > "$TMP/entries.txt"

# (a) entry names
if ! python3 -I - "$TMP/entries.txt" "$TMP/tokens.tsv" > "$TMP/hit.txt" <<'PY'
import re, sys
pats = [l.rstrip("\n").partition("\t")[2] for l in open(sys.argv[2], encoding="utf-8") if l.startswith("regex\t")]
rx = [re.compile(p) for p in pats]
for name in open(sys.argv[1], encoding="utf-8").read().split("\n"):
    if name and any(r.search(name) for r in rx):
        print(name)
        sys.exit(1)
PY
then fail "zip entry name carries a test-only token: $(cat "$TMP/hit.txt")"; fi

# (b) code identifiers in every dex
DEX_LIST="$(printf '%s\n' "$ENTRIES" | grep -E '^classes[0-9]*\.dex$' || true)"
[[ -n "$DEX_LIST" ]] || fail "no classes*.dex in $APK"
for dex in $DEX_LIST; do
  unzip -p "$APK" "$dex" >> "$TMP/all.dex" || fail "cannot read $dex"
done
if ! python3 -I - "$TMP/all.dex" "$TMP/tokens.tsv" > "$TMP/hit.txt" <<'PY'
import sys
data = open(sys.argv[1], "rb").read()
for line in open(sys.argv[2], encoding="utf-8"):
    grp, _, tok = line.rstrip("\n").partition("\t")
    if grp == "code" and tok.encode() in data:
        print(tok)
        sys.exit(1)
PY
then fail "test-only name present in dex: $(cat "$TMP/hit.txt")"; fi

# (c) manifest: code and name identifiers in both string encodings, then the three retired names
unzip -p "$APK" AndroidManifest.xml > "$TMP/manifest.bin" || fail "cannot read AndroidManifest.xml"
if ! python3 -I - "$TMP/manifest.bin" "$TMP/tokens.tsv" qa.readfault qa.hooks READ_FAULT > "$TMP/hit.txt" <<'PY'
import sys
data = open(sys.argv[1], "rb").read()
names = [l.rstrip("\n").partition("\t")[2] for l in open(sys.argv[2], encoding="utf-8")
         if l.partition("\t")[0] in ("code", "name")]
names += sys.argv[3:]
for n in names:
    if n.encode() in data or n.encode("utf-16le") in data:
        print(n)
        sys.exit(1)
PY
then fail "test-only component or action present in manifest: $(cat "$TMP/hit.txt")"; fi
echo "PASS: no test-only hook in $APK (no test-only entry names, no test-only code in dex, no test-only component or action in manifest)"
exit 0
