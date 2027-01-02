package com.nuvio.tv.livetv.data

import android.database.sqlite.SQLiteDatabase
import com.nuvio.tv.livetv.model.ChannelSort
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.ui.ChannelNameMatchers
import com.nuvio.tv.livetv.ui.ChannelNameSort
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.util.UUID

/**
 * Experimental, immutable raw-lineup catalogue. The current cache remains the source of truth.
 * SQLite retains only display/search metadata & record offsets, not URLs, DRM or request headers.
 * Full records are read on demand through the existing codec and a bounded hot cache.
 *
 * This is the raw storage/query layer, NOT the profile display/visibility projection. Callers
 * must not bypass that projection or parental controls when integrated. All methods doing IO
 * should run off the UI thread. This class is intentionally not wired into live screens yet.
 */
internal class IndexedSavedCatalogue private constructor(
    private val reader: SavedRecords,
    private val db: SQLiteDatabase,
    val sidecar: File,
    val guideSignature: String,
    val tvgShiftStamp: String?,
) : Closeable {
    val generation: String get() = reader.generation
    val fingerprint: String get() = reader.fingerprint
    val size: Int get() = reader.size
    data class Group(val id: String, val title: String, val sourceId: String, val count: Int)
    data class Page(val rows: List<LiveChannel>, val total: Int)
    private val hot = object : LinkedHashMap<Long, LiveChannel>(HOT_ROWS, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, LiveChannel>?): Boolean = size > HOT_ROWS
    }
    internal val cachedRecordCount: Int @Synchronized get() = hot.size

    private fun order(sort: ChannelSort) = when (sort) {
        ChannelSort.PLAYLIST -> "ordinal"
        ChannelSort.NUMBER -> "number,ordinal"
        ChannelSort.NAME -> "name_rank,ordinal"
    }

    private fun read(offset: Long): LiveChannel = hot[offset] ?: reader.at(offset).also { hot[offset] = it }

    @Synchronized fun sources(): Set<String> = buildSet {
        db.rawQuery("SELECT DISTINCT source_id FROM channel", null).use { cursor ->
            while (cursor.moveToNext()) add(cursor.getString(0))
        }
    }

    @Synchronized fun sourceSignatures(): Map<String,String> = buildMap {
        db.rawQuery("SELECT source_id,signature FROM source_signature ORDER BY source_position",null).use { cur ->
            while(cur.moveToNext()) put(cur.getString(0),cur.getString(1))
        }
    }

    @Synchronized fun intersectKeys(wanted:Set<String>):Set<String> = buildSet {
        if (wanted.isNotEmpty()) db.rawQuery("SELECT channel_key FROM channel",null).use { cur ->
            while (cur.moveToNext()) cur.getString(0).let { if(it in wanted) add(it) }
        }
    }

    @Synchronized fun orderedKeys(sort: ChannelSort):List<String> =
        db.rawQuery("SELECT channel_key FROM channel ORDER BY ${order(sort)}",null).use { cur ->
            List(cur.count) { check(cur.moveToNext()); cur.getString(0) }
        }

    /** The Guide's fast path only uses a simple, unambiguous raw lineup. */
    private val uniqueKeys by lazy { synchronized(this) {
        db.rawQuery("SELECT COUNT(DISTINCT channel_key)=COUNT(*) FROM channel", null)
            .use { it.moveToFirst(); it.getInt(0) == 1 }
    } }
    fun hasUniqueKeys(): Boolean = uniqueKeys

    @Synchronized internal fun offsetForKey(key: String, last: Boolean = false): Long? =
        db.rawQuery("SELECT offset FROM channel WHERE channel_key=? ORDER BY ordinal ${if (last) "DESC" else "ASC"} LIMIT 1",
            arrayOf(key)).use { if (it.moveToFirst()) it.getLong(0) else null }

    // At most three full-catalogue primitive arrays (one per sort). Immutable views share
    // these instead of repeating the same 60k-offset SQLite query on each settings emission.
    private val fullOffsets = mutableMapOf<ChannelSort, LongArray>()

    /** Positions, not channel objects, are kept in a sorted immutable row view. */
    @Synchronized internal fun offsets(groupId: String?, sort: ChannelSort): LongArray {
        if (groupId == null) fullOffsets[sort]?.let { return it }
        val where = if (groupId == null) "" else " WHERE group_id=?"
        val filter = groupId?.let { arrayOf(it) } ?: emptyArray()
        val positions = db.rawQuery("SELECT offset FROM channel$where ORDER BY ${order(sort)}", filter).use { cursor ->
            LongArray(cursor.count) { check(cursor.moveToNext()); cursor.getLong(0) }
        }
        if (groupId == null) fullOffsets[sort] = positions
        return positions
    }

    /** Iterate only lightweight indexed metadata, in the original view order. A read-only
     * SQLite query does not hold the record reader lock during each predicate/regex evaluation.
     * Actual channel records are decoded only for the small number of accepted event slots. */
    internal fun namedCandidates(sort: ChannelSort, matches: (String) -> Boolean): List<LiveChannel> = buildList {
        db.rawQuery("SELECT name,offset FROM channel ORDER BY ${order(sort)}", null).use { cursor ->
            while (cursor.moveToNext()) {
                if (matches(cursor.getString(0))) {
                    val offset = cursor.getLong(1)
                    add(synchronized(this@IndexedSavedCatalogue) { read(offset) })
                }
            }
        }
    }

    internal fun forEachName(sort: ChannelSort, visit: (String, String, String) -> Unit) {
        db.rawQuery("SELECT channel_key,name,group_title FROM channel ORDER BY ${order(sort)}", null).use { cursor ->
            while (cursor.moveToNext()) visit(cursor.getString(0), cursor.getString(1), cursor.getString(2))
        }
    }

    internal fun hiddenKeys(hides: (String, String) -> Boolean): Set<String> = buildSet {
        db.rawQuery("SELECT channel_key,group_id FROM channel", null).use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.getString(0)
                if (hides(key, cursor.getString(1))) add(key)
            }
        }
    }

    @Synchronized internal fun searchOffsets(query: String, sort: ChannelSort, showKeys: Set<String>): LongArray {
        val q = query.trim()
        if (q.isEmpty()) return LongArray(0)
        val result = LongArray(size)
        var used = 0
        val namedShowKeys = HashSet<String>()
        val order = order(sort)
        val asciiQuery = q.all { it in ' '..'~' }
        val where = if (asciiQuery)
            " WHERE ascii_name=0 OR instr(lower(name),?)>0 OR CAST(number AS TEXT)=?"
        else ""
        val filter = if (asciiQuery) arrayOf(q.lowercase(java.util.Locale.ROOT), q) else null
        db.rawQuery("SELECT name,number,channel_key,offset FROM channel$where ORDER BY $order", filter).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0).contains(q,ignoreCase=true) || cursor.getInt(1).toString()==q) {
                    result[used++] = cursor.getLong(3)
                    if (showKeys.isNotEmpty() && cursor.getString(2) in showKeys) namedShowKeys += cursor.getString(2)
                }
            }
        }
        if (showKeys.isNotEmpty()) db.rawQuery("SELECT channel_key,offset FROM channel ORDER BY $order", null).use { cursor ->
            while (cursor.moveToNext()) {
                val key=cursor.getString(0)
                if (key in showKeys && key !in namedShowKeys) result[used++] = cursor.getLong(1)
            }
        }
        return if (used == result.size) result else result.copyOf(used)
    }

    @Synchronized internal fun decodeWindow(offsets: LongArray, from: Int, to: Int): List<LiveChannel> =
        List(to-from) { read(offsets[from+it]) }

    @Synchronized fun groups(): List<Group> {
        val out = ArrayList<Group>()
        db.rawQuery(
            "SELECT c.group_id,c.group_title,c.source_id,g.n FROM channel c JOIN " +
                "(SELECT group_id,MIN(ordinal) AS first,COUNT(*) AS n FROM channel GROUP BY group_id) g " +
                "ON c.ordinal=g.first ORDER BY c.ordinal", null
        ).use { cursor ->
            while (cursor.moveToNext()) out += Group(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getInt(3))
        }
        return out
    }

    /** null means all channels, in the selected order. Duplicates keep their raw feed identity. */
    @Synchronized fun page(groupId: String?, sort: ChannelSort, offset: Int, limit: Int): Page {
        checkPage(offset, limit)
        val where = if (groupId == null) "" else " WHERE group_id=?"
        val filter = groupId?.let { arrayOf(it) } ?: emptyArray()
        val total = db.rawQuery("SELECT COUNT(*) FROM channel$where", filter).use { it.moveToFirst(); it.getInt(0) }
        val rows = ArrayList<LiveChannel>(minOf(limit, total))
        db.rawQuery("SELECT offset FROM channel$where ORDER BY ${order(sort)} LIMIT ? OFFSET ?",
            filter + arrayOf(limit.toString(), offset.toString())).use { cursor ->
            while (cursor.moveToNext()) rows += read(cursor.getLong(0))
        }
        return Page(rows, total)
    }

    @Synchronized fun find(key: String, last: Boolean = false): LiveChannel? =
        db.rawQuery("SELECT offset FROM channel WHERE channel_key=? ORDER BY ordinal ${if (last) "DESC" else "ASC"} LIMIT 1",
            arrayOf(key)).use { if (it.moveToFirst()) read(it.getLong(0)) else null }

    @Synchronized fun findNumber(number: Int): LiveChannel? =
        db.rawQuery("SELECT offset FROM channel WHERE number=? ORDER BY ordinal LIMIT 1", arrayOf(number.toString()))
            .use { if (it.moveToFirst()) read(it.getLong(0)) else null }

    /** Preserve the caller's key order and duplicate policy. Visibility is applied by the caller. */
    @Synchronized fun findKeys(keys: List<String>, last: Boolean = false): List<LiveChannel> =
        keys.mapNotNull { find(it, last) }

    /**
     * Exact Kotlin substring semantics, including Unicode case handling. SQLite's built-in NOCASE
     * is ASCII-only, so scan the small metadata cursor, never decode the entire playlist. Search
     * matches by name/number precede show-only matches, with stable ordering in both partitions.
     */
    @Synchronized fun search(query: String, sort: ChannelSort, offset: Int, limit: Int,
                             showKeys: Set<String> = emptySet()): Page {
        checkPage(offset, limit)
        val q = query.trim()
        if (q.isEmpty()) return Page(emptyList(), 0)
        val rows = ArrayList<LiveChannel>(limit)
        val order = order(sort)
        var names = 0
        var shows = 0
        val namedShowKeys = HashSet<String>()
        fun matches(name: String, number: Int) = name.contains(q, ignoreCase = true) || number.toString() == q
        val asciiQuery = q.all { it in ' '..'~' }
        val where = if (asciiQuery)
            " WHERE ascii_name=0 OR instr(lower(name),?)>0 OR CAST(number AS TEXT)=?"
        else ""
        val filter = if (asciiQuery) arrayOf(q.lowercase(java.util.Locale.ROOT), q) else null
        db.rawQuery("SELECT name,number,channel_key,offset FROM channel$where ORDER BY $order", filter).use { cursor ->
            while (cursor.moveToNext()) {
                if (matches(cursor.getString(0), cursor.getInt(1))) {
                    if (names >= offset && rows.size < limit) rows += read(cursor.getLong(3))
                    names++
                    if (showKeys.isNotEmpty() && cursor.getString(2) in showKeys) namedShowKeys += cursor.getString(2)
                }
            }
        }
        if (showKeys.isNotEmpty()) {
            val skip = (offset - names).coerceAtLeast(0)
            db.rawQuery("SELECT channel_key,offset FROM channel ORDER BY $order", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val key = cursor.getString(0)
                    if (key in showKeys && key !in namedShowKeys) {
                        if (shows >= skip && rows.size < limit) rows += read(cursor.getLong(1))
                        shows++
                    }
                }
            }
        }
        return Page(rows, names + shows)
    }

    @Synchronized override fun close() {
        hot.clear()
        try { db.close() } finally { reader.close() }
    }

    private fun checkPage(offset: Int, limit: Int) {
        require(offset >= 0 && limit in 1..HOT_ROWS) { "Only bounded catalogue pages are supported" }
    }

    companion object {
        const val HOT_ROWS = 128
        private const val SCHEMA_VERSION = 3

        /**
         * A missing/stale/corrupt index never changes the original saved cache. Return null and
         * use the legacy reader if validation or the rebuild fails. Caller controls lifecycle.
         * Generation-specific file names keep existing readers valid during an atomic refresh.
         */
        @Synchronized fun open(file: File, directory: File, expectedFingerprint: String? = null, buildWhenMissing: Boolean = true): IndexedSavedCatalogue? {
            val reader = runCatching { SavedRecords(file) }.getOrNull() ?: return null
            try {
                if (expectedFingerprint != null && reader.fingerprint != expectedFingerprint) {
                    reader.close()
                    return null
                }
                require(directory.isDirectory || directory.mkdirs())
                val index = File(directory, "catalogue-$SCHEMA_VERSION-${reader.generation}.sqlite")
                openValidated(reader, index)?.let { return it }
                if (!buildWhenMissing) { reader.close(); return null }
                build(reader, index)
                return openValidated(reader, index) ?: error("New catalogue failed validation")
            } catch (error: Exception) {
                reader.close()
                return null
            }
        }

        private fun openValidated(reader: SavedRecords, index: File): IndexedSavedCatalogue? {
            if (!index.isFile) return null
            val db = runCatching { SQLiteDatabase.openDatabase(index.path, null, SQLiteDatabase.OPEN_READONLY) }.getOrNull() ?: return null
            try {
                val stamps = db.rawQuery("SELECT schema_version,generation,cache_length,record_count,guide_signature,tvg_shift FROM metadata", null).use { cur ->
                    if (cur.moveToFirst() && cur.getInt(0)==SCHEMA_VERSION && cur.getString(1)==reader.generation &&
                        cur.getLong(2)==reader.length && cur.getInt(3)==reader.size) {
                        val value=cur.getString(4) to (if(cur.isNull(5)) null else cur.getString(5))
                        if(!cur.moveToNext()) value else null
                    } else null
                }
                if (stamps!=null) return IndexedSavedCatalogue(reader,db,index,stamps.first,stamps.second)
            } catch (_: Exception) { /* Rebuild from original. */ }
            db.close()
            return null
        }

        private fun build(reader: SavedRecords, file: File) {
            val tmp = File.createTempFile("catalogue-", ".tmp", file.parentFile)
            try {
                val db = SQLiteDatabase.openOrCreateDatabase(tmp, null)
                try {
                    db.execSQL("CREATE TABLE metadata(schema_version INTEGER NOT NULL,generation TEXT NOT NULL,cache_length INTEGER NOT NULL,record_count INTEGER NOT NULL,guide_signature TEXT NOT NULL,tvg_shift TEXT)")
                    db.execSQL("CREATE TABLE channel(ordinal INTEGER PRIMARY KEY,offset INTEGER NOT NULL,channel_key TEXT NOT NULL,source_id TEXT NOT NULL,group_id TEXT NOT NULL,group_title TEXT NOT NULL,name TEXT NOT NULL,number INTEGER NOT NULL,name_rank INTEGER NOT NULL,ascii_name INTEGER NOT NULL)")
                    db.execSQL("CREATE TABLE source_signature(source_position INTEGER PRIMARY KEY,source_id TEXT NOT NULL,signature TEXT NOT NULL)")
                    val signature=GuideSignatureAccumulator()
                    val sourceSignatures=LinkedHashMap<String,GuideSignatureAccumulator>()
                    var anyShift=false
                    var shiftHash=0L
                    // Sort only compact name keys, once. Do not populate the app-wide name cache.
                    val names = ArrayList<String>(reader.size)
                    val matchers = ChannelNameMatchers()
                    db.beginTransaction()
                    try {
                        db.compileStatement("INSERT INTO channel VALUES(?,?,?,?,?,?,?,?,?,?)").use { insert ->
                            reader.forEach { ordinal, at, row ->
                                insert.clearBindings()
                                insert.bindLong(1, ordinal.toLong())
                                insert.bindLong(2, at)
                                insert.bindString(3, row.key)
                                insert.bindString(4, row.sourceId)
                                insert.bindString(5, row.groupId)
                                insert.bindString(6, row.group)
                                insert.bindString(7, row.name)
                                insert.bindLong(8, row.number.toLong())
                                insert.bindLong(9, 0)
                                insert.bindLong(10, if (row.name.all { it in ' '..'~' }) 1L else 0L)
                                insert.executeInsert()
                                names += ChannelNameSort.uncachedKey(row.name, matchers)
                                signature.add(row)
                                sourceSignatures.getOrPut(row.sourceId){GuideSignatureAccumulator()}.add(row)
                                if(row.tvgShiftMinutes!=0) {
                                    anyShift=true
                                    shiftHash=shiftHash*31+row.key.hashCode()*7L+row.tvgShiftMinutes
                                }
                            }
                        }
                        val ranked = names.indices.sortedWith { a, b ->
                            val c = ChannelNameSort.compareNatural(names[a], names[b])
                            if (c != 0) c else a.compareTo(b)
                        }
                        db.compileStatement("UPDATE channel SET name_rank=? WHERE ordinal=?").use { update ->
                            ranked.forEachIndexed { rank, row ->
                                update.bindLong(1, rank.toLong()); update.bindLong(2, row.toLong()); update.executeUpdateDelete()
                            }
                        }
                        db.execSQL("CREATE INDEX channel_key_index ON channel(channel_key,ordinal)")
                        db.execSQL("CREATE INDEX channel_number_index ON channel(number,ordinal)")
                        db.execSQL("CREATE INDEX channel_name_index ON channel(name_rank,ordinal)")
                        db.execSQL("CREATE INDEX channel_group_index ON channel(group_id,ordinal)")
                        db.execSQL("CREATE INDEX channel_group_name_index ON channel(group_id,name_rank,ordinal)")
                        db.execSQL("CREATE INDEX channel_group_number_index ON channel(group_id,number,ordinal)")
                        db.execSQL("INSERT INTO metadata VALUES(?,?,?,?,?,?)",arrayOf<Any?>(SCHEMA_VERSION,reader.generation,
                            reader.length,reader.size,signature.value(),if(anyShift) shiftHash.toString() else null))
                        sourceSignatures.entries.forEachIndexed { i,entry ->
                            db.execSQL("INSERT INTO source_signature VALUES(?,?,?)",arrayOf<Any>(i,entry.key,entry.value.value()))
                        }
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                } finally { db.close() }
                // Keep the existing valid index until a complete replacement is ready.
                check(tmp.renameTo(file)) { "Could not publish complete catalogue" }
            } finally {
                tmp.delete()
                File(tmp.path + "-journal").delete()
            }
        }
    }
}

