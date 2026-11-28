package io.github.kelsin.mdns.responder

import io.github.kelsin.mdns.dns.DnsClass
import io.github.kelsin.mdns.dns.DnsCodec
import io.github.kelsin.mdns.dns.DnsMessage
import io.github.kelsin.mdns.dns.DnsQuestion
import io.github.kelsin.mdns.dns.DnsRecord
import io.github.kelsin.mdns.dns.DnsType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

class MdnsLogicTest {
    private val v4 = InetAddress.getByName("192.168.68.50") as Inet4Address
    private val v6a = InetAddress.getByName("2001:db8::50") as Inet6Address
    private val v6b = InetAddress.getByName("fd00::50") as Inet6Address
    private val ipv4Only = MdnsHost("nova", listOf(v4), emptyList())
    private val dualStack = MdnsHost("nova", listOf(v4), listOf(v6a, v6b))

    private fun query(name: String, type: Int, known: List<DnsRecord> = emptyList()) =
        DnsMessage(questions = listOf(DnsQuestion(name, type)), answers = known)

    /** Answers after a trip through the wire format, as a querier would read them. */
    private fun answerWire(query: DnsMessage, host: MdnsHost, port: Int = 5353): Reply? =
        MdnsLogic.answer(DnsCodec.decode(DnsCodec.encode(query)), host, port)
            ?.let { it.copy(message = DnsCodec.decode(DnsCodec.encode(it.message))) }

    @Test
    fun `answers A with the WiFi address`() {
        val reply = answerWire(query("nova.local", DnsType.A), ipv4Only)!!
        assertFalse(reply.unicast)
        val m = reply.message
        assertEquals(0, m.id)
        assertEquals(0x8400, m.flags)
        assertTrue(m.questions.isEmpty())
        val a = m.answers.single()
        assertEquals("nova.local", a.name)
        assertEquals(DnsType.A, a.type)
        assertEquals(DnsClass.IN, a.rclass)
        assertTrue(a.cacheFlush)
        assertEquals(120L, a.ttl)
        assertArrayEquals(v4.address, a.rdata)
        // No AAAA to add, just the NSEC saying so.
        assertEquals(listOf(DnsType.NSEC), m.additionals.map { it.type })
    }

    @Test
    fun `answers AAAA with every IPv6 address when IPv6 is on`() {
        val m = answerWire(query("nova.local", DnsType.AAAA), dualStack)!!.message
        assertEquals(listOf(DnsType.AAAA, DnsType.AAAA), m.answers.map { it.type })
        assertEquals(listOf(v6a.address.toList(), v6b.address.toList()), m.answers.map { it.rdata.toList() })
        assertEquals(listOf(DnsType.A, DnsType.NSEC), m.additionals.map { it.type })
    }

    @Test
    fun `answers AAAA with NSEC when IPv6 is off`() {
        val m = answerWire(query("nova.local", DnsType.AAAA), ipv4Only)!!.message
        val nsec = m.answers.single()
        assertEquals(DnsType.NSEC, nsec.type)
        // Next domain name is the name itself, then window 0 with only the A bit set.
        assertArrayEquals(DnsCodec.encodeName("nova.local") + byteArrayOf(0, 1, 0x40), nsec.rdata)
        assertEquals(listOf(DnsType.A), m.additionals.map { it.type })
    }

    @Test
    fun `NSEC bitmap lists A and AAAA`() {
        assertArrayEquals(byteArrayOf(0, 4, 0x40, 0, 0, 0x08), MdnsHost.typeBitmap(listOf(DnsType.A, DnsType.AAAA)))
    }

    @Test
    fun `answers ANY with every address`() {
        val m = answerWire(query("nova.local", DnsType.ANY), dualStack)!!.message
        assertEquals(listOf(DnsType.A, DnsType.AAAA, DnsType.AAAA), m.answers.map { it.type })
        assertEquals(listOf(DnsType.NSEC), m.additionals.map { it.type })
    }

    @Test
    fun `matches the name case-insensitively`() {
        assertNotNull(answerWire(query("NOVA.Local", DnsType.A), ipv4Only))
    }

    @Test
    fun `ignores other names, responses and non-IN classes`() {
        assertNull(answerWire(query("retro.local", DnsType.A), ipv4Only))
        assertNull(answerWire(query("nova.local.example", DnsType.A), ipv4Only))
        assertNull(MdnsLogic.answer(query("nova.local", DnsType.A).copy(flags = 0x8400), ipv4Only, 5353))
        assertNull(MdnsLogic.answer(DnsMessage(questions = listOf(DnsQuestion("nova.local", DnsType.A, qclass = 3))), ipv4Only, 5353))
    }

    @Test
    fun `answers only the matching questions in a multi-question query`() {
        val q = DnsMessage(questions = listOf(DnsQuestion("retro.local", DnsType.A), DnsQuestion("nova.local", DnsType.A)))
        assertEquals(1, answerWire(q, ipv4Only)!!.message.answers.size)
    }

