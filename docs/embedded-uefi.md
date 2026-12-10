# MineRISCraft custom UEFI

## Firmware packaging

MineRISCraft embeds OpenSBI and EDK2 RISC-V virt firmware in the common mod
resources. Run `bash tools/build-riscv-firmware.sh` on the firmware build host.
The script builds the firmware, applies the BDS diagnostics patch and
MineRISCraft EDK2 platform patch, then compresses the three images into
`common/src/main/resources/assets/mineriscraft/firmware/`. Gradle includes
those resources in both Fabric and NeoForge artifacts.

The generated firmware resource directory and raw firmware images are ignored by Git. The same build also writes third-party metadata and license notices to `common/src/main/resources/META-INF/mineriscraft/`. This metadata is packaged in both platform JARs. It records Sedna, OpenSBI and EDK II, including exact firmware source revisions and EDK II submodule commits. License files are copied from the pinned firmware checkouts, with the Sedna MIT notice maintained in `tools/licenses/`.

Released servers therefore need the mod JAR, not a separately installed
firmware directory.

## MineRISCraft platform devices

| Device | Guest address | Firmware interface |
| --- | ---: | --- |
| Linear framebuffer | `0x30000000` | GOP, 640x480, 32-bit BGRX |
| Absolute pointer mailbox | `0x10004000` | EFI Absolute Pointer protocol |
| Pointer device ID | `0x10004000` | `0x4d52504d` ("MRPM") |
| Pointer X / Y | `0x10004004` / `0x10004008` | 32-bit absolute coordinates |
| Pointer buttons | `0x1000400c` | bit 0 left, bit 1 right, bit 2 middle |
| Pointer sequence | `0x10004010` | increments for each host update |

The GOP DXE driver implements mode query, mode set and all four GOP BLT
operations against the Sedna framebuffer device. The pointer DXE driver
publishes the standard UEFI Absolute Pointer protocol and polls the MMIO
mailbox. The pointer is host-owned; guest writes to the mailbox are ignored.

## Graphical setup application

The EDK2 platform patch adds the MineRISCraft GOP and pointer drivers to the
DXE firmware volume and sets the platform Boot Manager menu file to
`MineRISCraftSetupApp.efi`.

The setup dashboard uses a dark, panel-based layout, the GOP for drawing,
and the HII Font protocol for text. English (`en-US`) and Japanese (`ja-JP`)
strings are included in the HII string package. The Language control changes
the standard `PlatformLang` UEFI variable. If a platform font cannot render a
localized glyph, the application falls back to English for that string.

A VM can be created without an ISO so the firmware setup remains accessible
before boot media is attached. An ISO can be attached later from the VM manager.

The UI supports both mouse and keyboard:
- Click a boot entry to select it.
- Use Move Up / Move Down to change BootOrder.
- Refresh asks EDK2's Boot Manager to reconnect devices and discover EFI boot
  applications on attached media.
- Boot starts the selected Boot#### option.
- Back returns to the firmware Boot Manager.

The boot list is refreshed through EDK2's boot-manager library, so media
enumeration, filesystem drivers, and EFI fallback paths remain owned by EDK2
rather than a second ISO parser in the setup application.

## Minecraft display and input bridge

Open the VM console and select **UEFI Display**. The screen shows the guest
framebuffer stream and forwards mouse coordinates/buttons to the server-side
pointer mailbox. Keyboard input is forwarded to the existing VirtIO keyboard;
Escape is forwarded to UEFI so the setup application can return to the Boot
Manager, while F10 or the on-screen Close control closes the Minecraft display.
The server validates VM ownership or operator permission before accepting
either input stream.

## Persistent UEFI variables

The EDK2 variable flash image is a template. Each VM creation request has a
persistent profile name (default: `default`). Names are restricted to 1-32
ASCII letters, digits, dots, underscores and hyphens. Profiles are stored
under:

```text
config/mineriscraft/vm-data/<owner-uuid>/<profile-name>/uefi-vars.fd.gz
```

The variable store is compressed and atomically replaced. It is checkpointed
every 60 seconds and again when a VM closes or the server shuts down. This
persists UEFI variables such as `BootOrder` and `PlatformLang` without
persisting guest RAM or disk contents. Different named profiles do not share
their NVRAM image.

## Current implementation boundary

The custom GOP and absolute pointer drivers, multilingual setup application,
BootOrder controls, EFI boot-option refresh, embedded firmware loader, and
persistent variable-store checkpointing are implemented in this branch.
The actual EDK2 build and in-game runtime have not yet been executed here;
firmware compilation and runtime verification remain necessary before calling
the feature release-ready.
