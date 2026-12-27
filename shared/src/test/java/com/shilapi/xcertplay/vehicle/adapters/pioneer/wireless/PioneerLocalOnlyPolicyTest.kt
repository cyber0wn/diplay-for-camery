package com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless

import org.junit.Assert.*
import org.junit.Test

class PioneerLocalOnlyPolicyTest {
    private val tag="diplay-ap-10001-"+"a".repeat(32)
    private fun initialSnapshot() = PioneerLocalOnlyPolicy.rules().groupBy { it.binary to it.chain }.mapValues { (key,rules) ->
        "-P ${key.second} DROP\n"+rules.asReversed().joinToString("\n") {
            it.command("-I",tag).substringAfter("-t filter ").replace("-I ${key.second} 1 ","-A ${key.second} ")
        }+"\n-A ${key.second} -j OEM_CHAIN\n[exit=0]"
    }
    @Test fun reusesOnlyACompleteIsolationBlockAtTheFront() {
        val snapshot=initialSnapshot()
        assertTrue(PioneerLocalOnlyPolicy.initialRulesAtFront(snapshot,tag))
        val key="/system/bin/iptables" to "INPUT"
        val shadowed=snapshot.toMutableMap()
        shadowed[key]="-A INPUT -j ACCEPT\n"+snapshot.getValue(key)
        assertFalse(PioneerLocalOnlyPolicy.initialRulesAtFront(shadowed,tag))
        val missing=snapshot.toMutableMap()
        missing[key]=snapshot.getValue(key).lineSequence().filterNot { it.contains("dns-tcp") }.joinToString("\n")
        assertFalse(PioneerLocalOnlyPolicy.initialRulesAtFront(missing,tag))
        assertFalse(PioneerLocalOnlyPolicy.initialRulesAtFront(snapshot,"diplay-ap-10001-"+"b".repeat(32)))
        val truncated=snapshot.mapValues { it.value+"\n[OUTPUT_TRUNCATED]" }
        assertThrows(IllegalStateException::class.java) { PioneerLocalOnlyPolicy.initialRulesAtFront(truncated,tag) }
    }
    @Test fun onlyOwnedHotspotEnablesIsolationInAllBuilds() {
        for(created in listOf(false,true)) for(disabled in listOf(false,true)) {
            assertEquals(created && !disabled,PioneerLocalOnlyPolicy.enabled(created,disabled))
        }
    }
    @Test fun deniesBothForwardingDirectionsForBothAddressFamilies() {
        for(binary in listOf("/system/bin/iptables","/system/bin/ip6tables")) {
            val forward=PioneerLocalOnlyPolicy.rules().filter { it.binary==binary && it.chain=="FORWARD" }
            assertEquals(setOf("-i bcm1","-o bcm1"),forward.map { it.match }.toSet())
            assertTrue(forward.all { it.target=="REJECT" })
        }
    }
    @Test fun dnsProxyIsDeniedButDhcpMdnsAndLocalCarPlayPortsArePreserved() {
        val input=PioneerLocalOnlyPolicy.rules().filter { it.chain=="INPUT" }
        assertEquals(4,input.size)
        for(rule in input) {
            assertTrue(rule.match=="-i bcm1 -p udp --dport 53" || rule.match=="-i bcm1 -p tcp --dport 53")
            assertTrue(rule.target.startsWith("REJECT"))
        }
        assertFalse(PioneerLocalOnlyPolicy.rules().any { it.chain=="PREROUTING" || it.chain=="POSTROUTING" })
    }
    @Test fun onlyRouterAdvertisementsAreFilteredOnLocalOutput() {
        val output=PioneerLocalOnlyPolicy.rules().filter { it.chain=="OUTPUT" }.single()
        assertEquals("/system/bin/ip6tables",output.binary)
        assertEquals("-o bcm1 -p ipv6-icmp --icmpv6-type 134",output.match)
        assertEquals("DROP",output.target)
    }
    @Test fun cleanupUsesExactLeaseAndSameRuleWithoutFlushingSharedChains() {
        val rules=PioneerLocalOnlyPolicy.rules()
        assertEquals(rules.size,rules.map { it.id }.distinct().size)
        for(rule in rules) {
            val insert=rule.command("-I",tag)
            val remove=rule.command("-D",tag)
            assertEquals(insert.replace(" -I ${rule.chain} 1 "," -D ${rule.chain} "),remove)
            assertTrue(insert.contains("$tag-local-${rule.id}"))
            assertTrue(insert.contains("bcm1"))
            assertFalse(insert.contains("usb0"));assertFalse(insert.contains("wlan0"))
            assertFalse(insert.contains(" -F "))
        }
    }
    @Test fun chainListingDistinguishesMissingRuleFromQueryFailureOnFirmware1420() {
        val rule=PioneerLocalOnlyPolicy.rules().first()
        assertFalse(PioneerLocalOnlyPolicy.taggedRulePresent("-P FORWARD ACCEPT\n[exit=0]",rule,tag))
        val line="-A FORWARD -i bcm1 -m comment --comment \"$tag-local-${rule.id}\" -j REJECT\n[exit=0]"
        assertTrue(PioneerLocalOnlyPolicy.taggedRulePresent(line,rule,tag))
        assertFalse(PioneerLocalOnlyPolicy.taggedRulePresent(line.replace(rule.id,rule.id+"-ready"),rule,tag))
        for(reply in listOf("[TIMEOUT]","syntax error\n[exit=2]","Permission denied\n[exit=4]","No chain/target/match by that name\n[exit=1]","[OUTPUT_TRUNCATED]\n[exit=0]")) {
            try { PioneerLocalOnlyPolicy.taggedRulePresent(reply,rule,tag);fail("must retain recovery record") }
            catch(expected: IllegalStateException) { }
        }
    }
    @Test fun batchedSnapshotsKeepChainAndFamilyIdentity() {
        val keys=listOf("/system/bin/iptables" to "FORWARD", "/system/bin/ip6tables" to "OUTPUT")
        val reply="__DIPLAY_AP_CHAIN_0__\n-P FORWARD DROP\n__DIPLAY_AP_CHAIN_1__\n-P OUTPUT DROP\n[exit=0]"
        val snapshots=PioneerLocalOnlyPolicy.splitChainListings(reply,keys)
        assertEquals("-P FORWARD DROP\n[exit=0]",snapshots.getValue(keys[0]))
        assertEquals("-P OUTPUT DROP\n[exit=0]",snapshots.getValue(keys[1]))
        for(bad in listOf(reply.replace("[exit=0]","[exit=1]"), reply.replace("-P OUTPUT DROP",""),reply.replace("__DIPLAY_AP_CHAIN_1__","__DIPLAY_AP_CHAIN_4__"))) {
            try { PioneerLocalOnlyPolicy.splitChainListings(bad,keys);fail("must reject incomplete snapshot") }
            catch(expected: IllegalStateException) { }
        }
    }
    @Test fun readyRulesCanBeInstalledBeforePreparationRulesAreRemoved() {
        for(rule in PioneerLocalOnlyPolicy.rules()) {
            val ready=rule.copy(id=rule.id+"-ready")
            assertNotEquals(rule.command("-D",tag),ready.command("-D",tag))
            assertEquals(rule.match,ready.match)
            assertEquals(rule.target,ready.target)
        }
    }
    @Test(expected=IllegalArgumentException::class) fun rejectsUntrustedTag() {
        PioneerLocalOnlyPolicy.rules().first().command("-I","a; echo bad")
    }
    @Test(expected=IllegalArgumentException::class) fun rejectsUnscopedOperation() {
        PioneerLocalOnlyPolicy.rules().first().command("-F",tag)
    }

