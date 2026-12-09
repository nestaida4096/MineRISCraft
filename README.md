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

This repository is being bootstrapped. ISO parsing, UEFI firmware integration, guest internet forwarding, VM lifecycle management, and the multiplayer quota system are planned components; they are not yet implemented.

## Build

Use JDK 21 and Gradle 8.10.2 or a compatible Gradle installation.

    gradle build

## Third-party dependency

Sedna is consumed from Maven Central as li.cil.sedna:sedna:2.0.10. See https://github.com/fnuecke/sedna and its MIT license. Sedna is a dependency of this project; no code is taken from the separate RISC-V-VM-for-Rhino repository.