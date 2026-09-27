package com.phoneparent.agent

import com.phoneparent.monitor.MonitoringStatus
import com.phoneparent.policy.FakeExpiryScheduler
import com.phoneparent.policy.FakeGrantStore
import com.phoneparent.policy.FakePackageEnumerator
import com.phoneparent.policy.FakePolicySetupStore
import com.phoneparent.policy.FakeSuspendController
import com.phoneparent.policy.MutableClock
import com.phoneparent.policy.NeverBlockedEntry
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PolicyEngine
import com.phoneparent.policy.PolicySetup
import okhttp3.mockwebserver.MockWebServer
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** In-memory test doubles for the agent's Android-facing seams — no device, no network. */

class FakeGrantLog : GrantLog {
    val entries = mutableListOf<LogEntry>()

    override fun append(entry: LogEntry) {
        entries += entry
    }

    override fun since(from: Instant, limit: Int): List<LogEntry> =
        entries.filter { !it.at.isBefore(from) }.takeLast(limit)

    fun kinds(): List<LogKind> = entries.map { it.kind }
}

class FakeContactAllowanceStore : ContactAllowanceStore {
    val allowances = mutableListOf<ContactAllowance>()

    override fun add(allowance: ContactAllowance) {
        allowances += allowance
    }

    override fun active(now: Instant): List<ContactAllowance> =
        allowances.filter { it.expiresAt.isAfter(now) }.sortedBy { it.expiresAt }
}

class FakeDnd(var accessGranted: Boolean = true) : PriorityDnd {
    var mode = DndMode.OFF
    var senders = PrioritySenders.STARRED

    override fun set(mode: DndMode, senders: PrioritySenders) {
        if (!accessGranted) throw DndAccessException("Do Not Disturb access is not granted")
        this.mode = mode
        this.senders = senders
    }

    override fun describe(): String =
        if (mode == DndMode.PRIORITY) "priority (calls/messages from: ${senders.toolValue})" else mode.toolValue

    override fun letContactsThrough(): String {
        if (mode != DndMode.PRIORITY) return "Do Not Disturb is not in priority mode."
        if (senders < PrioritySenders.CONTACTS) senders = PrioritySenders.CONTACTS
        return "Priority senders include contacts."
    }
}

class FakeUsageSource(var summary: UsageSummary? = null) : UsageSource {
    override fun summary(windowStart: Instant, now: Instant): UsageSummary? = summary
}

class FakeNotificationGateStatus(var available: Boolean = true) : NotificationGateStatus {
    override fun available(): Boolean = available
}

class FakeMonitoringStatus(var enabled: Boolean = false) : MonitoringStatus {
    override fun enabled(): Boolean = enabled
}

class FakeApiKeyStore(private var key: String? = "test-key") : ApiKeyStore {
    override fun get(): String? = key
    override fun set(apiKey: String) {
        key = apiKey
    }
    override fun clear() {
        key = null
    }
}

class FakeAgentSettingsStore(var settings: AgentSettings = AgentSettings()) : AgentSettingsStore {
    override fun load(): AgentSettings = settings
    override fun save(settings: AgentSettings) {
        this.settings = settings
    }
}

/** [AgentEndpoints] over fakes: [claudeKeys] and [openRouterKeys] are the two providers' slots. */
fun fakeEndpoints(
    settings: AgentSettingsStore = FakeAgentSettingsStore(),
    claudeKeys: ApiKeyStore = FakeApiKeyStore(),
    openRouterKeys: ApiKeyStore = FakeApiKeyStore("or-test-key")
) = AgentEndpoints(settings, mapOf(AgentProvider.ANTHROPIC to claudeKeys, AgentProvider.OPENROUTER to openRouterKeys))

/**
 * Points every provider at [server], keeping each real base URL's path — so the SDK's `/v1/messages`
 * lands on `/v1/messages` for Anthropic and `/api/v1/messages` for OpenRouter, as it would live.
 */
fun mockBaseUrls(server: MockWebServer): (AgentProvider) -> String = { provider ->
    server.url(URI(provider.baseUrl).path.ifEmpty { "/" }).toString().trimEnd('/')
}

