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

The server owns VM execution. Clients do not run duplicate guest machines. The implementation will enforce configurable caps for VM count, guest RAM, CPU execution budget, storage I/O, and network traffic. Defaults will be conservative and administrators will be able to disable VM creation.

## Emulator constraints

Sedna currently documents that its atomic operations do not lock underlying memory and that its FENCE/FENCE.I operations are no-ops. Therefore MineRISCraft will initially use one virtual CPU per guest. SMP must remain disabled until the emulator's concurrency semantics are demonstrably safe.

## Development status

The current feature branch includes an ISO-9660 / El Torito metadata reader, a read-only ISO block interface, a bounded round-robin VM scheduler, per-tick resource accounting, and a conservative guest egress policy. The Sedna R5Board platform (RV64 CPU, CLINT, PLIC, system controller, boot trampoline and DTB generation) is connected to bounded guest RAM, a 16550A serial console, and the server-side lifecycle manager. This is not yet a complete bootable VM: The ISO reader is connected to Sedna VirtIO Block, and a local OpenSBI/EDK2 firmware build-and-staging path is included. Full CFI flash semantics and a verified UEFI ISO boot are still outstanding, as are VirtIO networking/NAT and in-game server event/network wiring.

## Build

Build execution is intentionally manual. Open the repository's **Actions** tab, select **Manual Build**, and choose **Run workflow**. The workflow does not run automatically on pushes or pull requests.

To build the RISC-V firmware locally on Linux, install a RISC-V GCC cross-toolchain and the EDK2 host build dependencies, then run `bash tools/build-riscv-firmware.sh`. The generated images are kept under `run/firmware/` and are not committed.

For a local mod build, use JDK 21 and Gradle 8.10.2 or a compatible Gradle installation:

    gradle build

## Third-party dependency

Sedna is consumed from Maven Central as li.cil.sedna:sedna:5.2.0. See https://github.com/fnuecke/sedna and its MIT license. Sedna is a dependency of this project; no code is taken from the separate RISC-V-VM-for-Rhino repository.