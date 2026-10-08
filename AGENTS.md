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
- **Build emulator test APKs with `-PdevRestrictionExempt=true`** (`./gradlew assembleDebug
  -PdevRestrictionExempt=true`): only then is `BuildConfig.DEV_RESTRICTION_EXEMPT` true, and
  `UserRestrictions.forBuild` leaves `DISALLOW_DEBUGGING_FEATURES` (adb off for good) and
  `DISALLOW_INSTALL_APPS` (`adb install` refused) unapplied, so after confirming the emergency code
  adb, `adb install -r`, and `MainActivity` still work and HOME is the launcher. A plain
  `assembleDebug` (it may go on a real phone) and every release build apply both, and then only a
  `-wipe-data` recovers adb. The flag never clears either one if it is already set.
- `adb root` works on this image and lets `am start` reach non-exported activities
  (`OnboardingActivity`). `uiautomator dump` fails on `MainActivity` (its 1 s ticker never idles), so
  tap by coordinates from a `screencap` there. Right after a wipe, `dpm set-device-owner` can be
  refused for "already some accounts" for a few seconds after boot; retry once it settles.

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

## PolicyEngine and the stored never-blocked list

- **Model**: `PolicyEngine` (`app/src/main/kotlin/com/phoneparent/policy/PolicyEngine.kt`)
  owns default-deny. Every launchable package (`PackageEnumerator`) is suspended unless it's on
  the stored never-blocked list (`PolicySetup`, via `PolicySetupStore`) or has a live grant. The
  decision itself is the pure `PolicyDecider.decide()`, which the JUnit tests exercise directly.
- **No runtime derivation**: the list is stored, never re-resolved from device defaults. The
  device is interrogated (default dialer/SMS, camera/maps/Settings intent handlers) exactly
  once, by `AndroidDefaultsDeriver`, to prefill first-run setup (`OnboardingActivity` +
  `SetupBootstrap`). Don't reintroduce a runtime resolver: it would bring back the phase-2
  derivation defects and the "make an app the default to whitelist it" bypass.
