package io.github.kelsin.mdns.responder

import io.github.kelsin.mdns.dns.DnsClass
import io.github.kelsin.mdns.dns.DnsCodec
import io.github.kelsin.mdns.dns.DnsRecord
import io.github.kelsin.mdns.dns.DnsType
import java.net.Inet4Address
import java.net.Inet6Address

/** The records this device owns: `<label>.local` with its A and AAAA addresses. */
data class MdnsHost(
    val label: String,
    val ipv4: List<Inet4Address>,
    val ipv6: List<Inet6Address>,
) {
    val name: String get() = "$label.local"

    val hasAddresses: Boolean get() = ipv4.isNotEmpty() || ipv6.isNotEmpty()

    fun addressRecords(ttl: Long = MdnsLogic.HOST_TTL, cacheFlush: Boolean = true): List<DnsRecord> =
        ipv4.map { DnsRecord(name, DnsType.A, DnsClass.IN, cacheFlush, ttl, it.address) } +
            ipv6.map { DnsRecord(name, DnsType.AAAA, DnsClass.IN, cacheFlush, ttl, it.address) }

    /**
     * NSEC asserting which address types exist for the name (RFC 6762 section 6.1), so a querier asking for AAAA on an
     * IPv4-only device gets a fast "no" instead of waiting for a timeout.
     */
    fun nsec(ttl: Long = MdnsLogic.HOST_TTL, cacheFlush: Boolean = true): DnsRecord {
        val types = buildList {
            if (ipv4.isNotEmpty()) add(DnsType.A)
            if (ipv6.isNotEmpty()) add(DnsType.AAAA)
        }
        return DnsRecord(name, DnsType.NSEC, DnsClass.IN, cacheFlush, ttl, DnsCodec.encodeName(name) + typeBitmap(types))
    }

    companion object {
        /** RFC 4034 section 4.1.2 type bitmap; only window 0 (types below 256) is needed here. */
        fun typeBitmap(types: List<Int>): ByteArray {
            if (types.isEmpty()) return ByteArray(0)
            require(types.all { it in 1..255 })
            val bitmap = ByteArray(types.max() / 8 + 1)
            for (t in types) {
                bitmap[t / 8] = (bitmap[t / 8].toInt() or (0x80 ushr (t % 8))).toByte()
            }
            return byteArrayOf(0, bitmap.size.toByte()) + bitmap
        }
    }
}
