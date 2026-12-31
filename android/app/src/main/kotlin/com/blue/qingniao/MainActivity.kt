package com.blue.qingniao

import android.Manifest
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private val cadence by lazy { DisplayCadence(this) }
    private val appearance by lazy { AppearanceBridge(this) }
    private val aurora by lazy { AuroraBridge(this) }
    private val appUpdates by lazy { AppUpdateBridge(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var events: EventChannel.EventSink? = null
    private var pendingAccess: MethodChannel.Result? = null
    private var pendingSelection: MethodChannel.Result? = null
    private var observingMessages = false
    private var resumed = false
    private var correctedLocales = false
    private val localeChange = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_LOCALE_CHANGED) syncWindowLocales()
        }
    }
    private val changed = Runnable { events?.success("messages") }
    private val recoverOutgoing = object : Runnable {
        override fun run() {
            if (!resumed) return
            val appContext = applicationContext
            MessageIo.receiverExecutor.execute { SmsSendWatchdog.sweep(appContext) }
            handler.postDelayed(this, 30_000)
        }
    }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            // A continuous burst must still produce refreshes instead of postponing forever.
            if (!handler.hasCallbacks(changed)) handler.postDelayed(changed, 180)
        }
    }

    private fun stopMessageObserver() {
        if (observingMessages) contentResolver.unregisterContentObserver(observer)
        observingMessages = false
        handler.removeCallbacks(changed)
    }

    private fun updateMessageObserver() {
        if (!resumed || events == null || !SmsAccess.granted(this, Manifest.permission.READ_SMS)) {
            stopMessageObserver()
            return
        }
        if (observingMessages) return
        try {
            contentResolver.registerContentObserver(Uri.parse("content://mms-sms"), true, observer)
            observingMessages = true
            contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
            contentResolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, observer)
        } catch (_: SecurityException) {
            stopMessageObserver()
        }
    }
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        PushGateway.onSignal = { events?.success("sync") }

        val appContext = applicationContext
        MessageIo.executor.execute {
            try { ScheduledMessageAlarms.restore(appContext) }
            catch (_: Exception) { android.util.Log.w("ScheduleRecovery", "Unable to restore scheduled alarms") }
        }
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.blue.qingniao/messages").setMethodCallHandler(::handle)
        EventChannel(flutterEngine.dartExecutor.binaryMessenger, "com.blue.qingniao/changes").setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, sink: EventChannel.EventSink) {
                events = sink
                updateMessageObserver()
                // Each screen reads its initial snapshot when it subscribes.
                sink.success("intent")
            }
            override fun onCancel(arguments: Any?) {
                events = null
                stopMessageObserver()
            }
        })
    }
    private fun access() = mapOf(
        "defaultApp" to SmsAccess.isDefaultSmsApp(this),
        "readSms" to SmsAccess.granted(this, Manifest.permission.READ_SMS),
        "sendSms" to SmsAccess.granted(this, Manifest.permission.SEND_SMS),
        "receiveSms" to SmsAccess.granted(this, Manifest.permission.RECEIVE_SMS),
        "readContacts" to SmsAccess.granted(this, Manifest.permission.READ_CONTACTS),
        "readPhoneState" to SmsAccess.granted(this, Manifest.permission.READ_PHONE_STATE),
        "readPhoneNumbers" to SmsAccess.granted(this, Manifest.permission.READ_PHONE_NUMBERS),
        "notifications" to getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled(),
        "roleAvailable" to SmsAccess.roleAvailable(this),
        "systemSmsPackage" to SmsAccess.systemDefaultPackage(this)
    )
    private fun requireAccess() {
        val state = access()
        check(listOf("defaultApp", "readSms", "sendSms", "receiveSms").all { state[it] == true }) { "Set the default SMS role and grant SMS permissions" }
    }
    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        try {
            if (PushGateway.handle(this, call, result)) return
            if (appearance.handle(call, result)) return
        } catch (_: Exception) {
            result.error("appearance_unavailable", "Unable to read appearance settings", null)
            return
        }
        if (appUpdates.handle(call, result)) return
        if (aurora.handle(call, result)) return
        when (call.method) {
            "copySensitive" -> {
                val text = call.argument<String>("text")
                if (text == null || text.length > 120_000) {
                    result.error("clipboard_limit", "Selection is too large to copy", null)
                    return
                }
                val clip = android.content.ClipData.newPlainText("Qingniao", text)
                clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
                getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
                result.success(null)
                return
            }
            "pickContact", "pickAttachment", "pickFirebaseConfiguration" -> {
                if (pendingSelection != null) { result.error("busy", "A picker is already open", null); return }
                pendingSelection = result
                val selection = when (call.method) {
                    "pickContact" -> Intent(Intent.ACTION_PICK, android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
                    "pickFirebaseConfiguration" -> Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    else -> Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "audio/*", "video/*"))
                }
                val request = when(call.method) { "pickContact" -> 73; "pickFirebaseConfiguration" -> 75; else -> 74 }
                try { startActivityForResult(selection, request) }
                catch (_: android.content.ActivityNotFoundException) { pendingSelection = null; result.error("unavailable", "No picker is available", null) }
                return
            }
            "openFirebaseConsole" -> {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.firebase.google.com/"))); result.success(null) }
                catch (_: android.content.ActivityNotFoundException) { result.error("unavailable", "No browser is available", null) }
                return
            }
            "access" -> { result.success(access()); return }
            "incomingSmsStatus", "retryIncomingSms" -> {
                val app = applicationContext
                val retry = call.method == "retryIncomingSms"
                val executor = if (retry) MessageIo.smsDeliveryExecutor else MessageIo.executor
                executor.execute {
                    try {
                        val status = if (!app.getDatabasePath(IncomingSmsStore.DATABASE_NAME).exists()) {
                            mapOf("pending" to 0)
                        } else {
                            if (retry && SmsAccess.isDefaultSmsApp(app)) {
                                IncomingSmsRecovery.schedule(app)
                                IncomingSmsRecovery.drain(app)
                            }
                            IncomingSmsStore(app).use { it.status() }
                        }
                        val summary = status + ("lastStopAt" to SmsAccess.lastRecordedStop(app))
                        handler.post { result.success(summary) }
                    } catch (_: Exception) {
                        handler.post { result.error("sms_status_unavailable", "SMS journal unavailable", null) }
                    }
                }
                return
            }
            "requestAccess" -> {
                if (pendingAccess != null) { result.error("busy", "A permission request is already in progress", null); return }
                pendingAccess = result
                try {
                    if (SmsAccess.isDefaultSmsApp(this)) requestMessagePermissions()
                    else if (!launchSmsRoleRequest()) openDefaultApps(71)
                } catch (_: Exception) {
                    pendingAccess = null
                    result.error("role_unavailable", "Unable to open the system SMS role request", null)
                }
                return
            }
            "defaultAppsSettings" -> {
                try {
                    openDefaultApps()
                    result.success(null)
                } catch (_: Exception) {
                    result.error("unavailable", "This settings page is unavailable", null)
                }
                return
            }
            "launchIntent" -> {
                val request = SmsComposeRequest.parse(
                    intent.action, intent.dataString, intent.getStringExtra("address"),
                    intent.getStringArrayExtra(Intent.EXTRA_EMAIL)?.toList().orEmpty(),
                    intent.getCharSequenceExtra("sms_body")?.toString(),
                    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
                )
                val address = if (NotificationEntry.isFromNotification(this, intent)) {
                    intent.getStringExtra("address")
                } else null
                val threadId = if (address.isNullOrBlank()) null else intent.getLongExtra("threadId", -1L).takeIf { it > 0 }
                result.success(request?.fields() ?: mapOf("address" to address, "threadId" to threadId))
                if (request == null && !address.isNullOrBlank()) Notifications.cancelForAddress(this, address)
                intent = Intent(this, MainActivity::class.java)
                return
            }
            "settings" -> { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))); result.success(null); return }
        }
        val executor = if (call.method == "send") MessageIo.smsSendExecutor else MessageIo.executor
        executor.execute {
            try {
                requireAccess()
                val value: Any? = MessageStore(this).use { store ->
                    val repository = SmsRepository(this, store)
                    when (call.method) {
                        "conversations" -> repository.conversations(call.argument<String>("query")?.take(200) ?: "")
                        "mmsMessages" -> MmsRepository(this).messages(call.argument<Number>("before")?.toLong() ?: Long.MAX_VALUE)
                        "mmsImage" -> MmsRepository(this).image(requireNotNull(call.argument<Number>("id")).toLong())
                        "retryMms" -> { MmsTransport.retry(this); null }
                        "sendMms" -> {
                            MmsTransport.send(
                                this, requireNotNull(call.argument<List<String>>("recipients")),
                                requireNotNull(call.argument("body")),
                                SimSubscriptions.outgoingId(this, call.argument<Number>("subscriptionId")?.toInt() ?: -1),
                                call.argument<String>("attachment")?.let(Uri::parse),
                            )
                            null
                        }
                        "messages" -> repository.messages(call.argument<Number>("threadId")?.toLong(), call.argument<Number>("before")?.toLong() ?: Long.MAX_VALUE, trash = call.argument<Boolean>("trash") == true)
                        "markRead" -> { repository.markRead(requireNotNull(call.argument<Number>("threadId")).toLong()); null }
                        "send" -> SmsTransport.send(this, store, requireNotNull(call.argument("address")), requireNotNull(call.argument("body")), call.argument<Number>("subscriptionId")?.toInt() ?: -1)
                        "hide" -> { store.hide(requireNotNull(call.argument<Number>("id")).toLong()); null }
                        "restore" -> { store.restore(requireNotNull(call.argument<Number>("id")).toLong()); null }
                        "delete" -> { repository.delete(requireNotNull(call.argument<Number>("id")).toLong()); null }
                        "draft" -> store.draft(requireNotNull(call.argument("address")))
                        "saveDraft" -> { store.saveDraft(requireNotNull(call.argument("address")), requireNotNull(call.argument("body"))); null }
                        "subscriptions" -> SimSubscriptions.cards(this)
                        else -> throw IllegalArgumentException("Unsupported operation")
                    }
                }
                handler.post { result.success(value) }
            } catch (error: Exception) {
                val message = when (error) { is SecurityException -> "SMS permission was revoked. Grant permission again."; is IllegalArgumentException, is IllegalStateException -> error.message ?: "Unable to complete the action"; else -> "System messaging service unavailable. Try again." }
                handler.post { result.error("message_operation_failed", message, null) }
            }
        }
    }
    private fun launchSmsRoleRequest(): Boolean = runCatching {
        val roles = getSystemService(RoleManager::class.java)
        if (roles?.isRoleAvailable(RoleManager.ROLE_SMS) != true) return@runCatching false
        startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_SMS), 71)
        true
    }.getOrDefault(false)

    private fun openDefaultApps(requestCode: Int? = null) {
        fun open(intent: Intent) {
            if (requestCode == null) startActivity(intent) else startActivityForResult(intent, requestCode)
        }
        // Some OEMs only expose the full list. Never send the role shortcut to a third party.
        if (runCatching { SmsAccess.smsSettings(this)?.let { open(it); true } }.getOrNull() == true) return
        open(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
    }

    private fun finishAccessRequest() {
        val result = pendingAccess
        pendingAccess = null
        result?.success(access())
        updateMessageObserver()
        IncomingSmsRecovery.restore(applicationContext)
    }

    private fun requestMessagePermissions() {
        val permissions = mutableListOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.RECEIVE_MMS, Manifest.permission.RECEIVE_WAP_PUSH, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS, Manifest.permission.READ_CONTACTS)
        if (android.os.Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
        if (missing.isEmpty()) finishAccessRequest()
        else requestPermissions(missing, 72)
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (aurora.onActivityResult(requestCode, resultCode, data)) return
        if (requestCode == 73 || requestCode == 74 || requestCode == 75) {
            val result = pendingSelection ?: return
            pendingSelection = null
            val selected = data?.data
            if (resultCode != RESULT_OK || selected == null) { result.success(null); return }
            MessageIo.executor.execute {
                try {
                    val value: Any? = if (requestCode == 73) contentResolver.query(selected, arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                    else if (requestCode == 75) {
                        val bytes = contentResolver.openInputStream(selected)?.use { BoundedAttachmentReader.read(it, 131_072) }
                            ?: throw IllegalArgumentException("Unable to read Firebase configuration")
                        require(bytes.size <= 131_072) { "Firebase configuration is too large" }
                        FirebaseProject.fromGoogleServices(bytes.toString(Charsets.UTF_8), packageName).fields()
                    } else {
                        val type = contentResolver.getType(selected) ?: "application/octet-stream"
                        require(listOf("image/", "audio/", "video/").any(type::startsWith))
                        mapOf("uri" to selected.toString(), "type" to type)
                    }
                    handler.post { result.success(value) }
                } catch (_: Exception) { handler.post { result.error("selection_failed", "Unable to read the selected content", null) } }
            }
            return
        }
        if (requestCode == 71) {
            if (SmsAccess.isDefaultSmsApp(this)) requestMessagePermissions()
            else finishAccessRequest()
        }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 72) finishAccessRequest()
    }

    override fun onStart() {
        super.onStart()
        // Clearing an app language can match a retained window's stale locale.
        // Android then sends LOCALE_CHANGED without a window configuration change.
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(localeChange, IntentFilter(Intent.ACTION_LOCALE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun syncWindowLocales() {
        if (!resumed) return
        val window = resources.configuration
        val locales = LocalizedResources.currentLocales(this)
        val mismatch = window.locales != locales
        if (mismatch || correctedLocales) {
            flutterEngine?.localizationPlugin?.sendLocalesToFlutter(
                Configuration(window).apply { setLocales(locales) },
            )
        }
        correctedLocales = mismatch
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // FlutterView forwards the window configuration after the Activity.
        if (resumed) handler.post(::syncWindowLocales)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        syncWindowLocales()
        handler.removeCallbacks(recoverOutgoing)
        handler.post(recoverOutgoing)
        cadence.resume()
        updateMessageObserver()
        // Flutter refreshes on resume. Only real provider changes need another scan.
        IncomingSmsRecovery.restore(applicationContext)
    }
    override fun onPause() {
        resumed = false
        handler.removeCallbacks(recoverOutgoing)
        stopMessageObserver()
        cadence.pause()
        super.onPause()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        val sync = NotificationEntry.isFromNotification(this, intent) && intent.getBooleanExtra("remoteSync", false)
        events?.success(if (sync) "sync" else "intent")
    }
    override fun onStop() {
        if (Build.VERSION.SDK_INT >= 33) unregisterReceiver(localeChange)
        aurora.clearContacts()
        super.onStop()
    }
    override fun onDestroy() {
        handler.removeCallbacks(recoverOutgoing)
        cadence.pause()
        PushGateway.onSignal = null
        stopMessageObserver()
        aurora.cancelPending()
        appUpdates.close()
        events = null
        pendingAccess?.error("activity_closed", "Permission request ended. Try again.", null)
        pendingAccess = null
        pendingSelection?.error("activity_closed", "Selection canceled", null)
        pendingSelection = null
        super.onDestroy()
    }
}
