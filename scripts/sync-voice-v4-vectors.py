#!/usr/bin/env python3
"""Verify and sync the authoritative voice-v4 vector package."""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import re
import shutil
import sys

REPO_ROOT = Path(__file__).resolve().parents[1]
DESTINATION = REPO_ROOT / 'app/src/test/resources/voice-v4'
SUMS_NAME = 'SHA256SUMS'
SUM_LINE = re.compile(r'^([0-9a-f]{64})  ([^\r\n]+)$')
AUTHORITY_EXCEPTIONS = {
    'fixtures/live-bb64e2db230f4ea3-encoded-key.json': {
        'sha256': '825e796cab422cb2825e0e9b326f03ae5e097ad05f2e89a3aa7b8c31d9460c96',
        'reason': 'Tracked in vector-repo r16 but not listed in SHA256SUMS',
        'expires': 'Next vector-repo generate includes this path in SHA256SUMS',
    },
}


def fail(message: str) -> None:
    print('SYNC_FAIL ' + message, file=sys.stderr)
    raise SystemExit(2)


def digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            hasher.update(chunk)
    return hasher.hexdigest()


def relative_files(directory: Path) -> set[str]:
    if not directory.is_dir():
        fail('directory not found: %s' % directory)
    files: set[str] = set()
    for path in directory.rglob('*'):
        if path.is_symlink():
            fail('symbolic links are not permitted: %s' % path.relative_to(directory))
        if path.is_file():
            files.add(path.relative_to(directory).as_posix())
    return files


def load_authority(authority: Path) -> tuple[list[tuple[str, str]], bytes]:
    authority = authority.resolve(strict=True)
    sums_path = authority / SUMS_NAME
    if not sums_path.is_file():
        fail('missing authority %s' % SUMS_NAME)
    sums_bytes = sums_path.read_bytes()
    try:
        lines = sums_bytes.decode('utf-8').splitlines()
    except UnicodeDecodeError as error:
        fail('authority SHA256SUMS is not UTF-8: %s' % error)
    entries: list[tuple[str, str]] = []
    seen: set[str] = set()
    for number, line in enumerate(lines, 1):
        match = SUM_LINE.fullmatch(line)
        if match is None:
            fail('invalid authority SHA256SUMS line %d' % number)
        expected, relative = match.groups()
        if relative == SUMS_NAME or relative.startswith('/') or '\\' in relative or '..' in relative.split('/'):
            fail('invalid authority path on line %d: %s' % (number, relative))
        if relative in seen:
            fail('duplicate authority path on line %d: %s' % (number, relative))
        seen.add(relative)
        source = authority / relative
        if not source.is_file() or source.is_symlink():
            fail('missing or invalid authority file: %s' % relative)
        actual = digest(source)
        if actual != expected:
            fail('authority digest mismatch for %s: got=%s want=%s' % (relative, actual, expected))
        entries.append((relative, actual))
    actual_files = relative_files(authority) - {SUMS_NAME}
    exceptions = set(AUTHORITY_EXCEPTIONS)
    for relative, policy in AUTHORITY_EXCEPTIONS.items():
        path = authority / relative
        if relative in seen or not path.is_file() or path.is_symlink():
            fail('authority exception missing, listed, or invalid: %s' % relative)
        actual = digest(path)
        if actual != policy['sha256']:
            fail('authority exception digest mismatch for %s: got=%s want=%s' % (relative, actual, policy['sha256']))
    if actual_files != seen | exceptions:
        missing = sorted(seen - actual_files)
        extra = sorted(actual_files - seen - exceptions)
        fail('authority inventory mismatch missing=%s extra=%s' % (missing, extra))
    return entries, sums_bytes


def expected_sums(entries: list[tuple[str, str]]) -> bytes:
    return ''.join('%s  %s\n' % (sha, relative) for relative, sha in entries).encode('utf-8')


def check_destination(destination: Path, authority_entries: list[tuple[str, str]]) -> bytes:
    if not destination.is_dir():
        fail('destination directory not found: %s' % destination)
    actual_files = relative_files(destination) - {SUMS_NAME}
    for relative, expected_sha in authority_entries:
        if relative not in actual_files:
            fail('destination missing authority file: %s' % relative)
        target = destination / relative
        actual_sha = digest(target)
        if actual_sha != expected_sha:
            fail('destination digest mismatch for %s: got=%s want=%s' % (relative, actual_sha, expected_sha))
    regenerated = expected_sums(authority_entries)
    if (destination / SUMS_NAME).read_bytes() != regenerated:
        fail('destination SHA256SUMS does not match the r16 authority entries')
    return regenerated


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument('authority_dir', type=Path, help='verified voice-v4 authority directory')
    parser.add_argument('--check', action='store_true', help='verify only; do not write')
    args = parser.parse_args()

    authority = args.authority_dir.resolve(strict=True)
    destination = DESTINATION.resolve()
    if authority == destination:
        fail('authority and destination must be different directories')
    entries, _authority_sums = load_authority(authority)

    if args.check:
        regenerated_sums = check_destination(destination, entries)
        print('SYNC_CHECK_OK files=%d authority_files=%d SHA256SUMS=%s' % (
            len(entries), len(entries), hashlib.sha256(regenerated_sums).hexdigest()))
        return

    if not destination.is_dir():
        fail('destination directory not found: %s' % destination)
    for relative, _ in entries:
        source = authority / relative
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
    regenerated_sums = expected_sums(entries)
    (destination / SUMS_NAME).write_bytes(regenerated_sums)
    check_destination(destination, entries)
    print('SYNC_OK files=%d authority_files=%d SHA256SUMS=%s' % (
        len(entries), len(entries), hashlib.sha256(regenerated_sums).hexdigest()))


if __name__ == '__main__':
    main()