- **Never-brick invariants**: `SetupBootstrap` refuses setup without a dialer or Settings; the
  dialer, Settings, and this app are stored `pinned` and can never be removed (`ListEditGate`,
  and the DAO's delete skips pinned rows). Before setup completes, reconcile enforces nothing.
- **Modes**: `OperatingMode.COMMITMENT` (list fixed after setup) or `FLEXIBLE` (stores the
  user's goals, which steer the phase-4 agent — see below). Both still refuse list additions
  after setup: the agent only grants time-boxed access, never a permanent addition. Removing
  an unpinned entry is always allowed since it only makes the policy stricter.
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
  start/setup. Re-suspending packages whose access just ended runs first and needs only the
  grant rows. An unreadable grant store fails shut to the stored list; an unreadable setup store
  leaves the applied policy in place. See the KDoc on `reconcile()`.
- **Package visibility**: the manifest declares `QUERY_ALL_PACKAGES`. Without it, Android 11+
  package-visibility filtering hides most installed apps from `PackageManager` even though this
  app is Device Owner (confirmed empirically — `queryIntentActivities`/`resolveActivity` came
  back filtered, `AppsFilter: ... BLOCKED` in logcat) — seeing every app is this app's whole job,
  so the broad grant is the correct fit here, not a `<queries>` workaround.
- **Tests**: `app/src/test/kotlin/com/phoneparent/` — plain JUnit (no device) with in-memory
  fakes in `policy/Fakes.kt` for every Android-facing seam plus a `MutableClock`. Robolectric only
  where the behaviour is framework behaviour: `AndroidDefaultsDeriverTest` (`PackageManager`
  intent resolution) and `data/RoomPolicySetupStoreTest` (real Room schema, pinned-row deletes,
  and the full v1->current migration chain). Run with `./gradlew testDebugUnitTest`. CI
  (`.github/workflows/ci.yml`) runs this and `assembleDebug` on every PR; it does not run the
  emulator.

## LauncherActivity (phase 3: HOME)

- `LauncherActivity` (`app/src/main/kotlin/com/phoneparent/LauncherActivity.kt`) is the real
  entry point from phase 3 on: HOME + DEFAULT in its manifest intent filter, pinned as the
  persistent preferred HOME by `PhoneParentApplication.registerAsHomeIfOwner()` via
  `DevicePolicyManager.addPersistentPreferredActivity` (called every app start while Device
  Owner, alongside `reconcile()` — both idempotent; the platform API appends without
  de-duplicating, so `registerAsHomeIfOwner` clears this app's persistent-preferred filters
  first). `MainActivity`'s phase-1 debug screen has no LAUNCHER intent filter: once this app is
  HOME, a LAUNCHER filter would surface a tile into the hand-grant/revoke UI (a supervised
  tap-path to defeat the policy). It stays `exported` and reachable only via
  `adb shell am start -n com.phoneparent/.MainActivity`. It also carries its own
  `taskAffinity` (distinct from the package default that `LauncherActivity`'s HOME task holds):
  without one, `am start` folds it straight into that HOME task once it exists, and Home/Back
  can no longer leave it (confirmed empirically on the emulator).
- It renders a read-only, deliberately boring (no badges/chrome) grid or list over
  `PolicyEngine.accessiblePackages()` — the same
  `PolicyDecider.decide()` decision `reconcile()` applies (stored never-blocked list, which
  already includes the pinned dialer, plus live grants), just read instead of enforced. Do not
  add a second whitelist or re-derive access here; `accessiblePackages()` is the only source.
  The one exclusion is this app's own package (`LauncherTiles.tilePackages`): it is always
  accessible (pinned) but must never be a tile, or the supervised user could tap into
  `MainActivity` and hand-grant any suspended app.
- **Settings (display only)**: the gear on `LauncherActivity` opens `SettingsActivity`, which
  toggles two purely visual `LauncherPrefs` (`app/src/main/kotlin/com/phoneparent/LauncherPrefs.kt`,
  plain `SharedPreferences`) — layout mode (icon grid, default, vs. plain text list) and grayscale
  icon rendering (default off, full color). Neither touches `PolicyEngine` or changes which
  packages `accessiblePackages()` returns, only how the same set is drawn; see the KDoc on
  `SettingsActivity` for the invariant that it must never grow a path to granting/revoking apps.
  `SettingsActivity` is not exported and carries no LAUNCHER/HOME filter, same rationale as
  `MainActivity` above.

## Onboarding (first-run setup)

- `OnboardingActivity` is the only first-run setup: welcome (Device Owner check; shows the `dpm`
  command if not), provider + API key (live check by `onboarding/ApiKeyChecker`, its own client
  factory), goals chat, never-blocked list + mode review, one-time permissions, finish. Step rules and
  `OnboardingState -> PolicySetup` are the pure `onboarding/OnboardingFlow` (via
  `SetupBootstrap.finalize`); storage is still only `PolicyEngine.completeSetup`. Progress lives in
  memory (`OnboardingSession`, held by the application), so process death restarts it.
- Goals chat = `onboarding/OnboardingAgent`: same provider/key/negotiation model as the negotiator, but
  its only tool is `draft_goals` (no policy tools). It produces a `GoalsDocument` (markdown sections:
  goals, why, apps + purpose, hard limits, times of day) stored verbatim in `PolicySetup.goals` only
  when the user confirms; `ContextBuilder`/`VisionJudge` read that text. Its never-blocked/mode
  suggestions are shown unticked/unselected; only the user's tick adds an app. It names apps in words
  (no installed-app list is ever sent); the phone matches names to one installed label locally, and
  shows the rest as unmatched. No key -> hand-written
  `GoalsDocument.TEMPLATE`.
- Runs once: `LauncherActivity` opens it while not set up; its LAUNCHER `activity-alias`
  (`.OnboardingEntry`, so a fresh install is openable before provisioning) is disabled once setup is
  stored (`PhoneParentApplication.disableOnboardingEntry`, also on every start), and the activity
  finishes on start once set up.

## Agent (phase 4: negotiation)

- `agent/Negotiator` is the Claude API tool-use loop, run on `PhoneParentApplication.agentExecutor`
  (never the policy executor: its tools hop onto that via `PolicyRunner` for every `PolicyEngine`
  call). It uses the official Anthropic Java SDK (`com.anthropic:anthropic-java`, non-beta
  `client.messages()`, manual loop) behind the `MessagesClient` seam. Default model is
  `AgentConfig.MODEL` = `claude-sonnet-5` (PLAN.md cost analysis) — don't swap it without the owner.
- **Provider/model are runtime settings** (`agent/AgentProvider.kt`): Anthropic direct, or the same
  Messages requests to OpenRouter's Anthropic-compatible endpoint (base `https://openrouter.ai/api`,
  key via SDK `authToken` = bearer, not `x-api-key`). Negotiation and vision model ids are chosen on
  the adb-only `MainActivity` — never from HOME (a weaker model would be an escape hatch) — and read
  per call via `AgentEndpoints`; unset = today's Claude models. Only a `tool_use` stop runs tools: a
  missing/unrecognised stop reason fails safe (non-Claude models via OpenRouter can return odd ones).
- The five tools (`AgentTools`, executed by `AgentToolbox`) only act through existing seams:
  `grant_apps`/`revoke` -> `PolicyEngine.grant`/`revoke` (so expiry re-suspend applies unchanged),
  `set_dnd`/`allow_contact` -> `PriorityDnd` + `ContactAllowanceStore`. Tool input is untrusted:
  caps (`MAX_GRANT_MINUTES` etc.), unknown/never-blocked packages, and inactive grant ids are
  refused in code as error `tool_result`s, never trusted to the schema or the prompt.
- `ContextBuilder` sends two system blocks: `profile` (rules, mode, goals, never-blocked list —
  byte-identical every call, carries the cache breakpoint) then `situation` (clock, grants,
  usage summary, log). Keep anything clock- or state-dependent out of `profile`, or caching
  silently stops. Only summaries leave the phone (PLAN.md privacy table).
- Grant/claim log: Room `agent_log` (append-only, `data/RoomGrantLog`); `contact_allowances` is
  what the ContactGate reads (below); `PriorityDnd` also widens DND priority senders to contacts.
  Both modes negotiate time-boxed grants; FLEXIBLE adds the goals.
- API keys: `EncryptedApiKeyStore` (EncryptedSharedPreferences, one slot per provider; the Claude
  slot's entry name is original — don't rename it or installs lose their key), entered during
  onboarding (pre-setup only) or on the adb-only `MainActivity`. Usage summary needs usage access
  and DND needs notification-policy access — both one-time Settings approvals; without them the
  agent is told "unknown"/gets a tool error.
- Tests drive the real SDK against OkHttp `MockWebServer` (`agent/NegotiatorTest`) with fakes in
  `agent/AgentFakes.kt` (`AgentHarness`). Never make live API calls from tests.

## ContactGate (phase 5: notification holding)

- `ContactGateService` (`app/src/main/kotlin/com/phoneparent/ContactGateService.kt`) is the
  `NotificationListenerService`. "Quiet" is defined as *any active `contact_allowances` row* — so
  the gate reuses `ContactAllowanceStore.active(now)` and owns no expiry of its own. While quiet,
  it holds every notification back except from an allowed contact (and calls/alarms/ongoing/group
  summaries/this app), delivering the held ones as a batch; with no active allowance it is inert
  and the platform's DND alone governs silencing. It does the per-person filtering `PriorityDnd` can't.
- **Decision is off-device and unit-tested**: pure rule `ContactGateDecider.decide()` in
  `agent/ContactGate.kt`; stateful batching in `agent/NotificationGate.kt` (`NotificationGate`,
  behind the plain `evaluate()`/`forget()` seam). The service only extracts a `PostedNotification`
  from the `StatusBarNotification` and carries out the `GateOutcome` via `snoozeNotification`.
  Batching = snoozing all holds to a shared release instant (`DEFAULT_BATCH_INTERVAL`, 15 min); a held
  notification's own re-post is recognised by its key (only near its release instant, so a stale
  key can't wave a fresh post through) and let through, so an allowance expiring mid-hold never
  strands it. Don't move the decision into the service or add a second timer —
  allowance expiry is the only clock.
- **Known limitation**: group summaries are always let through (snoozing one would hide an allowed
  contact's child with it), so a summary posted after a held child can show held senders'
  previews. Proper handling needs group tracking in `NotificationGate`; deferred.
- **Privacy**: notification contents and contact names are read and matched *locally*; nothing new
  leaves the phone (PLAN.md table). The agent only ever sees the gate's availability line and the
  allowance summaries `ContextBuilder` already sends.
- **Access is a one-time Settings grant** (notification-listener access; manifest declares the
  service with `BIND_NOTIFICATION_LISTENER_SERVICE` + the `NotificationListenerService` intent
  filter, `exported="false"`). Absence degrades like usage/DND access: the system never binds the
  service, `AndroidNotificationGateStatus` reports unavailable, and `ContextBuilder` /
  `allow_contact`'s result tell the agent so it can warn the user. Nothing crashes.

## Hardening (phase 6)

- **User restrictions**: `UserRestrictions` (`app/src/main/kotlin/com/phoneparent/policy/UserRestrictions.kt`)
  holds the fixed set (`DISALLOW_FACTORY_RESET`, `SAFE_BOOT`, `DEBUGGING_FEATURES`, `APPS_CONTROL`,
  `INSTALL_APPS`, `ADD_USER`, `CONFIG_DATE_TIME`, `CONFIG_VPN` — the last is WebBlock's, below) and
  applies/clears them via `DevicePolicyManager`; a `-PdevRestrictionExempt=true` debug build skips two (see the emulator note above).
  `PhoneParentApplication.performDeviceOwnerStartupTasks()` — the one method both `onCreate()` and
  `BootReceiver` call, and `acknowledgeEmergencyCode()` — (re-)applies them every start once setup
  is complete and the owner has confirmed seeing the unlock code, until the code is used
  (`EmergencyUnlockGate.restrictionsApply`; never earlier, which could leave no way out). Once
  used, it clears them and lifts WebBlock instead, so an interrupted unlock converges;
  `addUserRestriction` no-ops if already set, so this needs no separate "already applied" check.
- **Emergency unlock code**: generated once by `OnboardingActivity`'s finish step just before
  `completeSetup()` (so a failed save can't leave setup done with no code),
  shown by `EmergencyCodeRevealActivity` (plaintext passed only via an Intent extra, confirmation
  checkbox gates Continue, which records `EmergencyUnlockRecord.acknowledgedAt`; until then
  `LauncherActivity` reveals it again — the same code while its plaintext survives in memory
  (`pendingEmergencyCode`, never persisted), a fresh one after process death; the screen is
  `singleInstance`, warns when its code is swapped, and a replaced code can't be confirmed), and immediately hashed
  (`EmergencyUnlockCode`, PBKDF2WithHmacSHA256 + a random salt) into `EmergencyUnlockStore` — the
  plaintext is never persisted. `EmergencyUnlockActivity`, reachable from its own control on
  `LauncherActivity` (deliberately separate from the Settings gear — see `SettingsActivity`'s
  KDoc on why that screen may never gain this path), calls the pure `EmergencyUnlockGate.attempt()`
  for verification and rate limiting (lockout after `MAX_ATTEMPTS_BEFORE_LOCKOUT` wrong tries).
  On success it calls `PhoneParentApplication.applyEmergencyUnlock()`, which clears every
  `UserRestrictions` entry, turns WebBlock off, and reconciles: `PolicyEngine`'s `isEmergencyUnlocked` seam then makes
  `reconcile()`/`accessiblePackages()` unsuspend every launchable package instead of deciding
  against the stored list — together, "removes all restrictions" per PLAN.md's verification. This
  is one-way (`EmergencyUnlockRecord.unlockedAt`), not a temporary grant.
- **Clock rollback**: expiry is wall-clock based (`Grant.isActiveAt`), so winding the system clock
  back would defer an RTC alarm and every reconciliation check, extending a grant indefinitely
  with no signal. `DISALLOW_CONFIG_DATE_TIME`
  (above) is the primary defense; `MonotonicClock` (`policy/MonotonicClock.kt`) is the cross-check
  for whenever that restriction doesn't apply (before setup, or after an emergency unlock clears
  it). It wraps `Instant.now()` as PolicyEngine's `clock` — nothing in `PolicyEngine`/`Grant`
  itself changed — so the effective time is always the later of the raw wall clock and "the last
  known-good reading plus however much `SystemClock.elapsedRealtime()` has genuinely ticked since
  then": a backward wall-clock jump can end a grant early but never extend one.
  `AlarmManagerExpiryScheduler` takes the same clock and arms `ELAPSED_REALTIME_WAKEUP` at "expiry
  minus effective now" from now, so the alarm isn't deferred either. A reboot resets
  `elapsedRealtime()`, so a negative delta against the persisted anchor (`ClockAnchorStore`, plain
  SharedPreferences) means a reboot happened, not that time ran backward, and the effective clock
  holds at its last known-good reading until a fresh anchor is established in the new boot session.
  See the KDoc on `MonotonicClock.now()`.
- **WebBlock**: `webblock/WebBlockVpnService` is DNS-level only (PLAN.md: "no TLS inspection"). It
  routes only DNS through the tun (a virtual resolver address, distinct from the tun's own address,
  plus the upstream's and other public resolvers' — see below; not `0.0.0.0/0`), so ordinary
  traffic stays on the normal network path untouched and needs no TCP/UDP passthrough relay. `webblock/DnsPacket` (pure, unit-tested) does
  all IPv4/UDP/DNS parsing and building; `webblock/BlockList` (pure, unit-tested) does the
  domain/subdomain matching; the blocklist is configured in `SettingsActivity`, stored by
  `webblock/WebBlockPrefs`, and re-read per query. `webblock/WebBlockController` (unit-tested) owns
  the rules: the list is add-only after setup (removal only via the emergency unlock, which also
  turns WebBlock off), and it's registered as Device Owner's always-on VPN
  (`DevicePolicyManager.setAlwaysOnVpnPackage`, no consent dialog) once a blocklist is configured,
  re-registered on every app start (which also restarts it if disconnected).
- **WebBlock can't be switched off** (measured on the emulator; details in `WebBlockVpnService`'s KDoc):
  Settings already locks a Device Owner's always-on VPN, but "Reset Mobile Network Settings"
  cleared it — `DISALLOW_CONFIG_VPN` closes that and blocks the VPN screen, and the platform still
  starts the always-on VPN under it. After a hard kill nothing restarted the VPN service
  (`START_STICKY` loses a race with the VPN framework's unbind), so `AdminService` (an empty
  `DeviceAdminService`, which the system keeps bound for a Device Owner) exists to restart the
  process, whose startup re-arms WebBlock within seconds. **Never enable lockdown** on the DNS-only
  route: it would break all non-DNS connectivity. What lockdown would add is failing closed during
  those seconds of downtime — that would need a full passthrough relay, deliberately not built.
  Private DNS set to a hostname fails closed (all lookups fail), so it needs no restriction.
- **Browser secure DNS (DoH/DoT)** — measured: Firefox's DoH loaded a blocked site. WebBlock always
  also blocks the well-known DoH/DoT resolvers (`webblock/EncryptedDnsResolvers`, unit-tested):
  their hostnames get NXDOMAIN, and their IPv4 addresses are routed into the tun, which filters
  port 53 and drops all else. Fallback modes then use system DNS; strict modes resolve nothing.
  Chrome already disables its secure DNS on a Device Owner phone, so it needs no managed config.
  Nothing new to lift: it all lives inside the VPN the emergency unlock stops. **Still open**: an
  unlisted resolver (custom DoH hostname or IP) and any IPv6-literal resolver (the tun is IPv4-only).

## Monitoring (flexible mode: drift detection and re-block)

- **Hybrid design** (PLAN.md "Chosen approach"): `MonitorService` (accessibility service) turns
  scroll / text-change / tap / window events into `monitor/InteractionEvent`s; the pure
  `monitor/InteractionClassifier` (scrolling / composing / interacting / passive dwell) and
  `monitor/DriftMonitor` (the whole state machine, unit-tested) decide; the service only carries out
  `MonitorAction`s. Every threshold and the **vision cadence knob** (`visionCadence`, default 2 min)
  are in `monitor/MonitorConfig`. Don't move decisions into the service.
- **Scope**: `MonitorScope.compute` — only packages under a live grant, only in FLEXIBLE mode,
  never never-blocked packages or this app, nothing after an emergency unlock. With an empty scope
  the service narrows its own subscription to window changes only.
- **Drift**: an unbroken run of active scrolling (`scrollingDriftAfter`), always — there is no
  per-grant opt-out, a false positive is what the appeal is for; or passive dwell -> screenshot ->
  `monitor/VisionJudge` (Claude Haiku 4.5 by default, structured output, the agent's `MessagesClientFactory` +
  `ApiKeyStore`; every failure is "unsure", which never re-blocks) says off goal. Drift -> overlay
  nudge -> `nudgeGrace` -> re-block via `monitor/MonitorPolicy.reblock` = `PolicyEngine.revoke` of
  every live batch covering the app (so a multi-app batch ends whole). DRIFT/REBLOCKED rows go to
  the agent log. Appeal (nudge button) holds the re-block `appealHold` and opens `LauncherActivity`,
  which prefixes the appeal header to whatever the user sends (never editable text); an answered
  appeal settles only a drift still held for it (the agent revokes or leaves the grant), a failed
  one lets the re-block proceed. Switching the service off during grace re-blocks at once
  (`onDestroy`).
- **Privacy boundary**: `canRetrieveWindowContent="false"`; event text is never read; screenshots
  are downscaled JPEG in memory, sent only in that one vision request, never written; only an
  off-goal verdict plus a coarse `ACTIVITIES` label is logged. Any systemui event marks the app
  covered (the shade may show others' notifications): no screenshot until the next app event or
  screen-off. Privacy over detection, deliberately — don't time-bound it. Onboarding copy
  (`MonitoringOnboardingActivity`, strings.xml) must stay exactly as true as the code.
- **Enabling**: Device Owner can't enable an accessibility service; the user switches it on in
  Settings > Accessibility (onboarding explains why). Over adb for testing:
  `adb shell settings put secure enabled_accessibility_services com.phoneparent/com.phoneparent.MonitorService`.
  Off = flexible mode as before, launcher shows "monitoring off", agent told via `MonitoringStatus`.
- **Measured on the emulator**: `notificationTimeout` must stay `0` — the platform *debounces* each
  event type by it, so any non-zero value turns a continuous scroll into one event. Chrome web
  content does send scroll events without window-content access, but Chrome's URL bar sends no
  text-change events, so typing there reads as passive dwell (vision's job).
- **Known gaps (not built)**: battery drain unmeasured (needs a real device); a pending re-block
  lives in memory, so process death during grace drops it (the DRIFT row stays); a "lite"
  accessibility-only mode and continuous vision polling are deliberately out.

## Visual style

- iOS-like grouped look, restyled only through resources: colors in `values/colors.xml` (dark
  overrides in `values-night/`), sizes in `dimens.xml`, styles in `themes.xml` (`PPCard`,
  `PPSectionHeader`/`Footer`, `PPLargeTitle`, `Widget.PP.Button[.Text]`, `OnboardingInput`). The theme
  makes every plain `<Button>` a filled pill; use `Widget.PP.Button.Text` for secondary actions. New
  screens use these, never hard-coded colors/sizes. The monitor's nudge overlay (`NudgeOverlay`) is
  always-dark on purpose: it floats over arbitrary apps. `docs/redesign/` holds before/after screenshots.

## Maintaining this file

Keep this file for knowledge useful to almost every future agent session in this project.
Do not repeat what the codebase already shows; point to the authoritative file or command instead.
Prefer rewriting or pruning existing entries over appending new ones.
When updating this file, preserve this bar for all agents and keep entries concise.
