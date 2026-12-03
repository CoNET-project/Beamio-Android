#!/usr/bin/env python3
"""Recreate the QA-only local Maven coordinate from package A's sealed handoff."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil


def fields(path: Path) -> dict[str, str]:
    return dict(line.split("=", 1) for line in path.read_text().splitlines()
                if line and not line.lstrip().startswith("#") and "=" in line)


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--sample", required=True, type=Path, help="package A directory containing READY and chat-debug.aar")
    parser.add_argument("--output", required=True, type=Path, help="task-local Maven repository root")
    args = parser.parse_args()
    lock = fields(Path(__file__).resolve().parent.parent / "app/chat-sdk.lock")
    marker = args.sample / "READY-r3"
    if not marker.is_file() or marker.read_bytes() != b"":
        raise SystemExit("r3 SDK handoff marker missing or malformed")
    if sha256(args.sample / "SHA256SUMS") != "342a5b4fca48e192a6e6e8c111deb2e0e7693d77941ea5e49040e2453d142762":
        raise SystemExit("r3 SDK sample manifest mismatch")
    summary = json.loads((args.sample / "test-summary.json").read_text())
    if (lock.get("chat_sdk_qa") != "true" or
            summary.get("androidSdkCommit") != lock.get("chat_sdk_code_commit") or
            summary.get("authorityCommit") != "81afdb1b6f117f9e876129ad08151f1604f6821c" or
            summary.get("authorityManifestSha256") != "760c1bb46d6206d0796bdd606365705cbf87e842c269b8803d2ba147f03b623c" or
            summary.get("failures") != 0 or summary.get("errors") != 0):
        raise SystemExit("local SDK source/QA lock mismatch")
    aar = args.sample / "chat-debug.aar"
    expected = lock.get("chat_sdk_aar_sha256")
    if not expected or summary.get("aarSha256") != expected or sha256(aar) != expected:
        raise SystemExit("local SDK AAR SHA256 mismatch")
    for line in (args.sample / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split("  ", 1)
        if Path(name).is_absolute() or ".." in Path(name).parts or sha256(args.sample / name) != digest:
            raise SystemExit(f"package A sample mismatch: {name}")
    version = lock["chat_sdk_version"]
    dest = args.output / "network/conet/chat" / version
    dest.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(aar, dest / f"chat-{version}.aar")
    dependencies = (
        ("org.jetbrains.kotlin", "kotlin-stdlib", "2.2.10", "compile"),
        ("androidx.core", "core-ktx", "1.17.0", "runtime"),
        ("org.bouncycastle", "bcprov-jdk18on", "1.87", "runtime"),
        ("org.bouncycastle", "bcpg-jdk18on", "1.87", "runtime"),
        ("androidx.security", "security-crypto", "1.1.0-alpha06", "runtime"),
    )
    pom = ["<?xml version=\"1.0\" encoding=\"UTF-8\"?>", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">",
           "<modelVersion>4.0.0</modelVersion><groupId>network.conet</groupId><artifactId>chat</artifactId>",
           f"<version>{version}</version><packaging>aar</packaging><dependencies>"]
    pom.extend(f"<dependency><groupId>{group}</groupId><artifactId>{artifact}</artifactId>"
               f"<version>{dep_version}</version><scope>{scope}</scope></dependency>"
               for group, artifact, dep_version, scope in dependencies)
    pom.append("</dependencies></project>")
    (dest / f"chat-{version}.pom").write_text("\n".join(pom) + "\n")
    print(f"{dest} SHA256 {expected}")


if __name__ == "__main__":
    main()
