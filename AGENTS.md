# Phone Parent — Android Device Owner app

Single-module Gradle/Kotlin project. Design doc: `PLAN.md` (authoritative — don't rewrite it,
or `office-hours-20-09-26.md`). Build phases live there too; this file only records the
environment/setup facts that hold across all of them.

## Toolchain

- **JDK 21, not the system JDK**: AGP rejects the system JDK 25 on this machine. `gradle.properties`
  is deliberately free of an `org.gradle.java.home` pin (that path exists only here, and it breaks
  CI's `ubuntu-latest` runner) — a local shell selects the JDK through the environment instead, so
  export this before invoking Gradle:
  ```
  export JAVA_HOME="$HOME/.local/jdk/jdk21"
  export ANDROID_HOME="$HOME/Android/Sdk"
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
  export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$JAVA_HOME/bin:$PATH"
  ```
- **minSdk 33** (Android 13): the floor exists so exact alarms need only the non-revocable
  `USE_EXACT_ALARM` permission, with no legacy API 31/32 `SCHEDULE_EXACT_ALARM` compatibility path.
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
- The `google_apis` x86_64 image has no `com.android.calculator2`; use a package that's
  actually present (verify with `adb shell pm list packages`) for any hard-coded debug
  target — phase 1's debug screen targets `com.google.android.deskclock` (Clock).

## Emulator graphics

The bundled SwiftShader software renderer's JIT render thread segfaults on this host because
SELinux is Enforcing with `selinuxuser_execheap` off. Every `-gpu`-software mode hits this —
don't spend time on software-renderer flags. Use the real GPU instead:
```
emulator -avd phoneparent -no-window -no-audio -no-snapshot -no-boot-anim -gpu host &
adb wait-for-device
adb shell 'while [[ -z $(getprop sys.boot_completed) ]]; do sleep 1; done'
```
`-gpu host` exactly; no env vars, AVD edits, or SDK changes needed. Boot takes ~15-30s.
Shut down with `adb emu kill` when done.

## PolicyEngine (phase 2)

- **Model**: `PolicyEngine` (`app/src/main/kotlin/com/phoneparent/policy/PolicyEngine.kt`)
  owns default-deny. Every launchable package (`PackageEnumerator`) is suspended unless it's in
  the whitelist or has a live grant. The whitelist is dynamic (`WhitelistResolver`: dialer via
  `TelecomManager`, SMS via `Telephony.Sms.getDefaultSmsPackage`, camera/maps/Settings via intent
  resolution, this app via `packageName`) plus a `ConfiguredWhitelistStore` for categories with no
  default-app API to resolve against (currently banking/2FA — explicit user-entered package
  names, not a guessed constant). The intent-resolved categories (camera/maps/Settings) whitelist
  **every system or updated-system handler** of the category intent and never consult
  `resolveActivity` or the user's chosen default — do not "simplify" either half away: without the
  system filter the owner permanently whitelists any app, with no grant and no log entry, just by
  installing one that declares the same intent filter; and honouring a default would let a
  third-party default empty the category and suspend the real system handler. The role-based dialer/SMS lookups deliberately keep no
  such filter (a third-party dialer/SMS app must still work); closing that bypass is phase 6. The actual default-deny decision is a pure function,
  `PolicyDecider.decide()`, with no Android dependency — that's what the JUnit tests exercise
  directly.
- **Persistence**: Room (`app/src/main/kotlin/com/phoneparent/data/`), not DataStore — grants are
  structured relational records (package, window, reason, status) that need querying by status
  and expiry, which fits Room's model better than a key-value/proto store. One `grants` table
  serves as both current state and the log: rows are never deleted, only transitioned
  `ACTIVE -> EXPIRED`/`REVOKED`, so the full table is the history.
- **Expiry**: `AlarmManagerExpiryScheduler` arms one exact alarm per grant batch
  (`setExactAndAllowWhileIdle`), caught by `receivers/ExpiryReceiver`. Requires the
  `USE_EXACT_ALARM` manifest permission, not `SCHEDULE_EXACT_ALARM` — confirmed empirically on
  this emulator image that Device Owner is **not** auto-exempted from the API 33+
  "Alarms & reminders" special-access requirement, so `SCHEDULE_EXACT_ALARM` throws
  `SecurityException` at grant time. `receivers/BootReceiver` re-runs reconciliation on
  `BOOT_COMPLETED` (alarms don't survive reboot); `PhoneParentApplication.onCreate()` does the
  same on process start. A missed/late alarm is never an extension: reconciliation always
  compares persisted `expiresAt` to the current clock and re-suspends anything already past it,
  regardless of whether its alarm ever fired.
- **Reconciliation**: `PolicyEngine.reconcile()` is the single place that makes actual suspend
  state match the persisted policy; it's idempotent and called from grant/revoke/expiry/boot/app
  start. Two halves fail independently: re-suspending packages whose access just ended (expired
  or revoked) needs no whitelist, so it always runs first and is immune to a store or whitelist
  failure — access must never outlive its window. Deciding what stays *allowed* does need the
  whitelist: if the Room store throws, that half fails shut to the dynamic whitelist only (no
  grants, no configured whitelist honored); if whitelist resolution itself throws, that half is
  skipped entirely, the previously applied policy is left in place, and a bounded retry alarm is
  armed rather than waiting for an unrelated trigger. See the KDoc on `reconcile()` for the exact
  breakdown.
- **Package visibility**: the manifest declares `QUERY_ALL_PACKAGES`. Without it, Android 11+
  package-visibility filtering hides most installed apps from `PackageManager` even though this
  app is Device Owner (confirmed empirically — `queryIntentActivities`/`resolveActivity` came
  back filtered, `AppsFilter: ... BLOCKED` in logcat) — seeing every app is this app's whole job,
  so the broad grant is the correct fit here, not a `<queries>` workaround.
- **Tests**: `app/src/test/kotlin/com/phoneparent/policy/` — plain JUnit (no device) using
  in-memory fakes in `Fakes.kt` for every Android-facing seam
  (`PackageEnumerator`, `WhitelistResolver`, `SuspendController`, `GrantStore`,
  `ConfiguredWhitelistStore`, `ExpiryScheduler`) plus a `MutableClock` to move time without
  sleeping. The one exception is `AndroidWhitelistResolverTest`, which runs under Robolectric
  because the intent-resolution rules above are `PackageManager` behaviour and a fake predicate
  would assert nothing. Run with `./gradlew testDebugUnitTest`. CI (`.github/workflows/ci.yml`) runs this and
  `assembleDebug` on every PR; it does not run the emulator.

## Maintaining this file

Keep this file for knowledge useful to almost every future agent session in this project.
Do not repeat what the codebase already shows; point to the authoritative file or command instead.
Prefer rewriting or pruning existing entries over appending new ones.
When updating this file, preserve this bar for all agents and keep entries concise.
