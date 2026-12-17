package com.example.sshtunnel.network

import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory as JSchSocketFactory
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

private fun readExactBytes(input: InputStream, buffer: ByteArray, length: Int): Boolean {
    var offset = 0
    while (offset < length) {
        val count = input.read(buffer, offset, length - offset)
        if (count < 0) return false
        offset += count
    }
    return true
}

class SshTunnelEngine(
    private val config: TunnelConfig,
    private val customSocketFactory: CustomTunnelSocketFactory,
    private val localSocksPort: Int = 10808,
    private val onLog: (String) -> Unit = {}
) {
    private var session: Session? = null
    private var socksServer: ServerSocket? = null
    private val running = AtomicBoolean(false)

    fun start(): Int {
        val jsch = JSch()
        val session = jsch.getSession(config.sshUser.trim(), config.sshHost.trim(), config.sshPort)
        session.setPassword(config.sshPassword)

        session.setSocketFactory(object : JSchSocketFactory {
            override fun connect(host: String, port: Int, timeout: Int): Socket {
                return customSocketFactory.createSocket(config.sshHost.trim(), config.sshPort)
            }

            override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
            override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
        })

        val props = Properties().apply {
            put("StrictHostKeyChecking", "no")
        }
        session.setConfig(props)
        session.timeout = 20000

        onLog("Authenticating SSH user '${config.sshUser}'...")
        session.connect(20000)
        this.session = session

        running.set(true)
        startSocks5Listener(session)
        onLog("SSH session connected. Local SOCKS5 proxy listening on 127.0.0.1:$localSocksPort")
        return localSocksPort
    }

    private fun startSocks5Listener(session: Session) {
        val server = ServerSocket(localSocksPort)
        socksServer = server
        Thread {
            while (running.get() && !server.isClosed) {
                try {
                    val client = server.accept()
                    Thread { handleSocks5Client(client, session) }.start()
                } catch (_: Exception) {
                    break
                }
            }
        }.start()
    }

    private fun handleSocks5Client(client: Socket, session: Session) {
        client.use { sock ->
            val input = sock.getInputStream()
            val output = sock.getOutputStream()

            val ver = input.read()
            if (ver != 5) return
            val nMethods = input.read()
            if (nMethods <= 0) return
            val methods = ByteArray(nMethods)
            if (!readExactBytes(input, methods, nMethods)) return

            output.write(byteArrayOf(0x05, 0x00))
            output.flush()

            val reqVer = input.read()
            val cmd = input.read()
            val rsv = input.read()
            val atyp = input.read()
            if (reqVer != 5 || cmd != 1 || rsv != 0) return

            val targetHost = when (atyp) {
                0x01 -> {
                    val ipBytes = ByteArray(4)
                    if (!readExactBytes(input, ipBytes, 4)) return
                    ipBytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
                }
                0x03 -> {
                    val len = input.read()
                    if (len <= 0) return
                    val domBytes = ByteArray(len)
                    if (!readExactBytes(input, domBytes, len)) return
                    String(domBytes, Charsets.UTF_8)
                }
                0x04 -> {
                    val ipBytes = ByteArray(16)
                    if (!readExactBytes(input, ipBytes, 16)) return
                    val parts = mutableListOf<String>()
                    for (i in 0 until 16 step 2) {
                        val hi = ipBytes[i].toInt() and 0xFF
                        val lo = ipBytes[i + 1].toInt() and 0xFF
                        parts.add(String.format("%x%02x", hi, lo))
                    }
                    parts.joinToString(":")
                }
                else -> return
            }

            val pHi = input.read()
            val pLo = input.read()
            if (pHi < 0 || pLo < 0) return
            val targetPort = ((pHi and 0xFF) shl 8) or (pLo and 0xFF)

            val channel = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
            channel.setHost(targetHost)
            channel.setPort(targetPort)
            channel.connect(15000)

            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()

            val chanIn = channel.inputStream
            val chanOut = channel.outputStream

            val t1 = Thread {
                runCatching {
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        chanOut.write(buf, 0, n)
                        chanOut.flush()
                    }
                }
            }
            val t2 = Thread {
                runCatching {
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = chanIn.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        output.flush()
                    }
                }
            }
            t1.start()
            t2.start()
            t1.join()
            t2.join()
            channel.disconnect()
        }
    }

    fun stop() {
        running.set(false)
        try {
            socksServer?.close()
        } catch (_: Exception) {
        }
        socksServer = null

        try {
            session?.disconnect()
            onLog("SSH session disconnected")
        } catch (_: Exception) {
        } finally {
            session = null
        }
    }
}
