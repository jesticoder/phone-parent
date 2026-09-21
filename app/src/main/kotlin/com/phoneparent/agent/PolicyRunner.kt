package com.phoneparent.agent

import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService

/**
 * Runs a block on the policy thread and waits for it. Every [com.phoneparent.policy.PolicyEngine]
 * call must go through the single policy executor (see PhoneParentApplication) so the agent's
 * grants never interleave with expiry, boot, or UI-triggered reconciliation. The agent loop
 * itself runs on its own thread, since a model round-trip must not hold that executor.
 */
interface PolicyRunner {
    fun <T> run(block: () -> T): T
}

class ExecutorPolicyRunner(private val executor: ExecutorService) : PolicyRunner {
    override fun <T> run(block: () -> T): T = try {
        executor.submit<T> { block() }.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}

/** Runs inline; for tests and callers already on the policy thread. */
object DirectPolicyRunner : PolicyRunner {
    override fun <T> run(block: () -> T): T = block()
}
