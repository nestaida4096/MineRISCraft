# MineRISCraft architecture

## Target matrix

- Minecraft: 1.21.1
- Java: 21
- Loaders: Fabric and NeoForge
- Shared implementation: Architectury common module
- Emulator: Maven Central `li.cil.sedna:sedna:2.0.10`

## Runtime ownership

A Minecraft integrated or dedicated server owns every guest VM. Clients send authenticated control requests and receive presentation/status updates; clients never instantiate a second copy of the guest CPU. VM ownership and permission checks are server-side.

The first multiplayer profile is intentionally conservative:

| Limit | Initial default |
| --- | ---: |
| Active guests per server | 1 |
| Guests per owner | 1 |
| Guest RAM | 512 MiB |
| Total guest RAM | 512 MiB |
| Instruction budget | 200,000 instructions/tick |
| Storage I/O budget | 2 MiB/tick |
| Internet egress budget | 256 KiB/tick |
| Guest CPU topology | 1 vCPU |

Sedna's R5Board is now used as the platform foundation. It supplies the RV64 CPU, CLINT, PLIC, system controller, reset/power-off handling, boot trampoline and flattened device-tree generation. MineRISCraft maps bounded RAM at 0x80000000 and a 16550A UART at 0x10000000, routes the UART interrupt to PLIC source 10, and configures the serial console. The round-robin scheduler single-steps the CPU and advances platform devices without asking the CPU to run ahead. SBI firmware/runtime is still a separate boot-stage requirement.

Sedna documents that its atomics do not lock backing memory and its FENCE/FENCE.I operations are no-ops. MineRISCraft therefore keeps SMP disabled. Do not expose multi-vCPU guests until emulator memory-ordering and atomic behavior has been verified or corrected upstream.

## Guest boot and storage

The implemented ISO layer validates the ISO-9660 primary volume descriptor, locates an El Torito catalog, validates its checksum, identifies a bootable EFI-platform entry, and exposes the original image through a read-only 2048-byte-sector block interface. A budgeted wrapper charges reads against the per-tick disk quota. It does not yet emulate a complete VirtIO block device.

The current platform uses the Sedna R5Board memory map: system controller at 0x01000000, CLINT at 0x02000000, PLIC at 0x0C000000, boot trampoline at 0x1000, UART at 0x10000000, and RAM at 0x80000000. The board builds a flattened device tree and places its address in the boot trampoline's a1 register. The UART is exposed as an ns16550a serial console and its interrupt is routed through PLIC source 10.

The intended boot path is:

1. An authorized server-side user selects an ISO that the server process can read.
2. The server validates file size, access policy, and image format.
3. The ISO is exposed as a read-only block device to the guest.
4. A RISC-V UEFI firmware image (planned EDK2/RISC-V integration) starts first.
5. UEFI discovers the virtual block device and loads the ISO's EFI boot application.
6. The guest OS continues booting from the selected image.

Sedna is the CPU/emulator dependency; it does not by itself provide a complete UEFI firmware implementation or a finished ISO boot pipeline. VirtIO block integration, firmware packaging, and boot validation remain implementation tasks.

Guest images are runtime data and must not be committed to this repository. Dedicated servers should only load images from an administrator-configured directory. Client-supplied paths must never be interpreted as server filesystem paths.

## Internet connectivity

The requirement is real internet access from the guest OS, not an isolated Minecraft-only virtual network.

The planned data path is:

`Guest TCP/IP stack -> VirtIO network device -> server-side egress/NAT adapter -> host network -> Internet`

A conservative egress destination policy and per-tick network-byte gate are implemented as reusable boundaries. They are not a network transport: there is no VirtIO NIC, host packet forwarding, DNS proxy, or NAT backend yet. The eventual network adapter must:
- provide outbound internet access through the host's permitted network path;
- keep guest addressing and packet forwarding internal to the implementation;
- deny unsolicited inbound connections by default;
- prevent access to loopback, link-local, private management, and other host/server-protected destinations unless an administrator explicitly allows them;
- enforce per-guest byte rates, connection counts, and timeouts;
- never let a remote player choose arbitrary host interface names, routes, or bind addresses.

This is host-mediated internet egress. It is not intended to create a player-to-player virtual LAN. The exact transport backend must be selected and tested on Windows, Linux, and macOS before claiming cross-platform internet support.

## Resource scheduling

The VM scheduler must run bounded work on the server tick or a dedicated bounded worker. It must not allow guest execution to monopolize the Minecraft tick thread. The configured instruction budget is a ceiling for the scheduler, not a promise of a fixed amount of guest progress per tick.

Storage and network operations require independent queues and quotas. A slow ISO read or blocked network peer must not stall the Minecraft server thread.

## Current implementation status

Implemented in the feature branch:
- Architectury common/Fabric/NeoForge project structure and Sedna dependency declaration.
- Server-side VM reservation ledger with count and RAM caps.
- Sedna R5Board platform integration: RV64 CPU, CLINT, PLIC, system controller, boot trampoline and DTB generation.
- Bounded guest RAM and 16550A UART mapping, UART interrupt routing and serial input/output.
- Exact one-instruction CPU stepping with platform-device servicing.
- Server-side VM lifecycle manager with reservation, scheduler registration, halt/fault cleanup and RAM release.
- Round-robin instruction scheduler with a shared per-tick instruction ceiling.
- Per-tick CPU, disk and network byte accounting.
- Read-only ISO-9660 block reader and El Torito EFI boot-entry validation.
- Budgeted ISO block-read facade.
- Guest egress destination filter and per-tick network-byte authorization gate.
- Unit tests for the ISO parser, resource gates, scheduler, and VM reservations.
- GitHub Actions build workflow configured for manual dispatch only.

Not implemented or not connected end to end yet:
- SBI runtime/firmware integration (OpenSBI) and firmware handoff to UEFI.
- VirtIO block device integration with the ISO reader.
- RISC-V UEFI firmware image, firmware execution, and successful ISO boot.
- VirtIO network device, host packet transport, NAT, DNS handling, and real guest internet access.
- Persistent VM lifecycle, GUI, multiplayer control packets, and server-side permission wiring.

The build and tests have not been executed. Run the workflow manually from the repository's Actions tab before treating this branch as build-verified. Do not describe the project as booting an ISO or having guest internet access until end-to-end tests pass on both loaders.