    @Test fun splitsFilterTablesExtractsChainsAndMatchesCarnetRules() {
        val v4 = listOf(
            "-P INPUT DROP",
            "-P FORWARD DROP",
            "-P OUTPUT ACCEPT",
            "-N CARNET_IN",
            "-N CARNET_OUT",
            "-A INPUT -i bcm1 -p tcp -m tcp --dport 53 -m comment --comment $tag-local-4-dns-tcp -j REJECT --reject-with tcp-reset",
            "-A CARNET_IN -i bcm1 -m comment --comment $tag-CARNET_IN -j ACCEPT",
            "-A CARNET_IN -j DROP",
            "-A CARNET_OUT -o bcm1 -m comment --comment \"$tag-CARNET_OUT\" -j ACCEPT",
        ).joinToString("\n")
        val v6 = listOf(
            "-P INPUT DROP",
            "-P FORWARD DROP",
            "-P OUTPUT ACCEPT",
            "-N CARNET_IN",
            "-A CARNET_IN -i bcm1 -m comment --comment other-CARNET_IN -j ACCEPT",
        ).joinToString("\n")
        val raw = "__DIPLAY_FILTER_TABLE_0__\n$v4\n__DIPLAY_FILTER_TABLE_1__\n$v6\n[exit=0]"
        val bins = listOf("/system/bin/iptables", "/system/bin/ip6tables")
        val tables = PioneerLocalOnlyPolicy.splitFilterTables(raw, bins)
        assertTrue(PioneerLocalOnlyPolicy.carnetRulePresent(tables.getValue(bins[0]), "CARNET_IN", "bcm1", tag))
        assertTrue(PioneerLocalOnlyPolicy.carnetRulePresent(tables.getValue(bins[0]), "CARNET_OUT", "bcm1", tag))
        assertFalse(PioneerLocalOnlyPolicy.carnetRulePresent(tables.getValue(bins[1]), "CARNET_IN", "bcm1", tag))
        val inputChain = PioneerLocalOnlyPolicy.extractChain(tables.getValue(bins[0]), "INPUT")
        assertTrue(inputChain.endsWith("[exit=0]"))
        assertTrue(inputChain.contains("4-dns-tcp"))
        assertThrows(IllegalStateException::class.java) {
            PioneerLocalOnlyPolicy.extractChain(tables.getValue(bins[1]), "CARNET_OUT")
        }
        assertThrows(IllegalStateException::class.java) {
            PioneerLocalOnlyPolicy.splitFilterTables(raw.replace("[exit=0]", "[OUTPUT_TRUNCATED]\n[exit=0]"), bins)
        }
        assertThrows(IllegalStateException::class.java) {
            PioneerLocalOnlyPolicy.splitFilterTables(raw.replace("-P OUTPUT ACCEPT", ""), bins)
        }
        val restoreLine = PioneerLocalOnlyPolicy.rules().first().restoreInsertLine(tag)
        assertTrue(restoreLine.startsWith("-I FORWARD 1 -i bcm1 "))
        assertTrue(restoreLine.contains("$tag-local-4-from"))
    }

