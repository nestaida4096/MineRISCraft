# MineRISCraft architecture

## Target matrix

- Minecraft: 1.21.1
- Java: 21
- Loaders: Fabric and NeoForge
- Shared implementation: Architectury common module
- Emulator: Maven Central `li.cil.sedna:sedna:5.2.0`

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

The CPU scheduler and I/O gates now enforce these ceilings when used by their adapters. The Sedna CPU adapter and VirtIO network transport still need to be connected before the limits cover a running guest end to end.

Sedna documents that its atomics do not lock backing memory and its FENCE/FENCE.I operations are no-ops. MineRISCraft therefore keeps SMP disabled. Do not expose multi-vCPU guests until emulator memory-ordering and atomic behavior has been verified or corrected upstream.

## Guest boot and storage

The implemented ISO layer validates the ISO-9660 primary volume descriptor, locates an El Torito catalog, validates its checksum, identifies a bootable EFI-platform entry, and exposes the original image through a read-only 2048-byte-sector block interface. A budgeted wrapper charges reads against the per-tick disk quota. It does not yet emulate a complete VirtIO block device.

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
- Sedna RV64GC CPU/RAM machine core with exact one-instruction debug stepping.
- Server-side VM lifecycle manager with reservation, scheduler registration, halt/fault cleanup and RAM release.
- Round-robin instruction scheduler with a shared per-tick instruction ceiling.
- Per-tick CPU, disk and network byte accounting.
- Read-only ISO-9660 block reader and El Torito EFI boot-entry validation.
- Budgeted ISO block-read facade.
- Guest egress destination filter and per-tick network-byte authorization gate.
- Unit tests for the ISO parser, resource gates, scheduler, and VM reservations.
- GitHub Actions build workflow configured for manual dispatch only.

Not implemented or not connected end to end yet:
- Full platform machine: UART, CLINT/PLIC wiring, SBI implementation and device-tree generation.
- VirtIO block device integration with the ISO reader.
- RISC-V UEFI firmware image, firmware execution, and successful ISO boot.
- VirtIO network device, host packet transport, NAT, DNS handling, and real guest internet access.
- Persistent VM lifecycle, GUI, multiplayer control packets, and server-side permission wiring.

The build and tests have not been executed. Run the workflow manually from the repository's Actions tab before treating this branch as build-verified. Do not describe the project as booting an ISO or having guest internet access until end-to-end tests pass on both loaders.

Do not describe the project as booting an ISO or having internet access until the corresponding end-to-end tests pass on both loaders.
