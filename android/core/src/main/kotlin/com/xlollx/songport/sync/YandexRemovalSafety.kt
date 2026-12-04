package com.xlollx.songport.sync

import com.xlollx.songport.model.Track

/** Check membership before destructive writes. Ordering may change on add; multiplicity must not. */
internal object YandexRemovalSafety {
    fun targetVerified(before: List<Track>, added: List<Track>, actual: List<Track>): Boolean {
        fun counts(list: List<Track>) = list.groupingBy { it.id }.eachCount()
        val previous = counts(before)
        val additions = counts(added)
        val observed = counts(actual)
        // An existing ID reported as already present must not manufacture an extra required copy.
        // Additional copies of an existing ID may be valid, but only up to the amount we requested.
        val expectedIds = previous.keys + additions.keys
        if (observed.keys != expectedIds) return false
        return expectedIds.all { id ->
            val old = previous[id] ?: 0
            val new = additions[id] ?: 0
            val count = observed[id] ?: 0
            count >= maxOf(old, new) && count <= old + new
        }
    }
}
