package com.phoneparent.data

import android.content.Context
import androidx.room.Room
import com.phoneparent.agent.ContactAllowance
import com.phoneparent.agent.LogEntry
import com.phoneparent.agent.LogKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Duration
import java.time.Instant

/** The grant/claim log and contact allowances over the real Room schema. */
@RunWith(RobolectricTestRunner::class)
class RoomGrantLogTest {

    private lateinit var context: Context
    private lateinit var db: PolicyDatabase
    private val t0 = Instant.parse("2026-09-21T10:00:00Z")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, PolicyDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `entries round-trip and since returns the newest within the window, oldest first`() {
        val log = RoomGrantLog(db.agentLogDao())
        (0L until 5L).forEach { i ->
            log.append(LogEntry(t0.plus(Duration.ofMinutes(i)), "n$i", LogKind.CLAIM, "claim $i", batchId = if (i == 4L) "b" else null))
        }

        val recent = log.since(t0.plus(Duration.ofMinutes(1)), limit = 3)

        assertEquals(listOf("claim 2", "claim 3", "claim 4"), recent.map { it.text })
        assertEquals(LogEntry(t0.plus(Duration.ofMinutes(4)), "n4", LogKind.CLAIM, "claim 4", "b"), recent.last())
    }

    @Test
    fun `only unexpired contact allowances are active`() {
        val store = RoomContactAllowanceStore(db.contactAllowanceDao())
        store.add(ContactAllowance("Anna", "text", t0, t0.plus(Duration.ofMinutes(30))))
        store.add(ContactAllowance("Ben", "call", t0, t0.plus(Duration.ofMinutes(10))))

        assertEquals(listOf("Ben", "Anna"), store.active(t0.plus(Duration.ofMinutes(5))).map { it.contactName })
        assertEquals(listOf("Anna"), store.active(t0.plus(Duration.ofMinutes(10))).map { it.contactName })
    }
}
