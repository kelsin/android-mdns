package io.github.kelsin.mdns.dns

import java.io.ByteArrayOutputStream

/**
 * DNS wire format (RFC 1035 section 4) for the mDNS subset this app needs. Decoding follows name compression pointers
 * with loop and bounds checks; encoding never compresses, which is always valid and keeps our small packets simple.
 */
object DnsCodec {
    private const val HEADER_SIZE = 12
    private const val MAX_NAME_LENGTH = 255
    private const val MAX_LABEL_LENGTH = 63
    private const val MAX_POINTER_JUMPS = 64
    private const val CLASS_MASK = 0x7FFF
    private const val TOP_BIT = 0x8000

    fun decode(data: ByteArray, length: Int = data.size): DnsMessage {
        if (length > data.size) throw DnsFormatException("length $length beyond buffer ${data.size}")
        val reader = Reader(data, length)
        if (length < HEADER_SIZE) throw DnsFormatException("packet shorter than a DNS header")
        val id = reader.u16()
        val flags = reader.u16()
        val qdCount = reader.u16()
        val anCount = reader.u16()
        val nsCount = reader.u16()
        val arCount = reader.u16()
        // Each question takes at least 5 bytes and each record at least 11: reject counts the packet can't hold.
        if (qdCount * 5L + (anCount + nsCount + arCount) * 11L > length - HEADER_SIZE) {
            throw DnsFormatException("section counts exceed packet length")
        }
        val questions = List(qdCount) {
            val name = reader.name()
            val type = reader.u16()
            val qclass = reader.u16()
            DnsQuestion(name, type, qclass and CLASS_MASK, qclass and TOP_BIT != 0)
        }
        val answers = List(anCount) { reader.record() }
        val authorities = List(nsCount) { reader.record() }
        val additionals = List(arCount) { reader.record() }
        return DnsMessage(id, flags, questions, answers, authorities, additionals)
    }

    fun encode(message: DnsMessage): ByteArray {
        val out = ByteArrayOutputStream(512)
        out.u16(message.id)
        out.u16(message.flags)
        out.u16(message.questions.size)
        out.u16(message.answers.size)
        out.u16(message.authorities.size)
        out.u16(message.additionals.size)
        for (q in message.questions) {
            out.name(q.name)
            out.u16(q.type)
            out.u16((q.qclass and CLASS_MASK) or (if (q.unicastResponse) TOP_BIT else 0))
        }
        for (r in message.answers + message.authorities + message.additionals) {
            out.name(r.name)
            out.u16(r.type)
            out.u16((r.rclass and CLASS_MASK) or (if (r.cacheFlush) TOP_BIT else 0))
            out.u32(r.ttl)
            out.u16(r.rdata.size)
            out.write(r.rdata)
        }
        return out.toByteArray()
    }

    /** A name in uncompressed wire format, for building RDATA such as NSEC's next domain name. */
    fun encodeName(name: String): ByteArray = ByteArrayOutputStream().apply { name(name) }.toByteArray()

    private fun ByteArrayOutputStream.u16(value: Int) {
        write((value shr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.u32(value: Long) {
        require(value in 0..0xFFFFFFFFL) { "TTL out of range: $value" }
        u16(((value shr 16) and 0xFFFF).toInt())
        u16((value and 0xFFFF).toInt())
    }

    private fun ByteArrayOutputStream.name(name: String) {
        val labels = name.trimEnd('.').split('.').filter { it.isNotEmpty() }
        var total = 1
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_LABEL_LENGTH) { "label longer than $MAX_LABEL_LENGTH bytes: $label" }
            total += bytes.size + 1
            write(bytes.size)
            write(bytes)
        }
        require(total <= MAX_NAME_LENGTH) { "name longer than $MAX_NAME_LENGTH bytes: $name" }
        write(0)
    }

    private class Reader(private val data: ByteArray, private val limit: Int) {
        var pos = 0

        private fun need(count: Int, at: Int = pos) {
            if (at < 0 || at + count > limit) throw DnsFormatException("truncated packet at offset $at")
        }

        fun u8(at: Int = pos): Int {
            need(1, at)
            return data[at].toInt() and 0xFF
        }

        fun u16(): Int {
            need(2)
            val value = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2
            return value
        }

        fun u32(): Long {
            val high = u16().toLong()
            return (high shl 16) or u16().toLong()
        }

        fun bytes(count: Int): ByteArray {
            need(count)
            val out = data.copyOfRange(pos, pos + count)
            pos += count
            return out
        }

        fun record(): DnsRecord {
            val name = name()
            val type = u16()
            val rclass = u16()
            val ttl = u32()
            val length = u16()
            val rdata = bytes(length)
            return DnsRecord(name, type, rclass and CLASS_MASK, rclass and TOP_BIT != 0, ttl, rdata)
        }

        /** Reads a possibly compressed name at [pos] and leaves [pos] after it (after the first pointer, if any). */
        fun name(): String {
            val labels = mutableListOf<String>()
            var cursor = pos
            var jumps = 0
            var endOfName = -1
            var length = 1
            while (true) {
                val len = u8(cursor)
                when (len and 0xC0) {
                    0x00 -> {
                        if (len == 0) {
                            if (endOfName < 0) endOfName = cursor + 1
                            break
                        }
                        need(len + 1, cursor)
                        length += len + 1
                        if (length > MAX_NAME_LENGTH) throw DnsFormatException("name longer than $MAX_NAME_LENGTH bytes")
                        labels += String(data, cursor + 1, len, Charsets.UTF_8)
                        cursor += len + 1
                    }
                    0xC0 -> {
                        val target = ((len and 0x3F) shl 8) or u8(cursor + 1)
                        if (endOfName < 0) endOfName = cursor + 2
                        // Pointers must point backwards; that alone rules out loops, the jump cap is a second guard.
                        if (target >= cursor || ++jumps > MAX_POINTER_JUMPS) {
                            throw DnsFormatException("bad compression pointer at offset $cursor")
                        }
                        cursor = target
                    }
                    else -> throw DnsFormatException("unsupported label type at offset $cursor")
                }
            }
            pos = endOfName
            return labels.joinToString(".")
        }
    }
}
