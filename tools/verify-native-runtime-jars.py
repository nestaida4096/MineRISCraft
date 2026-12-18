#!/usr/bin/env python3
"""Verify the two platform-native payloads inside each distributable MineRISCraft JAR."""
from __future__ import annotations

import argparse
import hashlib
import sys
import zipfile
from pathlib import Path

SUPPORTED_PLATFORMS = ("windows-x86_64", "linux-x86_64")


def load_manifest(path: Path) -> dict[str, str]:
    # splitlines() deliberately accepts both LF and CRLF manifests from Windows staging.
    values: dict[str, str] = {}
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def verify_jar(jar_path: Path, runtime_root: Path) -> None:
    try:
        with zipfile.ZipFile(jar_path, "r") as archive:
            names = set(archive.namelist())
            for platform in SUPPORTED_PLATFORMS:
                root = f"META-INF/native/{platform}/"
                manifest_path = runtime_root / platform / "native-runtime.properties"
                manifest = load_manifest(manifest_path)

                if manifest.get("status") != "READY":
                    raise ValueError(f"{platform}: manifest status is not READY")
                if manifest.get("platform") != platform or manifest.get("machine") != "AMD64":
                    raise ValueError(f"{platform}: manifest platform/machine metadata is inconsistent")

                libraries_value = manifest.get("libraries", "")
                libraries = [name.strip() for name in libraries_value.split(";") if name.strip()]
                if not libraries or len(libraries) != len(set(libraries)):
                    raise ValueError(f"{platform}: manifest libraries list is empty or contains duplicates")

                required_entries = [root + "native-runtime.properties"]
                required_entries.extend(root + name for name in libraries)
                missing = [entry for entry in required_entries if entry not in names]
                if missing:
                    raise ValueError(
                        f"{platform}: {jar_path.name} is missing root JAR resources: {', '.join(missing)}"
                    )

                for library in libraries:
                    expected = manifest.get(f"sha256.{library}", "").lower()
                    if len(expected) != 64 or any(c not in "0123456789abcdef" for c in expected):
                        raise ValueError(f"{platform}: invalid SHA-256 metadata for {library}")
                    entry = root + library
                    actual = hashlib.sha256(archive.read(entry)).hexdigest()
                    if actual != expected:
                        raise ValueError(
                            f"{platform}: SHA-256 mismatch for {entry} in {jar_path.name}; "
                            f"expected={expected}, actual={actual}"
                        )

                embedded_manifest = archive.read(root + "native-runtime.properties")
                staged_manifest = manifest_path.read_bytes()
                # Parse and compare semantic properties so benign line-ending changes do not fail.
                if load_manifest_from_bytes(embedded_manifest) != manifest:
                    raise ValueError(f"{platform}: embedded manifest differs from the staged manifest")

                print(
                    f"[PASS] {jar_path.name}: {platform}, {len(libraries)} libraries, "
                    "embedded manifest and all SHA-256 hashes verified"
                )
    except (OSError, zipfile.BadZipFile, KeyError) as error:
        raise ValueError(f"{jar_path}: could not inspect JAR: {error}") from error


def load_manifest_from_bytes(data: bytes) -> dict[str, str]:
    values: dict[str, str] = {}
    for raw_line in data.decode("utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-root", type=Path, required=True)
    parser.add_argument("--jar-dir", type=Path, required=True)
    args = parser.parse_args()

    try:
        jars = sorted(args.jar_dir.glob("*.jar"))
        fabric = [path for path in jars if path.name.endswith("-fabric.jar")]
        neoforge = [path for path in jars if path.name.endswith("-neoforge.jar")]
        if len(fabric) != 1 or len(neoforge) != 1:
            raise ValueError(
                f"expected exactly one Fabric and one NeoForge JAR in {args.jar_dir}; "
                f"found fabric={len(fabric)}, neoforge={len(neoforge)}"
            )

        for jar_path in (fabric[0], neoforge[0]):
            verify_jar(jar_path, args.runtime_root)

        print("Multi-platform Native DBT JAR verification: PASS")
        return 0
    except (OSError, UnicodeError, ValueError) as error:
        print(f"[FAIL] Multi-platform Native DBT JAR verification: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
