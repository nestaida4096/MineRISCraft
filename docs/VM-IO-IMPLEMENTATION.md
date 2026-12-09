# VM console, devices, display and audio implementation

This document records the current implementation on `feature/xml-vm-manager-ui`. It intentionally distinguishes host-side device plumbing from guest firmware/OS driver support.

## Implemented host-side plumbing

### UART console
- The existing 16550A UART remains mapped at `0x10000000`, PLIC source 10.
- The VM worker samples up to 256 UART output bytes per VM every 50 ms; the server sends queued output when its packet pump runs.
- Output is sent only to the VM owner's currently connected player.
- Console input is limited to 256 characters, receives a CR terminator, and is accepted only from the VM owner or an operator.
- Client output is kept in a bounded per-VM text buffer (8 KiB, at most 32 VMs).
- The VM manager opens a separate console screen for output, text input and opt-in keyboard capture.

### VirtIO keyboard
- Sedna's VirtIO input keyboard is mapped at `0x10003000`, PLIC source 3.
- Its device-tree provider advertises a VirtIO-MMIO transport.
- The dedicated UART console screen forwards a basic GLFW-to-Linux-evdev key mapping only after the user explicitly enables the Keyboard capture toggle. Its text field retains normal text editing.
- Keyboard packets contain a guest UUID, evdev key code and pressed/released state. The server checks VM ownership/operator permission before injection.

### Device inventory
The VM snapshot now reports actual attached devices and their current MMIO addresses:
- 16550A UART: `0x10000000`, IRQ 10.
- VirtIO block: `0x10001000`, IRQ 1, when an ISO is attached.
- VirtIO network: `0x10002000`, IRQ 2.
- VirtIO keyboard: `0x10003000`, IRQ 3.
- PCM audio endpoint: `0x10005000`.
- EDK2 pflash windows: `0x20000000` and `0x22000000`.
- Linear framebuffer: `0x30000000`, 640x480, XRGB8888.

### Software framebuffer and thumbnails
- A 640x480 XRGB8888 software framebuffer is mapped as a guest-visible MMIO memory region at `0x30000000`.
- Its device-tree node advertises `simple-framebuffer`, width, height, stride and format.
- The VM worker copies the guest framebuffer, reduces it to a 160x120 PNG once per second and places only the newest frame in a bounded mailbox; the server tick sends it to the owning client.
- PNG frame payloads are limited to 1 MiB and charged against the shared per-tick VM network byte budget. Client caches are limited to 16 VMs.
- The client uploads received frames as dynamic Minecraft textures and renders the selected VM's preview in the details panel.
- Before the guest writes pixels, the preview displays "No display signal".

Important: this is the host-side software framebuffer and preview path. It is not yet a complete UEFI GOP implementation. EDK2 does not automatically expose a GOP mode for this custom device. A firmware-side GOP driver must be added to the EDK2 build and must program the framebuffer mode before an EFI application or OS loader can use it. The Linux simple-framebuffer binding also needs to be verified against the generated DTB and the exact kernel being booted.

### PCM audio endpoint
- A MineRISCraft-specific polling PCM MMIO device is mapped at `0x10005000`.
- Register values identify the endpoint as `MRSA`, 48 kHz, signed 16-bit little-endian stereo.
- Guest reads the format registers at offsets `0x00`–`0x10`; writes to the data window at offset `0x100` enter a bounded 64 KiB FIFO.
- The server drains at most 12 KiB per VM per server tick and sends PCM packets to the owner, subject to the shared per-tick VM network byte budget.
- The client uses a bounded queue and a Java Sound playback worker.

Important: this is a custom MMIO PCM endpoint, not the standard VirtIO-Sound device. A guest firmware/OS driver is still required to discover this ABI and write PCM samples. The Java Sound path is separate from Minecraft's normal sound mixer and may not be available on every client audio environment.

## VM execution scheduling

