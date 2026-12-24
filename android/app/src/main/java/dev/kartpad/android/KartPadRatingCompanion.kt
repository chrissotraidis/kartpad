package dev.kartpad.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Pure RRRating.pul (6.14.0+ v2 & legacy v1 migration) and RRFriend.pul validation/merge
 * helpers (#634, #234). Does not read or write app data.
 */
internal object KartPadRatingCompanion {
    private const val MAGIC = 0x52525254 // "RRRT"
    private const val CAPACITY = 100
    private const val HEADER = 8
    private const val V1_ENTRY = 16
    private const val V2_ENTRY = 12
    private const val PENDING_RACE_BYTES = 8

    const val V2_BASE_BYTES = HEADER + CAPACITY * V2_ENTRY // 1,208
    const val V2_PENDING_BYTES = V2_BASE_BYTES + PENDING_RACE_BYTES // 1,216
    const val V1_BASE_BYTES = HEADER + CAPACITY * V1_ENTRY // 1,608
    const val V1_TAIL_BYTES = V1_BASE_BYTES + 32 // 1,640
    // Retained for callers sizing bounded reads (maximum valid rating file size).
    const val FILE_BYTES = V1_TAIL_BYTES
    const val FRIEND_LIST_BYTES = 4 * 0x3a20 // 59,520
    const val MAX_V2_RATING = 1_000_000

    data class Entry(val pid: Int, val vr: Int, val br: Int)
    data class PendingRace(val pid: Int, val penalizedVr: Int)
    data class ParsedTable(
        val version: Int,
        val entries: LinkedHashMap<Int, Entry>,
        val pendingRace: PendingRace?,
    )

    private fun buffer(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    private fun usable(id: Int) = id in 1 until 1_000_000_000

    fun parse(bytes: ByteArray): ParsedTable {
        require(bytes.size >= HEADER) { "Unsupported rating file length." }
        val data = buffer(bytes)
        require(data.getInt(0) == MAGIC && data.getShort(6).toInt() == CAPACITY) {
            "Unsupported rating file format."
        }
        val version = data.getShort(4).toInt() and 0xffff
        return when (version) {
            2 -> parseV2(bytes, data)
            1 -> parseV1(bytes, data)
            else -> throw IllegalArgumentException("Unsupported rating file format.")
        }
    }

    private fun parseV2(bytes: ByteArray, data: ByteBuffer): ParsedTable {
        require(bytes.size == V2_BASE_BYTES || bytes.size == V2_PENDING_BYTES) {
            "Unsupported rating file length."
        }
        val entries = linkedMapOf<Int, Entry>()
        repeat(CAPACITY) { index ->
            val offset = HEADER + index * V2_ENTRY
            val pid = data.getInt(offset)
            val vr = data.getInt(offset + 4)
            val br = data.getInt(offset + 8)
            if (pid == 0) {
                require(vr == 0 && br == 0) { "Invalid empty rating slot." }
            } else {
                require(usable(pid)) { "Invalid rating profile." }
                require(vr in 0..MAX_V2_RATING && br in 0..MAX_V2_RATING) { "Invalid rating value." }
                require(entries.put(pid, Entry(pid, vr, br)) == null) { "Duplicate rating profile." }
            }
        }
        val pending = if (bytes.size == V2_PENDING_BYTES) {
            val pid = data.getInt(V2_BASE_BYTES)
            val penalizedVr = data.getInt(V2_BASE_BYTES + 4)
            if (pid == 0 && penalizedVr == 0) {
                PendingRace(0, 0)
            } else {
                require(usable(pid) && penalizedVr in 0..MAX_V2_RATING) {
                    "Invalid pending race rating entry."
                }
                PendingRace(pid, penalizedVr)
            }
        } else {
            null
        }
        return ParsedTable(version = 2, entries = entries, pendingRace = pending)
    }

    private fun parseV1(bytes: ByteArray, data: ByteBuffer): ParsedTable {
        require(bytes.size == V1_BASE_BYTES || bytes.size == V1_TAIL_BYTES) {
            "Unsupported rating file length."
        }
        val entries = linkedMapOf<Int, Entry>()
        repeat(CAPACITY) { index ->
            val offset = HEADER + index * V1_ENTRY
            val flags = data.getInt(offset + 12)
            require(flags == 0 || flags == 1) { "Unsupported rating entry flags." }
            if (flags == 1) {
                val pid = data.getInt(offset)
                require(usable(pid)) { "Invalid rating profile." }
                val vrFloat = data.getFloat(offset + 4)
                val brFloat = data.getFloat(offset + 8)
                require(
                    vrFloat.isFinite() && vrFloat >= 0f && vrFloat <= 10000f &&
                        brFloat.isFinite() && brFloat >= 0f && brFloat <= 10000f,
                ) { "Invalid rating value." }
                // Matches RRRating.cpp:51-52 migration (vr * 100.0 + 0.5).
                val vr = (vrFloat.toDouble() * 100.0 + 0.5).toInt().coerceIn(0, MAX_V2_RATING)
                val br = (brFloat.toDouble() * 100.0 + 0.5).toInt().coerceIn(0, MAX_V2_RATING)
                require(entries.put(pid, Entry(pid, vr, br)) == null) { "Duplicate rating profile." }
            }
        }
        return ParsedTable(version = 1, entries = entries, pendingRace = null)
    }

    fun validate(bytes: ByteArray) {
        parse(bytes)
    }

    fun validateFriendList(bytes: ByteArray) {
        require(bytes.size == FRIEND_LIST_BYTES) {
            "A Retro Rewind friend list (RRFriend.pul) must be exactly $FRIEND_LIST_BYTES bytes."
        }
    }

    /** Returns validated v2 bytes, migrating legacy v1 (1608/1640 bytes) to canonical 1208-byte v2. */
    fun normalizeToV2(bytes: ByteArray): ByteArray {
        val parsed = parse(bytes)
        if (parsed.version == 2) return bytes.copyOf()
        return encodeV2(parsed.entries.values.toList(), pendingRace = null)
    }

    fun encodeV2(entries: List<Entry>, pendingRace: PendingRace? = null): ByteArray {
        require(entries.size <= CAPACITY) { "The destination rating file is full." }
        val size = if (pendingRace != null) V2_PENDING_BYTES else V2_BASE_BYTES
        val out = ByteArray(size)
        val data = buffer(out)
        data.putInt(0, MAGIC)
        data.putShort(4, 2)
        data.putShort(6, CAPACITY.toShort())
        entries.forEachIndexed { index, entry ->
            val offset = HEADER + index * V2_ENTRY
            data.putInt(offset, entry.pid)
            data.putInt(offset + 4, entry.vr)
            data.putInt(offset + 8, entry.br)
        }
        if (pendingRace != null) {
            data.putInt(V2_BASE_BYTES, pendingRace.pid)
            data.putInt(V2_BASE_BYTES + 4, pendingRace.penalizedVr)
        }
        return out
    }

    /**
     * Caller must obtain selected IDs from validated matching save licenses, never slot numbers
     * or friend-code text. Accepts v1 (1608/1640B) or v2 (1208/1216B) inputs and always writes
     * Retro Rewind 6.14+ v2 format. Any PendingRace entry for an overwritten PID is cleared so
     * a restored player is not penalized on boot.
     */
    fun merge(source: ByteArray, destination: ByteArray?, selectedProfileIds: Set<Int>): ByteArray {
        require(selectedProfileIds.isNotEmpty() && selectedProfileIds.size <= 4 &&
            selectedProfileIds.all(::usable)) { "Select one to four valid save profiles." }
        val parsedSource = parse(source)
        val matchedIds = selectedProfileIds.filter { it in parsedSource.entries }
        require(matchedIds.isNotEmpty()) {
            "None of the save's online profiles match a rating in RRRating.pul."
        }
        val parsedDestination = destination?.let(::parse)
        val merged = linkedMapOf<Int, Entry>()
        if (parsedDestination != null) {
            merged.putAll(parsedDestination.entries)
        }
        val addedCount = matchedIds.count { it !in merged }
        require(merged.size + addedCount <= CAPACITY) { "The destination rating file is full." }
        for (id in matchedIds.sorted()) {
            merged[id] = parsedSource.entries.getValue(id)
        }
        val destinationPending = parsedDestination?.pendingRace
        val preservedPending = when {
            destinationPending == null -> null
            destinationPending.pid != 0 && destinationPending.pid in matchedIds -> PendingRace(0, 0)
            else -> destinationPending
        }
        return encodeV2(merged.values.toList(), preservedPending)
    }
}
