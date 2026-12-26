package com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless

/** Interface-scoped isolation. This blocks Internet sharing; iPhone cellular selection is unverified. */
internal object PioneerLocalOnlyPolicy {
    const val DISABLE_FILE = "pioneer-wireless-local-only.disabled"

    fun enabled(created: Boolean, disabled: Boolean) = created && !disabled

    data class Rule(val binary: String, val chain: String, val match: String, val target: String, val id: String) {
        fun command(operation: String, tag: String): String {
            require(operation in listOf("-C", "-I", "-D"))
            require(tag.matches(Regex("diplay-ap-[0-9]+-[0-9a-f]{32}")))
            val position = if(operation=="-I") " 1" else ""
            return "$binary -w -t filter $operation $chain$position $match -m comment --comment $tag-local-$id -j $target"
        }

        fun restoreInsertLine(tag: String): String {
            command("-I", tag)
            return "-I $chain 1 $match -m comment --comment $tag-local-$id -j $target"
        }
    }

    data class AddressRouteAndFilterSnapshot(
        val addressOutput: String,
        val routeOutput: String,
        val filterTables: Map<String, String>,
    )

    fun splitAddressRouteAndFilterTables(reply: String, binaries: List<String>): AddressRouteAndFilterSnapshot {
        check(reply.endsWith("[exit=0]") && !reply.contains("[OUTPUT_TRUNCATED]")) {
            "AP address/route/filter snapshot failed"
        }
        val body = reply.removeSuffix("[exit=0]")
        val addrMarker = "__DIPLAY_AP_ADDR__\n"
        val routeMarker = "__DIPLAY_AP_ROUTE__\n"
        val firstFilterMarker = "__DIPLAY_FILTER_TABLE_0__\n"
        val addrStart = body.indexOf(addrMarker)
        val routeStart = body.indexOf(routeMarker)
        val filterStart = body.indexOf(firstFilterMarker)
        check(addrStart >= 0 && body.indexOf(addrMarker, addrStart + addrMarker.length) < 0) {
            "AP address marker missing or duplicated"
        }
        check(routeStart >= 0 && body.indexOf(routeMarker, routeStart + routeMarker.length) < 0) {
            "AP route marker missing or duplicated"
        }
        check(filterStart >= 0 && body.indexOf(firstFilterMarker, filterStart + firstFilterMarker.length) < 0) {
            "AP filter table marker missing or duplicated"
        }
        check(addrStart < routeStart && routeStart < filterStart) {
            "AP address/route/filter markers out of order"
        }
        val addressOutput = body.substring(addrStart + addrMarker.length, routeStart).trim()
        val routeOutput = body.substring(routeStart + routeMarker.length, filterStart).trim()
        val filterSection = body.substring(filterStart) + "[exit=0]"
        return AddressRouteAndFilterSnapshot(
            addressOutput = addressOutput,
            routeOutput = routeOutput,
            filterTables = splitFilterTables(filterSection, binaries),
        )
    }

    fun splitFilterTables(reply: String, binaries: List<String>): Map<String, String> {
        check(reply.endsWith("[exit=0]") && !reply.contains("[OUTPUT_TRUNCATED]")) { "AP filter table snapshot failed" }
        val body = reply.removeSuffix("[exit=0]")
        return binaries.mapIndexed { index, binary ->
            val marker = "__DIPLAY_FILTER_TABLE_${index}__\n"
            val begin = body.indexOf(marker)
            check(begin >= 0 && body.indexOf(marker, begin + marker.length) < 0) { "AP filter table identity missing" }
            val end = if (index + 1 < binaries.size) body.indexOf("__DIPLAY_FILTER_TABLE_${index + 1}__\n", begin + marker.length) else body.length
            check(end >= begin + marker.length) { "AP filter table snapshot incomplete" }
            val section = body.substring(begin + marker.length, end).trim()
            val lines = section.lineSequence()
            check(
                lines.any { it.startsWith("-P INPUT ") } &&
                    lines.any { it.startsWith("-P FORWARD ") } &&
                    lines.any { it.startsWith("-P OUTPUT ") }
            ) { "AP filter table policy lines missing" }
            binary to (section + "\n[exit=0]")
        }.toMap()
    }

