package com.ldtouch.controller.net

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class TransportMode {
    USB_TCP,
    WIFI_UDP,
    WIFI_TCP,
    HYBRID // USB TCP primary + Wi-Fi UDP hot standby (auto failover when the cable glitches)
}

data class DiscoveredServer(
    val hostName: String,
    val ip: String,
    val ldSerial: String,
    val width: Int,
    val height: Int
)

class TouchClient(
    private val onStateChanged: (connected: Boolean, label: String) -> Unit,
    private val onPingUpdated: (rttMs: Double) -> Unit,
    private val onWifiHostResolved: ((host: String) -> Unit)? = null
) {
    companion object {
        const val TCP_PORT = 27183
        const val UDP_PORT = 27184
        const val HTTP_PORT = 27185
        const val DISCOVERY_PORT = 27186
        const val PACKET_SIZE = 8

        const val OP_TOUCH_DOWN = 1
        const val OP_TOUCH_MOVE = 2
        const val OP_TOUCH_UP = 3
        const val OP_RESET_ALL = 4
        const val OP_KEY_DOWN = 5
        const val OP_KEY_UP = 6
        const val OP_PING = 7
        const val OP_PONG = 8
        const val OP_MOD_CMD = 9
        private const val WAKE_SENTINEL = -1L
        private const val MAX_BATCH = 32

        private const val USB_HOST = "127.0.0.1"
        private const val TCP_STALE_MS = 1200L   // Hybrid: no USB pong this long -> route via Wi-Fi
        private const val UDP_ALIVE_MS = 2000L   // Wi-Fi counts as alive if PC answered within this window

        fun isValidWifiHost(host: String?): Boolean {
            val h = host?.trim().orEmpty()
            if (h.isEmpty()) return false
            if (h == "127.0.0.1" || h == "localhost" || h == "0.0.0.0") return false
            return true
        }

        private fun isUsableLanIp(ip: String): Boolean =
            ip.isNotBlank() &&
                !ip.startsWith("127.") &&
                !ip.startsWith("169.254.") &&
                !ip.startsWith("192.168.56.") &&
                !ip.startsWith("192.168.99.") &&
                !ip.startsWith("25.")

        fun packPacket(op: Int, slot: Int, xNorm: Float, yNorm: Float): Long {
            val xi = (xNorm.coerceIn(0f, 1f) * 65535f + 0.5f).toInt() and 0xFFFF
            val yi = (yNorm.coerceIn(0f, 1f) * 65535f + 0.5f).toInt() and 0xFFFF
            return (op.toLong() and 0xFFL) or
                ((slot.toLong() and 0xFFL) shl 8) or
                ((xi.toLong() and 0xFFFFL) shl 16) or
                ((yi.toLong() and 0xFFFFL) shl 32)
        }

        fun packPing(seq: Int): Long {
            return (OP_PING.toLong() and 0xFFL) or
                ((seq.toLong() and 0xFFFFFFFFL) shl 16)
        }

        fun unpackToBytes(packed: Long, out: ByteArray, offset: Int = 0) {
            for (i in 0 until 8) {
                out[offset + i] = ((packed ushr (i * 8)) and 0xFFL).toByte()
            }
        }
    }

    private enum class Route { NONE, TCP, UDP }

    /** Wi-Fi host (PC LAN IP). For USB_TCP this is 127.0.0.1. */
    @Volatile var currentHost: String = USB_HOST
        private set
    @Volatile var currentMode: TransportMode = TransportMode.USB_TCP
        private set
    @Volatile var isConnected: Boolean = false
        private set

    private val running = AtomicBoolean(false)
    private val connGen = AtomicInteger(0)
    private val queue = LinkedBlockingQueue<Long>(2048)
    private val pingSeq = AtomicInteger(1)
    private val tcpWriteLock = Any()
    private val threads = mutableListOf<Thread>()

    // TCP (USB adb-reverse or Wi-Fi TCP)
    @Volatile private var tcpSocket: Socket? = null
    @Volatile private var tcpOut: OutputStream? = null
    @Volatile private var tcpConnectedMs = 0L
    @Volatile private var lastTcpPongMs = 0L
    @Volatile private var tcpPingSeq = 0
    @Volatile private var tcpPingNs = 0L

    // UDP (Wi-Fi)
    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var udpAddr: InetAddress? = null
    @Volatile private var udpStartMs = 0L
    @Volatile private var lastUdpPongMs = 0L
    @Volatile private var udpPingSeq = 0
    @Volatile private var udpPingNs = 0L
    @Volatile private var lastResolveMs = 0L

    @Volatile private var lastRoute = Route.NONE
    @Volatile private var lastPublished: Pair<Boolean, String>? = null

    private fun alive(gen: Int) = running.get() && connGen.get() == gen

    private fun usesTcp(m: TransportMode) = m != TransportMode.WIFI_UDP
    private fun usesUdp(m: TransportMode) = m == TransportMode.WIFI_UDP || m == TransportMode.HYBRID
    private fun tcpHost(m: TransportMode) = if (m == TransportMode.WIFI_TCP) currentHost else USB_HOST

    // ==================== PUBLIC API ====================

    fun connect(host: String, mode: TransportMode) {
        disconnect()
        val gen = connGen.incrementAndGet()
        currentMode = mode
        currentHost = when (mode) {
            TransportMode.USB_TCP -> USB_HOST
            else -> host.trim()
        }
        running.set(true)
        queue.clear()
        lastPublished = null
        lastUdpPongMs = 0L
        lastTcpPongMs = 0L
        lastResolveMs = 0L

        if (usesTcp(mode)) spawn("LDTouch-Tcp") { tcpLoop(gen) }
        if (usesUdp(mode)) spawn("LDTouch-Udp") { udpLoop(gen) }
        spawn("LDTouch-Sender", Thread.MAX_PRIORITY) { senderLoop(gen) }
        spawn("LDTouch-Ping") { pingLoop(gen) }
        publishState(force = true)
    }

    fun disconnect() {
        connGen.incrementAndGet()
        running.set(false)
        isConnected = false
        queue.clear()
        runCatching { tcpSocket?.close() }
        runCatching { udpSocket?.close() }
        tcpSocket = null
        tcpOut = null
        udpSocket = null
        udpAddr = null
        synchronized(threads) {
            threads.forEach { it.interrupt() }
            threads.clear()
        }
        lastPublished = Pair(false, "Disconnected")
        onStateChanged(false, "Disconnected")
    }

    private fun canSend(): Boolean =
        running.get() && (tcpOut != null || (udpSocket != null && udpAddr != null))

    fun sendTouchDown(slot: Int, nx: Float, ny: Float) {
        if (!canSend()) return
        queue.offer(packPacket(OP_TOUCH_DOWN, slot, nx, ny))
    }

    fun sendTouchMove(slot: Int, nx: Float, ny: Float) {
        if (!canSend()) return
        if (queue.size > 256) return
        queue.offer(packPacket(OP_TOUCH_MOVE, slot, nx, ny))
    }

    fun sendTouchUp(slot: Int) {
        if (!canSend()) return
        queue.offer(packPacket(OP_TOUCH_UP, slot, 0f, 0f))
    }

    fun sendResetAll() {
        if (!canSend()) return
        queue.offer(packPacket(OP_RESET_ALL, 0, 0f, 0f))
    }

    fun sendModCommand(featureId: Int, value: Int) {
        if (!canSend()) return
        val packed = (OP_MOD_CMD.toLong() and 0xFFL) or
            ((featureId.toLong() and 0xFFL) shl 8) or
            ((value.toLong() and 0xFFFFL) shl 16)
        queue.offer(packed)
    }

    // ==================== THREADS ====================

    private fun spawn(name: String, prio: Int = Thread.NORM_PRIORITY, body: () -> Unit) {
        val t = Thread({
            try { body() } catch (_: InterruptedException) { } catch (_: Exception) { }
        }, name).apply {
            priority = prio
            isDaemon = true
        }
        synchronized(threads) { threads.add(t) }
        t.start()
    }

    private fun tcpHealthy(now: Long): Boolean {
        if (tcpOut == null) return false
        val ref = maxOf(lastTcpPongMs, tcpConnectedMs)
        return now - ref < TCP_STALE_MS
    }

    private fun udpAlive(now: Long): Boolean =
        udpSocket != null && lastUdpPongMs > 0 && now - lastUdpPongMs < UDP_ALIVE_MS

    private fun chooseRoute(): Route {
        val now = System.currentTimeMillis()
        return when (currentMode) {
            TransportMode.USB_TCP, TransportMode.WIFI_TCP -> if (tcpOut != null) Route.TCP else Route.NONE
            TransportMode.WIFI_UDP -> if (udpSocket != null && udpAddr != null) Route.UDP else Route.NONE
            TransportMode.HYBRID -> when {
                tcpHealthy(now) -> Route.TCP
                udpAlive(now) -> Route.UDP
                tcpOut != null -> Route.TCP
                udpSocket != null && udpAddr != null -> Route.UDP
                else -> Route.NONE
            }
        }
    }

    private fun senderLoop(gen: Int) {
        val batch = ByteArray(PACKET_SIZE * (MAX_BATCH + 1))
        while (alive(gen)) {
            val first = queue.poll(400, TimeUnit.MILLISECONDS) ?: continue
            if (first == WAKE_SENTINEL) continue
            var count = 0
            var critical = false
            fun add(p: Long) {
                unpackToBytes(p, batch, count * PACKET_SIZE)
                val op = (p and 0xFFL).toInt()
                if (op == OP_TOUCH_DOWN || op == OP_TOUCH_UP || op == OP_RESET_ALL || op == OP_MOD_CMD) critical = true
                count++
            }
            add(first)
            while (count < MAX_BATCH) {
                val next = queue.poll() ?: break
                if (next == WAKE_SENTINEL) continue
                add(next)
            }
            val len = count * PACKET_SIZE
            val route = chooseRoute()
            if (route != lastRoute) {
                lastRoute = route
                publishState()
            }
            when (route) {
                Route.TCP -> {
                    if (!writeTcp(batch, len) && udpSocket != null) sendUdp(batch, len, critical)
                }
                Route.UDP -> sendUdp(batch, len, critical)
                Route.NONE -> {}
            }
        }
    }

    private fun writeTcp(buf: ByteArray, len: Int): Boolean {
        val out = tcpOut ?: return false
        return try {
            synchronized(tcpWriteLock) { out.write(buf, 0, len) }
            true
        } catch (_: Exception) {
            runCatching { tcpSocket?.close() }
            tcpOut = null
            publishState()
            false
        }
    }

    private fun sendUdp(buf: ByteArray, len: Int, critical: Boolean) {
        val sock = udpSocket ?: return
        val addr = udpAddr ?: return
        try {
            val dp = DatagramPacket(buf, 0, len, addr, UDP_PORT)
            sock.send(dp)
            // Critical transitions sent twice (idempotent in ldtouchd) -> 0% missed taps on Wi-Fi
            if (critical) sock.send(dp)
        } catch (_: Exception) {
        }
    }

    private fun tcpLoop(gen: Int) {
        val rb = ByteArray(PACKET_SIZE)
        while (alive(gen)) {
            var sock: Socket? = null
            try {
                sock = Socket().apply {
                    tcpNoDelay = true
                    keepAlive = true
                    trafficClass = 0x10
                }
                sock.connect(InetSocketAddress(tcpHost(currentMode), TCP_PORT), 1000)
                if (!alive(gen)) break
                tcpSocket = sock
                tcpConnectedMs = System.currentTimeMillis()
                lastTcpPongMs = 0L
                tcpOut = sock.getOutputStream()
                publishState()

                val inp: InputStream = sock.getInputStream()
                while (alive(gen)) {
                    var read = 0
                    while (read < PACKET_SIZE) {
                        val r = inp.read(rb, read, PACKET_SIZE - read)
                        if (r <= 0) throw java.io.EOFException()
                        read += r
                    }
                    handleTcpPong(rb)
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
            } finally {
                if (tcpSocket === sock) {
                    tcpOut = null
                    tcpSocket = null
                }
                runCatching { sock?.close() }
                if (alive(gen)) publishState()
            }
            if (!alive(gen)) break
            try { Thread.sleep(200) } catch (_: InterruptedException) { break }
        }
    }

    private fun udpLoop(gen: Int) {
        val rb = ByteArray(64)
        while (alive(gen)) {
            val host = currentHost
            if (!isValidWifiHost(host)) {
                // Hybrid: learn PC Wi-Fi IP automatically over USB
                if (currentMode == TransportMode.HYBRID) tryResolveWifiHostViaUsb()
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                continue
            }
            var sock: DatagramSocket? = null
            try {
                val addr = InetAddress.getByName(host)
                sock = DatagramSocket().apply {
                    trafficClass = 0x10
                    soTimeout = 1000
                }
                udpAddr = addr
                udpSocket = sock
                udpStartMs = System.currentTimeMillis()
                lastUdpPongMs = 0L
                publishState()

                val dp = DatagramPacket(rb, rb.size)
                while (alive(gen) && currentHost == host) {
                    try {
                        dp.length = rb.size
                        sock.receive(dp)
                        if (dp.length >= PACKET_SIZE) handleUdpPong(rb)
                    } catch (_: SocketTimeoutException) {
                        val now = System.currentTimeMillis()
                        // Hybrid: PC IP may have changed (DHCP) -> re-learn over USB while Wi-Fi is silent
                        if (currentMode == TransportMode.HYBRID &&
                            now - maxOf(lastUdpPongMs, udpStartMs) > 3000 &&
                            now - lastResolveMs > 3000
                        ) {
                            tryResolveWifiHostViaUsb()
                        }
                        publishState()
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
            } finally {
                if (udpSocket === sock) {
                    udpSocket = null
                    udpAddr = null
                }
                runCatching { sock?.close() }
                if (alive(gen)) publishState()
            }
            if (!alive(gen)) break
            try { Thread.sleep(300) } catch (_: InterruptedException) { break }
        }
    }

    private fun pingLoop(gen: Int) {
        val buf = ByteArray(PACKET_SIZE)
        while (alive(gen)) {
            if (tcpOut != null) {
                val seq = pingSeq.incrementAndGet()
                tcpPingSeq = seq
                tcpPingNs = System.nanoTime()
                unpackToBytes(packPing(seq), buf)
                writeTcp(buf, PACKET_SIZE)
            }
            val us = udpSocket
            val ua = udpAddr
            if (us != null && ua != null) {
                val seq = pingSeq.incrementAndGet()
                udpPingSeq = seq
                udpPingNs = System.nanoTime()
                unpackToBytes(packPing(seq), buf)
                runCatching { us.send(DatagramPacket(buf.copyOf(), PACKET_SIZE, ua, UDP_PORT)) }
            }
            publishState()
            val interval = if (currentMode == TransportMode.USB_TCP || currentMode == TransportMode.WIFI_TCP) 1000L else 300L
            Thread.sleep(interval)
        }
    }

    private fun readSeq(buf: ByteArray): Int =
        (buf[2].toInt() and 0xFF) or
            ((buf[3].toInt() and 0xFF) shl 8) or
            ((buf[4].toInt() and 0xFF) shl 16) or
            ((buf[5].toInt() and 0xFF) shl 24)

    private fun handleTcpPong(buf: ByteArray) {
        if ((buf[0].toInt() and 0xFF) != OP_PONG) return
        lastTcpPongMs = System.currentTimeMillis()
        if (readSeq(buf) == tcpPingSeq && tcpPingNs > 0L) {
            val ms = (System.nanoTime() - tcpPingNs) / 1_000_000.0
            if (lastRoute != Route.UDP) onPingUpdated(ms)
        }
        publishState()
    }

    private fun handleUdpPong(buf: ByteArray) {
        if ((buf[0].toInt() and 0xFF) != OP_PONG) return
        val wasAlive = udpAlive(System.currentTimeMillis())
        lastUdpPongMs = System.currentTimeMillis()
        if (readSeq(buf) == udpPingSeq && udpPingNs > 0L) {
            val ms = (System.nanoTime() - udpPingNs) / 1_000_000.0
            if (currentMode == TransportMode.WIFI_UDP || lastRoute == Route.UDP) onPingUpdated(ms)
        }
        if (!wasAlive) publishState()
    }

    private fun computeState(): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        return when (currentMode) {
            TransportMode.USB_TCP ->
                if (tcpOut != null) Pair(true, "USB") else Pair(false, "USB: รอสาย/adb...")
            TransportMode.WIFI_TCP ->
                if (tcpOut != null) Pair(true, "Wi-Fi TCP") else Pair(false, "Wi-Fi TCP: ต่อ $currentHost ไม่ได้")
            TransportMode.WIFI_UDP -> when {
                !isValidWifiHost(currentHost) -> Pair(false, "Wi-Fi: ยังไม่ได้ใส่ IP PC")
                udpAlive(now) -> Pair(true, "Wi-Fi UDP")
                udpSocket != null && now - udpStartMs > 2500 -> Pair(false, "Wi-Fi: PC ไม่ตอบ (เช็ค IP/Firewall)")
                else -> Pair(false, "Wi-Fi UDP Connecting...")
            }
            TransportMode.HYBRID -> {
                val usbOk = tcpHealthy(now)
                val wifiOk = udpAlive(now)
                when {
                    usbOk && wifiOk -> Pair(true, "⚡USB + Wi-Fi สำรอง")
                    usbOk -> Pair(true, "USB (Wi-Fi สำรอง ✗)")
                    wifiOk -> Pair(true, "📶 สายหลุด → Wi-Fi")
                    tcpOut != null -> Pair(true, "USB")
                    else -> Pair(false, "Hybrid: รอ USB/Wi-Fi...")
                }
            }
        }
    }

    private fun publishState(force: Boolean = false) {
        if (!running.get()) return
        val st = computeState()
        isConnected = st.first
        synchronized(this) {
            if (!force && st == lastPublished) return
            lastPublished = st
        }
        onStateChanged(st.first, st.second)
    }

    // ==================== HYBRID: auto-learn PC Wi-Fi IP over USB ====================

    private fun tryResolveWifiHostViaUsb() {
        lastResolveMs = System.currentTimeMillis()
        try {
            val conn = (URL("http://$USB_HOST:$HTTP_PORT/api/status").openConnection() as HttpURLConnection).apply {
                connectTimeout = 800
                readTimeout = 1200
            }
            val txt = try {
                if (conn.responseCode != 200) return
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
            val ips = JSONObject(txt).optJSONArray("ips") ?: return
            var best: String? = null
            for (i in 0 until ips.length()) {
                val ip = ips.optJSONObject(i)?.optString("address").orEmpty()
                if (isUsableLanIp(ip)) { best = ip; break }
            }
            if (best != null && best != currentHost) {
                currentHost = best
                onWifiHostResolved?.invoke(best)
            }
        } catch (_: Exception) {
        }
    }

    // ==================== SCREENSHOT / DISCOVERY ====================

    fun fetchScreenshot(callback: (Bitmap?, String?) -> Unit) {
        val host = when {
            currentMode == TransportMode.USB_TCP -> USB_HOST
            currentMode == TransportMode.HYBRID && tcpOut != null -> USB_HOST
            else -> currentHost
        }
        Thread({
            try {
                val url = URL("http://$host:$HTTP_PORT/api/screenshot")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3000
                    readTimeout = 5000
                    requestMethod = "GET"
                }
                if (conn.responseCode == 200) {
                    val bmp = conn.inputStream.use { BitmapFactory.decodeStream(it) }
                    conn.disconnect()
                    if (bmp != null) callback(bmp, null) else callback(null, "Failed to decode PNG")
                } else {
                    val code = conn.responseCode
                    conn.disconnect()
                    callback(null, "HTTP $code")
                }
            } catch (e: Exception) {
                callback(null, e.message ?: "Screenshot failed")
            }
        }, "LDTouch-Screenshot").start()
    }

    private fun broadcastTargets(): List<InetAddress> {
        val out = linkedSetOf<InetAddress>()
        runCatching { out.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    if (ia.address is Inet4Address) {
                        ia.broadcast?.let { out.add(it) }
                    }
                }
            }
        }
        return out.toList()
    }

    fun discoverServers(callback: (List<DiscoveredServer>) -> Unit) {
        Thread({
            val found = linkedMapOf<String, DiscoveredServer>()
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                sock.broadcast = true
                sock.soTimeout = 400

                val payload = "LDTOUCH_DISCOVER".toByteArray()
                val targets = broadcastTargets()
                // Send twice for lossy Wi-Fi
                repeat(2) {
                    for (t in targets) {
                        runCatching { sock.send(DatagramPacket(payload, payload.size, t, DISCOVERY_PORT)) }
                    }
                }

                val deadline = System.currentTimeMillis() + 1800
                val rBuf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val resp = DatagramPacket(rBuf, rBuf.size)
                        sock.receive(resp)
                        val txt = String(resp.data, 0, resp.length)
                        val json = JSONObject(txt)
                        // The reply's source address is the PC IP actually reachable from this phone
                        val srcIp = resp.address?.hostAddress.orEmpty()
                        val ip = if (isUsableLanIp(srcIp)) srcIp else json.optString("ip", srcIp)
                        if (ip.isNotBlank()) {
                            found[ip] = DiscoveredServer(
                                hostName = json.optString("host", "PC"),
                                ip = ip,
                                ldSerial = json.optString("ldSerial", ""),
                                width = json.optInt("width", 1280),
                                height = json.optInt("height", 720)
                            )
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sock?.close() }
            }
            callback(found.values.toList())
        }, "LDTouch-Discovery").start()
    }
}
