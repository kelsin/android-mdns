package io.github.kelsin.mdns.dns

/** Resource record types this app reads or writes. */
object DnsType {
    const val A = 1
    const val PTR = 12
    const val HINFO = 13
    const val TXT = 16
    const val AAAA = 28
    const val SRV = 33
    const val NSEC = 47
    const val ANY = 255
}

object DnsClass {
    const val IN = 1
    const val ANY = 255
}

object DnsFlags {
    const val RESPONSE = 0x8000
    const val AUTHORITATIVE = 0x0400
}

class DnsFormatException(message: String) : Exception(message)

/**
 * A question. [name] is dotted with no trailing dot ("nova.local"). [unicastResponse] is the mDNS "QU" bit, the top bit
 * of the class field (RFC 6762 section 5.4).
 */
data class DnsQuestion(
    val name: String,
    val type: Int,
    val qclass: Int = DnsClass.IN,
    val unicastResponse: Boolean = false,
)

/**
 * A resource record. [cacheFlush] is the mDNS cache-flush bit, the top bit of the class field (RFC 6762 section 10.2).
 * [rdata] is kept as raw bytes: this app only builds A, AAAA and NSEC data and only compares others byte for byte.
 */
class DnsRecord(
    val name: String,
    val type: Int,
    val rclass: Int = DnsClass.IN,
    val cacheFlush: Boolean = false,
    val ttl: Long,
    val rdata: ByteArray,
) {
    /** Same name (ignoring ASCII case), type, class and data: the same record whatever its TTL and cache-flush bit. */
    fun sameRecord(other: DnsRecord): Boolean =
        name.equals(other.name, ignoreCase = true) && type == other.type && rclass == other.rclass &&
            rdata.contentEquals(other.rdata)

    fun copy(ttl: Long = this.ttl, cacheFlush: Boolean = this.cacheFlush): DnsRecord =
        DnsRecord(name, type, rclass, cacheFlush, ttl, rdata)

    override fun equals(other: Any?): Boolean =
        other is DnsRecord && sameRecord(other) && name == other.name && ttl == other.ttl && cacheFlush == other.cacheFlush

    override fun hashCode(): Int = arrayOf(name.lowercase(), type, rclass, ttl, cacheFlush, rdata.contentHashCode()).contentHashCode()

    override fun toString(): String =
        "DnsRecord($name type=$type class=$rclass${if (cacheFlush) " flush" else ""} ttl=$ttl rdata=${rdata.toHex()})"
}

data class DnsMessage(
    val id: Int = 0,
    val flags: Int = 0,
    val questions: List<DnsQuestion> = emptyList(),
    val answers: List<DnsRecord> = emptyList(),
    val authorities: List<DnsRecord> = emptyList(),
    val additionals: List<DnsRecord> = emptyList(),
) {
    val isResponse: Boolean get() = flags and DnsFlags.RESPONSE != 0
    val opcode: Int get() = (flags shr 11) and 0xF
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
