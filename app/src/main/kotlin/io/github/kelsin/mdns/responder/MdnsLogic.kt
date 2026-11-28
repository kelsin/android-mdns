package io.github.kelsin.mdns.responder

import io.github.kelsin.mdns.dns.DnsClass
import io.github.kelsin.mdns.dns.DnsFlags
import io.github.kelsin.mdns.dns.DnsMessage
import io.github.kelsin.mdns.dns.DnsQuestion
import io.github.kelsin.mdns.dns.DnsRecord
import io.github.kelsin.mdns.dns.DnsType

/** A response to send, and whether it goes back to the querier (unicast) or to the multicast group. */
data class Reply(val message: DnsMessage, val unicast: Boolean)

/** The RFC 6762 decisions, with no sockets or clocks, so they can be unit tested with fixed packets. */
object MdnsLogic {
    const val MDNS_PORT = 5353

    /** RFC 6762 section 10: 120 seconds for records that carry a host name. */
    const val HOST_TTL = 120L

    /** RFC 6762 section 6.7: legacy unicast answers carry a TTL of at most 10 seconds. */
    const val LEGACY_TTL = 10L

    private const val RESPONSE_FLAGS = DnsFlags.RESPONSE or DnsFlags.AUTHORITATIVE

    /**
     * The answer to [query] for [host], or null when the query isn't about us or the querier already knows everything.
     * A query from a port other than 5353 is a legacy unicast query (section 6.7, e.g. `dig -p 5353 @224.0.0.251`): it
     * gets a unicast reply that echoes the ID and questions, with no cache-flush bits and short TTLs.
     */
    fun answer(query: DnsMessage, host: MdnsHost, sourcePort: Int): Reply? {
        if (query.isResponse || query.opcode != 0) return null
        val records = host.addressRecords()
        val nsec = host.nsec()
        val matched = mutableListOf<DnsQuestion>()
        val answers = mutableListOf<DnsRecord>()
        for (q in query.questions) {
            if (!q.name.equals(host.name, ignoreCase = true)) continue
            if (q.qclass != DnsClass.IN && q.qclass != DnsClass.ANY) continue
            matched += q
            val hits = if (q.type == DnsType.ANY) records else records.filter { it.type == q.type }
            // We own the name, so for a type we don't have (AAAA with IPv6 off, HINFO, ...) we say so with NSEC.
            for (r in hits.ifEmpty { listOf(nsec) }) {
                if (answers.none { it.sameRecord(r) }) answers += r
            }
        }
        if (matched.isEmpty()) return null

        // Known-answer suppression (section 7.1): skip records the querier holds with at least half our TTL left.
        val fresh = answers.filterNot { a -> query.answers.any { k -> k.sameRecord(a) && k.ttl >= a.ttl / 2 } }
        if (fresh.isEmpty()) return null
        // Section 6.2: send our other address records (and the NSEC) as additionals so one query fills the cache.
        val additionals = (records + nsec).filter { r -> fresh.none { it.sameRecord(r) } }

        val legacy = sourcePort != MDNS_PORT
        if (!legacy) return Reply(DnsMessage(flags = RESPONSE_FLAGS, answers = fresh, additionals = additionals), unicast = false)
        fun legacyRecord(r: DnsRecord) = r.copy(ttl = minOf(r.ttl, LEGACY_TTL), cacheFlush = false)
        return Reply(
            DnsMessage(
                id = query.id,
                flags = RESPONSE_FLAGS,
                questions = matched.map { it.copy(unicastResponse = false) },
                answers = fresh.map(::legacyRecord),
                additionals = additionals.map(::legacyRecord),
            ),
            unicast = true,
        )
    }

    /** Section 8.1 probe: an ANY question for the name, asking for unicast replies, with our records as authority. */
    fun probe(host: MdnsHost): DnsMessage = DnsMessage(
        questions = listOf(DnsQuestion(host.name, DnsType.ANY, DnsClass.IN, unicastResponse = true)),
        authorities = host.addressRecords(cacheFlush = false),
    )

    /** Section 8.3 announcement: our records with the cache-flush bit, so caches drop any old addresses for the name. */
    fun announcement(host: MdnsHost): DnsMessage =
        DnsMessage(flags = RESPONSE_FLAGS, answers = host.addressRecords(), additionals = listOf(host.nsec()))

    /** Section 10.1 goodbye: our records with TTL 0, sent when we stop. */
    fun goodbye(host: MdnsHost): DnsMessage =
        DnsMessage(flags = RESPONSE_FLAGS, answers = host.addressRecords(ttl = 0))

    /**
     * True when [message] shows another host using our name (sections 8.1 and 9): a response carrying an address record
     * for the name that isn't one of ours. Identical records aren't conflicts (a Bonjour Sleep Proxy may answer for us),
     * nor are goodbyes (TTL 0) or NSEC, whose bytes differ between implementations even for the same owner.
     */
    fun conflicts(message: DnsMessage, host: MdnsHost): Boolean {
        if (!message.isResponse) return false
        val ours = host.addressRecords()
        return (message.answers + message.additionals).any { r ->
            r.name.equals(host.name, ignoreCase = true) && r.ttl > 0 && r.type != DnsType.NSEC &&
                ours.none { it.sameRecord(r) }
        }
    }

    /**
     * Simultaneous probe tiebreaking (section 8.2). When [message] is another host's probe for our name, compares its
     * authority records with ours: negative means we lost (wait a second and probe again), positive means we won,
     * zero means it isn't a competing probe or the data is identical.
     */
    fun probeTiebreak(message: DnsMessage, host: MdnsHost): Int {
        if (message.isResponse) return 0
        if (message.questions.none { it.name.equals(host.name, ignoreCase = true) }) return 0
        val theirs = message.authorities.filter { it.name.equals(host.name, ignoreCase = true) }
        if (theirs.isEmpty()) return 0
        return compareRecordSets(host.addressRecords(cacheFlush = false), theirs)
    }

    internal fun compareRecordSets(ours: List<DnsRecord>, theirs: List<DnsRecord>): Int {
        val a = ours.sortedWith(::compareRecords)
        val b = theirs.sortedWith(::compareRecords)
        for (i in 0 until minOf(a.size, b.size)) {
            val c = compareRecords(a[i], b[i])
            if (c != 0) return c
        }
        return a.size.compareTo(b.size)
    }

    /** Section 8.2 ordering: class, then type, then RDATA as unsigned bytes. */
    internal fun compareRecords(x: DnsRecord, y: DnsRecord): Int {
        if (x.rclass != y.rclass) return x.rclass.compareTo(y.rclass)
        if (x.type != y.type) return x.type.compareTo(y.type)
        for (i in 0 until minOf(x.rdata.size, y.rdata.size)) {
            val c = (x.rdata[i].toInt() and 0xFF).compareTo(y.rdata[i].toInt() and 0xFF)
            if (c != 0) return c
        }
        return x.rdata.size.compareTo(y.rdata.size)
    }

    /** The name to try on attempt [attempt]: `nova`, then `nova-2`, `nova-3`, ... kept within one 63-byte label. */
    fun candidateLabel(base: String, attempt: Int): String {
        require(attempt >= 1)
        if (attempt == 1) return base
        val suffix = "-$attempt"
        return base.take(63 - suffix.length).trimEnd('-') + suffix
    }
}
