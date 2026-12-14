# NEXUS Vime Launcher

Android/Kotlin launcher for ARM64 Android devices, designed to run the official VimeWorld Linux AMD64 launcher inside an app-private Debian ARM64 guest using PRoot and Box64.

## Build

- JDK 17
- Android SDK 35
- Gradle 8.9

Run from this directory:

```bash
gradle --no-daemon testDebugUnitTest assembleDebug
```

## Current status

The app includes Debian provisioning, Box64 setup, Java provisioning, Xvfb/VNC display support, VimeWorld package auditing, and launcher startup orchestration.

The official VimeWorld launcher still does not create a confirmed usable game window on the test device. A successful APK build or Linux smoke test is not proof of gameplay or 60 FPS.

See [RUNTIME_ARCHITECTURE.md](RUNTIME_ARCHITECTURE.md) for the technical architecture and verification boundaries.
