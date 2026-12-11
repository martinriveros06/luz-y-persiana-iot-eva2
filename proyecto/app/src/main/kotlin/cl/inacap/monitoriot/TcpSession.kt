package cl.inacap.monitoriot

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.GeneralSecurityException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException

internal sealed interface LinkEvent {
    data object WaitingForPanel : LinkEvent
    data object Verifying : LinkEvent
    data object Connected : LinkEvent
    data class Received(val message: Message) : LinkEvent
    data class Failed(val reason: String, val recoverable: Boolean = true) : LinkEvent
}

internal class TcpSession(
    private val role: Role,
    private val peer: InetAddress?,
    private val code: CharArray,
    private val onEvent: (LinkEvent) -> Unit,
) {
    private val lock = Any()
    private var listener: ServerSocket? = null
    private var socket: Socket? = null
    private var channel: SecureChannel? = null
    private var closed = false
    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8),
        { runnable -> Thread(runnable, "persiana-tcp-send") },
    )

    fun start() {
        Thread(::run, "persiana-tcp-receive").start()
    }

    fun send(message: Message) {
        val wire = synchronized(lock) { channel } ?: return
        try {
            writer.execute {
                try {
                    wire.send(message)
                } catch (_: IOException) {
                    finish("Enlace perdido al enviar.", recoverable = true)
                } catch (_: GeneralSecurityException) {
                    finish("El enlace seguro se cerró.", recoverable = false)
                } catch (_: SecurityException) {
                    finish("Android restringió el acceso a la red.", recoverable = false)
                }
            }
        } catch (_: RejectedExecutionException) {
            finish("El dispositivo dejó de recibir datos.", recoverable = true)
        }
    }

    fun close() {
        finish()
    }

    private fun run() {
        var established = false
        try {
            val connected = if (role == Role.NODE) accept() else connect()
            connected.tcpNoDelay = true
            connected.soTimeout = 12_000
            onEvent(LinkEvent.Verifying)
            val wire = try {
                SecureChannel.open(
                    role,
                    DataInputStream(BufferedInputStream(connected.getInputStream())),
                    DataOutputStream(BufferedOutputStream(connected.getOutputStream())),
                    code,
                )
            } finally {
                code.fill('\u0000')
            }
            connected.soTimeout = 0
            synchronized(lock) {
                if (closed) return
                channel = wire
            }
            established = true
            onEvent(LinkEvent.Connected)
            while (true) onEvent(LinkEvent.Received(wire.receive()))
        } catch (_: AEADBadTagException) {
            finish(
                if (established) "El enlace recibió datos inválidos." else "Los códigos de vinculación no coinciden.",
                recoverable = false,
            )
        } catch (_: GeneralSecurityException) {
            finish("No se pudo inicializar el cifrado del enlace.", recoverable = false)
        } catch (_: SecurityException) {
            finish("Android restringió el acceso a la red.", recoverable = false)
        } catch (_: IOException) {
            finish(
                if (established) "Enlace perdido."
                else "Conexión interrumpida. Revisa la red local, la dirección del nodo y el código.",
                recoverable = true,
            )
        } finally {
            code.fill('\u0000')
            finish()
        }
    }

    private fun accept(): Socket {
        val server = ServerSocket()
        try {
            synchronized(lock) {
                if (closed) throw IOException("Sesión cerrada.")
                listener = server
            }
            server.reuseAddress = true
            server.bind(InetSocketAddress(PORT), 1)
            onEvent(LinkEvent.WaitingForPanel)
            val candidate = server.accept()
            if (!isLocal(candidate.inetAddress)) {
                closeQuietly(candidate::close)
                throw IOException("El panel debe estar en la red local.")
            }
            return candidate.also(::attach)
        } finally {
            synchronized(lock) { if (listener === server) listener = null }
            closeQuietly(server::close)
        }
    }

    private fun connect(): Socket {
        val address = peer ?: throw IOException("Falta la dirección del nodo.")
        return Socket().also {
            attach(it)
            it.connect(InetSocketAddress(address, PORT), 5_000)
        }
    }

    private fun attach(candidate: Socket) {
        synchronized(lock) {
            if (!closed) {
                socket = candidate
                return
            }
        }
        closeQuietly(candidate::close)
        throw IOException("Sesión cerrada.")
    }

    private fun finish(reason: String? = null, recoverable: Boolean = true) {
        val (server, connected) = synchronized(lock) {
            if (closed) return
            closed = true
            channel = null
            (listener to socket).also {
                listener = null
                socket = null
            }
        }
        writer.shutdownNow()
        if (server != null) closeQuietly(server::close)
        if (connected != null) closeQuietly(connected::close)
        if (reason != null) onEvent(LinkEvent.Failed(reason, recoverable))
    }

    private fun closeQuietly(close: () -> Unit) {
        try {
            close()
        } catch (_: IOException) {
            // Close is idempotent when racing with a failed socket operation.
        }
    }

    companion object {
        const val PORT = 5050

        fun localIpv4(text: String): InetAddress? {
            val groups = text.trim().split('.')
            if (groups.size != 4) return null
            val bytes = ByteArray(4)
            for ((index, group) in groups.withIndex()) {
                if (group.length !in 1..3 || group.any { it !in '0'..'9' }) return null
                val value = group.toInt()
                if (value > 255) return null
                bytes[index] = value.toByte()
            }
            return InetAddress.getByAddress(bytes).takeIf(::isLocal)
        }

        /** IPv4 local que el panel debe escribir. Prefiere la interfaz Wi-Fi (wlan). */
        fun wifiIpv4(): String? = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .sortedByDescending { it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (_: SocketException) {
            null
        }

        private fun isLocal(address: InetAddress) =
            address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress
    }
}