    @Test
    fun `legacy unicast query gets the ID, the question and short TTLs back`() {
        val q = DnsMessage(id = 0xBEEF, questions = listOf(DnsQuestion("nova.local", DnsType.A)))
        val reply = answerWire(q, ipv4Only, port = 53_123)!!
        assertTrue(reply.unicast)
        val m = reply.message
        assertEquals(0xBEEF, m.id)
        assertEquals(listOf(DnsQuestion("nova.local", DnsType.A)), m.questions)
        assertTrue((m.answers + m.additionals).all { it.ttl == 10L && !it.cacheFlush })
    }

    @Test
    fun `known answer with enough TTL suppresses the reply`() {
        val known = DnsRecord("nova.local", DnsType.A, ttl = 100, rdata = v4.address)
        assertNull(answerWire(query("nova.local", DnsType.A, listOf(known)), ipv4Only))
    }

    @Test
    fun `known answer near expiry does not suppress the reply`() {
        val known = DnsRecord("nova.local", DnsType.A, ttl = 59, rdata = v4.address)
        assertNotNull(answerWire(query("nova.local", DnsType.A, listOf(known)), ipv4Only))
    }

    @Test
    fun `known answer for an old address does not suppress the reply`() {
        val stale = DnsRecord("nova.local", DnsType.A, ttl = 120, rdata = byteArrayOf(10, 0, 0, 1))
        assertNotNull(answerWire(query("nova.local", DnsType.A, listOf(stale)), ipv4Only))
    }

    @Test
    fun `probe asks ANY with QU and carries our records as authority`() {
        val probe = MdnsLogic.probe(dualStack)
        assertFalse(probe.isResponse)
        assertEquals(listOf(DnsQuestion("nova.local", DnsType.ANY, DnsClass.IN, unicastResponse = true)), probe.questions)
        assertEquals(3, probe.authorities.size)
        assertTrue(probe.authorities.none { it.cacheFlush })
    }

    @Test
    fun `announcement and goodbye`() {
        val announce = MdnsLogic.announcement(dualStack)
        assertTrue(announce.isResponse)
        assertTrue(announce.answers.all { it.cacheFlush && it.ttl == 120L })
        assertTrue(MdnsLogic.goodbye(dualStack).answers.all { it.ttl == 0L })
    }

    private fun response(vararg records: DnsRecord) = DnsMessage(flags = 0x8400, answers = records.toList())

    @Test
    fun `another host's address for our name is a conflict`() {
        val theirs = DnsRecord("Nova.local", DnsType.A, cacheFlush = true, ttl = 120, rdata = byteArrayOf(192.toByte(), 168.toByte(), 68, 77))
        assertTrue(MdnsLogic.conflicts(response(theirs), ipv4Only))
    }

    @Test
    fun `our own records, goodbyes, NSEC, other names and queries are not conflicts`() {
        val same = DnsRecord("nova.local", DnsType.A, ttl = 120, rdata = v4.address)
        val bye = DnsRecord("nova.local", DnsType.A, ttl = 0, rdata = byteArrayOf(10, 0, 0, 9))
        val nsec = DnsRecord("nova.local", DnsType.NSEC, ttl = 120, rdata = byteArrayOf(1, 2, 3))
        val other = DnsRecord("retro.local", DnsType.A, ttl = 120, rdata = byteArrayOf(10, 0, 0, 9))
        assertFalse(MdnsLogic.conflicts(response(same, bye, nsec, other), ipv4Only))
        val query = DnsMessage(authorities = listOf(DnsRecord("nova.local", DnsType.A, ttl = 120, rdata = byteArrayOf(10, 0, 0, 9))))
        assertFalse(MdnsLogic.conflicts(query, ipv4Only))
    }

    private fun probeFrom(address: ByteArray) = MdnsLogic.probe(MdnsHost("nova", listOf(InetAddress.getByAddress(address) as Inet4Address), emptyList()))

    @Test
    fun `simultaneous probe tiebreak compares the data`() {
        // Ours is 192.168.68.50.
        assertTrue(MdnsLogic.probeTiebreak(probeFrom(byteArrayOf(192.toByte(), 168.toByte(), 68, 51)), ipv4Only) < 0)
        assertTrue(MdnsLogic.probeTiebreak(probeFrom(byteArrayOf(192.toByte(), 168.toByte(), 68, 49)), ipv4Only) > 0)
        assertEquals(0, MdnsLogic.probeTiebreak(MdnsLogic.probe(ipv4Only), ipv4Only))
        assertEquals(0, MdnsLogic.probeTiebreak(MdnsLogic.probe(MdnsHost("retro", listOf(v4), emptyList())), ipv4Only))
    }

    @Test
    fun `tiebreak treats the longer record set as later`() {
        val ours = dualStack.addressRecords(cacheFlush = false)
        assertTrue(MdnsLogic.compareRecordSets(ours, ours.take(1)) > 0)
        assertTrue(MdnsLogic.compareRecordSets(ours.take(1), ours) < 0)
    }

    @Test
    fun `candidate names add a numeric suffix within one label`() {
        assertEquals("nova", MdnsLogic.candidateLabel("nova", 1))
        assertEquals("nova-2", MdnsLogic.candidateLabel("nova", 2))
        assertEquals("rp-5-3", MdnsLogic.candidateLabel("rp-5", 3))
        val long = "a".repeat(63)
        assertEquals("a".repeat(61) + "-2", MdnsLogic.candidateLabel(long, 2))
    }
}
