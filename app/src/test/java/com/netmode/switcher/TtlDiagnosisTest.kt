package com.netmode.switcher

import org.junit.Assert.*
import org.junit.Test

class TtlDiagnosisTest {
    private val gki = """
        @UNAME 6.6.50-android15-8-gki
        @IPT iptables v1.8.10 (legacy)
        @T4 0
        @T6 0
        @CFG # CONFIG_NETFILTER_XT_TARGET_HL is not set
        @LOADED 0
        @USER 1
    """.trimIndent()

    @Test fun gkiWithoutTheTargetExplainsTheWorkarounds() {
        val r = TtlDiagnosis.parse(gki, false)
        assertFalse(r.ok)
        assertNull(r.loadable)
        assertTrue(r.text.contains("TTL/HL не собраны"))
        assertTrue(r.text.contains("net.inet.ip.ttl=65"))
    }

    @Test fun aModuleOnDiskThatIsNotLoadedCanBeLoaded() {
        val r = TtlDiagnosis.parse(gki.replace("@LOADED 0", "@MOD /vendor/lib/modules/xt_HL.ko\n@LOADED 0"), false)
        assertEquals("/vendor/lib/modules/xt_HL.ko", r.loadable)
        assertTrue(TtlDiagnosis.loadScript(r.loadable!!).startsWith("insmod '/vendor/lib/modules/xt_HL.ko'"))
    }

    @Test fun aWorkingKernelNeedsNothing() {
        val r = TtlDiagnosis.parse(gki.replace("@T4 0", "@T4 1"), true)
        assertTrue(r.ok)
        assertNull(r.loadable)
        assertTrue(r.text.contains("должна работать"))
    }

    @Test fun oddModulePathsAreRefused() {
        val r = TtlDiagnosis.parse(gki.replace("@LOADED 0", "@MOD /data/x;reboot.ko\n@LOADED 0"), false)
        assertNull(r.loadable)
    }

    @Test fun ourModuleCountsAsWorkingAndShowsItsCounters() {
        val r = TtlDiagnosis.parse(gki.replace("@LOADED 0", "@LOADED 0\n@NMS 64 64 120 7"), false)
        assertTrue(r.ok)
        assertNull(r.loadable)
        assertTrue(r.text.contains("IPv4 120 · IPv6 7"))
        assertTrue(r.text.contains("модуль nms_ttl"))
    }

    @Test fun anInstalledButUnloadedOwnModuleCanBeLoaded() {
        val r = TtlDiagnosis.parse(gki.replace("@LOADED 0", "@MOD /data/adb/modules/nms_ttl/nms_ttl.ko\n@LOADED 0"), false)
        assertEquals("/data/adb/modules/nms_ttl/nms_ttl.ko", r.loadable)
    }
}
