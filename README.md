# NewBlackbox - Distributed Android Testing Bridge

NewBlackbox is a rootless Android virtualization engine and distributed testing bridge. It enables physical Android devices (Android 10+) to run agent-selected test APKs inside isolated virtual profiles, connected over an outbound transport to a Node.js control plane.

## Overview

This fork repurposes BlackBox into a self-hosted remote Android testing runner:

*   **Integrated Test Bridge**: Runs a foreground transport service (`app`) paired with an app-private Binder broker in `Bcore` (`:black`) and isolated guest processes (`:pN`).
*   **Node Control Plane**: Includes a VPS-side control plane (`control-plane/`) for device registry, lease management, artifact grants, and agent HTTP APIs.
*   **Virtual App Execution**: Installs and launches test APKs in reserved virtual users without root access.
*   **UI & Input Automation**: Captures guest window semantics and screenshots (`PixelCopy` / view fallback) and dispatches scoped input actions.
*   **Multi-Architecture**: Supports ARMv7a, ARM64-v8a, and x86.

For the full architecture and protocol design, see [docs/distributed-android-testing-bridge.md](docs/distributed-android-testing-bridge.md).

## Requirements

*   **Android Version**: Android 5.0 (API 21) minimum; Android 10 (API 29) or higher required for remote testing.
*   **RAM**: 2GB minimum recommended.
*   **Architecture**: ARMv7a, ARM64-v8a, x86.

## Build Instructions

### Prerequisites
*   Android Studio (Arctic Fox or newer)
*   JDK 17 or JDK 21
*   Android SDK 35
*   NDK (Version 29.0.13846066)
*   Node.js 24 (for `control-plane/`)

### Building from Source

```bash
# Clone the repository
git clone https://github.com/makrand999/NewBlackbox.git
cd NewBlackbox

# Run Android unit tests
./gradlew testDebugUnitTest

# Build Debug APK
./gradlew assembleDebug

# Build Release APK
./gradlew assembleRelease
```

### Control Plane

```bash
cd control-plane
npm ci
npm test
```

## Updates

Install BlackBox 4.0.1 or later once to enable updates. BlackBox checks the Nginx
`/apks/list/` index when opened and downloads newer builds from `/apks/`.
On first use, allow BlackBox to install apps from this source in Android Settings, then confirm the
update in Android’s installer. **Settings → Check for BlackBox updates** runs a check on demand.

To publish an update automatically, push or dispatch a build on `main`. GitHub Actions passes
`-PciBuildNumber=$GITHUB_RUN_NUMBER` to Gradle so each build gets a strictly increasing
`versionCode` and `versionName`, and `newblackbox-apk-sync.timer` on the host syncs the universal
APKs from the latest successful `main` workflow run into `/var/www/apks/`. For manual releases,
update the base version in `build.gradle` and publish the universal APK signed with the same key.
Debug and release builds each look for their own build type.

## Integration

To use BlackBox Core in your own project, add the AAR dependency:

```gradle
dependencies {
    implementation fileTree(dir: "libs", include: ["*.aar"])
}
```

Refer to `Docs.md` for core API documentation.

## Underlying Open-Source Projects

*   **Virtualization Framework**: VirtualApp, VirtualAPK, BlackBox
*   **Native Hooks**: Dobby, xDL
*   **Reflection**: BlackReflection, FreeReflection

## License

Copyright 2022 BlackBox

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
