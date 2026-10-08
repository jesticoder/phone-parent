# "Phone Parent": an AI layer that turns an Android phone into a tool

## Context
Goal: an AI agent that sits between you and your phone. It keeps things locked by default, and you ask it for access in plain language ("I'm with friends, I need Maps and Spotify for 2 hours" / "keep calls from Mom coming through, block everything else"). It must be **deep enough that you can't just switch it off in Settings** (unlike iOS Screen Time / FamilyControls apps). It should **not** be a custom OS, and system security stays as it is. It's for you first, maybe other people later.
You have no Android phone yet; the AI runs in the cloud (Claude API).

### Demand evidence and the three failure modes (office hours, 2026-09-20)
Not hypothetical: I've personally beaten existing blockers before, using all three of the ways a blocker can fail —
1. **Disabled/uninstalled it via Settings** — the reason Device Owner mode is the foundation, not an add-on.
2. **Found a workaround that kept the blocker "on" but useless** (web version of an app, browser instead of the app) — the reason the local VPN / web-blocking piece (line ~123) is **load-bearing, not a footnote**. It closes a hole Device Owner alone does not.
3. **Talked myself into an override** — the reason the agent negotiation exists at all. See "Future idea" below for the strongest version of this defense.

Cost of doing nothing, measured: ~2-3 hrs/day, mostly short-video/social — matches the cost table below.

