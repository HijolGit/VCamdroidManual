package com.darusc.vcamdroid.networking.connection

import android.util.Log
import com.darusc.vcamdroid.util.Logger
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wrapper around a socket to manage the TCP connection
 * @param socket An already connected socket (either opened by us or accepted from the PC)
 * @param isOverAdb True if the connection goes through adb reverse
 * @param listener The registered listener for callbacks
 */
class TCPConnection(
    private var socket: Socket,
    private val isOverAdb: Boolean,
    private val listener: Connection.Listener
) : Connection() {

    /**
     * Connect to the remote endpoint
     * @param ipAddress Remote endpoint's IPv4 address
     * @param port Remote endpoint's port
     */
    constructor(ipAddress: String, port: Int, isOverAdb: Boolean, listener: Connection.Listener) :
            this(openSocket(ipAddress, port), isOverAdb, listener)

    companion object {
        private fun openSocket(ipAddress: String, port: Int): Socket {
            try {
                return Socket(ipAddress, port)
            } catch (e: Exception) {
                throw Connection.ConnectionFailedException("$ipAddress:$port", e.message ?: "")
            }
        }
    }

    override val maxPacketSize = 65472

    private var outputStream: OutputStream? = null
    private var inputStream: InputStream? = null

    private var thread: Thread
    private val running = AtomicBoolean(true)

    override val localIpAddress: String
        get() = socket.localAddress.hostAddress!!

    init {
        val remote = "${socket.inetAddress?.hostAddress}:${socket.port}"
        try {
            outputStream = socket.getOutputStream()
            inputStream = socket.getInputStream()

            Logger.log("TCPConnection", "Connected to $remote")

            thread = Thread { startReceiveBytesLoop() }
            thread.start()
        } catch (e: Exception) {
            throw ConnectionFailedException(remote, e.message ?: "")
        }
    }

    override fun send(bytes: ByteArray) {
        socket.getOutputStream().write(bytes)
    }

    override fun send(bytes: ByteArray, size: Int) {
        socket.getOutputStream().write(bytes, 0, size)
    }

    private fun startReceiveBytesLoop() {
        val buf = ByteArray(512)
        while (running.get()) {
            try {
                val bytes = inputStream?.read(buf)
                // When connected over ADB stream end of file might be reached
                if(isOverAdb && bytes == -1) {
                    listener.onDisconnected()
                    break
                }
                listener.onBytesReceived(buf, bytes ?: 0)
            } catch (e: Exception) {
                Logger.log("TCPConnection", "Error while reading. Closing socket. ${e.message}")
                listener.onDisconnected()
                break
            }
        }
    }

    override fun close() {
        running.set(false)
        socket.close()
        thread.join()
    }
}