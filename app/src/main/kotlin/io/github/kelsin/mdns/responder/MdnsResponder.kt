package io.github.kelsin.mdns.responder

import io.github.kelsin.mdns.dns.DnsCodec
import io.github.kelsin.mdns.dns.DnsFormatException
import io.github.kelsin.mdns.dns.DnsMessage
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Publishes `<label>.local` on one network interface: probes for the name, announces it, answers queries and defends
 * it (RFC 6762 sections 6 to 10). Uses only java.net, so it runs on a desktop JVM as well as on Android.
 *
 * All state lives on one executor thread; a second thread only blocks in receive() and hands packets over.
 */
class MdnsResponder(
    private val networkInterface: NetworkInterface,
    private val baseLabel: String,
    ipv4: List<Inet4Address>,
    ipv6: List<Inet6Address>,
    private val listener: Listener,
    /** Lets Android bind the socket to the WiFi Network so a VPN or mobile data can't capture it. */
    private val configureSocket: (MulticastSocket) -> Unit = {},
) {
    enum class State { STARTING, PROBING, ANNOUNCED, STOPPED, FAILED }

    interface Listener {
        fun onStateChanged(state: State, label: String)
        fun onError(message: String, error: Throwable?)
    }

    private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "mdns-responder").apply { isDaemon = true } }
    private val scheduled = mutableListOf<ScheduledFuture<*>>()
    private val recentConflicts = ArrayDeque<Long>()
    private var socket: MulticastSocket? = null
    private var ipv6Joined = false
    private var attempt = 1
    private var host = MdnsHost(baseLabel, ipv4, ipv6)
    private var state = State.STARTING

    fun start() = post {
        try {
            socket = openSocket()
        } catch (e: IOException) {
            setState(State.FAILED)
            listener.onError("Couldn't listen on UDP ${MdnsLogic.MDNS_PORT}: ${e.message}", e)
            return@post
        }
        Thread(::receiveLoop, "mdns-receive").apply { isDaemon = true }.start()
        startProbing(Random.nextLong(0, PROBE_INTERVAL_MS))
    }

    /** New addresses on the same interface: no new probe is needed (section 8.4), just announce the new records. */
    fun updateAddresses(ipv4: List<Inet4Address>, ipv6: List<Inet6Address>) = post {
        if (ipv4 == host.ipv4 && ipv6 == host.ipv6) return@post
        host = host.copy(ipv4 = ipv4, ipv6 = ipv6)
        if (state == State.ANNOUNCED) scheduleAnnouncements(0)
    }

    /** Sends goodbyes if the name was announced, closes the socket and waits briefly for the thread to finish. */
    fun stop() {
        post {
            cancelScheduled()
            if (state == State.ANNOUNCED) sendToGroups(MdnsLogic.goodbye(host))
            socket?.close()
            socket = null
            setState(State.STOPPED)
        }
        executor.shutdown()
        executor.awaitTermination(2, TimeUnit.SECONDS)
    }

    private fun post(block: () -> Unit) {
        try {
            executor.execute { guarded(block) }
        } catch (_: RejectedExecutionException) {
            // Stopped.
        }
    }

    /** A scheduled executor swallows exceptions into futures nobody reads, so report them here instead. */
    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            listener.onError("mDNS responder error: $e", e)
        }
    }

    private fun openSocket(): MulticastSocket {
        val s = MulticastSocket(null as SocketAddress?)
        try {
            // Other mDNS stacks (Android's own NSD, for one) may hold 5353 too; with SO_REUSEADDR every socket gets
            // a copy of each multicast packet.
            s.reuseAddress = true
            s.bind(InetSocketAddress(MdnsLogic.MDNS_PORT))
            configureSocket(s)
            s.networkInterface = networkInterface
            s.timeToLive = 255 // Section 11: mDNS packets go out with TTL / hop limit 255.
            @Suppress("DEPRECATION")
            s.loopbackMode = true // true *disables* loopback, so we never read our own packets back.
            var ipv4Joined = false
            try {
                s.joinGroup(InetSocketAddress(GROUP_V4, MdnsLogic.MDNS_PORT), networkInterface)
                ipv4Joined = true
            } catch (e: IOException) {
                listener.onError("Couldn't join $GROUP_V4: ${e.message}", e)
            }
            ipv6Joined = try {
                s.joinGroup(InetSocketAddress(GROUP_V6, MdnsLogic.MDNS_PORT), networkInterface)
                true
            } catch (_: IOException) {
                false // No IPv6 on this interface: answer over IPv4 only.
            } catch (_: IllegalArgumentException) {
                false // An IPv4-only socket (IPv6 disabled in the kernel).
            }
            if (!ipv4Joined && !ipv6Joined) throw IOException("couldn't join either mDNS multicast group")
            return s
        } catch (e: IOException) {
            s.close()
            throw e
        }
    }

    private fun receiveLoop() {
        val s = socket ?: return
        val buffer = ByteArray(9000)
        while (!s.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                s.receive(packet)
            } catch (_: IOException) {
                break // Closed by stop().
            }
            val data = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            val source = packet.address
            val port = packet.port
            post { handle(data, source, port) }
        }
    }

    private fun handle(data: ByteArray, source: InetAddress, port: Int) {
        val message = try {
            DnsCodec.decode(data)
        } catch (_: DnsFormatException) {
            return
        }
        when (state) {
            State.PROBING -> when {
                MdnsLogic.conflicts(message, host) -> onConflict()
                // Section 8.2: we lost a simultaneous probe; the winner may still give the name up, so retry it in 1s.
                MdnsLogic.probeTiebreak(message, host) < 0 -> startProbing(TIEBREAK_DELAY_MS)
            }
            State.ANNOUNCED -> {
                if (MdnsLogic.conflicts(message, host)) {
                    // Section 9: someone else answers for our name; probe again, which renames us if they keep it.
                    startProbing(0)
                    return
                }
                val reply = MdnsLogic.answer(message, host, port) ?: return
                val destination = if (reply.unicast) InetSocketAddress(source, port) else groupFor(source)
                send(reply.message, destination)
            }
            else -> Unit
        }
    }

    private fun onConflict() {
        val now = System.currentTimeMillis()
        recentConflicts.addLast(now)
        while (recentConflicts.isNotEmpty() && now - recentConflicts.first() > CONFLICT_WINDOW_MS) recentConflicts.removeFirst()
        attempt++
        host = host.copy(label = MdnsLogic.candidateLabel(baseLabel, attempt))
        // Section 8.1: after 15 conflicts in 10 seconds, wait 5 seconds between attempts.
        startProbing(if (recentConflicts.size >= 15) 5_000 else 0)
    }

    private fun startProbing(delayMs: Long) {
        cancelScheduled()
        setState(State.PROBING)
        for (i in 0 until PROBE_COUNT) schedule(delayMs + i * PROBE_INTERVAL_MS) { sendToGroups(MdnsLogic.probe(host)) }
        schedule(delayMs + PROBE_COUNT * PROBE_INTERVAL_MS) {
            setState(State.ANNOUNCED)
            scheduleAnnouncements(0)
        }
    }

    /** Section 8.3: at least two announcements, one second apart. Called on the executor. */
    private fun scheduleAnnouncements(delayMs: Long) {
        for (i in 0 until ANNOUNCE_COUNT) schedule(delayMs + i * ANNOUNCE_INTERVAL_MS) { sendToGroups(MdnsLogic.announcement(host)) }
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        scheduled.removeAll { it.isDone }
        scheduled += executor.schedule({ guarded(block) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun cancelScheduled() {
        scheduled.forEach { it.cancel(false) }
        scheduled.clear()
    }

    private fun setState(newState: State) {
        state = newState
        listener.onStateChanged(newState, host.label)
    }

    private fun groupFor(source: InetAddress): SocketAddress =
        InetSocketAddress(if (source is Inet6Address) GROUP_V6 else GROUP_V4, MdnsLogic.MDNS_PORT)

    private fun sendToGroups(message: DnsMessage) {
        send(message, InetSocketAddress(GROUP_V4, MdnsLogic.MDNS_PORT))
        if (ipv6Joined) send(message, InetSocketAddress(GROUP_V6, MdnsLogic.MDNS_PORT))
    }

    private fun send(message: DnsMessage, destination: SocketAddress) {
        val s = socket ?: return
        val bytes = DnsCodec.encode(message)
        try {
            s.send(DatagramPacket(bytes, bytes.size, destination))
        } catch (e: IOException) {
            listener.onError("Couldn't send to $destination: ${e.message}", e)
        }
    }

    companion object {
        val GROUP_V4: InetAddress = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))
        val GROUP_V6: InetAddress = InetAddress.getByAddress(
            byteArrayOf(0xff.toByte(), 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xfb.toByte()),
        )
        private const val PROBE_COUNT = 3
        private const val PROBE_INTERVAL_MS = 250L
        private const val ANNOUNCE_COUNT = 2
        private const val ANNOUNCE_INTERVAL_MS = 1_000L
        private const val TIEBREAK_DELAY_MS = 1_000L
        private const val CONFLICT_WINDOW_MS = 10_000L
    }
}
