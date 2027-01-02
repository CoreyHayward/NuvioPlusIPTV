package com.nuvio.tv.livetv.data

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/**
 * A bounded, disposable sequential cache of automatic name cleanup, not a second
 * catalogue or a source of settings. The caller supplies the exact input after
 * manual cleanup; user-renamed channels never enter this cache. An ordering or
 * input change falls back to the original cleaner. No name map is retained.
 *
 * The cache header includes app build and OS version, and the format version
 * below must change with the cleaning rules if a build keeps its version code.
 * The old file survives a failed/interrupted projection; hot hits do not write.
 * One transform owns the cache at a time (the channel store's combined flow).
 */
internal class AutomaticChannelNameCache(
    private val file: File,
    private val version: String,
    private val retain: () -> Boolean = { true },
) : AutoCloseable {
    private val temp = File(file.parentFile, file.name + ".tmp")
    private var reader = openReader()
    private var writer: DataOutputStream? = null
    private var writable = true
    private var writeBudget = MAX_BYTES
    private var committed = false
    var hits = 0
        private set
    var misses = 0
        private set

    private fun openReader(): DataInputStream? {
        if (!file.isFile || file.length() > MAX_BYTES) return null
        val input = try { DataInputStream(file.inputStream().buffered(BUFFER_BYTES)) }
        catch (_: IOException) { return null }
        return try {
            if (input.readInt() == MAGIC && input.readUTF() == version) input
            else { input.close(); null }
        } catch (_: IOException) {
            runCatching { input.close() }
            null
        }
    }

    private data class Record(val input: String, val cleaned: String)

    private fun record(input: DataInputStream): Record {
        val raw = input.readUTF()
        val cleaned = if (input.readBoolean()) input.readUTF() else raw
        if (input.readInt() != checksum(raw, cleaned)) throw IOException("Name cache checksum")
        return Record(raw, cleaned)
    }

    private fun checksum(raw: String, cleaned: String): Int = raw.hashCode() * 31 + cleaned.hashCode()

    private fun write(raw: String, cleaned: String) {
        val output = writer ?: return
        // DataOutput's modified UTF-8 is at most three bytes per UTF-16 unit.
        val changed = raw != cleaned
        val rawBytes = raw.length.toLong() * 3
        val cleanedBytes = if (changed) cleaned.length.toLong() * 3 else 0
        val cost = 9 + rawBytes + cleanedBytes
        if (rawBytes > 65_535 || cleanedBytes > 65_535 || cost > writeBudget) {
            disableWriter()
            return
        }
        try {
            output.writeUTF(raw)
            output.writeBoolean(changed)
            if (changed) output.writeUTF(cleaned)
            output.writeInt(checksum(raw, cleaned))
            writeBudget -= cost
        } catch (_: IOException) { disableWriter() }
    }

    private fun disableWriter() {
        writable = false
        runCatching { writer?.close() }
        writer = null
        runCatching { temp.delete() }
    }

    private fun startWriter() {
        if (!writable || !retain()) { writable = false; return }
        try {
            file.parentFile?.mkdirs()
            writer = DataOutputStream(temp.outputStream().buffered(BUFFER_BYTES))
            writer!!.writeInt(MAGIC)
            writer!!.writeUTF(version)
            writeBudget -= 6 + version.length.toLong() * 3
            // Write lazily, only when the first input misses. Copy verified earlier
            // entries from the old file instead of holding them all in memory.
            if (hits != 0) {
                val old = openReader() ?: throw IOException("Name cache vanished")
                old.use { input ->
                    repeat(hits) {
                        if (writer == null) return@use
                        val r = record(input)
                        write(r.input, r.cleaned)
                    }
                }
            }
        } catch (_: IOException) { disableWriter() }
    }

    fun clean(name: String, compute: (String) -> String): String {
        reader?.let { input ->
            val cached = try { record(input) } catch (_: IOException) { null }
            if (cached?.input == name) {
                hits++
                return cached.cleaned
            }
            runCatching { input.close() }
            reader = null
        }
        if (writer == null && writable) startWriter()
        misses++
        val result = compute(name)
        write(name, result)
        return result
    }

    /** Publish only after the complete source projection has succeeded. */
    fun finish() {
        val output = writer ?: return
        try {
            output.close()
            writer = null
            if (retain() && temp.length() <= MAX_BYTES) {
                // Both files are in the same directory. Never remove the old file
                // before rename: a failed rename just leaves the previous cache.
                committed = temp.renameTo(file)
            }
        } catch (_: IOException) { disableWriter() }
    }

    override fun close() {
        runCatching { reader?.close() }
        runCatching { writer?.close() }
        reader = null
        writer = null
        if (!committed) runCatching { temp.delete() }
    }

    private companion object {
        const val MAGIC = 0x4E414D31 // NAM1
        const val BUFFER_BYTES = 64 * 1024
        const val MAX_BYTES = 24L * 1024 * 1024
    }
}
