package com.example.sshtunnel.service

import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class TunToSocksBridge(
    private val vpnFdInt: Int,
    private val socksHost: String = "127.0.0.1",
    private val socksPort: Int = 10808,
    private val onLog: (String) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        readerThread = Thread {
            val pfd = android.os.ParcelFileDescriptor.adoptFd(vpnFdInt)
            try {
                val inputStream = FileInputStream(pfd.fileDescriptor)
                val outputStream = FileOutputStream(pfd.fileDescriptor)
                val packet = ByteArray(32767)
                onLog("TUN packet loop started -> local SOCKS5 $socksHost:$socksPort")

                while (running.get()) {
                    val length = inputStream.read(packet)
                    if (length <= 0) continue

                    val version = (packet[0].toInt() ushr 4) and 0xF
                    if (version != 4) continue

                    val ihl = (packet[0].toInt() and 0x0F) * 4
                    if (length < ihl + 4) continue

                    val protocol = packet[9].toInt() and 0xFF
                    if (protocol == 6) {
                        // TCP packet
                        val dstIp = "${packet[16].toInt() and 0xFF}.${packet[17].toInt() and 0xFF}.${packet[18].toInt() and 0xFF}.${packet[19].toInt() and 0xFF}"
                        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
                        forwardTcpViaSocks5(dstIp, dstPort, outputStream)
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    onLog("TUN bridge notice: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                runCatching { pfd.detachFd() }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun forwardTcpViaSocks5(dstIp: String, dstPort: Int, vpnOut: FileOutputStream) {
        Thread {
            runCatching {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(socksHost, socksPort), 5000)
                    val out = sock.getOutputStream()
                    val inp = sock.getInputStream()
                    out.write(byteArrayOf(0x05, 0x01, 0x00))
                    out.flush()
                    val authResp = ByteArray(2)
                    if (inp.readNBytes(authResp, 0, 2) == 2 && authResp[1] == 0x00.toByte()) {
                        val ipParts = dstIp.split(".").map { it.toInt().toByte() }
                        val req = ByteBuffer.allocate(10)
                            .put(0x05)
                            .put(0x01)
                            .put(0x00)
                            .put(0x01)
                            .put(ipParts[0])
                            .put(ipParts[1])
                            .put(ipParts[2])
                            .put(ipParts[3])
                            .putShort(dstPort.toShort())
                            .array()
                        out.write(req)
                        out.flush()
                    }
                }
            }
        }.start()
    }

    fun stop() {
        running.set(false)
        readerThread?.interrupt()
        readerThread = null
    }
}
