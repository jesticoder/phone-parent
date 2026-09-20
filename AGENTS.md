# Phone Parent — Android Device Owner app

Single-module Gradle/Kotlin project. Design doc: `PLAN.md` (authoritative — don't rewrite it,
or `office-hours-20-09-26.md`). Build phases live there too; this file only records the
environment/setup facts that hold across all of them.

## Toolchain

- **JDK 21 is pinned**, not the system JDK: AGP rejects the system JDK 25 on this machine.
  `gradle.properties` sets `org.gradle.java.home` explicitly so a fresh shell can't pick the
  wrong one. If invoking Gradle outside the wrapper's default env, also export:
  ```
  export JAVA_HOME="$HOME/.local/jdk/jdk21"
  export ANDROID_HOME="$HOME/Android/Sdk"
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
  export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$JAVA_HOME/bin:$PATH"
  ```
- compileSdk/targetSdk 35, build-tools 35.0.0, AGP 8.6.1, Kotlin 2.0.20, Gradle 8.9 (wrapper
  committed — always build via `./gradlew`, never a system `gradle`).
- `local.properties` (SDK path) is machine-specific and gitignored; regenerate it or let
  Android Studio/Gradle do so rather than committing one.

## Device Owner setup (emulator)

- AVD `phoneparent` (Pixel 6) must run the **`system-images;android-35;google_apis;x86_64`**
  image — **Google APIs, not Google Play**. `dpm set-device-owner` is refused on Play images
  because Play images always have a Google account pre-provisioned.
- Device Owner can only be set on a device with **no accounts and no prior owner/profile
  owner**. If provisioning is refused for that reason, wipe the AVD
  (`emulator -avd phoneparent -wipe-data`) rather than working around the refusal.
- Provisioning command (exact component name the app registers in the manifest):
  ```
  adb shell dpm set-device-owner com.phoneparent/.AdminReceiver
  ```
- `AdminReceiver` (`app/src/main/kotlin/com/phoneparent/AdminReceiver.kt`) is the
  `DeviceAdminReceiver` subclass; its device-admin policy XML is
  `app/src/main/res/xml/device_admin.xml`.

## Emulator graphics

The default software GL renderer segfaults on this host; the working `-gpu` mode/launch flags
were still being pinned down as of phase 1. Check for a confirmed launch command before
reinventing one.

## Maintaining this file

Keep this file for knowledge useful to almost every future agent session in this project.
Do not repeat what the codebase already shows; point to the authoritative file or command instead.
Prefer rewriting or pruning existing entries over appending new ones.
When updating this file, preserve this bar for all agents and keep entries concise.
