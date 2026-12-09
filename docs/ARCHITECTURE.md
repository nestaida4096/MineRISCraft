# MineRISCraft architecture

## Target matrix

- Minecraft: 1.21.1
- Java: 21
- Loaders: Fabric and NeoForge
- Shared implementation: Architectury common module
- Emulator: Maven Central `li.cil.sedna:sedna:2.0.10`

## Runtime ownership

A Minecraft integrated or dedicated server owns every guest VM. Clients send authenticated control requests and receive presentation/status updates; clients never instantiate a second copy of the guest CPU. VM ownership and permission checks are server-side.

Server policy is loaded from `config/mineriscraft/server.properties` at startup. Invalid settings disable VM creation rather than falling back to an unsafe configuration. Hard ceilings limit the maximum VM count (4), RAM (2 GiB aggregate), per-tick CPU work (500,000 instructions), disk reads (8 MiB), network accounting (2 MiB), and ISO size (8 GiB) even when administrators edit the file. A default example is in `docs/server.properties.example`.

The CPU, disk and network byte budgets are shared across all guests on a server, not granted independently to every VM. This prevents adding more guests from multiplying the host's per-tick work allowance.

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

Sedna's R5Board is now used as the platform foundation. It supplies the RV64 CPU, CLINT, PLIC, system controller, reset/power-off handling, boot trampoline and flattened device-tree generation. MineRISCraft maps bounded RAM at 0x80000000 and a 16550A UART at 0x10000000, routes the UART interrupt to PLIC source 10, and configures the serial console. The round-robin scheduler single-steps the CPU and advances platform devices without asking the CPU to run ahead. OpenSBI is built as the M-mode `fw_jump` stage; EDK2 is intended to run as its S-mode payload.

Sedna documents that its atomics do not lock backing memory and its FENCE/FENCE.I operations are no-ops. MineRISCraft therefore keeps SMP disabled. Do not expose multi-vCPU guests until emulator memory-ordering and atomic behavior has been verified or corrected upstream.

## Guest boot and storage

The ISO layer validates the ISO-9660 primary volume descriptor, locates an El Torito catalog, validates its checksum, and identifies a bootable EFI-platform entry. `Iso9660BlockDevice` adapts the 2048-byte ISO sectors to the 512-byte sector interface expected by Sedna's `VirtIOBlockDevice`, and charges the shared per-tick disk budget before reading each host sector. The VirtIO Block MMIO device is mapped at `0x10001000` and its interrupt is routed through PLIC source 1. A VirtIO Network MMIO device is also mapped at `0x10002000` with PLIC source 2. `GuestNetworkBridge` drains bounded Ethernet frames, parses IPv4/IPv6 destinations, applies the egress destination policy, and charges the per-tick network budget. It exposes a frame sink for the host NAT backend, which is not implemented yet.

The current platform uses the Sedna R5Board memory map: system controller at 0x01000000, CLINT at 0x02000000, PLIC at 0x0C000000, boot trampoline at 0x1000, UART at 0x10000000, and RAM at 0x80000000. The board builds a flattened device tree and places its address in the boot trampoline's a1 register. The UART is exposed as an ns16550a serial console and its interrupt is routed through PLIC source 10.

The intended boot path is:

1. The server installs an administrator-built OpenSBI `fw_jump.bin` at RAM base `0x80000000`.
2. The R5Board boot trampoline passes hart ID 0 and the generated DTB to OpenSBI.
3. OpenSBI jumps to EDK2's S-mode firmware in the code flash at `0x20000000`.
4. EDK2 code and variable images are mapped at `0x20000000` and `0x22000000`, respectively; both images are 32 MiB.
5. The server validates an administrator-selected ISO and maps it through Sedna's VirtIO Block device at `0x10001000` (PLIC source 1).
6. UEFI discovers the VirtIO block device and loads the ISO's EFI boot application.
7. The guest OS continues booting from the selected image.

