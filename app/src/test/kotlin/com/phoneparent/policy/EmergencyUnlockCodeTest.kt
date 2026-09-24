package com.phoneparent.policy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyUnlockCodeTest {

    @Test
    fun `generated code matches the grouped digit format`() {
        val code = EmergencyUnlockCode.generate()

        assertTrue(code.matches(Regex("\\d{4}-\\d{4}-\\d{4}")))
    }

    @Test
    fun `generate produces different codes`() {
        val codes = (1..20).map { EmergencyUnlockCode.generate() }.toSet()

        assertTrue(codes.size > 1)
    }

    @Test
    fun `the correct code verifies against its own hash`() {
        val salt = EmergencyUnlockCode.newSalt()
        val code = EmergencyUnlockCode.generate()
        val hash = EmergencyUnlockCode.hash(code, salt)

        assertTrue(EmergencyUnlockCode.verify(code, salt, hash))
    }

    @Test
    fun `verify tolerates the hyphens being typed back differently`() {
        val salt = EmergencyUnlockCode.newSalt()
        val code = "4821-7705-9034"
        val hash = EmergencyUnlockCode.hash(code, salt)

        assertTrue(EmergencyUnlockCode.verify("482177059034", salt, hash))
        assertTrue(EmergencyUnlockCode.verify("4821 7705 9034", salt, hash))
    }

    @Test
    fun `a wrong code does not verify`() {
        val salt = EmergencyUnlockCode.newSalt()
        val hash = EmergencyUnlockCode.hash("1111-1111-1111", salt)

        assertFalse(EmergencyUnlockCode.verify("2222-2222-2222", salt, hash))
    }

    @Test
    fun `the same code hashes differently under a different salt`() {
        val code = "1111-1111-1111"
        val hashA = EmergencyUnlockCode.hash(code, EmergencyUnlockCode.newSalt())
        val hashB = EmergencyUnlockCode.hash(code, EmergencyUnlockCode.newSalt())

        assertFalse(hashA.contentEquals(hashB))
    }

    @Test
    fun `hashing the same code and salt twice is deterministic`() {
        val salt = EmergencyUnlockCode.newSalt()
        val code = "1234-5678-9012"

        assertTrue(EmergencyUnlockCode.hash(code, salt).contentEquals(EmergencyUnlockCode.hash(code, salt)))
    }

    @Test
    fun `salts are not all the same`() {
        val salts = (1..10).map { EmergencyUnlockCode.newSalt().toList() }.toSet()

        assertNotEquals(1, salts.size)
    }
}
