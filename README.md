# MineRISCraft

MineRISCraft is a Minecraft 1.21.1 mod project that embeds the Sedna RISC-V emulator and exposes virtual-machine features in Minecraft.

## Supported platforms

- Fabric
- NeoForge
- Architectury API shared code

Java 21 is required.

## Goals

- Load guest ISO images from user-selected files.
- Provide a RISC-V virtual machine based on Sedna.
- Integrate a UEFI-capable firmware path for guest boot.
- Provide guest internet access through a host-managed NAT/forwarding layer (not an isolated in-game virtual network).
- Support multiplayer with server-authoritative VM execution and strict resource quotas.

## Multiplayer safety and resource policy

The server owns VM execution. Clients do not run duplicate guest machines. The server enforces VM count, guest RAM, CPU instruction, ISO storage-read and outbound-byte accounting limits. Initial VM creation is operator-only; each guest can be stopped by its owner or an operator.

## Emulator constraints

Sedna currently documents that its atomic operations do not lock underlying memory and that its FENCE/FENCE.I operations are no-ops. Therefore MineRISCraft will initially use one virtual CPU per guest. SMP must remain disabled until the emulator's concurrency semantics are demonstrably safe.

## Development status

The current feature branch includes a Sedna R5Board platform (RV64 CPU, CLINT, PLIC, system controller, boot trampoline and DTB generation), bounded RAM, a 16550A serial console, and a round-robin server-side VM lifecycle. ISO-9660 / El Torito images are exposed through Sedna VirtIO Block. OpenSBI and EDK2 firmware are built locally and compressed into the common mod resources. The MineRISCraft EDK2 platform patch adds a 640x480 GOP driver, a host-fed absolute-pointer protocol, and a graphical setup application with English/Japanese HII strings, mouse/keyboard navigation, EFI boot-option refresh and BootOrder editing. The Minecraft VM console includes a live UEFI display screen with mouse and keyboard forwarding. UEFI variables are checkpointed to compressed, atomic files by named VM profile and restored on the next creation. Architectury server tick/lifecycle events, configurable operator permission checks, multiplayer control/status packets, and an O-key VM control screen are wired up. Server policy is stored in `config/mineriscraft/server.properties`; bootable ISO files are stored in `config/mineriscraft/isos/`. Full CFI flash command semantics and end-to-end UEFI ISO boot/runtime verification remain outstanding. A VirtIO network interface is mapped into the guest, and a bounded frame-bridge API plus egress policy are implemented. The bridge is not yet connected to a host-side NAT transport.

## Build

Build execution is intentionally manual. Open the repository's **Actions** tab, select **Manual Build**, and choose **Run workflow**. The workflow does not run automatically on pushes or pull requests.

To build the RISC-V firmware locally on Linux, install a RISC-V GCC cross-toolchain and the EDK2 host build dependencies, then run `bash tools/build-riscv-firmware.sh`. The script builds OpenSBI/EDK2, packages compressed firmware resources under `common/src/main/resources/`, and generates third-party provenance and license metadata under `META-INF/mineriscraft/`; Gradle includes them in both Fabric and NeoForge mod JARs. Guests automatically install the embedded firmware when the bundle is present, so released servers do not need a separate firmware directory. Generated firmware resources and raw images are not committed. Put bootable EFI ISO files in `config/mineriscraft/isos/`.

The server creates a conservative `server.properties` on first startup. Defaults allow one guest, 512 MiB guest RAM, 200,000 instructions/tick, 2 MiB disk reads/tick, 256 KiB network accounting/tick, and operator-only creation. Changes require a server restart; hard safety ceilings are enforced even if the file is edited.

Press **O** in-game to open the VM control screen. Only authorized players can create guests; owners or operators can stop them.

For a local mod build, use JDK 21 and Gradle 8.10.2 or a compatible Gradle installation:

    gradle build

## Third-party components and notices

The mod artifacts include Sedna as a shaded Java library and embed OpenSBI and EDK II firmware images. The firmware build generates `META-INF/mineriscraft/third-party.json` with exact source revisions, EDK II submodule revisions, distribution paths and license-file inventory, plus `THIRD-PARTY-NOTICES.md` and the collected license texts. Sedna's version is taken from `gradle.properties`; OpenSBI and EDK II are checked out at the pinned refs in `tools/build-riscv-firmware.sh`. EDK II is patched at build time by MineRISCraft-owned patch scripts. No code is taken from the separate RISC-V-VM-for-Rhino repository.