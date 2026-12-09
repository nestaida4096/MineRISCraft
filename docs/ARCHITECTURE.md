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

These are policy defaults, not yet a complete runtime scheduler. Each limit must be enforced by the corresponding VM, storage, or network boundary before the feature is enabled on a public server.

Sedna documents that its atomics do not lock backing memory and its FENCE/FENCE.I operations are no-ops. MineRISCraft therefore keeps SMP disabled. Do not expose multi-vCPU guests until emulator memory-ordering and atomic behavior has been verified or corrected upstream.

## Guest boot and storage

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

The network adapter must:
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

Implemented in the bootstrap branch:
- Architectury common/Fabric/NeoForge project structure.
- Sedna Maven dependency declaration.
- Common loader entry points.
- A synchronized server-side VM reservation ledger with count and RAM caps.
- Unit tests for reservation and release behavior.
- A CI build workflow.

Not implemented yet:
- Sedna machine construction and execution loop.
- ISO9660 / El Torito parsing and virtual block device.
- RISC-V UEFI firmware integration.
- VirtIO network device and host internet egress/NAT.
- Tick-budget scheduler and actual storage/network rate enforcement.
- VM persistence, GUI, and multiplayer control packets.

Do not describe the project as booting an ISO or having internet access until the corresponding end-to-end tests pass on both loaders.
