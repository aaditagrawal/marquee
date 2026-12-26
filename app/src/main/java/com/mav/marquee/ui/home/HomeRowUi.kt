package com.mav.marquee.ui.home

import androidx.compose.runtime.Immutable
import com.mav.marquee.data.HomeRow
import com.mav.marquee.data.Item
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Freeze the transport list once per snapshot, rather than passing mutable List to lazy rows. */
@Immutable
data class HomeRowUi(val key: String, val title: String, val items: ImmutableList<Item>, val wide: Boolean) {
    constructor(row: HomeRow) : this(row.key, row.title, row.items.toImmutableList(), row.wide)
}

/** Keeps the frozen copy of every row whose [HomeRow] instance is unchanged since the last snapshot. */
internal class HomeRowUiCache {
    private var source: List<HomeRow> = emptyList()
    private var frozen: ImmutableList<HomeRowUi> = persistentListOf()
    fun update(rows: List<HomeRow>): ImmutableList<HomeRowUi> {
        if (rows.size == source.size && rows.indices.all { rows[it] === source[it] }) return frozen
        val known = java.util.IdentityHashMap<HomeRow, HomeRowUi>()
        source.forEachIndexed { index, row -> known[row] = frozen[index] }
        frozen = rows.map { known[it] ?: HomeRowUi(it) }.toImmutableList()
        source = rows
        return frozen
    }
}
