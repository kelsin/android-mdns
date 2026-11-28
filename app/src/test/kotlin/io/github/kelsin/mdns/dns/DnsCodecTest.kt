package io.github.kelsin.mdns.dns

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsCodecTest {
    private fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `encodes an A response byte for byte`() {
        val message = DnsMessage(
            flags = 0x8400,
            answers = listOf(DnsRecord("nova.local", DnsType.A, DnsClass.IN, cacheFlush = true, ttl = 120, rdata = byteArrayOf(192.toByte(), 168.toByte(), 68, 50))),
        )
        val expected = hex(
            "0000 8400 0000 0001 0000 0000" + // header: id 0, QR|AA, one answer
                "04 6e6f7661 05 6c6f63616c 00" + // nova.local
                "0001 8001 00000078 0004 c0a84432", // A, IN|cache-flush, TTL 120, 192.168.68.50
        )
        assertArrayEquals(expected, DnsCodec.encode(message))
    }

    @Test
    fun `round trips every section`() {
        val message = DnsMessage(
            id = 0x1234,
            flags = 0x8400,
            questions = listOf(DnsQuestion("nova.local", DnsType.AAAA, DnsClass.IN, unicastResponse = true)),
            answers = listOf(DnsRecord("nova.local", DnsType.A, cacheFlush = true, ttl = 120, rdata = byteArrayOf(10, 0, 0, 7))),
            authorities = listOf(DnsRecord("nova.local", DnsType.A, ttl = 120, rdata = byteArrayOf(10, 0, 0, 7))),
            additionals = listOf(DnsRecord("nova.local", DnsType.NSEC, cacheFlush = true, ttl = 4500, rdata = byteArrayOf(0, 1, 2))),
        )
        val decoded = DnsCodec.decode(DnsCodec.encode(message))
        assertEquals(message, decoded)
        assertTrue(decoded.isResponse)
        assertEquals(0, decoded.opcode)
    }

    @Test
    fun `decodes a query with a compressed known answer`() {
        // What macOS sends for `dns-sd -G v4 nova.local` once it has a cached answer: the question asks for a unicast
        // reply and the known answer's name is a pointer back to offset 12.
        val packet = hex(
            "0000 0000 0001 0001 0000 0000" +
                "04 6e6f7661 05 6c6f63616c 00 0001 8001" +
                "c00c 0001 0001 00000064 0004 c0a84432",
        )
        val message = DnsCodec.decode(packet)
        assertFalse(message.isResponse)
        assertEquals(listOf(DnsQuestion("nova.local", DnsType.A, DnsClass.IN, unicastResponse = true)), message.questions)
        val known = message.answers.single()
        assertEquals("nova.local", known.name)
        assertEquals(100L, known.ttl)
        assertFalse(known.cacheFlush)
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 68, 50), known.rdata)
    }

    @Test
    fun `decodes a pointer to the middle of a name`() {
        // Second question is "retro.local" written as "retro" + pointer to the "local" label at offset 17.
        val packet = hex(
            "0000 0000 0002 0000 0000 0000" +
                "04 6e6f7661 05 6c6f63616c 00 0001 0001" +
                "05 726574726f c011 001c 0001",
        )
        val names = DnsCodec.decode(packet).questions.map { it.name to it.type }
        assertEquals(listOf("nova.local" to DnsType.A, "retro.local" to DnsType.AAAA), names)
    }

    @Test
    fun `decodes mixed case names as sent`() {
        val packet = DnsCodec.encode(DnsMessage(questions = listOf(DnsQuestion("NoVa.LOCAL", DnsType.A))))
        assertEquals("NoVa.LOCAL", DnsCodec.decode(packet).questions.single().name)
    }

    @Test
    fun `honours the length argument`() {
        val packet = DnsCodec.encode(DnsMessage(questions = listOf(DnsQuestion("nova.local", DnsType.A))))
        val buffer = packet + ByteArray(100) { 0x55 }
        assertEquals("nova.local", DnsCodec.decode(buffer, packet.size).questions.single().name)
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects a packet shorter than the header`() {
        DnsCodec.decode(ByteArray(11))
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects a truncated name`() {
        DnsCodec.decode(hex("0000 0000 0001 0000 0000 0000 04 6e6f76"))
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects truncated rdata`() {
        DnsCodec.decode(hex("0000 8400 0000 0001 0000 0000 00 0001 0001 00000078 0004 c0a8"))
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects a pointer to itself`() {
        DnsCodec.decode(hex("0000 0000 0001 0000 0000 0000 c00c 0001 0001"))
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects a forward pointer`() {
        DnsCodec.decode(hex("0000 0000 0001 0000 0000 0000 c010 0001 0001 00"))
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects a pointer loop that only points backwards`() {
        // offset 12: label "a" then a pointer at 14 back to 12, which reads "a" and reaches the same pointer again.
        DnsCodec.decode(hex("0000 0000 0001 0000 0000 0000 01 61 c00c 0001 0001"))
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects counts the packet cannot hold`() {
        DnsCodec.decode(hex("0000 0000 ffff 0000 0000 0000 00 0001 0001"))
    }

    @Test(expected = DnsFormatException::class)
    fun `rejects extended label types`() {
        DnsCodec.decode(hex("0000 0000 0001 0000 0000 0000 41 00 0001 0001"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `refuses to encode a label over 63 bytes`() {
        DnsCodec.encodeName("a".repeat(64) + ".local")
    }
}
