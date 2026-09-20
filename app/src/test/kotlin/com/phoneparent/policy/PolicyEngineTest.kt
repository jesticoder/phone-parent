package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration
import java.time.Instant

class PolicyEngineTest {

    private val launchable = setOf("com.example.dialer", "com.example.a", "com.example.b")
    private val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))

    private lateinit var suspendController: FakeSuspendController
    private lateinit var grantStore: FakeGrantStore
    private lateinit var expiryScheduler: FakeExpiryScheduler
    private lateinit var configuredWhitelistStore: FakeConfiguredWhitelistStore
    private lateinit var whitelistResolver: FakeWhitelistResolver
    private lateinit var engine: PolicyEngine

    @Before
    fun setUp() {
        suspendController = FakeSuspendController()
        grantStore = FakeGrantStore()
        expiryScheduler = FakeExpiryScheduler()
        configuredWhitelistStore = FakeConfiguredWhitelistStore()
        whitelistResolver = FakeWhitelistResolver(setOf("com.example.dialer"))
        engine = PolicyEngine(
            packageEnumerator = FakePackageEnumerator(launchable),
            whitelistResolver = whitelistResolver,
            configuredWhitelistStore = configuredWhitelistStore,
            grantStore = grantStore,
            suspendController = suspendController,
            expiryScheduler = expiryScheduler,
            clock = clock::get
        )
    }

    @Test
    fun `app with no grant stays suspended after reconcile`() {
        engine.reconcile()

        assertTrue("com.example.a" in suspendController.suspended)
        assertTrue("com.example.b" in suspendController.suspended)
    }

    @Test
    fun `whitelisted app is never suspended`() {
        engine.reconcile()

        assertFalse("com.example.dialer" in suspendController.suspended)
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
    fun `an expiry is never consumed without re-suspending, even if the whitelist is unresolvable`() {
        val resolver = FakeWhitelistResolver(setOf("com.example.dialer"))
        val errors = mutableListOf<String>()
        val engine = PolicyEngine(
            packageEnumerator = FakePackageEnumerator(launchable),
            whitelistResolver = resolver,
            configuredWhitelistStore = configuredWhitelistStore,
            grantStore = grantStore,
            suspendController = suspendController,
            expiryScheduler = expiryScheduler,
            clock = clock::get,
            onError = { message, _ -> errors += message }
        )
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(1), "testing")
        assertFalse("com.example.a" in suspendController.suspended)

        // The alarm fires, and the whitelist happens to be unresolvable on this pass.
        clock.now = clock.now.plus(Duration.ofMinutes(1).plusSeconds(1))
        resolver.throwOnResolve = true
        engine.reconcile()

        assertTrue(
            "a consumed expiry must re-suspend its packages even when the pass can't complete",
            "com.example.a" in suspendController.suspended
        )
        assertEquals(GrantStatus.EXPIRED, grantStore.statusOf(batchId))
        assertEquals(1, errors.size)
        assertEquals(
            "an aborted pass must arm a bounded retry rather than wait for an unrelated trigger",
            clock.now.plus(Duration.ofMinutes(5)),
            expiryScheduler.retryAt
        )

        // The retry converges to the same state a successful pass would have reached.
        resolver.throwOnResolve = false
        engine.reconcile()

        assertTrue("com.example.a" in suspendController.suspended)
        assertTrue("com.example.b" in suspendController.suspended)
        assertFalse("com.example.dialer" in suspendController.suspended)
    }

    @Test
    fun `a revoked package is suspended even when whitelist resolution throws`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(30), "testing")
        assertFalse("com.example.a" in suspendController.suspended)

        whitelistResolver.throwOnResolve = true
        engine.revoke(batchId)

        assertTrue(
            "a revoked package must not stay launchable while the retry is pending",
            "com.example.a" in suspendController.suspended
        )
        assertEquals(clock.now.plus(Duration.ofMinutes(5)), expiryScheduler.retryAt)
    }

    @Test
    fun `revoke does not re-suspend a package another grant still covers`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(30), "revoked")
        engine.grant(setOf("com.example.a"), Duration.ofMinutes(30), "still live")

        whitelistResolver.throwOnResolve = true
        engine.revoke(batchId)

        assertFalse("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `a configured whitelist read that throws after rows were consumed still suspends them`() {
        val batchId = engine.grant(setOf("com.example.a"), Duration.ofMinutes(1), "testing")
        assertFalse("com.example.a" in suspendController.suspended)

        // The grant's alarm fires, and both the configured whitelist and the dynamic whitelist
        // fail on the same pass — the expiry has already been consumed by then.
        clock.now = clock.now.plus(Duration.ofMinutes(1).plusSeconds(1))
        configuredWhitelistStore.throwOnGet = true
        whitelistResolver.throwOnResolve = true
        engine.reconcile()

        assertTrue(
            "a consumed expiry must still re-suspend when the configured whitelist is unreadable",
            "com.example.a" in suspendController.suspended
        )
        assertEquals(GrantStatus.EXPIRED, grantStore.statusOf(batchId))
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
    fun `a configured (banking) package is not suspended, and is re-suspended once removed`() {
        engine.reconcile()
        assertTrue("com.example.a" in suspendController.suspended)

        engine.addConfiguredWhitelistPackage("com.example.a")

        assertFalse("com.example.a" in suspendController.suspended)
        assertEquals(setOf("com.example.a"), engine.configuredWhitelistSnapshot())

        engine.removeConfiguredWhitelistPackage("com.example.a")

        assertTrue("com.example.a" in suspendController.suspended)
        assertEquals(emptySet<String>(), engine.configuredWhitelistSnapshot())
    }

    @Test
    fun `corrupt policy store falls back to whitelist only, failing shut`() {
        grantStore.throwOnRead = true

        engine.reconcile()

        assertFalse("com.example.dialer" in suspendController.suspended)
        assertTrue("com.example.a" in suspendController.suspended)
        assertTrue("com.example.b" in suspendController.suspended)
    }

    @Test
    fun `corrupt configured whitelist store also fails shut rather than throwing`() {
        val configuredWhitelistStore = FakeConfiguredWhitelistStore(throwOnGet = true)
        val corruptEngine = PolicyEngine(
            packageEnumerator = FakePackageEnumerator(launchable),
            whitelistResolver = FakeWhitelistResolver(setOf("com.example.dialer")),
            configuredWhitelistStore = configuredWhitelistStore,
            grantStore = grantStore,
            suspendController = suspendController,
            expiryScheduler = expiryScheduler,
            clock = clock::get
        )

        corruptEngine.reconcile()

        assertFalse("com.example.dialer" in suspendController.suspended)
        assertTrue("com.example.a" in suspendController.suspended)
    }

    @Test
    fun `an unresolvable whitelist aborts reconcile instead of suspending from a partial one`() {
        val resolver = FakeWhitelistResolver(setOf("com.example.dialer"), throwOnResolve = true)
        val errors = mutableListOf<String>()
        val failing = PolicyEngine(
            packageEnumerator = FakePackageEnumerator(launchable),
            whitelistResolver = resolver,
            configuredWhitelistStore = configuredWhitelistStore,
            grantStore = grantStore,
            suspendController = suspendController,
            expiryScheduler = expiryScheduler,
            clock = clock::get,
            onError = { message, _ -> errors += message }
        )

        failing.reconcile()

        assertEquals(emptySet<String>(), suspendController.suspended)
        assertEquals(1, errors.size)
        assertEquals(clock.now.plus(Duration.ofMinutes(5)), expiryScheduler.retryAt)

        resolver.throwOnResolve = false
        failing.reconcile()

        assertTrue("com.example.a" in suspendController.suspended)
        assertFalse("com.example.dialer" in suspendController.suspended)
    }

    @Test
    fun `a whitelist that resolves to nothing without throwing still applies default-deny`() {
        val empty = PolicyEngine(
            packageEnumerator = FakePackageEnumerator(launchable),
            whitelistResolver = FakeWhitelistResolver(emptySet()),
            configuredWhitelistStore = configuredWhitelistStore,
            grantStore = grantStore,
            suspendController = suspendController,
            expiryScheduler = expiryScheduler,
            clock = clock::get
        )

        empty.reconcile()

        assertEquals(launchable, suspendController.suspended)
    }
}