    @Test fun splitsCombinedAddressRouteAndFilterSnapshot() {
        val bins = listOf("/system/bin/iptables", "/system/bin/ip6tables")
        val v4 = "-P INPUT DROP\n-P FORWARD DROP\n-P OUTPUT ACCEPT\n-N CARNET_IN\n-A CARNET_IN -i bcm1 -m comment --comment $tag-CARNET_IN -j ACCEPT"
        val v6 = "-P INPUT DROP\n-P FORWARD DROP\n-P OUTPUT ACCEPT"
        val raw = listOf(
            "",
            "__DIPLAY_AP_ADDR__",
            "12: bcm1: <BROADCAST,MULTICAST,UP>",
            "    inet 192.168.43.1/24 brd 192.168.43.255 scope global bcm1",
            "__DIPLAY_AP_ROUTE__",
            "192.168.43.0/24 dev bcm1  proto static  scope link",
            "__DIPLAY_FILTER_TABLE_0__",
            v4,
            "__DIPLAY_FILTER_TABLE_1__",
            v6,
            "[exit=0]",
        ).joinToString("\n")
        val parsed = PioneerLocalOnlyPolicy.splitAddressRouteAndFilterTables(raw, bins)
        assertTrue(parsed.addressOutput.contains("192.168.43.1/24"))
        assertTrue(parsed.routeOutput.contains("192.168.43.0/24 dev bcm1"))
        assertTrue(PioneerLocalOnlyPolicy.carnetRulePresent(parsed.filterTables.getValue(bins[0]), "CARNET_IN", "bcm1", tag))
        assertThrows(IllegalStateException::class.java) {
            PioneerLocalOnlyPolicy.splitAddressRouteAndFilterTables(raw.replace("__DIPLAY_AP_ROUTE__\n", ""), bins)
        }
        assertThrows(IllegalStateException::class.java) {
            PioneerLocalOnlyPolicy.splitAddressRouteAndFilterTables(
                raw.replace("__DIPLAY_AP_ROUTE__\n", "__DIPLAY_AP_ADDR__\n__DIPLAY_AP_ROUTE__\n"), bins,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            PioneerLocalOnlyPolicy.splitAddressRouteAndFilterTables(raw.replace("[exit=0]", "[OUTPUT_TRUNCATED]\n[exit=0]"), bins)
        }
        assertThrows(IllegalStateException::class.java) {
            PioneerLocalOnlyPolicy.splitAddressRouteAndFilterTables(raw.replace("[exit=0]", "[exit=1]"), bins)
        }
    }

    @Test fun parsesIptablesSaveFormatAndMatchesExactCommentTokens() {
        val bins = listOf("/system/bin/iptables", "/system/bin/ip6tables")
        val v4Rules = PioneerLocalOnlyPolicy.rules().filter { it.binary == bins[0] }
        val v6Rules = PioneerLocalOnlyPolicy.rules().filter { it.binary == bins[1] }
        val v4 = buildString {
            appendLine("# Generated by iptables-save v1.4.20")
            appendLine("*filter")
            appendLine(":INPUT DROP [0:0]")
            appendLine(":FORWARD DROP [0:0]")
            appendLine(":OUTPUT DROP [0:0]")
            appendLine(":CARNET_IN - [0:0]")
            appendLine(":CARNET_OUT - [0:0]")
            v4Rules.groupBy { it.chain }.forEach { (_, list) ->
                list.asReversed().forEach { rule ->
                    appendLine("-A ${rule.chain} ${rule.match} -m comment --comment $tag-local-${rule.id} -j ${rule.target}")
                }
            }
            appendLine("-A CARNET_IN -i bcm1 -m comment --comment \"$tag-CARNET_IN\" -j ACCEPT")
            appendLine("-A CARNET_OUT -o bcm1 -m comment --comment $tag-CARNET_OUT -j ACCEPT")
            appendLine("COMMIT")
        }.trimEnd()
        val v6 = buildString {
            appendLine("# Generated by ip6tables-save v1.4.20")
            appendLine("*filter")
            appendLine(":INPUT DROP [0:0]")
            appendLine(":FORWARD DROP [0:0]")
            appendLine(":OUTPUT DROP [0:0]")
            appendLine(":CARNET_IN - [0:0]")
            appendLine(":CARNET_OUT - [0:0]")
            v6Rules.groupBy { it.chain }.forEach { (_, list) ->
                list.asReversed().forEach { rule ->
                    appendLine("-A ${rule.chain} ${rule.match} -m comment --comment $tag-local-${rule.id} -j ${rule.target}")
                }
            }
            appendLine("-A CARNET_IN -i bcm1 -m comment --comment $tag-CARNET_IN -j ACCEPT")
            appendLine("-A CARNET_OUT -o bcm1 -m comment --comment $tag-CARNET_OUT -j ACCEPT")
            appendLine("COMMIT")
        }.trimEnd()
        val raw = listOf(
            "",
            "__DIPLAY_AP_ADDR__",
            "12: bcm1: <BROADCAST,MULTICAST,UP>",
            "    inet 192.168.43.1/24 brd 192.168.43.255 scope global bcm1",
            "__DIPLAY_AP_ROUTE__",
            "192.168.43.0/24 dev bcm1  proto static  scope link",
            "__DIPLAY_FILTER_TABLE_0__",
            v4,
            "__DIPLAY_FILTER_TABLE_1__",
            v6,
            "[exit=0]",
        ).joinToString("\n")
        val parsed = PioneerLocalOnlyPolicy.splitAddressRouteAndFilterTables(raw, bins)
        val tables = parsed.filterTables
        for (bin in bins) {
            assertTrue(PioneerLocalOnlyPolicy.carnetRulePresent(tables.getValue(bin), "CARNET_IN", "bcm1", tag))
            assertTrue(PioneerLocalOnlyPolicy.carnetRulePresent(tables.getValue(bin), "CARNET_OUT", "bcm1", tag))
        }
        val localSnapshot = PioneerLocalOnlyPolicy.rules().map { it.binary to it.chain }.distinct()
            .associateWith { (bin, chain) -> PioneerLocalOnlyPolicy.extractChain(tables.getValue(bin), chain) }
        assertTrue(PioneerLocalOnlyPolicy.initialRulesAtFront(localSnapshot, tag))
        val firstRule = PioneerLocalOnlyPolicy.rules().first()
        val eolComment = "-A ${firstRule.chain} ${firstRule.match} -m comment --comment $tag-local-${firstRule.id}\n[exit=0]"
        assertTrue(PioneerLocalOnlyPolicy.taggedRulePresent(eolComment, firstRule, tag))
        val prefixCollision = "-A ${firstRule.chain} ${firstRule.match} -m comment --comment $tag-local-${firstRule.id}-ready -j REJECT\n[exit=0]"
        assertFalse(PioneerLocalOnlyPolicy.taggedRulePresent(prefixCollision, firstRule, tag))
        val quotedCollision = "-A ${firstRule.chain} ${firstRule.match} -m comment --comment \"$tag-local-${firstRule.id}-ready\" -j REJECT\n[exit=0]"
        assertFalse(PioneerLocalOnlyPolicy.taggedRulePresent(quotedCollision, firstRule, tag))
        assertFalse(PioneerLocalOnlyPolicy.carnetRulePresent(
            "-A CARNET_IN -i bcm1 -m comment --comment $tag-CARNET_IN-extra -j ACCEPT\n[exit=0]", "CARNET_IN", "bcm1", tag,
        ))
    }
}
