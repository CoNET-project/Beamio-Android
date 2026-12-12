#!/bin/bash
# Pre-build checks for libopus Android recipe.
# 1) Host-path self-check on the whole tree, with an explicit allowlist.
# 2) cmakeOptions must match the in-repo voice-v4 opus-params.json (r16).
# 3) opus-1.6.1.tar.gz sha256 must be 6ffcb593…411a1.
# 4) opus-params.json sha256 must match the pinned vector digest.
#
# Optional:
#   --root <dir>     Run checks against this repository root (default: repo of this script).
#   --commit <rev>   Scan and hash blobs from that git revision (default: working tree).
set -euo pipefail

ROOT_OVERRIDE=""
COMMIT_REV=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --root)
      ROOT_OVERRIDE=${2:-}
      shift 2
      ;;
    --commit)
      COMMIT_REV=${2:-}
      shift 2
      ;;
    *)
      echo "PREFLIGHT_FAIL unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
OPUS_DIR_DEFAULT=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)
REPO_ROOT_DEFAULT=$(CDPATH= cd -- "$OPUS_DIR_DEFAULT/../.." && pwd)

if [[ -n "$ROOT_OVERRIDE" ]]; then
  REPO_ROOT=$(CDPATH= cd -- "$ROOT_OVERRIDE" && pwd)
else
  REPO_ROOT=$REPO_ROOT_DEFAULT
fi
OPUS_DIR="$REPO_ROOT/native/opus"
ALLOWLIST_FILE="$OPUS_DIR/host-path-allowlist.txt"
ALLOWLIST_REL=native/opus/host-path-allowlist.txt
# Pinned digest of native/opus/host-path-allowlist.txt (change allowlist => update this constant).
ALLOWLIST_SHA256_PIN=dd5d5ec7c087e34fa36f9181f3bc240c425909bb10ff48400c1e2fcf831decdf
ALLOWLIST_MAX_ROWS=5

# Assemble host-path pattern from fragments so this file never embeds contiguous
# markers that would themselves fail the self-check (list legitimate handling).
_hp_a='/Use'
_hp_b='rs/'
_hp_c='claude'
_hp_d='Temp'
_hp_e='\.work'
_hp_f='trees'
_hp_g='/private'
_hp_h='/tmp'
HOST_PATH_PATTERN="${_hp_a}${_hp_b}|${_hp_c}${_hp_d}|${_hp_e}${_hp_f}|${_hp_g}${_hp_h}"

# Strict allowlist parse + host-path scan (Python). Exit codes mirror shell checks.
python3 - "$REPO_ROOT" "$ALLOWLIST_FILE" "$ALLOWLIST_REL" "$ALLOWLIST_SHA256_PIN" "$ALLOWLIST_MAX_ROWS" "$HOST_PATH_PATTERN" "$COMMIT_REV" <<'PY'
import hashlib, os, re, subprocess, sys

root, allowlist_path, allowlist_rel, pin_sha, max_rows_s, pattern_ere, commit = sys.argv[1:8]
max_rows = int(max_rows_s)
test_prefixes = ("app/src/test/", "src/test/")
hex64 = re.compile(r"^[0-9a-f]{64}$")
host_re = re.compile(pattern_ere)

def die(code, msg):
    print(msg, file=sys.stderr)
    sys.exit(code)

def read_source_bytes(rel_path, disk_path, missing_label):
    if commit:
        try:
            return subprocess.check_output(
                ["git", "-C", root, "show", "%s:%s" % (commit, rel_path)],
                stderr=subprocess.PIPE,
            )
        except subprocess.CalledProcessError as e:
            err = e.stderr.decode("utf-8", errors="replace").strip() if e.stderr else str(e)
            die(2, "PREFLIGHT_FAIL %s missing in commit %s: %s (%s)" % (missing_label, commit, rel_path, err))
    if not os.path.isfile(disk_path):
        die(2, "PREFLIGHT_FAIL missing %s: %s" % (missing_label, disk_path))
    with open(disk_path, "rb") as fh:
        return fh.read()

raw = read_source_bytes(allowlist_rel, allowlist_path, "host-path allowlist")
got = hashlib.sha256(raw).hexdigest()
if got != pin_sha:
    die(8, "PREFLIGHT_FAIL allowlist pinned sha mismatch got=%s want=%s" % (got, pin_sha))
print("PREFLIGHT_ALLOWLIST_FILE_OK sha256=%s" % got)

