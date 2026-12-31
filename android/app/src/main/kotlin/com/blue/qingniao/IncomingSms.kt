package com.blue.qingniao

import java.nio.ByteBuffer
import java.security.MessageDigest

/** The received time is fixed when journaled, including across provider retries. */
internal data class IncomingSms(
    val key: String,
    val address: String,
    val body: String,
    val receivedAt: Long,
    val sentAt: Long,
    val subscriptionId: Int,
    val serviceCenter: String?,
    val protocol: Int,
    val replyPathPresent: Boolean,
) {
    // Include the SIM and the complete PDUs (including sender timestamp), never body alone.
    companion object {
        fun key(pdus: List<ByteArray>, format: String?, subscriptionId: Int, slotIndex: Int = -1): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val length = ByteBuffer.allocate(Int.SIZE_BYTES)
            fun add(bytes: ByteArray) {
                digest.update(length.putInt(0, bytes.size).array())
                digest.update(bytes)
            }
            add(subscriptionId.toString().toByteArray(Charsets.UTF_8))
            add(format.orEmpty().toByteArray(Charsets.UTF_8))
            pdus.forEach(::add)
            // Without phone-state permission, an explicit slot still separates two unknown SIMs.
            // It is only a dedupe discriminator, never a fabricated subscription ID.
            if (!SmsSubscriptionIdentity.validId(subscriptionId) && slotIndex >= 0) {
                add("slot:$slotIndex".toByteArray(Charsets.UTF_8))
            }
            return digest.digest().toLowerHex()
        }
    }
}

internal fun ByteArray.toLowerHex(): String = buildString(size * 2) {
    val digits = "0123456789abcdef"
    for (byte in this@toLowerHex) {
        val value = byte.toInt() and 0xff
        append(digits[value ushr 4])
        append(digits[value and 15])
    }
}

internal data class SavedIncomingSms(val threadId: Long, val read: Boolean)

/** Outcome of the most recent inbox write. POSTED means Android accepted notify(). */
internal enum class SmsAlert { POSTED, DISABLED, FILTERED, READ, FAILED }

/** Keep notification failures outside the durable delivery transaction. */
internal class IncomingSmsDelivery(private val target: Target) {
    interface Target {
        fun isDefaultSmsApp(): Boolean
        fun persist(message: IncomingSms): SavedIncomingSms?
        fun complete(key: String, alert: SmsAlert)
        fun notify(message: IncomingSms, saved: SavedIncomingSms): SmsAlert
        fun notificationFailed(error: Exception)
    }

    fun deliver(message: IncomingSms, fromSystemDelivery: Boolean = false): Boolean {
        // Telephony explicitly delivered the protected broadcast. Let the provider check
        // write access even if role state is momentarily unavailable or stale.
        if (!fromSystemDelivery && !target.isDefaultSmsApp()) return false
        val saved = checkNotNull(target.persist(message)) { "SMS provider did not save the message" }
        val alert = if (saved.read) SmsAlert.READ else try {
            target.notify(message, saved)
        } catch (error: Exception) {
            target.notificationFailed(error)
            SmsAlert.FAILED
        }
        // A crash before completion replays against the existing provider row.
        target.complete(message.key, alert)
        return true
    }
}
