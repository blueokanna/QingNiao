package com.blue.qingniao

import android.provider.Telephony
import org.junit.Assert.*
import org.junit.Test

class MmsAddressesTest {
    @Test fun incomingRepliesNeverUseOurOwnNumberOrAnUnverifiedList() {
        val addresses = MmsAddresses()
        addresses.add(151, "+15550102010")
        addresses.add(137, "insert-address-token")
        assertTrue(addresses.destinations(Telephony.Mms.MESSAGE_BOX_INBOX).isEmpty())
        addresses.add(137, " +15550102011 ")
        assertEquals(listOf("+15550102011"), addresses.destinations(Telephony.Mms.MESSAGE_BOX_INBOX))
    }

    @Test fun outgoingGroupsUseOnlyDistinctToAddressesInOrder() {
        val addresses = MmsAddresses()
        addresses.add(137, "+15550102010")
        addresses.add(151, "insert-address-token")
        addresses.add(151, "+15550102011")
        addresses.add(151, "+1 555 010 2011")
        addresses.add(151, "+15550102012")
        addresses.add(129, "+15550102013")
        assertEquals(listOf("+15550102011", "+15550102012"), addresses.destinations(Telephony.Mms.MESSAGE_BOX_SENT))
    }
}
