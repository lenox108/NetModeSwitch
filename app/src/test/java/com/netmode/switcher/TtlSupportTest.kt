package com.netmode.switcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtlSupportTest {
    @Test
    fun missingTargetIsRecognisedWhateverIptablesSays() {
        // Legacy iptables without the extension, and a kernel without xt_TTL / xt_HL.
        assertTrue(NetworkTweaks.unsupported("iptables v1.8.7 (legacy): Couldn't load target `TTL':No such file or directory"))
        assertTrue(NetworkTweaks.unsupported("iptables: No chain/target/match by that name."))
        assertTrue(NetworkTweaks.unsupported("ip6tables v1.8.7 (legacy): unknown option \"--hl-set\""))
    }

    @Test
    fun transientFailuresAreNotTakenForAMissingModule() {
        assertFalse(NetworkTweaks.unsupported("Another app is currently holding the xtables lock."))
        assertFalse(NetworkTweaks.unsupported("команда не выполнилась"))
        assertFalse(NetworkTweaks.unsupported(""))
    }
}