text = raw.decode("utf-8")
rows = []
for lineno, line in enumerate(text.splitlines(), 1):
    if not line.strip() or line.lstrip().startswith("#"):
        if host_re.search(line):
            die(6, "PREFLIGHT_FAIL host-path in allowlist comment/blank line %d: %s" % (lineno, line))
        continue
    parts = line.split("\t")
    if len(parts) != 5:
        die(2, "PREFLIGHT_FAIL allowlist line %d must have exactly 5 TAB columns" % lineno)
    path, line_s, literal, digest, reason = parts
    if not path or not literal or not digest or not reason:
        die(2, "PREFLIGHT_FAIL allowlist line %d has empty required field" % lineno)
    try:
        line_no = int(line_s)
    except ValueError:
        die(2, "PREFLIGHT_FAIL allowlist line %d: line number must be a positive integer" % lineno)
    if line_no < 1:
        die(2, "PREFLIGHT_FAIL allowlist line %d: line number must be a positive integer" % lineno)
    if not hex64.match(digest):
        die(2, "PREFLIGHT_FAIL allowlist line %d: sha must be 64 lowercase hex" % lineno)
    path_parts = path.split("/")
    if ".." in path_parts:
        die(2, "PREFLIGHT_FAIL allowlist path contains parent segment: %s" % path)
    normalized_path = os.path.normpath(path).replace(os.sep, "/")
    if normalized_path != path or os.path.isabs(path) or not any(normalized_path.startswith(p) for p in test_prefixes):
        die(2, "PREFLIGHT_FAIL allowlist path not under test dirs: %s" % path)
    if host_re.search(reason):
        die(6, "PREFLIGHT_FAIL host-path in allowlist reason column line %d" % lineno)
    rows.append({"path": path, "line": line_no, "literal": literal, "sha": digest, "reason": reason, "file_line": lineno})

if len(rows) > max_rows:
    die(2, "PREFLIGHT_FAIL allowlist has %d data rows; max is %d" % (len(rows), max_rows))

# Verify registered file digests (same source as scan: working tree or --commit).
for row in rows:
    fpath = os.path.join(root, row["path"])
    blob = read_source_bytes(row["path"], fpath, "allowlist file")
    got_sha = hashlib.sha256(blob).hexdigest()
    if got_sha != row["sha"]:
        die(8, "PREFLIGHT_FAIL allowlist sha mismatch path=%s got=%s want=%s" % (row["path"], got_sha, row["sha"]))
print("PREFLIGHT_ALLOWLIST_SHA_OK all registered file digests match (%d rows)" % len(rows))

# Host-path scan
cmd = ["git", "-C", root, "grep", "-n", "-E", pattern_ere]
if commit:
    cmd.append(commit)
proc = subprocess.run(cmd, capture_output=True, text=True)
if proc.returncode not in (0, 1):
    die(2, "PREFLIGHT_FAIL host-path git grep error (rc=%d) stderr=%s" % (proc.returncode, proc.stderr.strip()))
if proc.returncode == 1 or not proc.stdout.strip():
    print("PREFLIGHT_HOST_PATH_OK (repo) no host-path markers in whole tree")
    sys.exit(0)

row_index = {(r["path"], r["line"]): r for r in rows}
allowlist_by_file_line = {r["file_line"]: r for r in rows}
bad = 0
for raw_line in proc.stdout.splitlines():
    if not raw_line.strip():
        continue
    stripped = raw_line
    if commit and stripped.startswith(commit + ":"):
        stripped = stripped[len(commit) + 1:]
    elif stripped.startswith("HEAD:"):
        stripped = stripped[5:]
    # path:line:text
    first = stripped.find(":")
    second = stripped.find(":", first + 1)
    if first < 0 or second < 0:
        print("PREFLIGHT_FAIL host-path unparseable hit: %s" % raw_line, file=sys.stderr)
        bad = 1
        continue
    hit_path = stripped[:first]
    try:
        hit_line = int(stripped[first + 1:second])
    except ValueError:
        print("PREFLIGHT_FAIL host-path unparseable line in: %s" % raw_line, file=sys.stderr)
        bad = 1
        continue
    hit_text = stripped[second + 1:]

    if hit_path == allowlist_rel:
        # Only exempt verified data-row column-3 literals inside the allowlist file.
        row = allowlist_by_file_line.get(hit_line)
        if row is None or row["literal"] not in hit_text:
            print("PREFLIGHT_FAIL host-path in allowlist non-data or unmatched literal: %s" % stripped, file=sys.stderr)
            bad = 1
            continue
        residual = hit_text.replace(row["literal"], "", 1)
        if host_re.search(residual):
            print("PREFLIGHT_FAIL host-path outside allowlist literal (reason/other): %s" % stripped, file=sys.stderr)
            bad = 1
            continue
        continue

    row = row_index.get((hit_path, hit_line))
    if row is None or row["literal"] not in hit_text:
        print("PREFLIGHT_FAIL host-path not allowlisted (repo): %s" % stripped, file=sys.stderr)
        bad = 1
        continue
    residual = hit_text.replace(row["literal"], "", 1)
    if host_re.search(residual):
        print("PREFLIGHT_FAIL host-path outside allowlisted literal (repo): %s" % stripped, file=sys.stderr)
        bad = 1

