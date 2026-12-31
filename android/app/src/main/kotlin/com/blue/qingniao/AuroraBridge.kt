package com.blue.qingniao

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.telephony.SubscriptionManager
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class AuroraBridge(private val activity: Activity) {
    private val context: Context get() = activity
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { context.getSharedPreferences("appearance", Context.MODE_PRIVATE) }
    private val syncPrefs by lazy { context.getSharedPreferences("aurora_sync", Context.MODE_PRIVATE) }
    private var contactsCache: Pair<Long, Map<String, String>>? = null
    private var contactsGeneration = 0L
    private var pendingImport: MethodChannel.Result? = null

    companion object {
        private const val REQUEST_IMPORT = 75
    }

    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        if (call.method !in methods) return false
        try {
            when (call.method) {
                "dataDir" -> {
                    val dir = File(context.filesDir, "aurora").apply { mkdirs() }
                    result.success(dir.absolutePath)
                }
                "openUrl" -> {
                    val raw = call.argument<String>("url") ?: return false
                    val uri = Uri.parse(raw)
                    require(uri.scheme == "http" || uri.scheme == "https") { "Only HTTP and HTTPS links are supported" }
                    activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    result.success(null)
                }
                "testNotification" -> {
                    result.success(Notifications.postTest(context, call.argument<String>("channelId")))
                }
                "notificationCapabilities" -> result.success(notificationCapabilities())
                "batteryUnrestricted" -> result.success(requestBatteryUnrestricted())
                "autoStartSettings" -> result.success(openAutoStartSettings())
                "syncState" -> result.success(syncPrefs.getString("state", "") ?: "")
                "syncStateSet" -> {
                    syncPrefs.edit().putString("state", call.argument<String>("json") ?: "").apply()
                    result.success(null)
                }
                "syncStatus" -> result.success(syncStatus())
                "syncConfigure" -> {
                    syncPrefs.edit()
                        .putBoolean("enabled", call.argument<Boolean>("enabled") == true)
                        .putString("serverUrl", call.argument<String>("serverUrl")?.trim().orEmpty())
                        .apply()
                    result.success(syncStatus())
                }
                "syncPair", "syncNow" -> result.success(syncStatus())
                "syncReset" -> {
                    syncPrefs.edit().clear().apply()
                    result.success(null)
                }
                "importBackup" -> {
                    if (pendingImport != null) {
                        result.error("busy", "Choosing a backup file", null)
                    } else {
                        pendingImport = result
                        try {
                            activity.startActivityForResult(
                                Intent(Intent.ACTION_OPEN_DOCUMENT)
                                    .addCategory(Intent.CATEGORY_OPENABLE)
                                    .setType("application/json"),
                                REQUEST_IMPORT,
                            )
                        } catch (error: Exception) {
                            pendingImport = null
                            result.error("unavailable", "No file picker is available", null)
                        }
                    }
                }
                else -> {
                    MessageIo.executor.execute {
                        try {
                            val value = work(call)
                            handler.post { result.success(value) }
                        } catch (error: Exception) {
                            val message = when (error) {
                                is SecurityException -> "SMS permission was revoked. Grant permission again."
                                is IllegalArgumentException, is IllegalStateException ->
                                    error.message ?: "Unable to complete the action"
                                else -> "System messaging service unavailable. Try again."
                            }
                            handler.post {
                                result.error("message_operation_failed", message, null)
                            }
                        }
                    }
                }
            }
            return true
        } catch (error: Exception) {
            val message = when (error) {
                is SecurityException -> "SMS permission was revoked. Grant permission again."
                is IllegalArgumentException, is IllegalStateException -> error.message ?: "Unable to complete the action"
                else -> "System messaging service unavailable. Try again."
            }
            result.error("message_operation_failed", message, null)
            return true
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_IMPORT) return false
        val result = pendingImport ?: return true
        pendingImport = null
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            result.success(false)
            return true
        }
        MessageIo.executor.execute {
            try {
                val imported = importBackup(uri)
                handler.post { result.success(imported) }
            } catch (error: Exception) {
                handler.post {
                    result.error("import_failed", error.message ?: "Backup import failed", null)
                }
            }
        }
        return true
    }

    fun cancelPending() {
        pendingImport?.error("activity_closed", "Import canceled", null)
        pendingImport = null
    }

    @Synchronized fun clearContacts() {
        contactsGeneration++
        contactsCache = null
    }

    private fun work(call: MethodCall): Any? {
        requireAccess()
        return AuroraStore(context).use { store ->
            when (call.method) {
                "stats" -> stats()
                "exportBackup" -> exportBackup()
                "conversations" -> conversations(
                    store,
                    call.argument<String>("query")?.take(200) ?: "",
                    call.argument<String>("filter") ?: "all",
                )
                "messages" -> messages(
                    store,
                    requireNotNull(call.argument<Number>("threadId")).toLong(),
                    call.argument<Number>("before")?.toLong() ?: Long.MAX_VALUE,
                    call.argument<Number>("beforeDate")?.toLong() ?: Long.MAX_VALUE,
                    (call.argument<Number>("limit")?.toInt() ?: 80).coerceIn(1, 300),
                )
                "matchingThreadIds" -> SearchCorpus.matchingThreads(
                    context.contentResolver, store.hiddenIds(), requireNotNull(call.argument<String>("query")),
                ).toLongArray()
                "searchCorpus" -> SearchCorpus.page(
                    context.contentResolver, store.hiddenIds(), call.argument<Boolean>("mms") == true,
                    call.argument<Number>("beforeDate")?.toLong(), call.argument<Number>("beforeId")?.toLong(),
                    requireNotNull(call.argument<Number>("limit")).toInt(),
                )
                "markAllRead" -> ConversationOperations(context).markRead(null)
                "markThreadsRead" -> ConversationOperations(context).markRead(ConversationOperations.threadIds(call.argument("threadIds")))
                "trashThreads" -> ConversationOperations(context).moveToTrash(store, ConversationOperations.threadIds(call.argument("threadIds")))
                "copyThreads" -> ConversationOperations(context).copyText(store, ConversationOperations.threadIds(call.argument("threadIds")))
                "hideMessages" -> {
                    val ids = requireNotNull(call.argument<List<Number>>("ids"))
                    require(ids.isNotEmpty() && ids.size <= 10_000)
                    val db = store.writableDatabase
                    db.beginTransaction()
                    try {
                        ids.forEach { hideMessage(store, it.toLong()) }
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                    null
                }
                "markRead" -> {
                    markRead(requireNotNull(call.argument<Number>("threadId")).toLong())
                    null
                }
                "hide" -> {
                    val id = requireNotNull(call.argument<Number>("id")).toLong()
                    hideMessage(store, id)
                    null
                }
                "restore" -> {
                    val id = requireNotNull(call.argument<Number>("id")).toLong()
                    store.unhide(id)
                    null
                }
                "delete" -> {
                    val id = requireNotNull(call.argument<Number>("id")).toLong()
                    deleteForever(store, id)
                    null
                }
                "trash" -> store.trashItems().map {
                    mapOf(
                        "id" to it.id,
                        "threadId" to it.threadId,
                        "address" to it.address,
                        "body" to it.body,
                        "date" to it.date,
                        "deletedAt" to it.deletedAt,
                        "kind" to it.kind,
                    )
                }
                "trashRetention" -> {
                    prefs.edit().putString("trashDays", "${call.argument<Number>("days")?.toInt() ?: 30}").apply()
                    null
                }
                "purgeTrash" -> purgeTrash(store, call.argument<Number>("days")?.toInt() ?: 30)
                "subscriptions" -> subscriptions()
                "draft" -> store.draft(requireNotNull(call.argument<String>("address")))
                "saveDraft" -> {
                    store.saveDraft(
                        requireNotNull(call.argument<String>("address")),
                        requireNotNull(call.argument<String>("body")),
                    )
                    null
                }
                "pin" -> {
                    store.setPinned(
                        requireNotNull(call.argument<Number>("threadId")).toLong(),
                        call.argument<Boolean>("pinned") == true,
                    )
                    null
                }
                "archive" -> {
                    store.setArchived(
                        requireNotNull(call.argument<Number>("threadId")).toLong(),
                        call.argument<Boolean>("archived") == true,
                    )
                    null
                }
                "block" -> {
                    store.block(requireNotNull(call.argument<String>("address")))
                    null
                }
                "unblock" -> {
                    store.unblock(requireNotNull(call.argument<String>("address")))
                    null
                }
                "blocked" -> store.blocked().map {
                    mapOf("address" to it.address, "note" to it.note, "createdAt" to it.createdAt)
                }
                "attachmentData" -> attachmentData(requireNotNull(call.argument<String>("uri")))
                "schedule" -> schedule(
                    store,
                    requireNotNull(call.argument<String>("address")),
                    requireNotNull(call.argument<String>("body")),
                    requireNotNull(call.argument<Number>("at")).toLong(),
                    call.argument<Number>("subscriptionId")?.toInt() ?: -1,
                )
                "scheduled" -> store.scheduled().map {
                    mapOf("id" to it.id, "address" to it.address, "body" to it.body, "at" to it.at, "subscriptionId" to it.subId)
                }
                "cancelScheduled" -> {
                    val id = requireNotNull(call.argument<Number>("id")).toLong()
                    cancelAlarm(id)
                    store.cancelScheduled(id)
                    null
                }
                "remoteMessagesSince" -> remoteMessagesSince(
                    store,
                    call.argument<Number>("since")?.toLong() ?: 0L,
                )
                "insertRemoteMessage" -> insertRemoteMessage(
                    requireNotNull(call.argument<String>("address")),
                    requireNotNull(call.argument<String>("body")),
                    requireNotNull(call.argument<Number>("date")).toLong(),
                    call.argument<Number>("subscriptionId")?.toInt() ?: -1,
                )
                else -> throw IllegalArgumentException("Unsupported operation: ${call.method}")
            }
        }
    }

    private val methods = setOf(
        "markAllRead", "markThreadsRead", "trashThreads", "copyThreads", "hideMessages",
        "conversations", "messages", "markRead", "hide", "restore", "delete",
        "searchCorpus", "matchingThreadIds", "trash", "trashRetention", "purgeTrash", "subscriptions", "draft", "saveDraft",
        "pin", "archive", "block", "unblock", "blocked", "attachmentData",
        "schedule", "scheduled", "cancelScheduled", "dataDir", "openUrl",
        "stats", "exportBackup", "importBackup", "syncStatus", "syncConfigure",
        "syncPair", "syncNow", "syncReset", "syncState", "syncStateSet",
        "remoteMessagesSince", "insertRemoteMessage", "notificationCapabilities",
        "testNotification",
        "batteryUnrestricted", "autoStartSettings",
    )

    private fun requireAccess() {
        check(SmsAccess.isDefaultSmsApp(context) && granted(Manifest.permission.READ_SMS) &&
            granted(Manifest.permission.SEND_SMS) && granted(Manifest.permission.RECEIVE_SMS)) {
            "Set the default SMS role and grant SMS permissions"
        }
    }

    private fun granted(permission: String) = SmsAccess.granted(context, permission)


    private fun conversations(store: AuroraStore, query: String, filter: String): List<Map<String, Any?>> {
        val hidden = store.hiddenIds()
        val states = store.states()
        val blocked = store.blocked().map { normalize(it.address) }.toSet()
        val threads = linkedMapOf<Long, Conversation>()

        checkNotNull(context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf("_id", "thread_id", "address", "body", "date", "type", "read", "sub_id"),
            null,
            null,
            "date DESC, _id DESC",
        )) { "SMS inbox unavailable" }.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                if (id in hidden) continue
                val threadId = cursor.getLong(1)
                val type = cursor.getInt(5)
                val read = cursor.getInt(6) != 0
                val known = threads[threadId]
                // Older rows only supply counters unless a per-sender block must be checked.
                val address = if (known == null || blocked.isNotEmpty()) cursor.getString(2) ?: "Unknown number" else known.address
                if (blocked.isNotEmpty() && normalize(address) in blocked) continue
                val conversation = known ?: Conversation(
                    threadId, address, if (cursor.isNull(7)) -1 else cursor.getInt(7),
                    cursor.getLong(4), cursor.getString(3).orEmpty(), type,
                ).also { threads[threadId] = it }
                conversation.count += 1
                if (!read && type == 1) conversation.unread += 1
            }
        }

        checkNotNull(context.contentResolver.query(
            Telephony.Mms.CONTENT_URI,
            arrayOf("_id", "thread_id", "date", "msg_box", "sub_id", "sub", "read"),
            null,
            null,
            "date DESC, _id DESC",
        )) { "MMS inbox unavailable" }.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                if (MessageIdentity.mms(id) in hidden) continue
                val threadId = cursor.getLong(1)
                val date = cursor.getLong(2) * 1000
                val box = cursor.getInt(3)
                val read = cursor.getInt(6) != 0
                val known = threads[threadId]
                val destinations = if (known == null || blocked.isNotEmpty() || date > known.date)
                    MmsAddresses.read(context.contentResolver, id).destinations(box) else emptyList()
                val address = destinations.firstOrNull() ?: known?.address ?: "Unknown number"
                if (blocked.isNotEmpty() && normalize(address) in blocked) continue
                val conversation = known ?: Conversation(
                    threadId, address, if (cursor.isNull(4)) -1 else cursor.getInt(4),
                    date, cursor.getString(5).orEmpty(), typeForBox(box), true, recipients = destinations,
                ).also { threads[threadId] = it }
                conversation.count += 1
                conversation.hasMms = true
                if (!read && box == 1) conversation.unread += 1
                if (date > conversation.date) {
                    if (destinations.isNotEmpty()) {
                        conversation.address = address
                        conversation.recipients = destinations
                    }
                    conversation.date = date
                    conversation.subId = if (cursor.isNull(4)) -1 else cursor.getInt(4)
                    conversation.preview = cursor.getString(5).orEmpty()
                    conversation.type = typeForBox(box)
                }
            }
        }

        val lowered = query.trim().lowercase()
        val matches = if (lowered.isEmpty()) emptySet()
            else SearchCorpus.matchingThreads(context.contentResolver, hidden, query)
        val contacts = contacts(threads.values)
        return threads.values
            .asSequence()
            .filter { item ->
                val state = states[item.threadId]
                val archived = state?.archived == true
                when (filter) {
                    "unread" -> item.unread > 0 && !archived
                    "pinned" -> state?.pinned == true && !archived
                    "everything" -> true
                    "archived" -> archived
                    else -> !archived
                }
            }
            .filter { item ->
                lowered.isEmpty() || item.threadId in matches ||
                    contacts[normalize(item.address)]?.contains(lowered, ignoreCase = true) == true
            }
            .map { item ->
                val state = states[item.threadId]
                val name = if (item.recipients.size > 1) item.recipients.joinToString(", ")
                    else contacts[normalize(item.address)] ?: ""
                mapOf(
                    "threadId" to item.threadId,
                    "address" to item.address,
                    "displayName" to name,
                    "body" to item.preview,
                    "date" to item.date,
                    "unread" to item.unread,
                    "subscriptionId" to item.subId,
                    "messageType" to item.type,
                    "pinned" to (state?.pinned == true),
                    "archived" to (state?.archived == true),
                    "recipients" to item.recipients.ifEmpty { listOf(item.address) },
                    "count" to item.count,
                    "hasMms" to item.hasMms,
                )
            }
            .sortedWith(compareByDescending<Map<String, Any?>> { it["pinned"] == true }.thenByDescending { it["date"] as Long })
            .toList()
    }

    private data class Conversation(
        val threadId: Long,
        var address: String,
        var subId: Int,
        var date: Long,
        var preview: String,
        var type: Int,
        var hasMms: Boolean = false,
        var unread: Int = 0,
        var count: Int = 0,
        var recipients: List<String> = emptyList(),
    )

    private fun normalize(value: String): String = MessageAddress.normalize(value)

    private fun contacts(threads: Collection<Conversation>): Map<String, String> {
        if (threads.isEmpty() || !granted(Manifest.permission.READ_CONTACTS)) {
            clearContacts()
            return emptyMap()
        }
        val keys = threads.mapTo(HashSet()) { normalize(it.address) }
        val generation = synchronized(this) {
            val cached = contactsCache
            if (cached != null && android.os.SystemClock.elapsedRealtime() - cached.first < 120_000 &&
                cached.second.keys == keys) return cached.second
            contactsGeneration
        }
        // Cache matches and misses for this inbox only, never the whole address book.
        val map = keys.associateWithTo(HashMap()) { "" }
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val number = cursor.getString(1) ?: continue
                    val key = normalize(number)
                    if (key.isNotEmpty() && map[key] == "") map[key] = cursor.getString(0) ?: continue
                }
            }
        } catch (_: SecurityException) {
            clearContacts()
            return emptyMap()
        }
        synchronized(this) {
            if (generation == contactsGeneration) contactsCache = android.os.SystemClock.elapsedRealtime() to map
        }
        return map
    }


    private fun messages(store: AuroraStore, threadId: Long, before: Long, beforeDate: Long, limit: Int): List<Map<String, Any?>> {
        val hidden = store.hiddenIds()
        val page = MessagePageCursor(beforeDate, before)
        val rows = mutableListOf<Map<String, Any?>>()

        checkNotNull(context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf("_id", "thread_id", "address", "body", "date", "type", "read", "sub_id", "status"),
            "thread_id=? AND date<=?",
            arrayOf(threadId.toString(), beforeDate.toString()),
            "date DESC, _id DESC",
        )) { "SMS history unavailable" }.use { cursor ->
            while (cursor.moveToNext() && rows.size < limit) {
                val id = cursor.getLong(0)
                if (id in hidden || !page.includes(cursor.getLong(4), id)) continue
                rows.add(
                    mapOf(
                        "id" to id,
                        "threadId" to cursor.getLong(1),
                        "address" to (cursor.getString(2) ?: "Unknown number"),
                        "body" to (cursor.getString(3) ?: ""),
                        "date" to cursor.getLong(4),
                        "type" to cursor.getInt(5),
                        "read" to (cursor.getInt(6) != 0),
                        "subscriptionId" to (if (cursor.isNull(7)) -1 else cursor.getInt(7)),
                        "status" to cursor.getInt(8),
                        "mms" to false,
                        "attachments" to emptyList<Map<String, Any?>>(),
                        "sender" to "",
                        "subject" to "",
                        "pending" to false,
                    ),
                )
            }
        }

        var mmsCount = 0
        checkNotNull(context.contentResolver.query(
            Telephony.Mms.CONTENT_URI,
            arrayOf("_id", "thread_id", "date", "msg_box", "sub_id", "sub", "read"),
            "thread_id=? AND date<=?",
            arrayOf(threadId.toString(), (beforeDate / 1000).toString()),
            "date DESC, _id ASC",
        )) { "MMS history unavailable" }.use { cursor ->
            while (cursor.moveToNext() && mmsCount < limit) {
                val id = cursor.getLong(0)
                if (MessageIdentity.mms(id) in hidden) continue
                val date = cursor.getLong(2) * 1000
                if (!page.includes(date, MessageIdentity.mms(id))) continue
                mmsCount++
                val box = cursor.getInt(3)
                val parts = mmsParts(id)
                val addresses = MmsAddresses.read(context.contentResolver, id)
                rows.add(
                    mapOf(
                        "id" to MessageIdentity.mms(id),
                        "threadId" to cursor.getLong(1),
                        "address" to (addresses.destinations(box).firstOrNull() ?: "Unknown number"),
                        "body" to parts.text,
                        "date" to date,
                        "type" to typeForBox(box),
                        "read" to (cursor.getInt(6) != 0),
                        "subscriptionId" to (if (cursor.isNull(4)) -1 else cursor.getInt(4)),
                        "status" to -1,
                        "mms" to true,
                        "attachments" to parts.attachments,
                        "sender" to addresses.sender.orEmpty(),
                        "subject" to (cursor.getString(5) ?: ""),
                        "pending" to (parts.attachments.isEmpty() && parts.text.isEmpty()),
                    ),
                )
            }
        }

        rows.sortWith(compareBy<Map<String, Any?>> { it["date"] as Long }.thenBy { it["id"] as Long })
        return if (rows.size <= limit) rows else rows.takeLast(limit)
    }

    private data class MmsParts(
        val text: String,
        val attachments: List<Map<String, Any?>>,
    )

    private fun mmsParts(id: Long): MmsParts {
        val text = StringBuilder()
        val attachments = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(
            Uri.parse("content://mms/part"),
            arrayOf("_id", "ct", "name", "text", "fn", "cl"),
            "mid=?",
            arrayOf(id.toString()),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val partId = cursor.getLong(0)
                val type = cursor.getString(1) ?: ""
                val name = cursor.getString(2) ?: cursor.getString(5) ?: cursor.getString(4) ?: ""
                val preview = cursor.getString(3)
                if (type.startsWith("text/plain")) {
                    if (text.isNotEmpty()) text.append('\n')
                    text.append(preview.orEmpty())
                } else if (type.isNotEmpty() && !type.startsWith("application/smil")) {
                    attachments.add(
                        mapOf(
                            "id" to partId.toString(),
                            "uri" to ContentUris.withAppendedId(Uri.parse("content://mms/part"), partId).toString(),
                            "mime" to type,
                            "name" to name.ifBlank { "Attachment" },
                            "size" to 0,
                        ),
                    )
                }
            }
        }
        return MmsParts(text.toString(), attachments)
    }

    private fun typeForBox(box: Int): Int = when (box) {
        2 -> 2
        3 -> 3
        4 -> 4
        5 -> 5
        else -> 1
    }

    private fun markRead(threadId: Long) {
        context.contentResolver.update(
            Telephony.Sms.CONTENT_URI,
            ContentValues().apply { put("read", 1); put("seen", 1) },
            "thread_id=? AND read=0",
            arrayOf(threadId.toString()),
        )
        context.contentResolver.update(
            Telephony.Mms.CONTENT_URI,
            ContentValues().apply { put("read", 1); put("seen", 1) },
            "thread_id=? AND read=0",
            arrayOf(threadId.toString()),
        )
        val address = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf("address"),
            "thread_id=?",
            arrayOf(threadId.toString()),
            null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        if (address != null) {
            Notifications.cancelForAddress(context, address)
        }
    }

    private fun hideMessage(store: AuroraStore, key: Long) {
        val id = MessageIdentity.providerId(key)
        val mms = key < 0
        val uri = if (mms) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI
        val columns = if (mms) arrayOf("_id", "thread_id", "sub", "date", "msg_box")
            else arrayOf("_id", "thread_id", "address", "body", "date")
        context.contentResolver.query(uri, columns, "_id=?", arrayOf(id.toString()), null)?.use { row ->
            if (row.moveToFirst()) store.hide(AuroraStore.Trash(key, row.getLong(1),
                if (mms) MmsAddresses.read(context.contentResolver, id).destinations(row.getInt(4)).joinToString(", ")
                else row.getString(2).orEmpty(),
                row.getString(if (mms) 2 else 3).orEmpty(),
                row.getLong(if (mms) 3 else 4) * (if (mms) 1000 else 1),
                System.currentTimeMillis(), if (mms) 1 else 0))
        }
    }

    private fun deleteForever(store: AuroraStore, id: Long) {
        val item = store.trash(id) ?: return
        val uri = if (item.kind == 1) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI
        val itemUri = ContentUris.withAppendedId(uri, MessageIdentity.providerId(id))
        val removed = context.contentResolver.delete(itemUri, null, null)
        if (removed == 0) {
            val remains = context.contentResolver.query(itemUri, arrayOf("_id"), null, null, null)
                ?.use { it.moveToFirst() } ?: throw IllegalStateException("Unable to verify message deletion")
            check(!remains) { "The messaging provider did not delete this message" }
        }
        store.unhide(id)
    }

    private fun purgeTrash(store: AuroraStore, days: Int): Int {
        if (days <= 0) return 0
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val expired = store.expiredTrash(cutoff)
        for (item in expired) deleteForever(store, item.id)
        return expired.size
    }


    private fun subscriptions(): List<Map<String, Any?>> = SimSubscriptions.cards(context)

    private fun attachmentData(uri: String): ByteArray {
        val parsed = Uri.parse(uri)
        return context.contentResolver.openInputStream(parsed)?.use { stream ->
            BoundedAttachmentReader.read(stream)
        } ?: throw IllegalArgumentException("Unable to read attachment")
    }

    private fun schedule(store: AuroraStore, address: String, body: String, at: Long, subId: Int): Long {
        require(address.isNotBlank()) { "Recipient number is required" }
        require(body.isNotBlank()) { "Message text is required" }
        require(at > System.currentTimeMillis()) { "Scheduled time must be in the future" }
        val id = store.schedule(address, body, at, subId)
        try {
            ScheduledMessageAlarms.arm(context, id, at)
        } catch (error: Exception) {
            store.cancelScheduled(id)
            throw error
        }
        return id
    }

    private fun cancelAlarm(id: Long) {
        ScheduledMessageAlarms.cancel(context, id)
    }

    private fun stats(): Map<String, Any?> {
        val trash = AuroraStore(context).use { it.trashItems().size }
        val sms = count(Telephony.Sms.CONTENT_URI)
        val mms = count(Telephony.Mms.CONTENT_URI)
        val threadCount = countDistinct(Telephony.Sms.CONTENT_URI, "thread_id") +
            countDistinct(Telephony.Mms.CONTENT_URI, "thread_id")
        val dbBytes = File(context.getDatabasePath("aurora.db").absolutePath).length()
        return mapOf(
            "threads" to threadCount,
            "messages" to sms + mms,
            "indexed" to 0,
            "trash" to trash,
            "frameMs" to 0.0,
            "quality" to "full",
            "storageBytes" to dbBytes,
            "otpCount" to 0,
        )
    }

    private fun countDistinct(uri: Uri, column: String): Int =
        context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }.size
        } ?: 0

    private fun count(uri: Uri): Int = context.contentResolver.query(
        uri,
        arrayOf("_id"),
        null,
        null,
        null,
    )?.use { it.count } ?: 0

    private fun importBackup(uri: Uri): Boolean {
        check(SmsAccess.isDefaultSmsApp(context)) {
            "Set this app as default before restoring a backup"
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                require(total <= 32 * 1024 * 1024) { "Backup exceeds 32 MB" }
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        } ?: return false
        if (bytes.isEmpty()) return false
        val root = JSONObject(String(bytes, Charsets.UTF_8))

        val existing = HashSet<String>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf("address", "date", "body"),
            null,
            null,
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                existing.add(
                    backupKey(cursor.getString(0), cursor.getLong(1), cursor.getString(2)),
                )
            }
        }

        var inserted = 0
        AuroraStore(context).use { store ->
            root.optJSONArray("messages")?.let { messages ->
                val count = minOf(messages.length(), 20_000)
                for (index in 0 until count) {
                    val message = messages.optJSONObject(index) ?: continue
                    val address = message.optString("address").trim()
                    val body = message.optString("body")
                    val date = message.optLong("date", 0)
                    val type = message.optInt("type", 1)
                    if (address.isEmpty() || date <= 0 || type !in 1..2) continue
                    if (!existing.add(backupKey(address, date, body))) continue
                    val values = ContentValues().apply {
                        put("address", address)
                        put("body", body)
                        put("date", date)
                        put("date_sent", date)
                        put("type", type)
                        put("read", if (message.optBoolean("read", true)) 1 else 0)
                        put("seen", 1)
                        val subscription = message.optInt("subscriptionId", -1)
                        if (subscription >= 0) put("sub_id", subscription)
                    }
                    try {
                        if (context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values) != null) {
                            inserted += 1
                        }
                    } catch (_: Exception) {

                    }
                }
            }

            root.optJSONArray("blocked")?.let { blocked ->
                for (index in 0 until minOf(blocked.length(), 5_000)) {
                    val entry = blocked.optJSONObject(index) ?: continue
                    val address = entry.optString("address").trim()
                    if (address.isNotEmpty()) store.block(address, entry.optString("note"))
                }
            }

            root.optJSONArray("drafts")?.let { drafts ->
                for (index in 0 until minOf(drafts.length(), 5_000)) {
                    val entry = drafts.optJSONObject(index) ?: continue
                    val address = entry.optString("address").trim()
                    if (address.isNotEmpty()) store.saveDraft(address, entry.optString("body"))
                }
            }

            root.optJSONArray("threadState")?.let { states ->
                for (index in 0 until minOf(states.length(), 5_000)) {
                    val entry = states.optJSONObject(index) ?: continue
                    val address = entry.optString("address").trim()
                    if (address.isEmpty()) continue
                    val threadId = try {
                        Telephony.Threads.getOrCreateThreadId(context, address)
                    } catch (_: Exception) {
                        continue
                    }
                    if (entry.optBoolean("pinned", false)) store.setPinned(threadId, true)
                    if (entry.optBoolean("archived", false)) store.setArchived(threadId, true)
                }
            }
        }
        return inserted >= 0
    }

    private fun backupKey(address: String?, date: Long, body: String?): String =
        "${address.orEmpty()}|$date|${body.orEmpty().hashCode()}"

    private fun exportBackup(): Boolean {
        val payload = JSONObject().apply {
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("blocked", JSONArray().apply {
                AuroraStore(context).use { store ->
                    store.blocked().forEach {
                        put(JSONObject().apply { put("address", it.address); put("note", it.note); put("createdAt", it.createdAt) })
                    }
                }
            })
            put("messages", JSONArray().apply {
                context.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf("_id", "thread_id", "address", "body", "date", "type", "read", "sub_id"),
                    null,
                    null,
                    "date ASC",
                )?.use { cursor ->
                    while (cursor.moveToNext() && length() < 20_000) {
                        put(JSONObject().apply {
                            put("id", cursor.getLong(0))
                            put("threadId", cursor.getLong(1))
                            put("address", cursor.getString(2))
                            put("body", cursor.getString(3))
                            put("date", cursor.getLong(4))
                            put("type", cursor.getInt(5))
                            put("read", cursor.getInt(6) != 0)
                            put("subscriptionId", (if (cursor.isNull(7)) -1 else cursor.getInt(7)))
                        })
                    }
                }
            })
            put("drafts", JSONArray().apply {
                AuroraStore(context).use { store ->
                    store.draftsAll().forEach { (address, body) ->
                        put(JSONObject().apply {
                            put("address", address)
                            put("body", body)
                        })
                    }
                }
            })
            put("threadState", JSONArray().apply {
                val addresses = HashMap<Long, String>()
                context.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf("thread_id", "address"),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        addresses.putIfAbsent(cursor.getLong(0), cursor.getString(1) ?: "")
                    }
                }
                AuroraStore(context).use { store ->
                    store.states().forEach { (threadId, state) ->
                        val address = addresses[threadId]
                        if (!address.isNullOrEmpty()) {
                            put(JSONObject().apply {
                                put("address", address)
                                put("pinned", state.pinned)
                                put("archived", state.archived)
                            })
                        }
                    }
                }
            })
        }.toString()

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "qingniao-backup-${System.currentTimeMillis()}.json")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Qingniao")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return false
        context.contentResolver.openOutputStream(uri)?.use { it.write(payload.toByteArray()) } ?: return false
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        return true
    }

    private fun remoteMessagesSince(store: AuroraStore, since: Long): List<Map<String, Any?>> {
        val hidden = store.hiddenIds()
        val remote = store.remoteIds()
        val rows = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf("_id", "thread_id", "address", "body", "date", "type", "sub_id"),
            "date>?",
            arrayOf(since.toString()),
            "date ASC",
        )?.use { cursor ->
            while (cursor.moveToNext() && rows.size < 120) {
                val id = cursor.getLong(0)
                if (id in hidden || id in remote) continue
                val body = cursor.getString(3) ?: ""
                if (body.isBlank()) continue
                rows.add(
                    mapOf(
                        "id" to id,
                        "threadId" to cursor.getLong(1),
                        "address" to (cursor.getString(2) ?: "Unknown number"),
                        "body" to body,
                        "date" to cursor.getLong(4),
                        "type" to cursor.getInt(5),
                        "subscriptionId" to (if (cursor.isNull(6)) -1 else cursor.getInt(6)),
                    ),
                )
            }
        }
        return rows
    }

    private fun insertRemoteMessage(address: String, body: String, date: Long, subId: Int): Long {
        require(address.isNotBlank()) { "Remote message is missing a number" }
        require(body.isNotBlank()) { "Remote message is missing text" }
        val values = ContentValues().apply {
            put("address", address)
            put("body", body)
            put("date", date)
            put("date_sent", date)
            put("read", 0)
            put("seen", 0)
            put("type", Telephony.Sms.MESSAGE_TYPE_INBOX)
            if (subId >= 0) put("sub_id", subId)
        }
        val uri = context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
            ?: throw IllegalArgumentException("Unable to write to the system message store")
        val id = ContentUris.parseId(uri)
        AuroraStore(context).use { it.markRemote(id) }
        return id
    }

    private fun notificationCapabilities(): Map<String, Any?> {
        val power = context.getSystemService(PowerManager::class.java)
        return mapOf(
            "fluidCloud" to Notifications.canPromote(context),
            "fluidCloudActive" to Notifications.promotionActive(context),
            "fluidCloudEnabled" to Notifications.fluidCloudEnabled(context),
            "batteryUnrestricted" to power.isIgnoringBatteryOptimizations(context.packageName),
            "sdk" to Build.VERSION.SDK_INT,
            "manufacturer" to Build.MANUFACTURER,
        )
    }

    private fun requestBatteryUnrestricted(): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        if (!power.isIgnoringBatteryOptimizations(context.packageName)) {
            try {
                activity.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}")))
                return true
            } catch (_: Exception) {
                // Some vendor builds only expose the battery optimization list.
            }
        }
        return try {
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            true
        } catch (_: Exception) {
            false
        }
    }

    
    private fun openAutoStartSettings(): Boolean {
        val candidates = listOf(
            "com.oplus.battery/com.oplus.startupapp.view.StartupAppListActivity",
            "com.coloros.safecenter/com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter/com.coloros.safecenter.startupapp.StartupAppListActivity",
            "com.oplus.battery/com.oplus.battery.startupapp.StartupAppListActivity",
            "com.oneplus.security/com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            "com.coloros.oppoguardelf/com.coloros.powermanager.fuelgaue.PowerUsageModelActivity",
        )
        for (flattened in candidates) {
            val component = ComponentName.unflattenFromString(flattened) ?: continue
            try {
                // Recent ColorOS releases protect this screen with a vendor-only permission.
                @Suppress("DEPRECATION")
                val info = context.packageManager.getActivityInfo(component, 0)
                if (!info.exported || !info.enabled || info.permission?.let { !granted(it) } == true) continue
                activity.startActivity(Intent().setComponent(component))
                return true
            } catch (_: Exception) {
            }
        }
        return try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun syncStatus(): Map<String, Any?> = mapOf(
        "enabled" to syncPrefs.readFlag("enabled", false),
        "serverUrl" to (syncPrefs.getString("serverUrl", "") ?: ""),
        "deviceName" to (syncPrefs.getString("deviceName", Build.MODEL) ?: Build.MODEL),
        "fingerprint" to (syncPrefs.getString("fingerprint", "") ?: ""),
        "lastSync" to syncPrefs.getLong("lastSync", 0),
        "pending" to syncPrefs.getInt("pending", 0),
        "devices" to emptyList<Map<String, Any?>>(),
    )
}
