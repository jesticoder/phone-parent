package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration
import java.time.Instant

class PolicyEngineTest {

    private val launchable = setOf(
        "com.phoneparent", "com.example.dialer", "com.android.settings",
        "com.example.bank", "com.example.a", "com.example.b"
    )
    private val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))

    private lateinit var suspendController: FakeSuspendController
    private lateinit var grantStore: FakeGrantStore
    private lateinit var expiryScheduler: FakeExpiryScheduler
    private lateinit var setupStore: FakePolicySetupStore
    private lateinit var errors: MutableList<String>
    private lateinit var engine: PolicyEngine

    private fun setup(mode: OperatingMode = OperatingMode.COMMITMENT) = PolicySetup(
        mode = mode,
        goals = if (mode == OperatingMode.FLEXIBLE) "less scrolling" else null,
        entries = setOf(
            NeverBlockedEntry("com.phoneparent", pinned = true),
            NeverBlockedEntry("com.example.dialer", pinned = true),
            NeverBlockedEntry("com.android.settings", pinned = true),
            NeverBlockedEntry("com.example.bank", pinned = false)
        ),
        completedAt = clock.now
    )

    @Before
    fun setUp() {
        suspendController = FakeSuspendController()
        grantStore = FakeGrantStore()
        expiryScheduler = FakeExpiryScheduler()
        setupStore = FakePolicySetupStore(setup())
        errors = mutableListOf()
        engine = engineWith(setupStore)
    }

    private fun engineWith(store: PolicySetupStore, isEmergencyUnlocked: () -> Boolean = { false }) = PolicyEngine(
        packageEnumerator = FakePackageEnumerator(launchable),
        setupStore = store,
        grantStore = grantStore,
        suspendController = suspendController,
        expiryScheduler = expiryScheduler,
        clock = clock::get,
        isEmergencyUnlocked = isEmergencyUnlocked,
        onError = { message, _ -> errors += message }
    )

    @Test
    fun `app with no grant stays suspended after reconcile`() {
        engine.reconcile()

        assertTrue("com.example.a" in suspendController.suspended)
        assertTrue("com.example.b" in suspendController.suspended)
    }

    @Test
    fun `every stored never-blocked app is left unsuspended`() {
        engine.reconcile()

        assertEquals(setOf("com.example.a", "com.example.b"), suspendController.suspended)
    }

    @Test
    fun `the stored list is the whole truth, with no device default consulted`() {
        // Phase-6 bypass regression: under derivation, making a third-party app the default
        // dialer/SMS/camera whitelisted it. The engine has no device lookup to be fooled: an
        // app not on the stored list is suspended whatever it claims to handle.
        engine.reconcile()

        assertTrue("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `before setup, reconcile suspends nothing rather than enforcing an empty list`() {
        val engine = engineWith(FakePolicySetupStore(setup = null))

        engine.reconcile()

        assertEquals(emptySet<String>(), suspendController.suspended)
        assertFalse(engine.isSetUp())
    }

    @Test
    fun `completing setup stores it and enforces the list`() {
        val store = FakePolicySetupStore(setup = null)
        val engine = engineWith(store)

        engine.completeSetup(setup())

        assertTrue(engine.isSetUp())
        assertEquals(setOf("com.example.a", "com.example.b"), suspendController.suspended)
    }

    @Test
    fun `setup cannot be completed twice`() {
        assertThrows(ListEditRefusedException::class.java) {
            engine.completeSetup(setup(OperatingMode.FLEXIBLE))
        }
        assertEquals(OperatingMode.COMMITMENT, engine.setupSnapshot()?.mode)
    }

    @Test
    fun `a grant before setup is refused`() {
        val engine = engineWith(FakePolicySetupStore(setup = null))

        assertThrows(IllegalStateException::class.java) {
            engine.grant(setOf("com.example.a"), Duration.ofMinutes(5), "testing")
        }
    }

    @Test
    fun `adding to the list is refused in commitment mode`() {
        assertThrows(ListEditRefusedException::class.java) { engine.addNeverBlocked("com.example.a") }

        engine.reconcile()
        assertTrue("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `adding to the list is refused in flexible mode too`() {
        val engine = engineWith(FakePolicySetupStore(setup(OperatingMode.FLEXIBLE)))

        assertThrows(ListEditRefusedException::class.java) { engine.addNeverBlocked("com.example.a") }
    }

    @Test
    fun `adding a package already on the list is a no-op, not a refusal`() {
        engine.addNeverBlocked("com.example.bank")

        assertTrue("com.example.bank" in engine.setupSnapshot()!!.neverBlocked)
    }

    @Test
    fun `removing an unpinned entry is allowed and re-suspends it`() {
        engine.reconcile()
        assertFalse("com.example.bank" in suspendController.suspended)

        engine.removeNeverBlocked("com.example.bank")

        assertTrue("com.example.bank" in suspendController.suspended)
        assertFalse("com.example.bank" in engine.setupSnapshot()!!.neverBlocked)
    }

    @Test
    fun `pinned dialer, Settings, and self can never be removed`() {
        for (pinned in listOf("com.phoneparent", "com.example.dialer", "com.android.settings")) {
            assertThrows(ListEditRefusedException::class.java) { engine.removeNeverBlocked(pinned) }
        }

        engine.reconcile()
        assertEquals(setOf("com.example.a", "com.example.b"), suspendController.suspended)
    }

    @Test
    fun `the store keeps a pinned entry even if a caller skips the gate`() {
        setupStore.removeEntry("com.android.settings")

        assertTrue("com.android.settings" in setupStore.load()!!.neverBlocked)
    }

    @Test
    fun `flexible mode behaves exactly like commitment at runtime`() {
        engine.reconcile()
        val commitment = suspendController.suspended.toSet()

        suspendController = FakeSuspendController()
        engineWith(FakePolicySetupStore(setup(OperatingMode.FLEXIBLE))).reconcile()

        assertEquals(commitment, suspendController.suspended)
    }

    @Test
    fun `grant unsuspends exactly its packages and nothing else`() {
        engine.grant(setOf("com.example.a"), Duration.ofMinutes(5), "testing")

        assertFalse("com.example.a" in suspendController.suspended)
        assertTrue("com.example.b" in suspendController.suspended)
    }

    @Test
    fun `grant arms an expiry alarm for its expiry time`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(5), "testing")

        assertEquals(clock.now.plus(Duration.ofMinutes(5)), expiryScheduler.armed[batchId])
    }

    @Test
    fun `expiry re-suspends when the alarm fires on time`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(1), "testing")
        assertFalse("com.example.a" in suspendController.suspended)

        clock.now = clock.now.plus(Duration.ofMinutes(1).plusSeconds(1))
        engine.reconcile()

        assertTrue("com.example.a" in suspendController.suspended)
        assertEquals(GrantStatus.EXPIRED, grantStore.statusOf(batchId))
    }

    @Test
    fun `an expiry is never consumed without re-suspending, even if the stored list is unreadable`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(1), "testing")
        assertFalse("com.example.a" in suspendController.suspended)

        clock.now = clock.now.plus(Duration.ofMinutes(1).plusSeconds(1))
        setupStore.throwOnLoad = true
        engine.reconcile()

        assertTrue("com.example.a" in suspendController.suspended)
        assertEquals(GrantStatus.EXPIRED, grantStore.statusOf(batchId))
        assertEquals(1, errors.size)
    }

    @Test
    fun `an unreadable stored list leaves the applied policy alone instead of deciding from nothing`() {
        engine.reconcile()
        val applied = suspendController.suspended.toSet()

        setupStore.throwOnLoad = true
        engine.reconcile()

        assertEquals(applied, suspendController.suspended)
        assertFalse("com.example.dialer" in suspendController.suspended)
    }

    @Test
    fun `an unreadable store is reported as such, never as not set up`() {
        setupStore.throwOnLoad = true

        assertThrows(PolicyStoreCorruptException::class.java) { engine.isSetUp() }
    }

    @Test
    fun `a revoked package is suspended even when the stored list is unreadable`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(30), "testing")
        assertFalse("com.example.a" in suspendController.suspended)

        setupStore.throwOnLoad = true
        engine.revoke(batchId)

        assertTrue("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `revoke does not re-suspend a package another grant still covers`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(30), "revoked")
        engine.grant(setOf("com.example.a"), Duration.ofMinutes(30), "still live")

        engine.revoke(batchId)

        assertFalse("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `an expiry does not re-suspend a package another grant still covers`() {
        val shortBatch = engine.grant(setOf("com.example.a"), Duration.ofMinutes(1), "short")
        engine.grant(setOf("com.example.a"), Duration.ofHours(1), "long")

        clock.now = clock.now.plus(Duration.ofMinutes(1).plusSeconds(1))
        engine.reconcile()

        assertEquals(GrantStatus.EXPIRED, grantStore.statusOf(shortBatch))
        assertFalse("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `revoke ends a grant early and re-suspends its packages`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(30), "testing")
        assertFalse("com.example.a" in suspendController.suspended)

        engine.revoke(batchId)

        assertTrue("com.example.a" in suspendController.suspended)
        assertTrue(batchId in expiryScheduler.cancelled)
    }

    @Test
    fun `an expiry missed while the process was dead re-suspends on next start rather than extending`() {
        // Simulate: a grant was made and the alarm should have fired at T+1m, but the process
        // was dead the whole time and the alarm never ran. The only thing that survives a
        // process death is the persisted grant row itself.
        val grantedAt = clock.now
        val expiresAt = grantedAt.plus(Duration.ofMinutes(1))
        grantStore.seed(Grant("missed-batch", "com.example.a", "testing", grantedAt, expiresAt, GrantStatus.ACTIVE))

        // Time has moved well past expiry before the process starts again.
        clock.now = expiresAt.plus(Duration.ofHours(2))

        // This is what app start / BOOT_COMPLETED calls — no alarm involved.
        engine.reconcile()

        assertTrue(
            "a grant missed during process death must re-suspend, not stay unsuspended",
            "com.example.a" in suspendController.suspended
        )
        assertTrue(
            "the missed grant must be marked EXPIRED, not left ACTIVE (which would extend it)",
            grantStore.statusOf("missed-batch") == GrantStatus.EXPIRED
        )
    }

    @Test
    fun `reconcile before expiry keeps an active grant unsuspended`() {
        engine.grant(setOf("com.example.a"), Duration.ofMinutes(10), "testing")

        clock.now = clock.now.plus(Duration.ofMinutes(5))
        engine.reconcile()

        assertFalse("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `corrupt grant store falls back to the stored list only, failing shut`() {
        grantStore.throwOnRead = true

        engine.reconcile()

        assertFalse("com.example.dialer" in suspendController.suspended)
        assertFalse("com.example.bank" in suspendController.suspended)
        assertTrue("com.example.a" in suspendController.suspended)
        assertTrue("com.example.b" in suspendController.suspended)
    }

    @Test
    fun `accessible packages are the stored never-blocked list plus live grants`() {
        engine.grant(setOf("com.example.a"), Duration.ofMinutes(5), "testing")

        val accessible = engine.accessiblePackages()

        assertEquals(
            setOf("com.phoneparent", "com.example.dialer", "com.android.settings", "com.example.bank", "com.example.a"),
            accessible
        )
    }

    @Test
    fun `accessible packages excludes an expired grant`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(1), "testing")
        clock.now = clock.now.plus(Duration.ofMinutes(1).plusSeconds(1))

        val accessible = engine.accessiblePackages()

        assertFalse("com.example.a" in accessible)
        assertEquals(GrantStatus.ACTIVE, grantStore.statusOf(batchId)) // read-only: no reconcile side effect
    }

    @Test
    fun `accessible packages is empty before setup`() {
        val engine = engineWith(FakePolicySetupStore(setup = null))

        assertEquals(emptySet<String>(), engine.accessiblePackages())
    }

    @Test
    fun `accessible packages fails shut to the stored list when the grant store is unreadable`() {
        grantStore.throwOnRead = true

        val accessible = engine.accessiblePackages()

        assertEquals(
            setOf("com.phoneparent", "com.example.dialer", "com.android.settings", "com.example.bank"),
            accessible
        )
    }

    @Test
    fun `accessible packages is empty when the stored list is unreadable`() {
        setupStore.throwOnLoad = true

        assertEquals(emptySet<String>(), engine.accessiblePackages())
    }

    @Test
    fun `emergency unlock unsuspends every launchable package, not just the never-blocked list`() {
        val engine = engineWith(setupStore, isEmergencyUnlocked = { true })

        engine.reconcile()

        assertEquals(emptySet<String>(), suspendController.suspended)
    }

    @Test
    fun `emergency unlock keeps a package unsuspended even after an active grant expires`() {
        val engine = engineWith(setupStore, isEmergencyUnlocked = { true })
        engine.grant(setOf("com.example.a"), Duration.ofMinutes(1), "testing")

        clock.now = clock.now.plus(Duration.ofMinutes(1).plusSeconds(1))
        engine.reconcile()

        assertEquals(emptySet<String>(), suspendController.suspended)
    }

    @Test
    fun `emergency unlock makes every launchable package accessible`() {
        val engine = engineWith(setupStore, isEmergencyUnlocked = { true })

        assertEquals(launchable, engine.accessiblePackages())
    }

    @Test
    fun `emergency unlock still enforces nothing before setup`() {
        val engine = engineWith(FakePolicySetupStore(setup = null), isEmergencyUnlocked = { true })

        engine.reconcile()

        assertEquals(emptySet<String>(), suspendController.suspended)
        assertEquals(emptySet<String>(), engine.accessiblePackages())
    }
}