if bad:
    sys.exit(6)
allowlist_src = ("%s:%s" % (commit, allowlist_rel)) if commit else allowlist_path
print("PREFLIGHT_HOST_PATH_OK (repo) all hits covered by allowlist %s" % allowlist_src)
PY

EXPECTED_TARBALL_SHA=6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1
# vectors/media/opus-params.json @ b6-vectors r16 (SHA256SUMS)
EXPECTED_PARAMS_SHA=8b6cb24e6bfa74f8eb3d9912e94929b2efac1fdd2dcb9b6017b9aba053df6d4a
PARAMS_REL=native/opus/vectors/opus-params.json
VECTOR_JSON="$OPUS_DIR/vectors/opus-params.json"
if [[ -z "$COMMIT_REV" && ! -f "$VECTOR_JSON" ]]; then
  echo "PREFLIGHT_FAIL missing opus-params.json: $VECTOR_JSON" >&2
  exit 2
fi

TARBALL=${OPUS_TARBALL:-}
if [[ -z "$TARBALL" ]]; then
  if [[ -n "${BEAMIO_OPUS_TARBALL_CACHE:-}" && -f "${BEAMIO_OPUS_TARBALL_CACHE}" ]]; then
    TARBALL=$BEAMIO_OPUS_TARBALL_CACHE
  elif [[ -n "${OPUS_TARBALL_CACHE:-}" && -f "${OPUS_TARBALL_CACHE}" ]]; then
    TARBALL=$OPUS_TARBALL_CACHE
  fi
fi
if [[ -z "$TARBALL" || ! -f "$TARBALL" ]]; then
  echo "PREFLIGHT_FAIL missing opus-1.6.1.tar.gz (set BEAMIO_OPUS_TARBALL_CACHE or OPUS_TARBALL)" >&2
  exit 2
fi

python3 - "$VECTOR_JSON" "$PARAMS_REL" "$TARBALL" "$EXPECTED_TARBALL_SHA" "$EXPECTED_PARAMS_SHA" "$REPO_ROOT" "$COMMIT_REV" <<'PY'
import json, hashlib, os, re, subprocess, sys
vector_path, vector_rel, tarball, expected_tar, expected_params, repo_root, commit_rev = sys.argv[1:8]

if commit_rev:
    try:
        params_bytes = subprocess.check_output(
            ["git", "-C", repo_root, "show", "%s:%s" % (commit_rev, vector_rel)],
            stderr=subprocess.PIPE,
        )
    except subprocess.CalledProcessError as e:
        err = e.stderr.decode("utf-8", errors="replace").strip() if e.stderr else str(e)
        print("PREFLIGHT_FAIL missing opus-params.json in commit %s: %s (%s)" % (commit_rev, vector_rel, err), file=sys.stderr)
        sys.exit(2)
    params_label = "%s:%s" % (commit_rev, vector_rel)
else:
    with open(vector_path, "rb") as fh:
        params_bytes = fh.read()
    params_label = vector_path

params_digest = hashlib.sha256(params_bytes).hexdigest()
if params_digest != expected_params:
    print("PREFLIGHT_FAIL opus-params.json sha256=%s want=%s path=%s" % (params_digest, expected_params, params_label))
    sys.exit(5)
print("PREFLIGHT_PARAMS_OK sha256=%s path=%s" % (params_digest, params_label))

