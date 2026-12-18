package dev.kartpad.android

import java.nio.ByteBuffer
import java.nio.ByteOrder

fun testRatingCompanion() {
    var assertions = 0
    fun verify(value: Boolean) { check(value); assertions++ }
    fun rejected(block: () -> Unit) { verify(runCatching(block).exceptionOrNull() is IllegalArgumentException) }
    fun view(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    fun fixtureV2(vararg ids: Int, pendingPid: Int? = null, pendingVr: Int = 0): ByteArray =
        ByteArray(if (pendingPid != null) 1216 else 1208).also { bytes ->
            val b = view(bytes)
            b.putInt(0, 0x52525254).putShort(4, 2).putShort(6, 100)
            ids.forEachIndexed { slot, id ->
                val offset = 8 + slot * 12
                b.putInt(offset, id).putInt(offset + 4, 8325 + slot * 100).putInt(offset + 8, 5000)
            }
            if (pendingPid != null) {
                b.putInt(1208, pendingPid).putInt(1212, pendingVr)
            }
        }
    fun fixtureV1(vararg ids: Int, size: Int = 1640): ByteArray = ByteArray(size).also { bytes ->
        val b = view(bytes)
        b.putInt(0, 0x52525254).putShort(4, 1).putShort(6, 100)
        ids.forEachIndexed { slot, id ->
            val offset = 8 + slot * 16
            b.putInt(offset, id).putFloat(offset + 4, 83.25f + slot)
                .putFloat(offset + 8, 0f).putInt(offset + 12, 1)
        }
    }

    // 1. v2 merge preserves unrelated entries, updates matched PIDs, clears overwritten PendingRace.
    val source = fixtureV2(10, 20, 30)
    val destination = fixtureV2(40, 20, pendingPid = 20, pendingVr = 8115)
    val beforeSource = source.copyOf()
    val beforeDestination = destination.copyOf()
    val merged = KartPadRatingCompanion.merge(source, destination, setOf(20, 10))
    verify(merged.size == 1216)
    val parsedMerged = KartPadRatingCompanion.parse(merged)
    verify(parsedMerged.version == 2)
    verify(parsedMerged.entries.keys == setOf(40, 20, 10))
    verify(parsedMerged.entries.getValue(40).vr == 8325)
    verify(parsedMerged.entries.getValue(20).vr == 8425)
    verify(parsedMerged.entries.getValue(10).vr == 8325)
    verify(parsedMerged.pendingRace == KartPadRatingCompanion.PendingRace(0, 0))
    verify(source.contentEquals(beforeSource) && destination.contentEquals(beforeDestination))
    verify(KartPadRatingCompanion.merge(source, merged, setOf(10, 20)).contentEquals(merged))

    // Unrelated PendingRace is preserved across merge.
    val unrelatedPendingDest = fixtureV2(40, 20, pendingPid = 40, pendingVr = 8115)
    val mergedUnrelated = KartPadRatingCompanion.merge(source, unrelatedPendingDest, setOf(20))
    verify(KartPadRatingCompanion.parse(mergedUnrelated).pendingRace == KartPadRatingCompanion.PendingRace(40, 8115))

    // 2. Legacy v1 (both 1608B and 1640B) migrates cleanly to v2 (* 100 + 0.5).
    for (v1Size in listOf(1608, 1640)) {
        val v1Src = fixtureV1(10, 20, 30, size = v1Size)
        KartPadRatingCompanion.validate(v1Src)
        val migrated = KartPadRatingCompanion.merge(v1Src, null, setOf(10, 30))
        verify(migrated.size == 1208)
        val p = KartPadRatingCompanion.parse(migrated)
        verify(p.entries.getValue(10).vr == 8325 && p.entries.getValue(30).vr == 8525)
    }

    // 3. Fresh v2 creation when destination is null.
    val fresh = KartPadRatingCompanion.merge(source, null, setOf(30))
    verify(fresh.size == 1208 && view(fresh).getInt(8) == 30 && view(fresh).getInt(20) == 0)
    KartPadRatingCompanion.validate(fresh)

    // 4. Reject invalid IDs, sizes, versions, bounds, duplicates, and corrupt pending race.
    for (ids in listOf(emptySet(), setOf(99), setOf(0), setOf(-1), setOf(1_000_000_000),
        setOf(1, 2, 3, 4, 5))) rejected { KartPadRatingCompanion.merge(source, destination, ids) }
    for (size in listOf(0, 8, 1207, 1209, 1215, 1217, 1607, 1609, 1639, 1641)) rejected {
        KartPadRatingCompanion.validate(ByteArray(size))
    }
    for ((offset, value) in listOf(0 to 0, 4 to 0x00030064, 4 to 0x00020063,
        8 to -1, 8 to 1_000_000_000, 12 to -1, 12 to 1_000_001, 20 to 10)) {
        val corrupt = source.copyOf().also { view(it).putInt(offset, value) }
        rejected { KartPadRatingCompanion.merge(corrupt, destination, setOf(10)) }
    }
    // v2 valid max 1,000,000 accepted.
    KartPadRatingCompanion.validate(fixtureV2(10).also { view(it).putInt(12, 1_000_000).putInt(16, 1_000_000) })
    assertions++
    // Corrupt v2 PendingRace rejected.
    rejected { KartPadRatingCompanion.validate(fixtureV2(10, pendingPid = 10, pendingVr = 0)) }
    rejected { KartPadRatingCompanion.validate(fixtureV2(10, pendingPid = 10, pendingVr = 1_000_001)) }
    // Legacy v1 invalid float values rejected.
    val v1Source = fixtureV1(10)
    for (rating in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f, 10001f)) {
        for (offset in listOf(12, 16)) rejected {
            KartPadRatingCompanion.validate(v1Source.copyOf().also { view(it).putFloat(offset, rating) })
        }
    }
    val full = fixtureV2(*(1..100).toList().toIntArray())
    val fullBefore = full.copyOf()
    rejected { KartPadRatingCompanion.merge(fixtureV2(101), full, setOf(101)) }
    verify(full.contentEquals(fullBefore))
    verify(KartPadRatingCompanion.merge(source, full, setOf(10)).size == 1208)

    // 5. RRFriend.pul exact 59,520-byte validation (4 * 0x3a20).
    KartPadRatingCompanion.validateFriendList(ByteArray(59_520))
    assertions++
    rejected { KartPadRatingCompanion.validateFriendList(ByteArray(59_519)) }
    rejected { KartPadRatingCompanion.validateFriendList(ByteArray(59_521)) }

    println("Android rating companion passed: $assertions checks (synthetic bytes only)")
}