    fun extractChain(tableListing: String, chain: String): String {
        check(tableListing.endsWith("[exit=0]") && !tableListing.contains("[OUTPUT_TRUNCATED]")) {
            "AP filter table listing failed"
        }
        val lines = tableListing.removeSuffix("[exit=0]").lineSequence().filter { line ->
            line.startsWith("-P $chain ") || line == "-N $chain" || line.startsWith("-N $chain ") || line.startsWith("-A $chain ")
        }.toList()
        check(lines.isNotEmpty()) { "AP filter chain missing: $chain" }
        return lines.joinToString("\n") + "\n[exit=0]"
    }

    fun carnetRulePresent(tableListing: String, chain: String, iface: String, tag: String): Boolean {
        val listing = extractChain(tableListing, chain)
        val direction = if (chain == "CARNET_IN") " -i $iface " else " -o $iface "
        val comment = Regex("--comment \"?" + Regex.escape("$tag-$chain") + "\"?(?:\\s|$)")
        return listing.lineSequence().any { line ->
            line.startsWith("-A $chain ") &&
                line.contains(direction) &&
                comment.containsMatchIn(line) &&
                line.contains(" -j ACCEPT")
        }
    }

    fun taggedRulePresent(listing: String, rule: Rule, tag: String): Boolean {
        rule.command("-C",tag) // Validate the tag before matching it against kernel output.
        check(listing.endsWith("[exit=0]") && !listing.contains("[OUTPUT_TRUNCATED]")) {
            "AP local-only rule listing failed; recovery record must be retained"
        }
        val comment=Regex("--comment \"?"+Regex.escape("$tag-local-${rule.id}")+"\"?(?:\\s|$)")
        return listing.lineSequence().any { it.startsWith("-A ${rule.chain} ") && comment.containsMatchIn(it) }
    }

    fun splitChainListings(reply: String, keys: List<Pair<String,String>>): Map<Pair<String,String>,String> {
        check(reply.endsWith("[exit=0]") && !reply.contains("[OUTPUT_TRUNCATED]")) { "AP rule snapshot failed" }
        val body=reply.removeSuffix("[exit=0]")
        return keys.mapIndexed { index,key ->
            val marker="__DIPLAY_AP_CHAIN_${index}__\n"
            val begin=body.indexOf(marker)
            check(begin>=0 && body.indexOf(marker,begin+marker.length)<0) { "AP rule snapshot identity missing" }
            val end=if(index+1<keys.size) body.indexOf("__DIPLAY_AP_CHAIN_${index+1}__\n",begin+marker.length) else body.length
            check(end>=begin+marker.length) { "AP rule snapshot incomplete" }
            val section=body.substring(begin+marker.length,end).trim()
            check(section.lineSequence().any { it.startsWith("-P ${key.second} ") || it.startsWith("-A ${key.second} ") }) { "AP rule chain identity missing" }
            key to (section+"\n[exit=0]")
        }.toMap()
    }

    /** Reuse only when no OEM jump/ACCEPT can precede our complete isolation block. */
    fun initialRulesAtFront(snapshot: Map<Pair<String,String>,String>, tag: String): Boolean =
        rules().groupBy { it.binary to it.chain }.all { (key, expected) ->
            val listing=snapshot.getValue(key)
            check(listing.endsWith("[exit=0]") && !listing.contains("[OUTPUT_TRUNCATED]")) { "AP rule snapshot failed" }
            val front=listing.lineSequence().filter { it.startsWith("-A ${key.second} ") }
                .take(expected.size).toList()
            front.size==expected.size && expected.asReversed().zip(front).all { (rule,line) ->
                taggedRulePresent(line+"\n[exit=0]",rule,tag)
            }
        }

    fun rules(): List<Rule> = buildList {
        for((family,binary) in listOf("4" to "/system/bin/iptables", "6" to "/system/bin/ip6tables")) {
            add(Rule(binary,"FORWARD","-i bcm1","REJECT",family+"-from"))
            add(Rule(binary,"FORWARD","-o bcm1","REJECT",family+"-to"))
            // DNS proxying is INPUT/OUTPUT, so FORWARD rules alone do not stop it.
            // DHCP 67/68, mDNS 5353, AirPlay and all other local services remain untouched.
            add(Rule(binary,"INPUT","-i bcm1 -p udp --dport 53","REJECT",family+"-dns-udp"))
            add(Rule(binary,"INPUT","-i bcm1 -p tcp --dport 53","REJECT --reject-with tcp-reset",family+"-dns-tcp"))
        }
        // Preserve link-local IPv6, RS and neighbor discovery; suppress upstream RA/RDNSS.
        add(Rule("/system/bin/ip6tables","OUTPUT","-o bcm1 -p ipv6-icmp --icmpv6-type 134","DROP","6-ra"))
    }
}
