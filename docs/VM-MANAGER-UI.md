# MineRISCraft VM Manager UI

The VM manager is defined by `assets/mineriscraft/ui/vm_manager.xml`. XML owns navigation labels and feature availability metadata. Java remains responsible for Minecraft widgets, packet handling, authorization, VM execution, device emulation, and rendering. XML must never name arbitrary Java classes or invoke methods.

## Implemented so far

- O-key opens the XML-defined manager shell.
- The Machines view requests a server-side VM snapshot on open and on Refresh.
- VM rows can be selected by clicking them.
- Snapshots show UUID, RAM, run state, guest PC, retired instruction count, uptime, firmware presence, ISO attachment, and network-device presence.
- The selected VM details show the currently configured UART, VirtIO block, VirtIO network, and pflash MMIO/IRQ descriptors.
- VM list results are filtered on the server: operators can inspect all guests; other players see only guests they own.
- Create and stop/close requests remain server-authorized.
- ISO attach and eject requests are available for an existing selected VM. The current virtual block device implementation permits eject only before guest firmware execution starts; it is not hot-unplug.
- ISO paths are resolved only under the server's configured `config/mineriscraft/isos` directory.
- XML parsing disables DTDs, external entities, external DTD access, external schema access, XInclude, and entity expansion.

## Remaining milestones

| Order | Feature | Status |
| --- | --- | --- |
| 1 | VM selection, detailed information, uptime | Initial implementation |
| 1 | Periodic live-frame thumbnails | Blocked on guest display/framebuffer |
| 2 | Device inventory and disk attach/eject | Partial: static current-device descriptors; ISO attach/eject before boot |
| 3 | UART console and guest keyboard input | Not implemented |
| 4 | Guest-visible software framebuffer device | Not implemented |
| 5 | UEFI GOP integration and Minecraft texture streaming | Not implemented |
| 6 | Guest audio device, PCM transport and playback | Not implemented |

## Thumbnail policy

A VM thumbnail must be derived from that VM's actual guest display output. It must not be a generated placeholder, a VM icon, or a static image chosen by VM name.

After the framebuffer pipeline exists, capture a bounded preview frame periodically (initial target: at most once per second per VM), downscale it to a small preview size, and use the latest successfully received frame in the VM list. The preview transport must be size-limited and rate-limited. Before the first valid frame, show an explicit "No display signal" state. A halted VM may retain its last captured frame, marked stale.

## Display implementation direction

Start with a software framebuffer and a guest-visible device interface. The guest firmware/OS must be able to discover and program the device; the client then receives bounded frame updates and uploads them to a Minecraft texture. UEFI GOP support requires a GOP-capable firmware driver or an explicitly designed firmware integration; drawing a framebuffer only in the Minecraft client is not sufficient.

3D acceleration is out of scope for the first display milestone.

## Console implementation direction

UART output must be drained with a bounded byte budget and delivered to authorized clients. Keyboard input must be sent to the server, checked against VM ownership/operator permissions, and injected through the existing 16550A UART input path. Input packets need strict length limits.

## Audio implementation direction

Audio requires a guest-visible virtual audio device, a bounded PCM ring buffer, server/client transport, and client playback. A UI volume slider alone is not an audio implementation.

## Current limitations

- VM registrations are runtime-only and are lost when the Minecraft server stops.
- The current create screen accepts a server-side ISO filename and RAM amount.
- The current stop/close operation releases the VM; it is not a persistent VM-library delete operation.
- No VM thumbnail, virtual display, guest audio device, disk hot-plug after boot, or guest keyboard console path is implemented yet.
- Feature tabs marked `planned` are deliberately not presented as working controls.

## Verification

No Gradle build or GitHub Actions run is performed as part of this change. Build and runtime compatibility must be checked by the project owner before treating these changes as verified.