opts = json.loads(params_bytes.decode("utf-8"))["buildArithmetic"]["cmakeOptions"]
# Must match CMakeLists FORCE block (fixed-point production).
required = {
    "OPUS_FIXED_POINT": "ON",
    "OPUS_ENABLE_FLOAT_API": "ON",
    "OPUS_FLOAT_APPROX": "OFF",
    "OPUS_DRED": "OFF",
    "OPUS_OSCE": "OFF",
    "OPUS_DEEP_PLC": "OFF",
    "OPUS_CUSTOM_MODES": "OFF",
    "OPUS_FAST_MATH": "OFF",
    "OPUS_ASSERTIONS": "OFF",
    "OPUS_FIXED_POINT_DEBUG": "OFF",
    "OPUS_DNN_FLOAT_DEBUG": "OFF",
    "OPUS_CHECK_ASM": "OFF",
    "OPUS_FUZZING": "OFF",
    "OPUS_HARDENING": "ON",
    "OPUS_DISABLE_INTRINSICS": "OFF",
    "OPUS_VAR_ARRAYS": "OFF",
    "OPUS_USE_ALLOCA": "ON",
    "OPUS_NONTHREADSAFE_PSEUDOSTACK": "OFF",
    "CMAKE_BUILD_TYPE": "Release",
}
mismatched = []
for key, want in required.items():
    got = str(opts.get(key))
    if got != want:
        mismatched.append("%s: vector=%s want=%s" % (key, got, want))
if mismatched:
    print("PREFLIGHT_FAIL cmakeOptions mismatch:")
    print("\n".join(mismatched))
    sys.exit(3)
print("PREFLIGHT_CMAKE_OK matched %d cmakeOptions keys from %s" % (len(required), params_label))

cmake_rel = "native/opus/CMakeLists.txt"
cmake_path = os.path.join(repo_root, cmake_rel)
if commit_rev:
    try:
        cmake_bytes = subprocess.check_output(
            ["git", "-C", repo_root, "show", "%s:%s" % (commit_rev, cmake_rel)],
            stderr=subprocess.PIPE,
        )
    except subprocess.CalledProcessError as e:
        err = e.stderr.decode("utf-8", errors="replace").strip() if e.stderr else str(e)
        print("PREFLIGHT_FAIL missing CMakeLists.txt in commit %s: %s (%s)" % (commit_rev, cmake_rel, err), file=sys.stderr)
        sys.exit(2)
else:
    try:
        with open(cmake_path, "rb") as fh:
            cmake_bytes = fh.read()
    except OSError as e:
        print("PREFLIGHT_FAIL cannot read CMakeLists.txt: %s (%s)" % (cmake_path, e), file=sys.stderr)
        sys.exit(2)

cmake_text = cmake_bytes.decode("utf-8")
force_options = {}
force_pattern = re.compile(r"^\s*set\(\s*([A-Za-z0-9_]+)\s+([^\s)]+)\s+CACHE\b[^\n]*\bFORCE\s*\)\s*$", re.MULTILINE)
for key, value in force_pattern.findall(cmake_text):
    force_options[key] = value
fixed_default = re.search(r"^\s*set\(\s*BEAMIO_OPUS_FIXED_POINT\s+([^\s)]+)\s+CACHE\b", cmake_text, re.MULTILINE)
if "${BEAMIO_OPUS_FIXED_POINT}" in force_options.get("OPUS_FIXED_POINT", ""):
    force_options["OPUS_FIXED_POINT"] = fixed_default.group(1) if fixed_default else "<unresolved>"
cmake_mismatches = []
for key, expected in opts.items():
    actual = force_options.get(key)
    if actual != str(expected):
        cmake_mismatches.append("%s: CMakeLists=%s vector=%s" % (key, actual, expected))
if cmake_mismatches:
    print("PREFLIGHT_FAIL CMakeLists FORCE options differ from opus-params.json:")
    print("\n".join(cmake_mismatches))
    sys.exit(3)
print("PREFLIGHT_CMAKE_FORCE_OK matched %d vector options from %s" % (len(opts), cmake_rel))

digest = hashlib.sha256(open(tarball, "rb").read()).hexdigest()
if digest != expected_tar:
    print("PREFLIGHT_FAIL tarball sha256=%s want=%s path=%s" % (digest, expected_tar, tarball))
    sys.exit(4)
print("PREFLIGHT_TARBALL_OK sha256=%s path=%s" % (digest, tarball))
PY

echo "PREFLIGHT_OK"
