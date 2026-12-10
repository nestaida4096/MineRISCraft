# Embedded UEFI firmware and setup experience

## Packaging model

MineRISCraft ships OpenSBI and EDK2 RISC-V virt firmware inside the mod JAR.
The firmware build remains a reproducible build-time step; released servers will
not need a separately installed firmware directory.

Run `bash tools/build-riscv-firmware.sh`. The build stages the three images
under `run/firmware/` and compresses them into
`common/src/main/resources/assets/mineriscraft/firmware/`. The generated
resource directory is git-ignored and is included by Gradle's normal resource
processing before the common code is shaded into Fabric and NeoForge JARs.

The EDK2 variable-store image is a template. Each VM load receives its own
writable byte array so one guest cannot mutate another guest's in-memory
template. Persistent per-world/per-VM variable storage will be implemented
separately with atomic writes and strict path/size limits.

## UEFI setup UI direction

The setup experience is a guest-side UEFI application, independent of the
Minecraft overlay. It will use UEFI Boot Services, HII configuration
infrastructure, and MineRISCraft's guest graphics/input devices. The intended
visual language is a modern firmware dashboard: dark neutral surfaces,
restrained accent color, clear boot-device cards, readable status, keyboard
navigation, and compact advanced settings. Serial console interaction remains
available as a fallback.

The current EDK2 payload is still upstream RISC-V virt firmware with
MineRISCraft diagnostics. This packaging milestone does not claim the custom
graphical setup application or GOP driver is complete. Those require a verified
guest graphics protocol path and will be introduced as separate EDK2 changes.
