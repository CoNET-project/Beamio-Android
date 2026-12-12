import argparse
import hashlib
from pathlib import Path
import re
import sys
from zipfile import BadZipFile, ZipFile


ZIP_SIGNATURES = (b"PK\x03\x04", b"PK\x05\x06")
APK_ASSET = "assets/SilentPassUI.zip"
AAB_ASSET = "base/assets/SilentPassUI.zip"


def zip_assets(archive, entries):
    for entry in entries:
        if entry.is_dir():
            continue
        with archive.open(entry) as stream:
            header = stream.read(4)
            if entry.filename.lower().endswith(".zip") or header in ZIP_SIGNATURES:
                digest = hashlib.sha256(header)
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(chunk)
                yield entry.filename, digest.hexdigest()


def check_apk_assets(source):
    if not source.is_dir():
        raise ValueError("compressed APK assets directory is missing")
    for wrapper in sorted(source.rglob("*")):
        if wrapper.is_symlink():
            raise ValueError("compressed APK asset is a symbolic link")
        if wrapper.is_dir():
            continue
        relative = wrapper.relative_to(source).as_posix()
        if not relative.startswith("assets/") or not relative.endswith(".jar"):
            raise ValueError(f"unexpected compressed APK asset wrapper: {relative}")
        name = relative[:-4]
        with ZipFile(wrapper) as archive:
            entries = archive.infolist()
            if len(entries) != 1 or entries[0].is_dir() or entries[0].filename != name:
                raise ValueError(f"compressed APK asset wrapper does not match its entry: {relative}")
            yield from zip_assets(archive, entries)


def check_aab(source):
    with ZipFile(source) as archive:
        yield from zip_assets(archive, archive.infolist())


def main():
    parser = argparse.ArgumentParser(description="Verify the Android terminal task's consumed PWA ZIP")
    parser.add_argument("mode", choices=("apk-compressed-assets", "aab-intermediary"))
    parser.add_argument("input", type=Path)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    if re.fullmatch(r"[0-9a-f]{64}", args.sha256) is None:
        parser.error("--sha256 must be a lowercase SHA-256 digest")
    apk = args.mode == "apk-compressed-assets"
    expected = APK_ASSET if apk else AAB_ASSET
    try:
        assets = list(check_apk_assets(args.input) if apk else check_aab(args.input))
        if [name for name, _ in assets] != [expected]:
            raise ValueError(f"expected exactly one PWA ZIP at {expected}")
        if assets[0][1] != args.sha256:
            raise ValueError(f"PWA ZIP at {expected} does not match the locked SHA-256")
    except (OSError, BadZipFile, RuntimeError, ValueError) as error:
        print(f"REFUSED {args.mode}: {error}", file=sys.stderr)
        return 1
    print(f"PASS {args.mode}: {expected} sha256={args.sha256}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
