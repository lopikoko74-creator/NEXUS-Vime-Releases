# NEXUS Vime Launcher: x86_64 runtime architecture

## Verified input and host

- The inspected VimeWorld Debian package declares `Architecture: amd64`.
- The target POCO F6 declares Android ARM64 (`arm64-v8a`).
- The current Android app installs the official amd64 DEB into the app-private Debian guest and starts its x86_64 launcher through Box64. A usable launcher window and gameplay are not yet confirmed.
- On-device PRoot test on Xiaomi 24069PC21G / Android 16 (API 36) passed: PRoot v3.4.2-dirty, `process_vm = yes`, `seccomp_filter = yes`, Android child command exit code 0.

## Implemented single-app runtime architecture

1. **Android host layer (Kotlin):** UI, file picker, package inspection, lifecycle, logs and storage under the app's private files directory.
2. **Native Android ARM64 launcher:** a host-side executable built for Android/Bionic. It must not be confused with a Linux/glibc executable.
3. **Rootless Linux filesystem:** a Debian ARM64 glibc root filesystem unpacked into app-private storage on first setup. It must not require root, Termux, or a separately installed app.
4. **Root filesystem supervisor:** Android ARM64 PRoot. Its API 23 build now reports `process_vm = yes` and successfully executes an Android child process on the target POCO F6.
5. **x86_64 translation:** build or package Box64 for ARM64 Linux inside the guest Linux environment, with ARM64 host libraries available in that guest. Box64 is not a standalone Android compatibility switch.
6. **Application dependencies:** resolve only after the complete DEB `Depends` field and package payload are inspected. Keep x86_64 libraries and ARM64 host libraries clearly separated.
7. **Graphics and input:** prove a supported path from the Linux guest to Android's graphics surface and touch input. A working shell is not proof that the graphical launcher or Minecraft can render.

## PRoot provenance and validation

- Initial API 21 prebuilt reported `process_vm = no` on POCO F6.
- Replacement source snapshot: `localdesktop/localdesktop.github.io`, commit `f5b11b51b87b2fed1904f049212a71bbf4afa4ac`.
- Vendored PRoot source: `termux/proot` commit `ab2e3464d04483b98a0614b470f3f8950d5a6468`.
- Cross-compiled with Android NDK 23.2.8568313 and API 23.
- On-device report confirms all three ELF payloads and successful child execution.

## Debian ARM64 provisioning implementation (0.6.1)

- Pinned Debian Bookworm AArch64 rootfs archive from termux/proot-distro v4.17.3.
- Download is bounded by exact expected size and checked against a pinned SHA-256 before extraction.
- Extracts to an app-private staging directory using Apache Commons Compress, including USTAR prefix fields, PAX extended paths and GNU long-name/link records. Preserves root-relative `./etc/...` entries and strips wrapper components before the first recognized Linux root directory, rejects absolute and parent-traversal paths, checks parent symlinks, checks rootfs markers, then activates by directory rename.
- 0.6.0 device attempt failed final marker validation after extraction. Version 0.6.1 added wrapper-directory-aware root-path normalization and marker diagnostics.
- Verified on POCO F6 / Android 16 with 0.6.1: PRoot exit code 0; guest marker present; `aarch64`; `glibc 2.36`; Debian GNU/Linux 12 (bookworm); `/usr/bin/dpkg` present. All app smoke-test checks passed.
- Unit tests cover root-relative path preservation, PAX long paths and traversal rejection. Production XZ input is passed to one TAR parser (no nested TAR wrapper). Guest smoke test validates `glibc 2.x` output from `getconf GNU_LIBC_VERSION`, `aarch64`, Debian identity and `dpkg` independently. Unit tests cover the actual `glibc 2.36` output format.
- Adds Debian guest smoke test for `uname -m`, `getconf GNU_LIBC_VERSION`, `/etc/os-release`, and `dpkg`.
- Requires 1.8 GB free space. Rootfs installation and Debian/glibc guest command execution are now confirmed on POCO F6.

## Box64 build path added in 0.6.3

