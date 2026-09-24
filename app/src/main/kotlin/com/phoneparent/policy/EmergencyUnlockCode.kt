package com.phoneparent.policy

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The phase-6 escape hatch's code: generated once at setup, shown to the user exactly once to
 * write down and keep somewhere else, and never persisted in plaintext — only [hash] and its
 * [newSalt] are stored (see `EmergencyUnlockStore`). Pure and dependency-free (no Android
 * framework, no PolicyEngine), so it's exercised directly by unit tests the same way
 * `PolicyDecider` is.
 */
object EmergencyUnlockCode {
    private const val GROUP_COUNT = 3
    private const val DIGITS_PER_GROUP = 4
    private const val PBKDF2_ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_LENGTH_BYTES = 16
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"

    /** e.g. "4821-7705-9034": digits only (no letters to mistranscribe by hand), grouped for
     *  handwriting. ~40 bits of entropy, which is enough given [EmergencyUnlockGate]'s lockout
     *  makes brute forcing infeasible in practice — this is friction against your future self,
     *  not a vault (see PLAN.md's "hard limits" on what this app defends against). */
    fun generate(random: SecureRandom = SecureRandom()): String =
        (1..GROUP_COUNT).joinToString("-") {
            (1..DIGITS_PER_GROUP).joinToString("") { random.nextInt(10).toString() }
        }

    fun newSalt(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(SALT_LENGTH_BYTES).also(random::nextBytes)

    /** Digits-only normalization tolerates the user typing the code back with or without the
     *  hyphens [generate] adds for readability. */
    fun hash(code: String, salt: ByteArray): ByteArray {
        val digits = normalize(code)
        val spec = PBEKeySpec(digits.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
        return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
    }

    /** Constant-time comparison so a timing side-channel can't narrow down the code faster than
     *  the rate limit allows. */
    fun verify(code: String, salt: ByteArray, expectedHash: ByteArray): Boolean =
        MessageDigest.isEqual(hash(code, salt), expectedHash)

    private fun normalize(code: String): String = code.filter { it.isDigit() }
}
