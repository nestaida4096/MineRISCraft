#!/usr/bin/env python3
"""Install the MineRISCraft GOP, absolute-pointer and setup-app modules into EDK2."""
from __future__ import annotations

import shutil
import sys
from pathlib import Path

PACKAGE_NAME = "MineRISCraftPkg"
APP_GUID_BYTES = "{ 0xE4, 0xA1, 0xD2, 0xB6, 0x39, 0x7C, 0x6A, 0x4D, 0x9E, 0x2B, 0x4F, 0x8C, 0x2D, 0x71, 0xA9, 0x05 }"


def replace_once(text: str, old: str, new: str, label: str) -> str:
    count = text.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return text.replace(old, new, 1)


def main() -> int:
    if len(sys.argv) != 2:
        print(f"Usage: {Path(sys.argv[0]).name} EDK2_SOURCE_DIR", file=sys.stderr)
        return 2

    edk2 = Path(sys.argv[1]).resolve()
    repo_root = Path(__file__).resolve().parents[1]
    source_package = repo_root / "firmware" / "edk2" / PACKAGE_NAME
    target_package = edk2 / PACKAGE_NAME
    dsc_path = edk2 / "OvmfPkg/RiscVVirt/RiscVVirtQemu.dsc"
    fdf_path = edk2 / "OvmfPkg/RiscVVirt/RiscVVirtQemu.fdf"

    if not source_package.is_dir() or not dsc_path.is_file() or not fdf_path.is_file():
        raise RuntimeError("EDK2 source tree or MineRISCraft EDK2 package is incomplete.")

    shutil.copytree(source_package, target_package, dirs_exist_ok=True)

    dsc = dsc_path.read_text(encoding="utf-8")
    custom_pcd_line = f"  gEfiMdeModulePkgTokenSpaceGuid.PcdBootManagerMenuFile|{APP_GUID_BYTES}"
    if custom_pcd_line not in dsc:
        pcd_line = "  gEfiMdeModulePkgTokenSpaceGuid.PcdBootManagerMenuFile|{ 0x21, 0xaa, 0x2c, 0x46, 0x14, 0x76, 0x03, 0x45, 0x83, 0x6e, 0x8a, 0xb6, 0xf4, 0x66, 0x23, 0x31 }"
        dsc = replace_once(dsc, pcd_line, custom_pcd_line, "Boot Manager menu application GUID")

    component_anchor = "  #\\n  # Video support\\n  #\\n  OvmfPkg/QemuVideoDxe/QemuVideoDxe.inf\\n"
    component_block = (
        "  # MineRISCraft platform display, pointer and graphical setup application\\n"
        "  MineRISCraftPkg/Drivers/GopDxe/MineRISCraftGopDxe.inf\\n"
        "  MineRISCraftPkg/Drivers/PointerDxe/MineRISCraftPointerDxe.inf\\n"
        "  MineRISCraftPkg/Applications/SetupApp/MineRISCraftSetupApp.inf\\n\\n"
    )
    if "MineRISCraftPkg/Drivers/GopDxe/MineRISCraftGopDxe.inf" not in dsc:
        dsc = replace_once(dsc, component_anchor, component_block + component_anchor, "DSC components")

    fdf = fdf_path.read_text(encoding="utf-8")
    apriori_start = fdf.find("APRIORI DXE {")
    if apriori_start < 0:
        raise RuntimeError("FDF APRIORI DXE section was not found.")
    apriori_end = fdf.find("\n}", apriori_start)
    if apriori_end < 0:
        raise RuntimeError("FDF APRIORI DXE section is malformed.")
    apriori = fdf[apriori_start:apriori_end]
    if "MineRISCraftGopDxe.inf" not in apriori:
        apriori += (
            "\n  INF  MineRISCraftPkg/Drivers/GopDxe/MineRISCraftGopDxe.inf"
            "\n  INF  MineRISCraftPkg/Drivers/PointerDxe/MineRISCraftPointerDxe.inf"
        )
        fdf = fdf[:apriori_start] + apriori + fdf[apriori_end:]

    video_anchor = "#\\n# Video support\\n#\\nINF  OvmfPkg/QemuVideoDxe/QemuVideoDxe.inf\\n"
    video_block = (
        "#\\n# Video support\\n#\\n"
        "INF  MineRISCraftPkg/Drivers/GopDxe/MineRISCraftGopDxe.inf\\n"
        "INF  MineRISCraftPkg/Drivers/PointerDxe/MineRISCraftPointerDxe.inf\\n"
        "INF  OvmfPkg/QemuVideoDxe/QemuVideoDxe.inf\\n"
    )
    if "MineRISCraftPkg/Drivers/GopDxe/MineRISCraftGopDxe.inf" not in fdf:
        fdf = replace_once(fdf, video_anchor, video_block, "FDF GOP and pointer modules")

    app_anchor = "INF  MdeModulePkg/Application/UiApp/UiApp.inf\\n"
    app_module = "INF  MineRISCraftPkg/Applications/SetupApp/MineRISCraftSetupApp.inf"
    if app_module not in fdf:
        fdf = replace_once(
            fdf,
            app_anchor,
            app_anchor + app_module + "\\n",
            "FDF setup application",
        )

    dsc_path.write_text(dsc, encoding="utf-8", newline="\n")
    fdf_path.write_text(fdf, encoding="utf-8", newline="\n")
    print("MineRISCraft UEFI modules installed:")
    print("  GOP: 0x30000000, 640x480 XRGB8888")
    print("  Absolute pointer: 0x10004000")
    print("  Boot Manager menu: MineRISCraftSetupApp")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"MineRISCraft EDK2 patch failed: {exc}", file=sys.stderr)
        raise SystemExit(1)