`tools/build-riscv-firmware.sh` builds OpenSBI and EDK2 locally. It stages the resulting `fw_jump.bin`, `RISCV_VIRT_CODE.fd`, and `RISCV_VIRT_VARS.fd` under the ignored `run/firmware/` directory. Call `VmRuntimeManager.installFirmware` and `attachIso` before the first server tick to install them and regenerate the DTB.

Important firmware limitation: the current `FirmwareFlashDevice` is a byte-addressable memory-backed flash window, not a full CFI command-set implementation. EDK2 variable-store programming and full UEFI boot are therefore not yet verified. Do not treat firmware image staging as a successful UEFI boot.

Sedna is the CPU/emulator dependency. Its R5Board does not supply OpenSBI or EDK2; MineRISCraft now has a local build/staging script and memory-map integration for those images. Full CFI flash command behavior and end-to-end firmware boot validation remain incomplete.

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

The VM scheduler is attached to Architectury's server post-tick event. It runs a bounded round-robin slice and enforces the shared instruction ceiling. It must not allow guest execution to monopolize the Minecraft tick thread. The configured instruction budget is a ceiling for the scheduler, not a promise of a fixed amount of guest progress per tick.

Storage and network operations require independent queues and quotas. A slow ISO read or blocked network peer must not stall the Minecraft server thread.

## Current implementation status

Implemented in the feature branch:
- Architectury server lifecycle/tick integration with per-server VM runtime ownership.
- Permission-checked C2S create/stop packets and S2C status updates.
- Client VM control screen opened with the O key; Fabric and NeoForge client entry points.
- Server-side ISO name-only resolution with canonical-path/symlink containment checks; no client-supplied host paths.
- Architectury common/Fabric/NeoForge project structure and Sedna dependency declaration.
- Server-side VM reservation ledger with count and RAM caps.
- Sedna R5Board platform integration: RV64 CPU, CLINT, PLIC, system controller, boot trampoline and DTB generation.
- Bounded guest RAM and 16550A UART mapping, UART interrupt routing and serial input/output.
- Exact one-instruction CPU stepping with platform-device servicing.
- Server-side VM lifecycle manager with reservation, scheduler registration, halt/fault cleanup and RAM release.
- Round-robin instruction scheduler with a shared per-tick instruction ceiling.
- Per-tick CPU, disk and network byte accounting.
- Read-only ISO-9660 reader and El Torito EFI boot-entry validation.
- 512-byte-sector ISO backing adapter connected to Sedna's VirtIO Block MMIO device.
- Budgeted ISO block reads and pre-boot DTB refresh.
- Guest egress destination filter and per-tick network-byte authorization gate.
- VirtIO Network MMIO device, DTB node, PLIC interrupt, bounded frame bridge and IPv4/IPv6 destination parser.
- Unit tests for ISO parsing/sector translation, firmware flash access, resource gates, scheduler, and VM reservations.
- GitHub Actions build workflow configured for manual dispatch only.

Not implemented or not connected end to end yet:
- OpenSBI/EDK2 build and image staging plus pflash memory-map integration are implemented; actual firmware handoff is not yet verified because the CFI flash protocol is incomplete.
- VirtIO block boot from a real ISO has not been verified end to end.
- Full CFI flash command semantics and persistent EDK2 variable-store writes are not implemented.
- Full CFI flash command semantics, persistent EDK2 variable-store writes, and verified OpenSBI-to-EDK2-to-ISO boot.
- Host-side Ethernet egress transport, DHCP/DNS services, TCP/UDP user-mode NAT, and real guest internet access.
- Persistent VM state across server restarts and guest console streaming. Advanced server limits are configured in server.properties; the in-game screen currently provides create/stop controls.

The build and tests have not been executed. Run the workflow manually from the repository's Actions tab before treating this branch as build-verified. The O-key screen sends control packets; server creation follows the `requireOperator` setting and uses server-side firmware/ISO directories. Resource limits are loaded from server.properties and require a restart to change. Do not describe the project as booting an ISO or having guest internet access until end-to-end tests pass on both loaders.