/** One descriptor stays bound to the original lineup inode across atomic cache replacement. */
internal class SavedRecords(file: File) : Closeable {
    private val input = RandomAccessFile(file, "r")
    private val stream = object : BufferedInputStream(Channels.newInputStream(input.channel), 64 * 1024) {
        fun offset(): Long = input.filePointer - (count - pos)
        fun seek(offset: Long) {
            val bufferStart = input.filePointer - count
            if (offset in bufferStart..input.filePointer) {
                pos = (offset-bufferStart).toInt()
            } else {
                input.seek(offset)
                pos = 0; count = 0
            }
            markpos = -1
        }
    }
    private val data = DataInputStream(stream)
    val length: Long = input.length()
    val generation: String
    val fingerprint: String
    val size: Int
    private val version: Int
    private val strings: Array<String>
    private val start: Long
    private val end: Long

    init {
        try {
            val footer = length - SavedChannelIndex.FOOTER_BYTES
            require(footer > 0)
            stream.seek(footer)
            require(data.readLong() == SavedChannelIndex.MAGIC)
            end = data.readInt().toLong()
            require(end in 1 until footer)
            generation = UUID(data.readLong(), data.readLong()).toString()
            stream.seek(0)
            fingerprint = data.readUTF()
            version = fingerprint.substringBefore('|').toInt()
            require(version == CHANNELS_CACHE_VERSION)
            val sources = data.readInt()
            require(sources in 0..100_000)
            repeat(sources) {
                data.readUTF()
                val urls = data.readInt()
                require(urls in 0..100_000)
                repeat(urls) { data.readUTF() }
            }
            val n = data.readInt()
            require(n >= 0 && n <= (end - stream.offset()) / 2)
            strings = Array(n) { data.readUTF() }
            size = data.readInt()
            start = stream.offset()
            require(size > 0 && start < end && size <= (end - start) / 32)
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }

    fun at(offset: Long): LiveChannel {
        require(offset in start until end)
        stream.seek(offset)
        return readSavedChannel(data, strings, version).also { require(stream.offset() <= end) }
    }

    fun forEach(consume: (Int, Long, LiveChannel) -> Unit) {
        stream.seek(start)
        val sharing = ChannelValueSharing()
        repeat(size) { ordinal ->
            val offset = stream.offset()
            require(offset in start until end)
            consume(ordinal, offset, readSavedChannel(data, strings, version, sharing))
        }
        require(stream.offset() == end)
    }

    override fun close() = input.close()
}
