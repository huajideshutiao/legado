package io.legado.app.help.sync

import io.legado.app.data.AppDbAccessor
import io.legado.app.data.AppDbProviders
import io.legado.app.data.readSnapshot
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.KeywordHighlight
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.ReadRecord
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.entities.SourceFilterRule
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.source.SearchBookFilter
import io.legado.app.ui.compose.platform.syncGetString
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

private const val ITEMS_KEY = "items"

private class RecordTable<T>(
    val serializer: KSerializer<T>,
    val read: suspend AppDbAccessor.() -> List<T>,
    val replace: suspend AppDbAccessor.(List<T>) -> Unit,
)

internal object CloudRecords {

    private val bookmarkTable = RecordTable(
        serializer = Bookmark.serializer(),
        read = { bookmarkDao.all() },
        replace = { rows ->
            bookmarkDao.clear()
            if (rows.isNotEmpty()) bookmarkDao.insert(*rows.toTypedArray())
        },
    )

    private val keywordHighlightTable = RecordTable(
        serializer = KeywordHighlight.serializer(),
        read = { keywordHighlightDao.all().map { it.copy(id = 0L) } },
        replace = { rows ->
            keywordHighlightDao.clear()
            if (rows.isNotEmpty()) keywordHighlightDao.insert(*rows.map { it.copy(id = 0L) }.toTypedArray())
        },
    )

    private val readRecordTable = RecordTable(
        serializer = ReadRecord.serializer(),
        read = { ReadRecord.mergeIntervals(readRecordDao.all()) },
        replace = { rows ->
            readRecordDao.clear()
            val merged = ReadRecord.mergeIntervals(rows)
            if (merged.isNotEmpty()) readRecordDao.insert(*merged.toTypedArray())
        },
    )

    private val replaceRuleTable = RecordTable(
        serializer = ReplaceRule.serializer(),
        read = { replaceRuleDao.all() },
        replace = { rows ->
            replaceRuleDao.clear()
            if (rows.isNotEmpty()) replaceRuleDao.insert(*rows.toTypedArray())
        },
    )

    private val sourceFilterRuleTable = RecordTable(
        serializer = SourceFilterRule.serializer(),
        read = { sourceFilterRuleDao.all() },
        replace = { rows ->
            sourceFilterRuleDao.clear()
            if (rows.isNotEmpty()) sourceFilterRuleDao.insert(*rows.toTypedArray())
        },
    )

    private val txtTocRuleTable = RecordTable(
        serializer = TxtTocRule.serializer(),
        read = { txtTocRuleDao.all() },
        replace = { rows ->
            txtTocRuleDao.clear()
            if (rows.isNotEmpty()) txtTocRuleDao.insert(*rows.toTypedArray())
        },
    )

    private val ruleSubTable = RecordTable(
        serializer = RuleSub.serializer(),
        read = { ruleSubDao.all() },
        replace = { rows ->
            ruleSubDao.clear()
            if (rows.isNotEmpty()) ruleSubDao.insert(*rows.toTypedArray())
        },
    )

    private val dictRuleTable = RecordTable(
        serializer = DictRule.serializer(),
        read = { dictRuleDao.all() },
        replace = { rows ->
            dictRuleDao.clear()
            if (rows.isNotEmpty()) dictRuleDao.insert(*rows.toTypedArray())
        },
    )

    private val httpTTSTable = RecordTable(
        serializer = HttpTTS.serializer(),
        read = { httpTTSDao.all() },
        replace = { rows ->
            httpTTSDao.clear()
            if (rows.isNotEmpty()) httpTTSDao.insert(*rows.toTypedArray())
        },
    )

    private val keyboardAssistsTable = RecordTable(
        serializer = KeyboardAssist.serializer(),
        read = { keyboardAssistsDao.all() },
        replace = { rows ->
            keyboardAssistsDao.clear()
            if (rows.isNotEmpty()) keyboardAssistsDao.insert(*rows.toTypedArray())
        },
    )

    private val searchHistoryTable = RecordTable(
        serializer = SearchKeyword.serializer(),
        read = { searchKeywordDao.all().sortedBy { it.word } },
        replace = { rows ->
            searchKeywordDao.deleteAll()
            if (rows.isNotEmpty()) searchKeywordDao.insert(*rows.toTypedArray())
        },
    )

    suspend fun snapshot(key: String): JsonObject = withContext(IoDispatcher) {
        val db = AppDbProviders.get()
        @Suppress("UNCHECKED_CAST")
        val table = tableFor(key) as RecordTable<Any>
        val rows = db.readSnapshot { table.read(this) }
        JsonObject(mapOf(ITEMS_KEY to syncJson.encodeToJsonElement(ListSerializer(table.serializer), rows)))
    }

    suspend fun apply(key: String, target: JsonObject) = withContext(IoDispatcher) {
        val items = target[ITEMS_KEY] as? JsonArray
            ?: throw IllegalArgumentException(syncGetString("cloud_records_missing_items", key))
        @Suppress("UNCHECKED_CAST")
        val table = tableFor(key) as RecordTable<Any>
        val rows = syncJson.decodeFromJsonElement(ListSerializer(table.serializer), items)
        val db = AppDbProviders.get()
        db.runInTransactionSuspending { table.replace(db, rows) }
        when (key) {
            "replaceRule" -> ContentProcessorProviders.get().upReplaceRules()
            "sourceFilterRule" -> SearchBookFilter.reload()
        }
    }

    private fun tableFor(key: String): RecordTable<*> = when (key) {
        "bookmark" -> bookmarkTable
        "keywordHighlight" -> keywordHighlightTable
        "readRecord" -> readRecordTable
        "replaceRule" -> replaceRuleTable
        "sourceFilterRule" -> sourceFilterRuleTable
        "txtTocRule" -> txtTocRuleTable
        "sourceSub" -> ruleSubTable
        "dictRule" -> dictRuleTable
        "httpTTS" -> httpTTSTable
        "keyboardAssists" -> keyboardAssistsTable
        "searchHistory" -> searchHistoryTable
        else -> throw IllegalArgumentException(syncGetString("cloud_records_unsupported_category", key))
    }
}
