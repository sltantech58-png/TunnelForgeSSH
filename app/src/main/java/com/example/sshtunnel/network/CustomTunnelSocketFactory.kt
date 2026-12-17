package com.example.sshtunnel.network

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

enum class TunnelMode(val label: String) {
    DIRECT_SSH("Direct SSH"),
    HTTP_PROXY_PAYLOAD("HTTP Proxy + Payload + SSH"),
    SSL_SNI_SSH("SSL/TLS (SNI) + SSH"),
    SSL_SNI_PAYLOAD_SSH("SSL/TLS (SNI) + Payload + SSH")
}

data class TunnelConfig(
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUser: String = "",
    val sshPassword: String = "",
    val tunnelMode: TunnelMode = TunnelMode.DIRECT_SSH,
    val remoteProxy: String = "",
    val sniHost: String = "",
    val payload: String = "CONNECT [host_port] [protocol][crlf]Host: [host][crlf][crlf]",
    val primaryDns: String = "8.8.8.8",
    val secondaryDns: String = "1.1.1.1"
)

object PayloadProcessor {
    fun render(
        template: String,
        targetHost: String,
        targetPort: Int,
        protocol: String = "HTTP/1.1"
    ): String {
        val hostPort = "$targetHost:$targetPort"
        val netData = "CONNECT $hostPort $protocol"
        return template
            .replace("[host_port]", hostPort)
            .replace("[host]", targetHost)
            .replace("[port]", targetPort.toString())
            .replace("[protocol]", protocol)
            .replace("[netData]", netData)
            .replace("[crlf]", "\r\n")
            .replace("[cr]", "\r")
            .replace("[lf]", "\n")
    }
}

class CustomTunnelSocketFactory(
    private val config: TunnelConfig,
    private val protectSocket: ((Socket) -> Boolean)? = null,
    private val onLog: (String) -> Unit = {}
) : SocketFactory() {

    private fun createProtectedTcpSocket(host: String, port: Int, timeoutMs: Int = 15000): Socket {
        val socket = Socket()
        protectSocket?.invoke(socket)
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = 30000
        return socket
    }

    private fun wrapWithTlsSni(rawSocket: Socket, sni: String, host: String, port: Int): SSLSocket {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        })
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, trustAll, java.security.SecureRandom())
        val sslFactory: SSLSocketFactory = sslContext.socketFactory
        val sslSocket = sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket
        if (sni.isNotBlank()) {
            val params = sslSocket.sslParameters
            params.serverNames = listOf(SNIHostName(sni.trim()))
            sslSocket.sslParameters = params
        }
        sslSocket.startHandshake()
        return sslSocket
    }

    private fun sendHttpPayload(output: OutputStream, input: InputStream, renderedPayload: String) {
        output.write(renderedPayload.toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()
        // Consume initial proxy/server response line if available without blocking indefinitely
        val buffer = ByteArray(1024)
        if (input.available() > 0) {
            input.read(buffer)
        }
    }

    override fun createSocket(host: String, port: Int): Socket {
        return when (config.tunnelMode) {
            TunnelMode.DIRECT_SSH -> {
                onLog("Opening direct socket to $host:$port")
                createProtectedTcpSocket(host, port)
            }

            TunnelMode.HTTP_PROXY_PAYLOAD -> {
                val (proxyHost, proxyPort) = parseHostPort(config.remoteProxy, host, port)
                onLog("Connecting to proxy $proxyHost:$proxyPort with payload")
                val sock = createProtectedTcpSocket(proxyHost, proxyPort)
                val rendered = PayloadProcessor.render(config.payload, host, port)
                sendHttpPayload(sock.getOutputStream(), sock.getInputStream(), rendered)
                onLog("HTTP payload sent")
                sock
            }

            TunnelMode.SSL_SNI_SSH -> {
                val sni = config.sniHost.ifBlank { host }
                onLog("Connecting TCP to $host:$port for TLS SNI=$sni")
                val tcp = createProtectedTcpSocket(host, port)
                val tls = wrapWithTlsSni(tcp, sni, host, port)
                onLog("TLS handshake complete (SNI=$sni)")
                tls
            }

            TunnelMode.SSL_SNI_PAYLOAD_SSH -> {
                val sni = config.sniHost.ifBlank { host }
                onLog("Connecting TCP to $host:$port for TLS SNI=$sni + Payload")
                val tcp = createProtectedTcpSocket(host, port)
                val tls = wrapWithTlsSni(tcp, sni, host, port)
                val rendered = PayloadProcessor.render(config.payload, host, port)
                sendHttpPayload(tls.outputStream, tls.inputStream, rendered)
                onLog("TLS handshake + payload sent")
                tls
            }
        }
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket(host.hostAddress ?: "", port)

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int
    ): Socket = createSocket(address.hostAddress ?: "", port)

    private fun parseHostPort(raw: String, fallbackHost: String, fallbackPort: Int): Pair<String, Int> {
        val clean = raw.trim()
        if (clean.isEmpty()) return fallbackHost to fallbackPort
        val parts = clean.split(":")
        return if (parts.size == 2) {
            val p = parts[1].toIntOrNull() ?: fallbackPort
            parts[0].trim() to p
        } else {
            clean to fallbackPort
        }
    }
}
