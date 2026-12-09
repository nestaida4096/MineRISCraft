# MineRISCraft VM Manager UI

The VM manager is defined by `assets/mineriscraft/ui/vm_manager.xml`. The XML file owns navigation labels and feature availability metadata. Java remains responsible for Minecraft widgets, packet handling, authorization, VM execution, device emulation, and rendering. XML must never name arbitrary Java classes or invoke methods.

## Implemented in the initial UI phase

- O-key opens the XML-defined manager shell.
- The Machines view requests a server-side VM snapshot on open and on Refresh.
- The list shows UUID, RAM, run state, guest PC, retired instruction count, ISO attachment, and network-device presence.
- VM list results are filtered on the server: operators can inspect all guests; other players see only guests they own.
- Existing create and stop/close requests remain server-authorized.
- XML parsing disables DTDs, external entities, external DTD access, external schema access, XInclude, and entity expansion.

## Planned pages

| Page | Planned responsibility |
| --- | --- |
| Machines | VM creation, list, selection, deletion |
| VM Details | UUID, owner, CPU, RAM, uptime, execution state |
| Devices | Enumerate registered devices, MMIO ranges, IRQs |
| Storage | List ISO and virtual disks; attach/eject media |
| Display | Guest framebuffer backed by a virtual display device; first target is UEFI GOP / 2D framebuffer |
| Console | UART output and bounded keyboard input |
| Audio | Guest PCM output and Minecraft-side playback |
| Settings | Per-VM configuration and resource limits |

## Display implementation direction

Start with a software framebuffer and a guest-visible device interface. The guest firmware/OS must be able to discover and program the device; the client then receives bounded frame updates and uploads them to a Minecraft texture. UEFI GOP support requires a GOP-capable firmware driver or an explicitly designed firmware integration; drawing a framebuffer only in the Minecraft client is not sufficient.

3D acceleration is out of scope for the first display milestone.

## Audio implementation direction

Audio requires a guest-visible virtual audio device, a bounded PCM ring buffer, server/client transport, and client playback. A UI volume slider alone is not an audio implementation.

## Current limitations

- VM registrations are currently runtime-only and are lost when the Minecraft server stops.
- The current create screen accepts a server-side ISO filename and RAM amount.
- The current stop/close operation releases the VM; it is not a persistent VM-library delete operation.
- No VM thumbnail, virtual display, guest audio device, disk hot-plug after boot, or guest keyboard console path is implemented yet.
- Feature tabs marked `planned` are deliberately not presented as working controls.

## Verification

No Gradle build or GitHub Actions run is performed as part of this change. Build and runtime compatibility must be checked by the project owner before treating the UI phase as verified.