- Guest CPU execution now runs on a dedicated daemon worker named `MineRISCraft-VM-CPU`, not inside `SERVER_POST`.
- The worker uses 1 ms fixed-delay slices. Each slice can request up to one twentieth of the 50 ms instruction budget; the full interval remains capped by the configured instruction, disk and network budgets.
- The scheduler gives each guest a round-robin batch of at most 25,000 instructions per visit, while a worker slice may execute multiple guest batches up to one twentieth of `maxInstructionsPerTick`.
- The scheduler remains round-robin across guests. Sedna VM operations are serialized through the runtime manager and VM methods, so a worker slice can briefly contend with a server-thread device operation. The slice cap bounds, but does not eliminate, that contention.
- UART, framebuffer and PCM device sampling run on the worker into bounded mailboxes. Packet sending and player lookup remain on the logical server thread. VM CPU execution no longer waits for those polls.
- Server shutdown stops and joins the worker before releasing guest devices and RAM.

### Batched interpreter execution

- The previous worker invoked Sedna's debugger single-step API once per guest instruction. That path intentionally runs the interpreter in single-step mode and prevents Sedna from using its normal multi-instruction trace loop.
- The worker now calls `R5Board.step(cycles)` through `SednaVm.executeInstructions`. Sedna's normal interpreter can execute sequential instructions inside a trace before returning to the scheduler.
- Each scheduler visit is bounded to 25,000 requested cycles/instructions. The scheduler records actual retired instructions and shares the 50 ms accounting budget across guests.
- Sedna can finish a trace past the requested cycle boundary and repay that cycle debt on a later call. Therefore actual retired instructions are accounted from the CPU counter rather than assumed equal to the requested batch size.
- The default instruction budget is now 5,000,000 per 50 ms interval (a nominal ceiling of 100 million instructions/s); the server config hard ceiling is 20,000,000 per interval. This is a resource limit, not a speed guarantee. The previous observed 4.5–6 million instructions/s has not yet been remeasured with batched execution.
- A Java interpreter remains fundamentally different from native RISC-V execution. Matching a physical CPU's throughput is not promised; JIT/native execution would be a separate major engineering project.

## Worker-side device I/O sampling

- UART output is sampled by the VM worker every 50 ms into a bounded per-guest queue (16 chunks, 256 bytes each).
- PCM is sampled every 10 ms into a bounded per-guest queue (8 chunks, at most 12 KiB each); oldest chunks are dropped on overflow to prevent unbounded latency and memory growth.
- Framebuffer memory is copied and reduced to a 160x120 PNG thumbnail by the VM worker once per second. Only the newest pending frame is retained per guest.
- The server tick thread now only drains these bounded mailboxes, applies the shared network-byte budget, resolves the owning player and sends packets. It no longer reads UART/framebuffer/audio device state or performs PNG encoding.
- Mailboxes are cleared when the worker shuts down. Entries for guests removed by halt/fault/close are pruned during sampling.
- The scheduler registry is protected separately from the runtime-manager lock, so the whole instruction slice does not hold the manager lock and does not block ordinary server-side VM lookups. Each Sedna VM operation is synchronized on that VM, preventing simultaneous CPU/device access. A framebuffer copy/PNG encode still briefly pauses that guest's next instruction while its VM lock is held.

## Not yet complete

- A firmware-side UEFI GOP driver for the MineRISCraft framebuffer.
- A guest Linux framebuffer driver or verified generic simple-framebuffer boot path.
- A standard VirtIO-Sound implementation and guest driver.
- Full keyboard layout coverage, key repeat, international input and focus/capture controls.
- Framebuffer/audio rate control tied into the shared network byte budget.
- Device hot-plug after guest firmware execution.
- Verification of actual guest display output, thumbnail correctness and audible guest PCM.

## Added tests

- `GuestFramebufferDeviceTest`: framebuffer size and little-endian pixel read/write.
- `GuestPcmAudioDeviceTest`: PCM identification registers, FIFO write and complete stereo-frame draining.

These tests have been added but have not been executed in this change.

## Verification status

No Gradle build, test task, Minecraft runtime test or GitHub Actions run was performed. Treat all new code as unverified until the project owner runs the build and tests. In particular, confirm the exact Minecraft 1.21.1 mappings for the dynamic texture API, both Fabric and NeoForge packaging, dedicated-server class loading, and that the framebuffer/audio device-tree nodes are accepted by EDK2/Linux.
