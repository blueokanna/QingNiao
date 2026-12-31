package com.blue.qingniao

import android.app.Application
import android.database.MatrixCursor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class SearchCorpusTest {
    private fun cursor() = MatrixCursor(arrayOf("_id", "thread_id", "date", "body", "read", "address"))

    @Test fun filtersTrashAndEmptyRowsAndAdvancesAcrossEqualDates() {
        cursor().use { rows ->
            rows.addRow(arrayOf<Any>(4, 3, 123, "hidden", 0, "1234"))
            rows.addRow(arrayOf<Any>(3, 3, 123, "", 0, "1234"))
            rows.addRow(arrayOf<Any>(2, 3, 123, "first", 1, "1234"))
            rows.addRow(arrayOf<Any>(1, 3, 123, "second", 0, "1234"))
            val first = SearchCorpus.read(rows, setOf(4L), false, 1)
            assertEquals(2L, first["beforeId"])
            assertEquals(123L, first["beforeDate"])
            assertEquals(listOf(listOf(2L, 3L, "1234", "first", 123L, true)), first["rows"])
            val second = SearchCorpus.read(rows, emptySet(), false, 20)
            assertFalse(second.containsKey("beforeId"))
            assertEquals(listOf(listOf(1L, 3L, "1234", "second", 123L, false)), second["rows"])
        }
    }

    @Test fun mmsCursorUsesPositiveIdsAndSecondsWhileResultsUseNegativeIdsAndMilliseconds() {
        cursor().use { rows ->
            rows.addRow(arrayOf<Any?>(3, 10, 42, "trash", 0, null))
            rows.addRow(arrayOf<Any?>(2, 10, 41, "subject", 1, null))
            val page = SearchCorpus.read(rows, setOf(-3L), true, 1)
            assertEquals(2L, page["beforeId"])
            assertEquals(41L, page["beforeDate"])
            assertEquals(listOf(listOf(-2L, 10L, "MMS", "subject", 41000L, true)), page["rows"])
        }
    }

    @Test fun longMessagesRespectTheTextBudgetWithoutSplittingUnicodeScalars() {
        cursor().use { rows ->
            val text = "🪶".repeat(4001)
            repeat(100) { rows.addRow(arrayOf<Any>(100 - it, 1, 5, text, 0, "a")) }
            val items = SearchCorpus.read(rows, emptySet(), false, 100)["rows"] as List<*>
            assertEquals(17, items.size)
            assertEquals("🪶".repeat(4000), (items.first() as List<*>)[3])
        }
    }
}