- The launcher now has a user-triggered `УСТАНОВИТЬ И ПРОВЕРИТЬ BOX64` action. It installs build tools into the existing app-private Debian guest, checks out the pinned upstream Box64 commit `b8e162ba638a5ba80ef162e5b030cc04f87a3e18`, and builds generic ARM64 with `ARM_DYNAREC` and `BAD_SIGNAL` enabled.
- Build is deliberately done inside the target Debian Bookworm guest so the binary links against the guest's glibc rather than an incompatible newer CI sysroot. It installs Git, CMake, GCC/build tools, x86_64 binutils, `file`, Python 3 and `pkg-config`; it uses two build jobs, requires at least 3 GB free app storage, and has a 45-minute timeout.
- The action also assembles a minimal static x86_64 Linux ELF using only `write` and `exit` syscalls, then runs it through Box64 and checks for `NEXUS_BOX64_X86_64_OK`. This tests basic translation and syscall handling only; it does not prove GTK/WebKit, graphics, audio, Java or VimeWorld compatibility.
- Verified on POCO F6 / Android 16: Box64 v0.4.5 passes a static x86_64 ELF smoke test. This proves basic instruction translation and syscall handling, not GTK/WebKit or game compatibility.

## Engineering gates

- [x] Parse DEB control metadata, including plain/gzip/XZ control archives.
- [x] Add unit tests for malformed DEB input.
- [x] Add on-device ELF architecture and executable-file checks.
- [x] Add a copyable PRoot diagnostic report.
- [x] Build and package API 23 PRoot in CI.
- [x] Verify `process_vm = yes` and child execution on POCO F6 / Android 16.
- [x] Implement pinned Debian ARM64 rootfs download and staged extraction in the Android app.
- [x] Add support for archives with leading wrapper directories and unit tests for rooted/wrapped paths.
- [x] Install Debian rootfs on POCO F6 and verify the resulting filesystem.
- [x] Verify ARM64 glibc guest command execution on POCO F6 (`aarch64`, `glibc 2.36`, Debian 12, dpkg).
- [x] Run the in-app Box64 builder on POCO F6 and pass the minimal static x86_64 Linux ELF smoke test.
- [x] Install OpenJDK 17 amd64 and pass the Box64 Java version probe on POCO F6.
- [x] Implement the Xvfb + localhost VNC + in-app RFB display path; pending POCO F6 validation of rendered test pattern and touch input.
- [x] Inspect the VimeWorld DEB payload; record ELF architecture, interpreter, Java requirements and dependencies.
- [x] Install the official package and start the VimeWorld launcher process under Box64; usable X11 window remains unconfirmed.
- [ ] Verify graphics, audio, networking, controls, memory use and stability on POCO F6.
- [ ] Only then attempt Minecraft startup and measure frame rate.

## Non-goals

- No authentication bypass, anti-cheat bypass, or modification of VimeWorld account/security flows.
- No claim of compatibility or 60 FPS before device testing.
- No claim that a DEB is executable merely because its metadata was parsed.


## x86_64 Java runtime path

- Added an in-app action to enable Debian multiarch (amd64) and install openjdk-17-jre-headless:amd64 without upgrading the ARM64 base system.
- The action checks the Java ELF machine type and executes java -version through the installed ARM64 Box64 binary. It produces a copyable device report.
- This is a Java 17 baseline, not a claim that every VimeWorld build or legacy modpack accepts Java 17. The selected DEB and client metadata must determine the final Java major version.
- Verified on POCO F6: OpenJDK 17 amd64 is installed and `java -version` succeeds through Box64. This does not prove that the VimeWorld UI or game can render.

## Graphics output investigation

- The current app has no Linux display server, Android Surface bridge, or guest-to-Android input transport. The decorative touch controller is not connected to a game process.
- The graphics gate remains open. The next implementation must choose and test a real display transport (prefer an in-process Android Surface/EGL bridge; otherwise a documented X11/VNC bridge with an actual Android viewer), then prove frame presentation and input delivery on device.
- Do not label a blank activity, a successful X server start, or a VNC port as working game output. Require a rendered test pattern in the Android app before attempting VimeWorld.


## Embedded Linux display implementation

