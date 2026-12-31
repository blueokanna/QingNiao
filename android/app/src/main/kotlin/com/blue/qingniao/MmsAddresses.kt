package com.blue.qingniao

import android.content.ContentResolver
import android.net.Uri
import android.provider.Telephony
import com.google.android.mms.pdu_alt.PduHeaders

/** Only outgoing TO entries are explicit group destinations. Incoming TO can include our own SIM. */
internal class MmsAddresses {
    var sender: String? = null
        private set
    private val to = linkedMapOf<String, String>()

    fun add(type: Int, raw: String?) {
        val value = raw?.trim()?.takeUnless { it.isBlank() || it == "insert-address-token" } ?: return
        when (type) {
            PduHeaders.FROM -> if (sender == null) sender = value
            PduHeaders.TO -> to.putIfAbsent(MessageAddress.normalize(value), value)
        }
    }

    fun destinations(box: Int): List<String> =
        if (box == Telephony.Mms.MESSAGE_BOX_INBOX) listOfNotNull(sender) else to.values.toList()

    companion object {
        fun read(resolver: ContentResolver, id: Long): MmsAddresses {
            val result = MmsAddresses()
            resolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"), null, null, null)?.use {
                while (it.moveToNext()) result.add(it.getInt(1), it.getString(0))
            }
            return result
        }
    }
}
