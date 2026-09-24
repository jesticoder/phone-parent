package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class EmergencyUnlockGateTest {

    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val code = "4821-7705-9034"
    private val salt = EmergencyUnlockCode.newSalt()
    private val hash = EmergencyUnlockCode.hash(code, salt)

    private fun freshRecord() = EmergencyUnlockRecord(salt = salt, hash = hash, createdAt = now)

    @Test
    fun `no record configured is refused without touching any counters`() {
        val (result, record) = EmergencyUnlockGate.attempt(null, code, now)

        assertEquals(EmergencyUnlockResult.NotConfigured, result)
        assertNull(record)
    }

    @Test
    fun `the correct code succeeds and marks the record unlocked`() {
        val (result, record) = EmergencyUnlockGate.attempt(freshRecord(), code, now)

        assertEquals(EmergencyUnlockResult.Success, result)
        assertEquals(now, record?.unlockedAt)
    }

    @Test
    fun `a wrong code is refused and increments the failed-attempt counter`() {
        val (result, record) = EmergencyUnlockGate.attempt(freshRecord(), "0000-0000-0000", now)

        assertEquals(EmergencyUnlockResult.WrongCode(4), result)
        assertEquals(1, record?.failedAttempts)
    }

    @Test
    fun `already-unlocked refuses further attempts, correct code or not`() {
        val unlocked = freshRecord().copy(unlockedAt = now)

        val (result, _) = EmergencyUnlockGate.attempt(unlocked, code, now.plusSeconds(60))

        assertEquals(EmergencyUnlockResult.AlreadyUnlocked, result)
    }

    @Test
    fun `the attempt after the max wrong tries locks out instead of just decrementing`() {
        var record = freshRecord()
        repeat(EmergencyUnlockGate.MAX_ATTEMPTS_BEFORE_LOCKOUT - 1) {
            val (_, updated) = EmergencyUnlockGate.attempt(record, "0000-0000-0000", now)
            record = updated!!
        }
        assertEquals(EmergencyUnlockGate.MAX_ATTEMPTS_BEFORE_LOCKOUT - 1, record.failedAttempts)

        val (result, locked) = EmergencyUnlockGate.attempt(record, "0000-0000-0000", now)

        assertTrue(result is EmergencyUnlockResult.LockedOut)
        assertEquals(now.plus(EmergencyUnlockGate.LOCKOUT_DURATION), locked?.lockedUntil)
    }

    @Test
    fun `a locked-out record refuses even the correct code before the lockout expires`() {
        val locked = freshRecord().copy(failedAttempts = 5, lockedUntil = now.plus(Duration.ofMinutes(5)))

        val (result, _) = EmergencyUnlockGate.attempt(locked, code, now.plus(Duration.ofMinutes(1)))

        assertEquals(EmergencyUnlockResult.LockedOut(now.plus(Duration.ofMinutes(5))), result)
    }

    @Test
    fun `once the lockout window passes, the correct code succeeds again`() {
        val locked = freshRecord().copy(failedAttempts = 5, lockedUntil = now.plus(Duration.ofMinutes(5)))

        val (result, record) = EmergencyUnlockGate.attempt(locked, code, now.plus(Duration.ofMinutes(6)))

        assertEquals(EmergencyUnlockResult.Success, result)
        assertEquals(now.plus(Duration.ofMinutes(6)), record?.unlockedAt)
    }

    @Test
    fun `a spent lockout resets the counter rather than accumulating toward a longer one`() {
        val locked = freshRecord().copy(failedAttempts = 5, lockedUntil = now.plus(Duration.ofMinutes(5)))

        val (result, record) = EmergencyUnlockGate.attempt(locked, "0000-0000-0000", now.plus(Duration.ofMinutes(6)))

        assertEquals(EmergencyUnlockResult.WrongCode(4), result)
        assertEquals(1, record?.failedAttempts)
    }

    private fun acknowledgedRecord() = freshRecord().copy(acknowledgedAt = now)

    @Test
    fun `restrictions are not applied before setup even once a confirmed code exists`() {
        assertFalse(EmergencyUnlockGate.restrictionsApply(isSetUp = false, record = acknowledgedRecord()))
        assertFalse(EmergencyUnlockGate.needsReveal(isSetUp = false, record = null))
    }

    @Test
    fun `restrictions are not applied after setup while no code exists to lift them`() {
        assertFalse(EmergencyUnlockGate.restrictionsApply(isSetUp = true, record = null))
        assertTrue(EmergencyUnlockGate.needsReveal(isSetUp = true, record = null))
    }

    @Test
    fun `restrictions are not applied after setup until the owner confirms seeing the code`() {
        assertFalse(EmergencyUnlockGate.restrictionsApply(isSetUp = true, record = freshRecord()))
        assertTrue(EmergencyUnlockGate.needsReveal(isSetUp = true, record = freshRecord()))
    }

    @Test
    fun `restrictions apply once setup is complete and the code has been confirmed as seen`() {
        assertTrue(EmergencyUnlockGate.restrictionsApply(isSetUp = true, record = acknowledgedRecord()))
        assertFalse(EmergencyUnlockGate.needsReveal(isSetUp = true, record = acknowledgedRecord()))
    }

    @Test
    fun `restrictions are never re-applied once the code has been used`() {
        val unlocked = acknowledgedRecord().copy(unlockedAt = now)

        assertFalse(EmergencyUnlockGate.restrictionsApply(isSetUp = true, record = unlocked))
        assertFalse(EmergencyUnlockGate.needsReveal(isSetUp = true, record = unlocked))
    }

    @Test
    fun `confirming the shown code records the acknowledgement`() {
        val acknowledged = EmergencyUnlockGate.acknowledge(freshRecord(), code, now)

        assertEquals(now, acknowledged?.acknowledgedAt)
    }

    @Test
    fun `confirming a stale code that was since replaced acknowledges nothing`() {
        val newSalt = EmergencyUnlockCode.newSalt()
        val replaced = EmergencyUnlockRecord(newSalt, EmergencyUnlockCode.hash("1111-2222-3333", newSalt), now)

        assertNull(EmergencyUnlockGate.acknowledge(replaced, code, now))
        assertNull(EmergencyUnlockGate.acknowledge(null, code, now))
    }

    @Test
    fun `the code issued earlier in this process is re-shown while it is still the stored one`() {
        assertEquals(code, EmergencyUnlockGate.reusableCode(freshRecord(), code))
    }

    @Test
    fun `no surviving plaintext, or one that was since replaced, means a fresh code is needed`() {
        assertNull(EmergencyUnlockGate.reusableCode(freshRecord(), null))
        assertNull(EmergencyUnlockGate.reusableCode(freshRecord(), "1111-2222-3333"))
        assertNull(EmergencyUnlockGate.reusableCode(null, code))
    }
}
