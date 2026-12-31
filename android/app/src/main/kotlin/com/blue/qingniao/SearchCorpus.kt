package com.blue.qingniao

import android.content.ContentResolver
import android.database.Cursor
import android.provider.Telephony

/** Keep only one channel payload alive. The cursor key stays in the provider's time unit. */
internal object SearchCorpus {
    private const val ROW_LIMIT = 384
    private const val TEXT_LIMIT = 128 * 1024

    /** A substring lookup only needs thread identities. Reuse the loaded inbox for names and counters. */
    fun matchingThreads(resolver: ContentResolver, hidden: Set<Long>, query: String): Set<Long> {
        val matches = HashSet<Long>()
        val pattern = "%${query.take(200)}%"
        for (mms in listOf(false, true)) {
            val uri = if (mms) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI
            val selection = if (mms) "sub LIKE ?" else "address LIKE ? OR body LIKE ?"
            val args = if (mms) arrayOf(pattern) else arrayOf(pattern, pattern)
            checkNotNull(resolver.query(uri, arrayOf("_id", "thread_id"), selection, args, null)) {
                if (mms) "MMS inbox unavailable" else "SMS inbox unavailable"
            }.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val key = if (mms) MessageIdentity.mms(id) else id
                    if (key !in hidden) matches.add(cursor.getLong(1))
                }
            }
        }
        return matches
    }

    fun page(resolver: ContentResolver, hidden: Set<Long>, mms: Boolean,
             beforeDate: Long?, beforeId: Long?, limit: Int): Map<String, Any> {
        require((beforeId == null) == (beforeDate == null))
        val uri = if (mms) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI
        val columns = if (mms) arrayOf("_id", "thread_id", "date", "sub", "read")
            else arrayOf("_id", "thread_id", "date", "body", "read", "address")
        val selection = beforeId?.let { "date < ? OR (date = ? AND _id < ?)" }
        val args = beforeId?.let { arrayOf(beforeDate.toString(), beforeDate.toString(), it.toString()) }
        return checkNotNull(resolver.query(uri, columns, selection, args, "date DESC, _id DESC"))
            .use { read(it, hidden, mms, limit) }
    }

    // Match Rust's Unicode scalar limits, preserving complete supplementary characters.
    private fun String.bounded(max: Int): String {
        if (length <= max || codePointCount(0, length) <= max) return this
        return substring(0, offsetByCodePoints(0, max))
    }

    internal fun read(cursor: Cursor, hidden: Set<Long>, mms: Boolean, limit: Int): Map<String, Any> {
        require(limit > 0)
        val rows = mutableListOf<List<Any>>()
        val maxRows = minOf(limit, ROW_LIMIT)
        var units = 0
        while (cursor.moveToNext()) {
            val id = cursor.getLong(0)
            val key = if (mms) MessageIdentity.mms(id) else id
            if (key in hidden) continue
            val text = cursor.getString(3).orEmpty().bounded(4000)
            if (text.isEmpty()) continue
            val address = if (mms) "MMS" else cursor.getString(5).orEmpty().bounded(256)
            val date = cursor.getLong(2)
            rows.add(listOf(key, cursor.getLong(1), address, text, if (mms) date * 1000 else date, cursor.getInt(4) != 0))
            units += address.length + text.length
            if (rows.size == maxRows || units >= TEXT_LIMIT) {
                return mapOf("rows" to rows, "beforeDate" to date, "beforeId" to id)
            }
        }
        return mapOf("rows" to rows)
    }
}