/** Human labels for the harness packages; anything else is labelled by its package name. */
val fakeLabeler = AppLabeler { pkg -> LABELS[pkg] ?: pkg }

private val LABELS = mapOf(
    "com.phoneparent" to "Phone Parent",
    "com.example.dialer" to "Phone",
    "com.android.settings" to "Settings",
    "com.spotify.music" to "Spotify",
    "com.google.android.apps.maps" to "Maps",
    "com.zhiliaoapp.musically" to "TikTok"
)

/** A PolicyEngine plus every agent component over fakes, sharing one [MutableClock]. */
class AgentHarness(
    mode: OperatingMode = OperatingMode.FLEXIBLE,
    val clock: MutableClock = MutableClock(Instant.parse("2026-09-21T17:30:00Z")),
    clientFactory: MessagesClientFactory = MessagesClientFactory { _, _ -> error("no client configured") },
    val apiKeys: FakeApiKeyStore = FakeApiKeyStore(),
    val openRouterKeys: FakeApiKeyStore = FakeApiKeyStore("or-test-key"),
    val settings: FakeAgentSettingsStore = FakeAgentSettingsStore(),
    maxToolRounds: Int = AgentConfig.MAX_TOOL_ROUNDS
) {
    val zone: ZoneId = ZoneOffset.UTC
    val launchable = setOf(
        "com.phoneparent", "com.example.dialer", "com.android.settings",
        "com.spotify.music", "com.google.android.apps.maps", "com.zhiliaoapp.musically"
    )
    val setup = PolicySetup(
        mode = mode,
        goals = if (mode == OperatingMode.FLEXIBLE) "Less short video. Music and maps are fine when out with people." else null,
        entries = setOf(
            NeverBlockedEntry("com.phoneparent", pinned = true),
            NeverBlockedEntry("com.example.dialer", pinned = true),
            NeverBlockedEntry("com.android.settings", pinned = true)
        ),
        completedAt = clock.now
    )
    val setupStore = FakePolicySetupStore(setup)
    val grantStore = FakeGrantStore()
    val suspendController = FakeSuspendController()
    val expiryScheduler = FakeExpiryScheduler()
    val packageEnumerator = FakePackageEnumerator(launchable)
    val engine = PolicyEngine(
        packageEnumerator = packageEnumerator,
        setupStore = setupStore,
        grantStore = grantStore,
        suspendController = suspendController,
        expiryScheduler = expiryScheduler,
        clock = clock::get
    )
    val log = FakeGrantLog()
    val contacts = FakeContactAllowanceStore()
    val dnd = FakeDnd()
    val usage = FakeUsageSource()
    val gateStatus = FakeNotificationGateStatus()
    val monitoringStatus = FakeMonitoringStatus()
    val errors = mutableListOf<String>()

    val contextBuilder = ContextBuilder(
        policyEngine = engine,
        packageEnumerator = packageEnumerator,
        labeler = fakeLabeler,
        usageSource = usage,
        dnd = dnd,
        contacts = contacts,
        log = log,
        policy = DirectPolicyRunner,
        gateStatus = gateStatus,
        monitoringStatus = monitoringStatus,
        clock = clock::get,
        zone = { zone }
    )
    val toolbox = AgentToolbox(
        policyEngine = engine,
        packageEnumerator = packageEnumerator,
        labeler = fakeLabeler,
        dnd = dnd,
        contacts = contacts,
        log = log,
        contextBuilder = contextBuilder,
        policy = DirectPolicyRunner,
        gateStatus = gateStatus,
        clock = clock::get,
        zone = { zone },
        onError = { message, _ -> errors += message }
    )
    val negotiator = Negotiator(
        clientFactory = clientFactory,
        endpoints = fakeEndpoints(settings, apiKeys, openRouterKeys),
        contextBuilder = contextBuilder,
        toolbox = toolbox,
        log = log,
        clock = clock::get,
        onError = { message, _ -> errors += message },
        maxToolRounds = maxToolRounds
    )

    init {
        engine.reconcile()
    }

    fun call(name: String, input: Map<String, Any?>?) = toolbox.execute(ToolCall("toolu_test", name, input), "neg-test")
}
