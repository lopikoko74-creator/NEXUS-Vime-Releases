# NEXUS Vime Launcher

Public source repository and release home for the NEXUS Vime Android launcher.

## Project

The Android app targets ARM64 Android devices and attempts to run the official VimeWorld Linux AMD64 launcher inside an app-private Debian ARM64 environment using PRoot and Box64.

**Important:** a working VimeWorld window and gameplay are not yet confirmed. Passing a build or runtime smoke test does not mean the game is playable. Do not treat 60 FPS as guaranteed.

## Source

The Android project is in [projects/NEXUS-Vime-Launcher](projects/NEXUS-Vime-Launcher/).

## Build

- JDK 17
- Android SDK 35
- Gradle 8.9

From the project directory:

```bash
gradle --no-daemon testDebugUnitTest assembleDebug
```

The `NEXUS Vime Android` GitHub Actions workflow builds the debug APK on pushes and manual dispatch.

## Releases and updates

The `NEXUS Vime Release` workflow publishes signed APK releases to this repository after a successful Android build. The Android app checks this public repository for updates.

Configure these repository Actions secrets to enable signed release publishing:

- `NEXUS_RELEASE_KEYSTORE_BASE64`
- `NEXUS_RELEASE_STORE_PASSWORD`
- `NEXUS_RELEASE_KEY_ALIAS`
- `NEXUS_RELEASE_KEY_PASSWORD`

The workflow uses the repository-scoped `GITHUB_TOKEN`; no personal access token is required to publish releases in this same repository.

Never commit keystores, passwords, API keys, personal access tokens, or local machine configuration.

## Current verification boundary

Build success verifies compilation and unit tests only. Device compatibility, VimeWorld GUI startup, gameplay, graphics acceleration, audio, touch input, memory use, and sustained stability must be tested separately on the target device.