- The launcher now has a Linux display action in Settings. It provisions ARM64 Debian packages `xvfb`, `x11vnc`, `x11-apps`, `x11-utils`, `xterm`, `dbus-x11`, and DejaVu fonts when missing.
- The display server starts Xvfb at `:0` with a 1280x720x24 framebuffer and GLX extension requested, creates a visible `xclock` test client, and starts x11vnc on `127.0.0.1:5900` only. No VNC password is configured because the server is loopback-only inside the app's local process environment; do not expose this port beyond localhost.
- An in-app RFB viewer was added. It negotiates RFB 3.8 None security, requests 32-bit true-colour pixels, handles Raw and CopyRect rectangles, and sends pointer and basic keyboard events. It connects only to 127.0.0.1.
- The Android activity is registered in the manifest and opened from the Settings action after the VNC listener becomes reachable.
- CI compilation is not proof of successful Xvfb startup or frame presentation. The first POCO F6 device test must confirm the xclock image is visible and taps/keyboard reach the guest.
- Xvfb is a software framebuffer. The presence of the GLX extension does not prove working accelerated OpenGL or adequate Minecraft performance. Box64 + x86_64 Mesa/LWJGL compatibility is a separate gate.
- The VNC viewer currently implements basic keysyms (letters, digits, arrows, Enter, Escape, Tab, Space and modifiers). Full Unicode IME input, clipboard, mouse wheel and gamepad mapping are not yet implemented.


## Automated VimeWorld payload audit (2026-12-13)

The Play flow now runs an eighth stage after the Linux display server is ready. `VimeWorldRuntimeAudit` inspects the installed payload and original DEB metadata without executing client code. It reports package Depends, desktop-file Exec commands, executable ELF machine/interpreter/NEEDED entries, JAR manifests, and launcher script candidates. The audit is a discovery step only; it does not install dependencies or start VimeWorld. A real device report is required before choosing a launch command or claiming compatibility.


## Current runtime status (2026-12-14)

The following is the current state; older milestone notes above describe the earlier 0.6.1/0.6.3 development stages.

1. Android host packages the ARM64 PRoot executable and loaders, stores the Debian guest privately, and exposes a landscape launcher with Play, profile/settings and launch logs.
2. Debian Bookworm ARM64 runs under PRoot. The official VimeWorld `amd64` package is installed through apt after enabling amd64 multiarch.
3. Box64 ARM64 v0.4.5 passes a static x86_64 ELF smoke test on POCO F6. OpenJDK 17 amd64 also starts through Box64.
4. Linux display uses Xvfb :0 and x11vnc bound to 127.0.0.1:5900. The Android app includes a basic RFB viewer.
5. The official VimeWorld launcher process starts and reaches its HTTP update endpoints, but currently fails the X11 window readiness gate. No playable frame has been confirmed.
6. The wrapped/native GTK experiment was device-tested and failed: x86_64 WebKit/libsoup mixed with ARM64 GTK/GLib/GObject/GIO, producing unresolved symbols and ELF relocation errors before an X11 window was created. Current source now requests one coherent amd64 GTK/WebKit dependency graph under Box64 (`BOX64_NOGTK=1`, `BOX64_PREFER_EMULATED=1`) and checks/installs `libgtk-3-0:amd64` plus `libwebkit2gtk-4.1-0:amd64`. This profile is a hypothesis until CI and POCO F6 device validation pass.
7. The updater still reports an invalid-argument error for a path ending in a NUL byte. The error is recorded separately from the missing-window result; causality is not yet established.

## Current proof boundaries

- PRoot, Debian/glibc, Box64 smoke test, Java, DEB installation and Xvfb/VNC startup have device evidence from POCO F6.
- An X11 process/window must be distinguished from the actual VimeWorld UI. A 10×10 placeholder window does not pass readiness.
- A live process or successful HTTP response is not proof of a usable launcher.
- VNC refresh rate is not the game's FPS. VRAM is not currently readable through the Android-side viewer.
- POCO F6 is a test host only. HONOR Pad X8b compatibility, actual gameplay, performance and stability remain separate gates.

