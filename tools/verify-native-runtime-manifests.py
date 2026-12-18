#!/usr/bin/env python3
"""Validate staged multi-platform Native DBT runtime manifests and payload hashes."""
from __future__ import annotations

import argparse
import hashlib
import re
import sys
from pathlib import Path
EXPECTED = {
    "windows-x86_64": {
        "machine": "AMD64",
        "c_api": "mineriscraft_rv64_dbt.dll",
        "jni": "mineriscraft_rv64_dbt_jni.dll",
    },
    "linux-x86_64": {
        "machine": "AMD64",
        "c_api": "libmineriscraft_rv64_dbt.so",
        "jni": "libmineriscraft_rv64_dbt_jni.so",
    },
}


def fail(message: str) -> None:
    raise ValueError(message)


def verify(runtime_root: Path, platform: str, expected: dict[str, str]) -> None:
    directory = runtime_root / platform
    manifest = directory / "native-runtime.properties"
    if not manifest.is_file() or manifest.stat().st_size == 0:
        fail(f"{platform}: missing or empty manifest: {manifest}")

    # splitlines() accepts both LF and CRLF manifests emitted by Linux and Windows.
    properties: dict[str, str] = {}
    for line_number, raw_line in enumerate(manifest.read_text(encoding="ascii").splitlines(), 1):
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            fail(f"{platform}: malformed manifest line {line_number}: {raw_line!r}")
        key, value = line.split("=", 1)
        if key in properties:
            fail(f"{platform}: duplicate manifest key {key!r}")
        properties[key] = value

    for key, value in (("status", "READY"), ("platform", platform),
                       ("machine", expected["machine"])):
        if properties.get(key) != value:
            fail(f"{platform}: expected {key}={value}, got {properties.get(key)!r}")

    libraries = properties.get("libraries", "").split(";")
    if not libraries or libraries == [""]:
        fail(f"{platform}: manifest has no libraries")
    if len(libraries) != len(set(libraries)):
        fail(f"{platform}: manifest contains duplicate library names")

    if expected["c_api"] not in libraries:
        fail(f"{platform}: C API library is missing from manifest")
    if libraries[-1] != expected["jni"]:
        fail(f"{platform}: JNI bridge must be the final library in load order")

    for name in libraries:
        if not re.fullmatch(r"[A-Za-z0-9_.+-]+", name) or name in {".", ".."}:
            fail(f"{platform}: unsafe library name in manifest: {name!r}")
        library = directory / name
        if not library.is_file() or library.stat().st_size == 0:
            fail(f"{platform}: missing or empty library: {library}")

        expected_hash = properties.get(f"sha256.{name}", "")
        if not re.fullmatch(r"[0-9a-fA-F]{64}", expected_hash):
            fail(f"{platform}: invalid or missing SHA-256 entry for {name}")
        actual_hash = hashlib.sha256(library.read_bytes()).hexdigest()
        if actual_hash.lower() != expected_hash.lower():
            fail(f"{platform}: SHA-256 mismatch for {name}: expected={expected_hash}, actual={actual_hash}")

        if not properties.get(f"source.{name}"):
            fail(f"{platform}: missing source metadata for {name}")

    print(f"[PASS] {platform}: {len(libraries)} libraries, all SHA-256 hashes verified")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--runtime-root",
        type=Path,
        default=Path("native-dbt-runtimes"),
        help="directory containing the platform runtime folders (default: native-dbt-runtimes)",
    )
    args = parser.parse_args()
    try:
        for platform, expected in EXPECTED.items():
            verify(args.runtime_root, platform, expected)
    except (OSError, UnicodeError, ValueError) as error:
        print(f"[FAIL] Native runtime manifest validation: {error}", file=sys.stderr)
        return 1
    print("Native runtime manifest validation: PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
