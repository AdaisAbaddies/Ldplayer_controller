package com.ldtouch.controller.net

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class TransportMode {
    USB_TCP,
    WIFI_UDP,
    WIFI_TCP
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
    private val onPingUpdated: (rttMs: Double) -> Unit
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

        fun unpackToBytes(packed: Long, out: ByteArray) {
            out[0] = (packed and 0xFFL).toByte()
            out[1] = ((packed ushr 8) and 0xFFL).toByte()
            out[2] = ((packed ushr 16) and 0xFFL).toByte()
            out[3] = ((packed ushr 24) and 0xFFL).toByte()
            out[4] = ((packed ushr 32) and 0xFFL).toByte()
            out[5] = ((packed ushr 40) and 0xFFL).toByte()
            out[6] = ((packed ushr 48) and 0xFFL).toByte()
            out[7] = ((packed ushr 56) and 0xFFL).toByte()
        }
    }

    @Volatile var currentHost: String = "127.0.0.1"
        private set
    @Volatile var currentMode: TransportMode = TransportMode.USB_TCP
        private set
    @Volatile var isConnected: Boolean = false
        private set

    private val running = AtomicBoolean(false)
    private val connGen = AtomicInteger(0)
    private val queue = LinkedBlockingQueue<Long>(2048)
    private val pingSeq = AtomicInteger(1)
    @Volatile private var lastPingSentNs: Long = 0L
    @Volatile private var lastPingSeqSent: Int = 0

    private var workerThread: Thread? = null
    private var readerThread: Thread? = null
    private var pingThread: Thread? = null
    @Volatile private var tcpSocket: Socket? = null
    @Volatile private var udpSocket: DatagramSocket? = null

    fun connect(host: String, mode: TransportMode) {
        disconnect()
        val myGen = connGen.incrementAndGet()
        currentHost = host.trim().ifEmpty { "127.0.0.1" }
        currentMode = mode
        running.set(true)
        queue.clear()

        workerThread = Thread({
            if (mode == TransportMode.WIFI_UDP) {
                runUdpLoop(currentHost, myGen)
            } else {
                runTcpLoop(currentHost, mode, myGen)
            }
        }, "LDTouch-Sender").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun disconnect() {
        connGen.incrementAndGet()
        running.set(false)
        isConnected = false
        queue.clear()
        runCatching { tcpSocket?.close() }
        runCatching { udpSocket?.close() }
        tcpSocket = null
        udpSocket = null
        workerThread?.interrupt()
        readerThread?.interrupt()
        pingThread?.interrupt()
        workerThread = null
        readerThread = null
        pingThread = null
        onStateChanged(false, "Disconnected")
    }

    fun sendTouchDown(slot: Int, nx: Float, ny: Float) {
        if (!isConnected) return
        queue.offer(packPacket(OP_TOUCH_DOWN, slot, nx, ny))
    }

    fun sendTouchMove(slot: Int, nx: Float, ny: Float) {
        if (!isConnected) return
        // Avoid queue buildup only under extreme saturation
        if (queue.size > 256) return
        queue.offer(packPacket(OP_TOUCH_MOVE, slot, nx, ny))
    }

    fun sendTouchUp(slot: Int) {
        if (!isConnected) return
        queue.offer(packPacket(OP_TOUCH_UP, slot, 0f, 0f))
    }

    fun sendResetAll() {
        if (!isConnected) return
        queue.offer(packPacket(OP_RESET_ALL, 0, 0f, 0f))
    }

    fun sendModCommand(featureId: Int, value: Int) {
        if (!isConnected) return
        val packed = (OP_MOD_CMD.toLong() and 0xFFL) or
            ((featureId.toLong() and 0xFFL) shl 8) or
            ((value.toLong() and 0xFFFFL) shl 16)
        queue.offer(packed)
    }

    private fun runTcpLoop(host: String, mode: TransportMode, myGen: Int) {
        val labelPrefix = if (mode == TransportMode.USB_TCP) "USB" else "Wi-Fi TCP"
        val packetBuf = ByteArray(PACKET_SIZE)

        while (running.get() && connGen.get() == myGen) {
            var activeSock: Socket? = null
            try {
                onStateChanged(false, "$labelPrefix Connecting...")
                val sock = Socket()
                sock.tcpNoDelay = true
                sock.keepAlive = true
                sock.trafficClass = 0x10 // IPTOS_LOWDELAY
                sock.connect(InetSocketAddress(host, TCP_PORT), 1200)
                if (!running.get() || connGen.get() != myGen) {
                    runCatching { sock.close() }
                    break
                }
                activeSock = sock
                tcpSocket = sock
                val out: OutputStream = sock.getOutputStream()
                val inp: InputStream = sock.getInputStream()

                isConnected = true
                onStateChanged(true, labelPrefix)

                startTcpPongReader(sock, inp, myGen)
                startPingLoop(myGen)

                while (running.get() && connGen.get() == myGen && !sock.isClosed) {
                    val packed = queue.poll(400, TimeUnit.MILLISECONDS) ?: continue
                    if (packed == WAKE_SENTINEL) continue
                    unpackToBytes(packed, packetBuf)
                    out.write(packetBuf, 0, PACKET_SIZE)
                    // Drain any immediately queued events in the same flush burst
                    var drained = 0
                    while (drained < 16) {
                        val next = queue.poll() ?: break
                        if (next == WAKE_SENTINEL) continue
                        unpackToBytes(next, packetBuf)
                        out.write(packetBuf, 0, PACKET_SIZE)
                        drained++
                    }
                    out.flush()
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
                if (connGen.get() == myGen && running.get()) {
                    isConnected = false
                    onStateChanged(false, "$labelPrefix Reconnecting...")
                }
            } finally {
                if (connGen.get() == myGen) {
                    isConnected = false
                }
                runCatching { activeSock?.close() }
                if (tcpSocket === activeSock) tcpSocket = null
                readerThread?.interrupt()
                pingThread?.interrupt()
            }

            if (running.get() && connGen.get() == myGen) {
                try { Thread.sleep(250) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun startTcpPongReader(sock: Socket, inp: InputStream, myGen: Int) {
        readerThread?.interrupt()
        readerThread = Thread({
            val buf = ByteArray(PACKET_SIZE)
            try {
                while (running.get() && connGen.get() == myGen && !sock.isClosed) {
                    var read = 0
                    while (read < PACKET_SIZE) {
                        val r = inp.read(buf, read, PACKET_SIZE - read)
                        if (r <= 0) {
                            // Unblock sender thread immediately on dead/closed socket without killing runTcpLoop!
                            runCatching { sock.close() }
                            queue.offer(WAKE_SENTINEL)
                            return@Thread
                        }
                        read += r
                    }
                    handlePong(buf)
                }
            } catch (_: Exception) {
                if (running.get() && connGen.get() == myGen) {
                    runCatching { sock.close() }
                    queue.offer(WAKE_SENTINEL)
                }
            }
        }, "LDTouch-TcpReader").apply { start() }
    }

    private fun runUdpLoop(host: String, myGen: Int) {
        val packetBuf = ByteArray(PACKET_SIZE)
        try {
            val addr = InetAddress.getByName(host)
            val sock = DatagramSocket()
            sock.trafficClass = 0x10
            udpSocket = sock

            isConnected = true
            onStateChanged(true, "Wi-Fi UDP")

            // Pong receiver thread
            readerThread = Thread({
                val rBuf = ByteArray(64)
                val dp = DatagramPacket(rBuf, rBuf.size)
                try {
                    while (running.get() && connGen.get() == myGen && !sock.isClosed) {
                        sock.receive(dp)
                        if (dp.length >= PACKET_SIZE) {
                            handlePong(rBuf)
                        }
                    }
                } catch (_: Exception) {
                }
            }, "LDTouch-UdpReader").apply { start() }

            startPingLoop(myGen)

            val sendPacket = DatagramPacket(packetBuf, PACKET_SIZE, addr, UDP_PORT)
            while (running.get() && connGen.get() == myGen && !sock.isClosed) {
                val packed = queue.take()
                unpackToBytes(packed, packetBuf)
                sock.send(sendPacket)
                // Send critical state transitions twice (idempotent in ldtouchd) for 0% missed taps on Wi-Fi
                val op = (packed and 0xFFL).toInt()
                if (op == OP_TOUCH_DOWN || op == OP_TOUCH_UP || op == OP_RESET_ALL || op == OP_MOD_CMD) {
                    sock.send(sendPacket)
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (connGen.get() == myGen) onStateChanged(false, "UDP Error")
        } finally {
            if (connGen.get() == myGen) isConnected = false
            runCatching { udpSocket?.close() }
            udpSocket = null
            readerThread?.interrupt()
            pingThread?.interrupt()
        }
    }

    private fun startPingLoop(myGen: Int) {
        pingThread?.interrupt()
        pingThread = Thread({
            try {
                while (running.get() && connGen.get() == myGen && isConnected) {
                    val seq = pingSeq.incrementAndGet()
                    lastPingSeqSent = seq
                    lastPingSentNs = System.nanoTime()
                    queue.offer(packPing(seq))
                    Thread.sleep(1000)
                }
            } catch (_: InterruptedException) {
            }
        }, "LDTouch-Ping").apply { start() }
    }

    private fun handlePong(buf: ByteArray) {
        if ((buf[0].toInt() and 0xFF) == OP_PONG) {
            val seq = (buf[2].toInt() and 0xFF) or
                ((buf[3].toInt() and 0xFF) shl 8) or
                ((buf[4].toInt() and 0xFF) shl 16) or
                ((buf[5].toInt() and 0xFF) shl 24)
            if (seq == lastPingSeqSent && lastPingSentNs > 0L) {
                val ms = (System.nanoTime() - lastPingSentNs) / 1_000_000.0
                onPingUpdated(ms)
            }
        }
    }

    fun fetchScreenshot(callback: (Bitmap?, String?) -> Unit) {
        val host = currentHost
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
                    if (bmp != null) {
                        callback(bmp, null)
                    } else {
                        callback(null, "Failed to decode PNG")
                    }
                } else {
                    conn.disconnect()
                    callback(null, "HTTP ${conn.responseCode}")
                }
            } catch (e: Exception) {
                callback(null, e.message ?: "Screenshot failed")
            }
        }, "LDTouch-Screenshot").start()
    }

    fun discoverServers(callback: (List<DiscoveredServer>) -> Unit) {
        Thread({
            val found = linkedMapOf<String, DiscoveredServer>()
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                sock.broadcast = true
                sock.soTimeout = 1200

                val payload = "LDTOUCH_DISCOVER".toByteArray()
                val targets = listOf("255.255.255.255")
                for (t in targets) {
                    runCatching {
                        val dp = DatagramPacket(payload, payload.size, InetAddress.getByName(t), DISCOVERY_PORT)
                        sock.send(dp)
                    }
                }

                val deadline = System.currentTimeMillis() + 1300
                val rBuf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val resp = DatagramPacket(rBuf, rBuf.size)
                        sock.receive(resp)
                        val txt = String(resp.data, 0, resp.length)
                        val json = JSONObject(txt)
                        val ip = json.optString("ip", resp.address.hostAddress ?: "")
                        if (ip.isNotBlank()) {
                            found[ip] = DiscoveredServer(
                                hostName = json.optString("host", "PC"),
                                ip = ip,
                                ldSerial = json.optString("ldSerial", ""),
                                width = json.optInt("width", 1280),
                                height = json.optInt("height", 720)
                            )
                        }
                    } catch (_: Exception) {
                        break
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
