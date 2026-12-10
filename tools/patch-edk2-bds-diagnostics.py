#!/usr/bin/env python3
"""Apply focused BDS LoadImage diagnostics to an EDK2 checkout.

The patch is intentionally limited to UefiBootManagerLib/BmBoot.c. It does not
change boot selection, device connection, image loading, or status handling.
"""

from pathlib import Path
import sys


def replace_once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise SystemExit(
            f"Cannot patch EDK2 BDS diagnostics: expected one {label} anchor, found {count}."
        )
    return source.replace(old, new, 1)


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: patch-edk2-bds-diagnostics.py EDK2_WORKSPACE", file=sys.stderr)
        return 2

    workspace = Path(sys.argv[1]).resolve()
    source_path = workspace / "MdeModulePkg/Library/UefiBootManagerLib/BmBoot.c"
    if not source_path.is_file():
        raise SystemExit(f"EDK2 source file not found: {source_path}")

    source = source_path.read_text(encoding="utf-8")
    if "[MineRISCraft-BDS]" in source:
        print("EDK2 BDS diagnostics are already installed.")
        return 0

    helper = r'''STATIC
VOID
BmDebugPrintDevicePath (
  IN CONST CHAR16                  *Label,
  IN CONST EFI_DEVICE_PATH_PROTOCOL *DevicePath
  )
{
  UINTN        Size;
  UINTN        DumpSize;
  UINTN        Index;
  CONST UINT8  *Bytes;

  if (DevicePath == NULL) {
    DEBUG ((DEBUG_INFO | DEBUG_LOAD, "[MineRISCraft-BDS] %s: <null>\\n", Label));
    return;
  }

  Size     = GetDevicePathSize ((EFI_DEVICE_PATH_PROTOCOL *)DevicePath);
  DumpSize = (Size < 192) ? Size : 192;
  Bytes    = (CONST UINT8 *)DevicePath;

  DEBUG ((
    DEBUG_INFO | DEBUG_LOAD,
    "[MineRISCraft-BDS] %s: %u bytes, raw=",
    Label,
    (UINT32)Size
    ));
  for (Index = 0; Index < DumpSize; Index++) {
    DEBUG ((DEBUG_INFO | DEBUG_LOAD, "%02x", Bytes[Index]));
  }

  if (DumpSize < Size) {
    DEBUG ((DEBUG_INFO | DEBUG_LOAD, "...(truncated)"));
  }

  DEBUG ((DEBUG_INFO | DEBUG_LOAD, "\\n"));
}

'''
    description = "Attempt to boot the EFI boot option."
    description_pos = source.find(description)
    if description_pos < 0:
        raise SystemExit("Cannot find EfiBootManagerBoot() documentation anchor.")
    comment_start = source.rfind("/**", 0, description_pos)
    if comment_start < 0:
        raise SystemExit("Cannot locate EfiBootManagerBoot() documentation block.")
    source = source[:comment_start] + helper + source[comment_start:]

    source = replace_once(
        source,
        '''  //
  // 2. Set BootCurrent
  //
''',
        '''  DEBUG ((
    DEBUG_INFO | DEBUG_LOAD,
    "[MineRISCraft-BDS] Boot%04x attributes=0x%08x optional-data=%u description=%s\\n",
    (UINT32)OptionNumber,
    BootOption->Attributes,
    (UINT32)BootOption->OptionalDataSize,
    (BootOption->Description == NULL) ? L"<null>" : BootOption->Description
    ));
  BmDebugPrintDevicePath (L"BootOption.FilePath", BootOption->FilePath);

  //
  // 2. Set BootCurrent
  //
''',
        "BootCurrent insertion",
    )

    source = replace_once(
        source,
        '''    Status   = EFI_NOT_FOUND;
    FilePath = NULL;
    EfiBootManagerConnectDevicePath (BootOption->FilePath, NULL);
    FileBuffer = BmGetNextLoadOptionBuffer (LoadOptionTypeBoot, BootOption->FilePath, &FilePath, &FileSize);
    if (FileBuffer != NULL) {
''',
        '''    Status   = EFI_NOT_FOUND;
    FilePath = NULL;
    FileSize = 0;
    DEBUG ((
      DEBUG_INFO | DEBUG_LOAD,
      "[MineRISCraft-BDS] Boot%04x ConnectDevicePath begin\\n",
      (UINT32)OptionNumber
      ));
    EfiBootManagerConnectDevicePath (BootOption->FilePath, NULL);
    DEBUG ((
      DEBUG_INFO | DEBUG_LOAD,
      "[MineRISCraft-BDS] Boot%04x resolving load-option buffer\\n",
      (UINT32)OptionNumber
      ));
    FileBuffer = BmGetNextLoadOptionBuffer (LoadOptionTypeBoot, BootOption->FilePath, &FilePath, &FileSize);
    DEBUG ((
      DEBUG_INFO | DEBUG_LOAD,
      "[MineRISCraft-BDS] Boot%04x buffer=%p size=%u resolved-path=%p\\n",
      (UINT32)OptionNumber,
      FileBuffer,
      (UINT32)FileSize,
      FilePath
      ));
    BmDebugPrintDevicePath (L"ResolvedFilePath", FilePath);
    if (FileBuffer != NULL) {
''',
        "LoadOption buffer diagnostics",
    )

    source = replace_once(
        source,
        '''      REPORT_STATUS_CODE (EFI_PROGRESS_CODE, PcdGet32 (PcdProgressCodeOsLoaderLoad));
      Status = gBS->LoadImage (
''',
        '''      REPORT_STATUS_CODE (EFI_PROGRESS_CODE, PcdGet32 (PcdProgressCodeOsLoaderLoad));
      DEBUG ((
        DEBUG_INFO | DEBUG_LOAD,
        "[MineRISCraft-BDS] Boot%04x LoadImage begin buffer=%p size=%u\\n",
        (UINT32)OptionNumber,
        FileBuffer,
        (UINT32)FileSize
        ));
      Status = gBS->LoadImage (
''',
        "LoadImage begin diagnostics",
    )

    source = replace_once(
        source,
        '''                      &ImageHandle
                      );
    }

    if (FileBuffer != NULL) {
''',
        '''                      &ImageHandle
                      );
      DEBUG ((
        DEBUG_INFO | DEBUG_LOAD,
        "[MineRISCraft-BDS] Boot%04x LoadImage returned %r image=%p\\n",
        (UINT32)OptionNumber,
        Status,
        ImageHandle
        ));
    } else {
      DEBUG ((
        DEBUG_ERROR,
        "[MineRISCraft-BDS] Boot%04x has no loadable file buffer; status=%r\\n",
        (UINT32)OptionNumber,
        Status
        ));
    }

    if (FileBuffer != NULL) {
''',
        "LoadImage result diagnostics",
    )

    source_path.write_text(source, encoding="utf-8", newline="\n")
    print(f"Patched {source_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
