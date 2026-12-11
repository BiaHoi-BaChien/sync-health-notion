package net.biahoi.stepnotionsync

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncResilienceTest {
    private val events = mutableListOf<String>()

    private fun cycle(error: Exception? = null, enabled: Boolean = true) = runBlocking {
        runAutoSyncCycle(
            sync = { onFailure ->
                val steps = syncSource(onFailure) {
                    if (error != null) throw error
                    1
                }
                val weight = syncSource(onFailure) { events.add("weight"); 2 }
                SyncResultCounts(steps, null, weight)
            },
            recordSuccess = { events.add("success") },
            recordFailure = { events.add("failure") },
            scheduleNext = { if (enabled) events.add("next") }
        )
    }

    @Test
    fun invalidColumnDoesNotBlockOtherSourcesOrTheNextRun() {
        assertFalse(cycle(NotionRequestException(400, null, null, null)))
        assertEquals(listOf("weight", "failure", "next"), events)
        events.clear()
        assertFalse(cycle())
        assertEquals(listOf("weight", "success", "next"), events)
    }

    @Test
    fun oversizedSourceStillAllowsOtherSourcesAndTomorrow() {
        assertFalse(cycle(NotionSyncDataException("oversize")))
        assertEquals(listOf("weight", "failure", "next"), events)
    }

    @Test
    fun invalidDataIsRecordedEvenWhenScheduleWasDisabled() {
        assertFalse(cycle(NotionSyncDataException("oversize"), enabled = false))
        assertEquals(listOf("weight", "failure"), events)
    }

    @Test
    fun transientErrorsRetryWithoutAnExtraReservation() {
        for (error in listOf(IOException(), NotionRequestException(429, null, null, null),
            NotionRequestException(503, null, null, null))) {
            assertTrue(cycle(error))
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun permanentFailureIsRecordedEvenIfAnotherSourceNeedsRetry() = runBlocking {
        val retry = runAutoSyncCycle(
            sync = { onFailure ->
                syncSource(onFailure) { throw NotionSyncDataException("invalid") }
                throw IOException()
            },
            recordSuccess = { events.add("success") },
            recordFailure = { events.add(it.message.orEmpty()) },
            scheduleNext = { events.add("next") }
        )
        assertTrue(retry)
        assertEquals(listOf("invalid"), events)
    }

    @Test
    fun cancellationDoesNotRestartOrContinueWork() {
        assertThrows(CancellationException::class.java) { cycle(CancellationException()) }
        assertTrue(events.isEmpty())
    }

    @Test
    fun manualSyncStillPropagatesPermanentFailures() {
        assertThrows(NotionSyncDataException::class.java) {
            runBlocking { syncSource(null) { throw NotionSyncDataException("invalid") } }
        }
    }

    @Test
    fun exactUtf8ByteLimitAndEmptyBodyAreAccepted() {
        val body = "あ".repeat(3000)
        assertEquals(body, readNotionResponse(body.byteInputStream(), 9000))
        assertEquals("", readNotionResponse("".byteInputStream()))
        assertThrows(NotionSyncDataException::class.java) {
            readNotionResponse(body.byteInputStream(), 8999)
        }
    }

    @Test
    fun oversizedStreamStopsAtFirstExcessByte() {
        val stream = ByteArrayInputStream(ByteArray(4 * 1024 * 1024 + 100))
        assertThrows(NotionSyncDataException::class.java) { readNotionResponse(stream) }
        assertEquals(99, stream.available())
    }

    @Test
    fun shortReadsCannotBypassTheByteLimit() {
        val stream = object : ByteArrayInputStream(ByteArray(150)) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 3))
        }
        assertThrows(NotionSyncDataException::class.java) { readNotionResponse(stream, 100) }
        assertEquals(49, stream.available())
    }
}