## Feasibility verdict: yes, one person can build this
Android has a built-in, supported mechanism that does exactly this: **Device Owner mode** (the same thing companies use to manage work phones). An app set as Device Owner:
- **cannot be uninstalled or disabled** (`setUninstallBlocked`, and Device Owners can't be removed from Settings)
- can **suspend or hide any app** on the whole phone (`setPackagesSuspended`, `setApplicationHidden`), which greys the app out system-wide, so it's more than an overlay
- can block the escape routes with user restrictions: `DISALLOW_FACTORY_RESET`, `DISALLOW_SAFE_BOOT`, `DISALLOW_DEBUGGING_FEATURES`, `DISALLOW_APPS_CONTROL`, `DISALLOW_INSTALL_APPS`, `DISALLOW_ADD_USER`
- can **force itself as the home screen** (`addPersistentPreferredActivity`), so the agent *is* the phone's main interface
- leaves Android's security model (encryption, sandbox, updates) untouched

Proof it works: **TimeLimit.io** is open source (F-Droid/Codeberg), runs as Device Owner, and is set up with a single `adb shell dpm set-device-owner …` command. We can read its code for reference.

**Hard limits (be honest about these):**
1. **One factory reset is needed** at setup. Device Owner can only be set on a phone with no accounts, and you add accounts afterwards. Fine on a new phone.
2. **Recovery-mode factory reset** is the one escape you can't block completely. That's a *good* safety valve, and it costs you all your data, which is strong friction. (Enterprise FRP policy can go further, but it isn't needed for yourself.)
3. **You can lie to the agent.** That's accepted: the point is friction and reflection, not a prison. The agent can cross-check with context (time, calendar, location, how long you've been alone, how much you've used today) and remember past claims.
4. **Distribution to others:** from 2026, Google requires verified developers for sideloaded apps (enforcement starts Sept 30 2026 in BR/ID/SG/TH and goes global in 2027). **ADB installs are exempt**, and Device Owner setup already uses ADB or a QR code, so this doesn't block you. Later you'd register as a verified developer (free/hobbyist tier) or use QR provisioning. The Play Store is unlikely to accept a consumer DPC, so plan on direct distribution.
5. Emergency calls always work (Android guarantees this). Suspended apps still get security updates.

## Market & positioning (researched 2026-09-19)
- **Apps where you ask an AI to unlock**, all built on Apple's Screen Time API and so all removable in Settings: Zensi, Sway Focus, Superhappy, blissio.ai (Android).
- **Blockers without AI**: ScreenZen, Opal, one sec, Freedom, TimeLimit (Device Owner, open source).
- **Hardware options**: Brick, Unpluq, Light Phone.
- **The gap**: none of them combines AI negotiation, being impossible to remove from inside the phone (Device Owner), control over which contacts can reach you, and being the home screen. That combination is how this project would stand out.

## iOS option (possible later, not the first build)
Jailbreaking is not realistic on current iPhones. The legitimate route is **Supervised mode + your own MDM server**:
- Apple Configurator (needs a Mac) wipes the iPhone and marks it as supervised.
- A self-hosted NanoMDM server with a free push certificate from mdmcert.download manages the phone.
- The AI server pushes and removes `blockedAppBundleIDs` restriction profiles through the MDM, which hides apps or brings them back.
- The profile can't be removed from the phone.
- It's meant for organizations, so there's more friction, and the MDM API gives no control over individual contacts.

## Architecture (Kotlin + Jetpack Compose, one app)
```
┌─ PhoneParent app (Device Owner) ─────────────────────────────┐
│ Launcher UI: chat box + currently-granted apps + dialer      │
│ PolicyEngine: default-deny, list of time-boxed "grants"      │
│   └─ DevicePolicyManager: suspend/unsuspend packages         │
│ Agent: Claude API tool-use loop                              │
│   tools: grant_apps(pkgs, minutes, reason), revoke(),        │
│          allow_contact(name, until), set_dnd(mode),          │
│          get_context() -> time, calendar, usage today,       │
│                          past grants, location (coarse)      │
│ ContactGate: NotificationListener + DND priority senders     │
│   ("keep the line open for X")                               │
│ Expiry: AlarmManager/WorkManager re-suspends on grant end    │
│ Offline fallback: the stored never-blocked list              │
└──────────────────────────────────────────────────────────────┘
```
- **Never-blocked list**: an explicit list the user confirms at first-run setup and that is then stored — the single source of truth, never re-derived from device defaults (so changing a default app can't whitelist it). Setup prefills it once from the device (dialer, SMS, camera, maps, Settings, the app itself; banking/2FA added by hand). The dialer, Settings, and the app itself are pinned: setup refuses to finish without them and they can never be removed.
- **Mode, chosen at setup**: *commitment* — the list is fixed after setup (nothing can be added mid-session; the anti-temptation device); or *AI-steered flexible* — the agent manages the same list dynamically from the user's stated goals/mindset (negotiated additions, re-blocks on behavioural drift). Flexible's dynamic behaviour is the agent (phase 4) negotiating against the goals, plus the behavioural monitoring below, which re-blocks grants that drift from their purpose.
- **Everything else** is suspended until the agent grants it. Grants are always time-boxed and logged.
- **Agent persona and memory**: a system prompt with your goals, plus a local log of grants and claims, sent as context on every request.
- **API key**: stored in EncryptedSharedPreferences; later behind a small proxy if shared with others.
- **WebBlock (local VPN)** closes failure mode #2 above (browser/web-app workaround around an app-level block). Treat this as a core component with its own build step, not a line item under "Acting" in the appendix.

### Future idea (deferred past MVP): real-time behavioral interrupt
Beyond the "sparing, on-demand" screen watching described in the appendix, the agent could run continuous local screen-state monitoring and **interrupt on a rule trigger** — e.g. detect sustained scrolling and cut it off — independent of anything argued in chat. This is a stronger defense against failure mode #3 (talking myself into it) than conversational memory alone, because it doesn't require winning an argument with yourself. Deliberately **not** in the MVP: continuous local inference has real battery/perf cost, and rule-triggered kills risk false positives on legitimate scrolling. Revisit after phases 1-4 prove out the foundation.

**Chosen approach (for flexible mode's re-block): hybrid.** An always-on, on-device accessibility interaction signal (scrolling vs. composing) is the primary check; only ambiguous passive dwell escalates to an occasional screenshot + vision check, at roughly a 2-minute cadence.

**Built (2026-09-25)** — see the Monitoring section of `AGENTS.md`. `MonitorService` (an accessibility service the user switches on once in Settings; Device Owner can't) watches only apps under a live grant, only in flexible mode. A sustained run of scrolling is drift at once; passive dwell escalates to a downscaled screenshot judged by Claude Haiku 4.5 against the goals and the grant's purpose (2-minute default cadence, one constant). Drift gets a nudge overlay, a one-minute grace, then a re-block through the policy engine's revoke; the nudge's Appeal opens the agent chat for the user's side, and the agent decides with its own tools. Drift and re-blocks go into the grant log. Without the service, flexible mode works as before and the launcher shows "monitoring off". Still open: measuring battery drain on a real device (phase 7); a "lite" accessibility-only mode toggle; continuous vision polling (deliberately not built); and the smaller gaps listed in `AGENTS.md`.

### Future idea: Quiet day (AI-triaged notifications)
**Not built.** For after phase 7's real-phone use. The phone as a pure getting-things-done tool (maps, chats/calls, banking, paying, booking), never entertainment: the user declares in the morning that they probably won't need the phone today and states what counts as important; the phone locks down to essentials for the day and only truly important notifications get through.

- **Quiet-day session**: locks to essentials via the existing `PolicyEngine` (no new enforcement mechanism); the user's importance rules are stated at lock time.
- **Three-level notification triage**, building on `ContactGate`'s existing hold-and-batch: spam / important-but-not-urgent (e.g. a friend texting) / urgent (delivered instantly). Non-urgent items arrive as one evening digest that links back to the originals, since small-model summaries can slip.
- **Calendar**: scheduled events always pass through via the calendar provider directly, no AI involved.
- **Calls**: full AI transcript screening isn't possible on stock Android — third-party apps have had no call-audio access since Android 10, and Pixel Call Screen's transcripts aren't exposed to other apps. Fall back to the platform call-screening hook with rules instead: contacts/starred numbers, a repeat call within ~3 minutes rings through, known spam numbers, and the morning's stated rules; an optional auto-reply text; use Pixel Call Screen where available.
- **On-device AI only** for notification content — no cloud calls for this feature. Cheap rules decide first; the model is only invoked for ambiguous cases.
- **Device tiers** (mid-2026 estimates): flagships with 12-16 GB RAM can run 2-4B models (e.g. Gemma 3n, Gemini Nano via AICore) well enough for triage and digests; 8 GB mid-range phones only 1-2B plus rules; older phones rules-only. Gemini Nano's third-party access terms need verification before relying on it.
- **Battery** (unmeasured estimate): roughly 2-5 J per classification, ~1% of battery per day at 200 notifications; resident-model memory (1.5-3 GB) and heat are the more likely limits than battery. Measure alongside the phase 7 battery-drain check.
- **Open question**: flexible-mode monitoring currently sends screenshots to Claude's cloud vision model, and the negotiation agent runs on cloud Claude — decide whether "sensitive content stays on the device" should extend to monitoring too.
- **Sensitive apps** (banking etc.): monitoring must never capture them, or only process on-device with immediate deletion — the same standard as the broader idea that screenshots stay disabled in apps like banking, except when processed locally and deleted instantly.

## Build phases (project at `~/Documents/ai/phone-parent/`)
You can start **now without a phone**: the Android Emulator supports `dpm set-device-owner`.
1. **Skeleton DPC**: DeviceAdminReceiver, set Device Owner on the emulator, suspend/unsuspend one app from a debug button, block uninstall.
2. **PolicyEngine + grants**: default-deny over all launchable apps, time-boxed grants, and expiry that re-suspends. Persist in Room/DataStore.
3. **Launcher UI**: become HOME, with a minimal, deliberately boring look (no badges; grayscale icons are an opt-in Settings toggle, default off — full colour).
4. **Agent**: Claude API tool-use loop (check the `claude-api` skill for the current model/SDK at build time), context builder, grant log.
5. **ContactGate**: NotificationListenerService plus DND priority senders for "wait for a text/call from X". **Built** — `ContactGateService` holds and batches everything but allowed contacts while a contact allowance is live; see the ContactGate section of `AGENTS.md`. This is distinct from flexible mode's behavioural monitoring + re-block (above), built separately.
6. **Hardening**: user restrictions (factory reset / safe boot / debugging / install apps), with a separate emergency "unlock code" you write down and keep somewhere else. **Built** — `DISALLOW_*` user restrictions (including `DISALLOW_CONFIG_DATE_TIME`), the salted-hash emergency unlock code with rate limiting, the clock-rollback cross-check, and WebBlock (the DNS-blocking local VPN) as an always-on VPN the user can't switch off: `DISALLOW_CONFIG_VPN` closes the one Settings path that could (a mobile-network reset), and a `DeviceAdminService` brings the app, and with it the VPN, back within seconds if its process is killed; the emergency unlock code lifts all of it. See the Hardening section of `AGENTS.md`. A browser's own DNS-over-HTTPS is covered for the well-known resolvers: WebBlock blocks their hostnames and IPv4 addresses, so secure DNS falls back to the filtered system DNS or fails (an unlisted resolver still gets around it). Deliberately not built: lockdown mode (it would cut all non-DNS traffic on a DNS-only VPN; failing closed during those seconds would need a full passthrough relay).
7. **Real device**: buy a Pixel (clean Android, long updates, easy ADB), factory reset, provision, and live with it for 2 weeks. Also measure here: monitoring's battery drain (see "Future idea (deferred past MVP): real-time behavioral interrupt" above) and the on-device triage model's battery, memory, and heat cost (see "Future idea: Quiet day" above).

## Verification
- Emulator: `adb shell dpm set-device-owner com.phoneparent/.AdminReceiver` succeeds. Check that suspended apps show greyed out, the app can't be uninstalled from Settings, and the "Disable" and "Force stop" buttons are unavailable.
- Say "with friends, need Spotify 30 min" → Spotify unsuspends, then re-suspends after expiry (test with a 1-min grant).
- Say "waiting for a text from Anna": send an SMS to the emulator via `adb emu sms send` and check that it comes through while other notifications are silenced.
- Airplane mode: check that the offline fallback whitelist still works and nothing is bricked.
- The emergency unlock code removes all restrictions.
- Flexible mode, monitoring enabled: scrolling a granted app gets a nudge, then a re-block about a minute later; typing in it never does.

## Decision for you after reading
The plan is for me to scaffold phases 1–2 on the emulator first, so you can see the "can't turn it off" part working before buying a phone.

**Confirmed 2026-09-20 (office hours session):** build order stays as written above — Approach A, minimal viable, phases 1-4 in sequence — over reordering around WebBlock (Approach B) or building the real-time interrupt first (Approach C, see "Future idea" above). Prove the Device Owner foundation first; the other two failure modes get closed in their existing phase slots (WebBlock in phase 6, interrupt deferred). Full session record: `design-phone-parent-20260920.md` in this folder.

**Immediate next step:** `adb shell dpm set-device-owner com.phoneparent/.AdminReceiver` on the emulator, wire one debug button to suspend/unsuspend an app, confirm "Disable"/"Force stop" are greyed out in Settings. That's all of phase 1 — no UI, no agent yet.

---

## Appendix: local AI, privacy, cost, and the tools the app has

### Local vs cloud AI
On-device models are good enough for the routine work and not for the hard part. Gemma 4 / Gemini Nano 4 (2026) run on recent Android phones with NPU support, ~4x faster and up to 60% less battery than the previous generation, and they support function calling and JSON output; first token in 80-200 ms vs ~600-1500 ms for a cloud call.
- **Local is right for**: checking a request against rules already agreed, labelling what's on screen without anything leaving the phone, working offline.
- **Local falls short at**: noticing that you're rationalising, holding you to something you said last week, and resisting being talked around. Small models are agreeable, and here *you* are the adversary. That's the main reason the negotiation runs in the cloud.
- **Split**: cloud model for the conversation, local model for the constant watching.

### Privacy: what leaves the phone
| Stays on the phone | Goes to the API |
|---|---|
| Screenshots, screen text, messages, contact names | "short-video apps 90 min today, mostly evening" |
| Raw GPS | "at home" / "not at home" / "moving" |
| Which videos, chats, pages you saw | "3 unlock requests in the last hour, 2 granted" |
| Your contacts | "waiting for a message from contact #4" |
The model sees a short summary plus what you type. Screenshots are handled by the local model, which returns a label; the image is deleted immediately. (Exception chosen 2026-09-21 for flexible mode's monitoring: an occasional downscaled screenshot of a granted app in passive dwell goes to Claude Haiku 4.5 in that one request, never stored; only an off-goal verdict and a coarse label are kept.) Anthropic API inputs aren't used for training, retention is limited, and zero-retention exists for business accounts. (Added 2026-09-27: the provider and both models are owner-chosen at runtime. Choosing OpenRouter sends these same summaries, messages, and screenshots to OpenRouter and on to the selected upstream model's provider, under their terms, not Anthropic's.) Stricter option for later: self-host an open model at home, reachable over Tailscale.

### Cost (per million tokens, checked 2026-09-20)
| Model | Input | Output | Cached input |
|---|---|---|---|
| Claude Opus 5 | $5 | $25 | $0.50 |
| Claude Sonnet 5 | $2 | $10 | $0.20 |
| Claude Haiku 4.5 | $1 | $5 | $0.10 |

The profile and rules are identical call to call, so they get cached at a tenth of the price. One negotiation is roughly 3,500 tokens in, 300 out.

| Usage | Haiku 4.5 | Sonnet 5 | Opus 5 |
|---|---|---|---|
| 20 requests/day | ~$0.60/mo | ~$3/mo | ~$8/mo |
| 50 requests/day | ~$1.50/mo | ~$7/mo | ~$19/mo |

**Default: Sonnet 5**, with Opus for a weekly review. The one thing that would blow the budget is sending screenshots to the cloud (1,000-1,600 tokens per image; every 5 min for 8h is ~$5-10/mo and sends your screen to a server) — another reason screen watching stays local.

### The agent's tools
**Context, cheap, always on**: UsageStatsManager (minutes per app, unlock counts); accessibility events (foreground app, live); location + geofences (home/work/gym, no stored track); activity recognition (walking/driving/still); nearby Bluetooth + Wi-Fi (a decent hint whether you're actually with people); calendar; screen on/off, headphones, battery.

**Screen watching, powerful, sparing**:
- Screen *text* through the accessibility service — how every blocker tells the Shorts feed apart from writing a message. Cheap and reliable.
- Silent screenshots via `AccessibilityService.takeScreenshot()` (Android 11+), no notification or icon. This covers the "am I doing the work I said I'd do" check.
- Rules for it, because this is the same capability spyware uses: only during a session you asked to be checked on, one frame every few minutes, processed by the local model, deleted at once, only a verdict stored. Costs battery, so on-demand.

**Acting**: suspend/hide apps (Device Owner, the real blocking); be the home screen; Do Not Disturb with priority senders; call screening per contact; notification listener (hold back, deliver in batches); local VPN for websites in any browser; block installing new apps.

**Setup note**: the accessibility service is switched on once over a cable, and usage access is a one-time approval in Settings. Device Owner keeps both in place afterwards.
