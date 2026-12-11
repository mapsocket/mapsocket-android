package com.mapsocket.internal

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Where the queue's JSON lives. */
internal interface QueueStorage {
    fun read(): String?
    fun write(content: String)
}

/** A file, replaced atomically (write a temp file, then rename) so a crash can't leave half a queue. */
internal class FileQueueStorage(private val file: File) : QueueStorage {
    override fun read(): String? = try {
        if (file.exists()) file.readText() else null
    } catch (_: IOException) {
        null
    }

    override fun write(content: String) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (_: IOException) {
            // Losing the queue is better than crashing the app.
        }
    }
}

internal class InMemoryQueueStorage(var content: String? = null) : QueueStorage {
    override fun read(): String? = content
    override fun write(content: String) {
        this.content = content
    }
}

/**
 * Failed track calls waiting to be sent again: oldest first, at most [capacity] (adding past that drops the oldest).
 * Each entry is the exact request body, so it keeps its original `recordedAt`.
 */
internal class TrackQueue(private val storage: QueueStorage, val capacity: Int = DEFAULT_CAPACITY) {
    private val items: ArrayDeque<JSONObject> = ArrayDeque(load())

    @get:Synchronized
    val size: Int get() = items.size

    @Synchronized
    fun isEmpty(): Boolean = items.isEmpty()

    /** Adds [body] at the end. Returns how many old entries were dropped to make room. */
    @Synchronized
    fun add(body: JSONObject): Int {
        items.addLast(body)
        var dropped = 0
        while (items.size > capacity) {
            items.removeFirst()
            dropped++
        }
        save()
        return dropped
    }

    @Synchronized
    fun peek(): JSONObject? = items.firstOrNull()

    @Synchronized
    fun removeFirst() {
        if (items.isNotEmpty()) {
            items.removeFirst()
            save()
        }
    }

    @Synchronized
    fun snapshot(): List<JSONObject> = items.toList()

    @Synchronized
    fun clear() {
        items.clear()
        save()
    }

    private fun load(): List<JSONObject> {
        val raw = storage.read() ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.takeLast(capacity)
        } catch (_: JSONException) {
            emptyList()
        }
    }

    private fun save() {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        storage.write(arr.toString())
    }

    companion object {
        const val DEFAULT_CAPACITY = 50
    }
}
