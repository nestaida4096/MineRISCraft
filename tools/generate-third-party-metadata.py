#!/usr/bin/env python3
"""Generate in-JAR provenance and license metadata for bundled third-party code."""
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
from pathlib import Path

LICENSE_NAMES = re.compile(r"^(license|copying|copyright|notice)(?:\..*)?$", re.I)


def git(root, *args):
    return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()


def git_version(root):
    try:
        return git(root, "describe", "--tags", "--exact-match").lstrip("v")
    except subprocess.CalledProcessError:
        return git(root, "describe", "--tags", "--always").lstrip("v")


def collect_licenses(root, destination, label):
    copied = []
    for current, directories, filenames in os.walk(root):
        directories[:] = [name for name in directories if name != ".git"]
        current_path = Path(current)
        for filename in sorted(filenames):
            if not LICENSE_NAMES.match(filename):
                continue
            path = current_path / filename
            relative = path.relative_to(root)
            target = destination / label / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)
            copied.append("licenses/" + label + "/" + relative.as_posix())
    return copied


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--opensbi-dir", type=Path, required=True)
    parser.add_argument("--edk2-dir", type=Path, required=True)
    parser.add_argument("--sedna-version", required=True)
    parser.add_argument("--output-resource-root", type=Path, required=True)
    args = parser.parse_args()

    root = args.output_resource_root / "META-INF" / "mineriscraft"
    licenses = root / "licenses"
    if licenses.exists():
        shutil.rmtree(licenses)
    licenses.mkdir(parents=True, exist_ok=True)

    sedna_license = Path(__file__).with_name("licenses") / "Sedna-MIT.txt"
    if not sedna_license.is_file():
        raise SystemExit("Missing Sedna license text: " + str(sedna_license))
    shutil.copy2(sedna_license, licenses / "Sedna-MIT.txt")

    opensbi_files = collect_licenses(args.opensbi_dir, licenses, "opensbi")
    edk2_files = collect_licenses(args.edk2_dir, licenses, "edk2")
    submodules = []
    status = git(args.edk2_dir, "submodule", "status", "--recursive")
    for line in status.splitlines():
        match = re.match(r"^[ +U-]?([0-9a-f]{40})\s+(\S+)", line)
        if match:
            submodules.append({"path": match.group(2), "commit": match.group(1)})

    artifacts = []
    for relative in [
        "assets/mineriscraft/firmware/fw_jump.bin.gz",
        "assets/mineriscraft/firmware/RISCV_VIRT_CODE.fd.gz",
        "assets/mineriscraft/firmware/RISCV_VIRT_VARS.fd.gz"
    ]:
        artifact = args.output_resource_root / relative
        if not artifact.is_file():
            raise SystemExit("Missing packaged firmware resource: " + str(artifact))
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        artifacts.append({
            "path": relative,
            "sizeBytes": artifact.stat().st_size,
            "sha256": digest,
            "compression": "gzip"
        })

    metadata = {
        "schemaVersion": 1,
        "project": "MineRISCraft",
        "description": "Third-party software and generated firmware included in MineRISCraft mod artifacts.",
        "firmwareArtifacts": artifacts,
        "components": [
            {
                "name": "Sedna",
                "kind": "Java library",
                "version": args.sedna_version,
                "coordinates": "li.cil.sedna:sedna:" + args.sedna_version,
                "source": "https://github.com/fnuecke/sedna",
                "license": "MIT",
                "licenseFiles": ["licenses/Sedna-MIT.txt"],
                "distribution": "Shaded into the Fabric and NeoForge mod JARs.",
                "modifications": "No upstream Sedna source modifications are applied by the firmware build."
            },
            {
                "name": "OpenSBI",
                "kind": "RISC-V machine-mode firmware",
                "version": git_version(args.opensbi_dir),
                "source": "https://github.com/riscv-software-src/opensbi",
                "revision": git(args.opensbi_dir, "rev-parse", "HEAD"),
                "license": "BSD-2-Clause",
                "licenseFiles": opensbi_files,
                "distribution": "Built as generic-platform fw_jump.bin and gzip-compressed into assets/mineriscraft/firmware/fw_jump.bin.gz.",
                "buildConfiguration": {"platform": "generic", "FW_JUMP_ADDR": "0x20000000"},
                "modifications": "Built from the pinned upstream source; no MineRISCraft source patch is applied."
            },
            {
                "name": "EDK II",
                "kind": "RISC-V UEFI firmware",
                "source": "https://github.com/tianocore/edk2",
                "revision": git(args.edk2_dir, "rev-parse", "HEAD"),
                "license": "BSD-2-Clause-Patent at the project root; individual components may carry additional notices",
                "licenseFiles": edk2_files,
                "submodules": submodules,
                "distribution": ["assets/mineriscraft/firmware/RISCV_VIRT_CODE.fd.gz", "assets/mineriscraft/firmware/RISCV_VIRT_VARS.fd.gz"],
                "modifications": "Patched during the build by tools/patch-edk2-bds-diagnostics.py and tools/patch-edk2-mineriscraft-uefi.py; includes MineRISCraft GOP, absolute-pointer and setup-app modules."
            }
        ],
        "firmwareResourceDirectory": "assets/mineriscraft/firmware/",
        "metadataPath": "META-INF/mineriscraft/third-party.json",
        "noticePath": "META-INF/mineriscraft/THIRD-PARTY-NOTICES.md"
    }
    (root / "third-party.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    notice = [
        "# Third-party software notices",
        "",
        "This mod artifact contains or redistributes the components listed in third-party.json.",
        "Corresponding license texts and upstream component notices are included under licenses/.",
        "",
        "## Components",
        "",
        "- Sedna " + args.sedna_version + " — MIT; shaded Java library (li.cil.sedna:sedna).",
        "- OpenSBI " + git_version(args.opensbi_dir) + " — BSD-2-Clause; embedded as the fw_jump firmware image.",
        "- EDK II — BSD-2-Clause-Patent at the project root, with additional component notices copied from the pinned source checkout; embedded as RISC-V UEFI code and variable-store images.",
        "",
        "EDK II is modified at build time by MineRISCraft patch scripts. MineRISCraft-specific GOP, pointer and setup application sources are maintained in this repository and are not upstream EDK II code.",
        "",
        "Exact OpenSBI and EDK II source revisions, EDK II submodule revisions, license-file inventory and distribution paths are recorded in third-party.json.",
        ""
    ]
    (root / "THIRD-PARTY-NOTICES.md").write_text("\n".join(notice), encoding="utf-8")


if __name__ == "__main__":
    main()
