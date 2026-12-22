package kz.global.api.domain.rankings

import kz.global.api.db.tables.MapRecordsTable
import kz.global.api.db.tables.PlayersTable
import kz.global.api.db.tables.GlobalBestTimesTable
import kz.global.api.security.WsPayloadValidator
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere

class GlobalBestTimeSort private constructor(
    val parameter: String,
    private val keys: List<Key<*>>,
) {
    private class Key<T : Comparable<T>>(
        val column: Column<T>,
        val read: (RankedRun) -> T,
        val parse: (String) -> T?,
    ) {
        fun after(raw: String, descending: Boolean, tie: Op<Boolean>?): Op<Boolean> {
            val value = requireNotNull(parse(raw))
            val beyond = if (descending) column less value else column greater value
            return if (tie == null) beyond else beyond or ((column eq value) and tie)
        }
    }

    private val order = keys.mapIndexed { index, key ->
        // Map and category break ties in ascending order, regardless of the primary direction.
        val descending = index == 0 && parameter.startsWith('-')
        key.column to if (descending) SortOrder.DESC else SortOrder.ASC
    }

    fun cursorKeys(run: RankedRun) = keys.map { it.read(run).toString() }

    fun validCursor(values: List<String>, category: String?): Boolean =
        values.size == keys.size && keys.indices.all { keys[it].parse(values[it]) != null } &&
            (category == null || values[keys.indexOf(categoryKey)] == category)

    fun applyTo(query: Query, after: List<String>) {
        order.forEach { (column, direction) -> query.orderBy(column, direction) }
        if (after.isEmpty()) return
        val condition = keys.foldRightIndexed<Key<*>, Op<Boolean>?>(null) { index, key, tie ->
            key.after(after[index], order[index].second == SortOrder.DESC, tie)
        }
        query.andWhere { checkNotNull(condition) }
    }

    companion object {
        private val mapKey = Key(GlobalBestTimesTable.mapName, RankedRun::map) { name ->
            name.takeIf { WsPayloadValidator.validateMapName(it) == null }
        }
        private val categoryKey = Key(GlobalBestTimesTable.category, RankedRun::category) { category ->
            category.takeIf { it == "pro" || it == "nub" }
        }
        private val columns = mapOf(
            "map" to mapKey,
            "category" to categoryKey,
            "jumper" to Key(PlayersTable.lastNickname, RankedRun::nickname) { name ->
                name.takeIf { it.length <= WsPayloadValidator.MAX_NICKNAME_LENGTH && '\u0000' !in it }
            },
            "time" to Key(MapRecordsTable.timeMs, RankedRun::timeMs, String::toLongOrNull),
            "checkpoints" to Key(MapRecordsTable.checkpoints, RankedRun::checkpoints, String::toIntOrNull),
            "gochecks" to Key(MapRecordsTable.gochecks, RankedRun::gochecks, String::toIntOrNull),
        )
        private val sorts = buildMap {
            for ((name, column) in columns) {
                val keys = listOf(column, mapKey, categoryKey).distinct()
                put(name, GlobalBestTimeSort(name, keys))
                put("-$name", GlobalBestTimeSort("-$name", keys))
            }
        }
        val default = sorts.getValue("map")
        fun parse(parameter: String) = sorts[parameter]
    }
}
