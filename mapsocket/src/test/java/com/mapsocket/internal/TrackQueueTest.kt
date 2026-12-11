package com.mapsocket.internal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TrackQueueTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun body(i: Int) = JSONObject().put("n", i)

    @Test fun capsAtFiftyDroppingOldest() {
        val q = TrackQueue(InMemoryQueueStorage())
        var dropped = 0
        for (i in 1..60) dropped += q.add(body(i))
        assertEquals(50, q.size)
        assertEquals(10, dropped)
        assertEquals(11, q.peek()!!.getInt("n"))
        assertEquals((11..60).toList(), q.snapshot().map { it.getInt("n") })
    }

    @Test fun keepsFifoOrder() {
        val q = TrackQueue(InMemoryQueueStorage())
        (1..3).forEach { q.add(body(it)) }
        val out = mutableListOf<Int>()
        while (!q.isEmpty()) {
            out += q.peek()!!.getInt("n")
            q.removeFirst()
        }
        assertEquals(listOf(1, 2, 3), out)
    }

    @Test fun survivesRestartInAFile() {
        val file = File(tmp.root, "mapsocket/track-queue.json")
        TrackQueue(FileQueueStorage(file)).apply { (1..3).forEach { add(body(it)) } }
        val reloaded = TrackQueue(FileQueueStorage(file))
        assertEquals(listOf(1, 2, 3), reloaded.snapshot().map { it.getInt("n") })
        assertTrue(file.exists())
    }

    @Test fun corruptFileIsAnEmptyQueue() {
        val file = tmp.newFile("q.json").apply { writeText("{garbage") }
        assertEquals(0, TrackQueue(FileQueueStorage(file)).size)
    }

    @Test fun oversizedStoredQueueIsTrimmedOnLoad() {
        val arr = org.json.JSONArray().apply { (1..70).forEach { put(body(it)) } }
        val q = TrackQueue(InMemoryQueueStorage(arr.toString()))
        assertEquals(50, q.size)
        assertEquals(21, q.peek()!!.getInt("n"))
    }
}
