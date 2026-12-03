package com.darusc.vcamdroid.networking

import android.util.Log
import com.darusc.vcamdroid.networking.connection.Connection
import com.darusc.vcamdroid.networking.connection.TCPConnection
import com.darusc.vcamdroid.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

class ConnectionManager private constructor() : Connection.Listener {

    private val TAG = "VCamdroid"

    companion object {
        /** Port the app listens on so the PC can connect to it manually (DroidCam style) */
        const val LISTEN_PORT = 6970

        @Volatile private var instance: ConnectionManager? = null

        fun getInstance(): ConnectionManager {
            synchronized(this) {
                return instance ?: ConnectionManager().also { instance = it }
            }
        }

        fun getInstance(connectionStateCallback: ConnectionStateCallback): ConnectionManager {
            synchronized(this) {
                if(instance == null) {
                    instance = ConnectionManager()
                }
                instance!!.setConnectionStateCallback(connectionStateCallback)
                return instance!!
            }
        }
    }

    enum class Mode {
        USB,
        WIFI
    }

    interface ConnectionStateCallback {
        fun onConnectionSuccessful(connectionMode: Mode) { }
        fun onConnectionFailed(connectionMode: Mode) { }
        fun onDisconnected() { }
    }

    val localIpAddress: String
        get() = tcpConn!!.localIpAddress

    private var connectionStateCallback: ConnectionStateCallback? = null
    private var onBytesReceivedCallback: ((buffer: ByteArray, bytes: Int) -> Unit)? = null

    private var tcpConn: TCPConnection? = null

    private var streamingEnabled = false

    private val connected = AtomicBoolean(false)

    @Volatile private var serverSocket: ServerSocket? = null
    private var listenThread: Thread? = null

    val isListening: Boolean
        get() = serverSocket?.isClosed == false

    private fun setConnectionStateCallback(connectionStateCallback: ConnectionStateCallback) {
        this.connectionStateCallback = connectionStateCallback
    }

    /**
     * The bytesReceivedListener is called only for packets of type different than PacketType.ACTIVATION.
     * These packets are handled internally
     */
    fun setOnBytesReceivedCallback(onBytesReceivedCallback: (buffer: ByteArray, bytes: Int) -> Unit) {
        this.onBytesReceivedCallback = onBytesReceivedCallback
    }

    /**
     * Connect in WIFI mode.
     */
    fun connect(ipAddress: String, port: Int) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val conn = TCPConnection(ipAddress, port, false, this@ConnectionManager)
                if (!connected.compareAndSet(false, true)) {
                    // The PC connected to us in the meantime
                    conn.close()
                    return@launch
                }
                tcpConn = conn
                stopListening()
                connectionStateCallback?.onConnectionSuccessful(Mode.WIFI)
            } catch (e: Connection.ConnectionFailedException) {
                Logger.log("CONNECTION MANAGER", "" + e.message)
                connectionStateCallback?.onConnectionFailed(Mode.WIFI)
            }
        }
    }

    /**
     * Connect in USB mode (through adb)
     */
    fun connect(port: Int) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                tcpConn = TCPConnection("127.0.0.1", port, true, this@ConnectionManager)
                connected.set(true)
                stopListening()
                connectionStateCallback?.onConnectionSuccessful(Mode.USB)
            } catch (e: Connection.ConnectionFailedException) {
                Logger.log("CONNECTION MANAGER", "" + e.message)
                connectionStateCallback?.onConnectionFailed(Mode.USB)
            }
        }
    }

    /**
     * Wait for the PC to connect to this device (the user types the phone's IP and port
     * in the Windows client, DroidCam style). Only the first incoming connection is used.
     */
    fun startListening(port: Int = LISTEN_PORT) {
        if (isListening || connected.get()) return

        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
        } catch (e: Exception) {
            Logger.log("CONNECTION MANAGER", "Cannot listen on port $port: ${e.message}")
            return
        }
        serverSocket = server
        Logger.log("CONNECTION MANAGER", "Listening for incoming connection on port $port")

        listenThread = Thread {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    if (!connected.compareAndSet(false, true)) {
                        // Already connected through another way (QR / manual / USB)
                        socket.close()
                        continue
                    }
                    try {
                        tcpConn = TCPConnection(socket, false, this@ConnectionManager)
                    } catch (e: Connection.ConnectionFailedException) {
                        connected.set(false)
                        Logger.log("CONNECTION MANAGER", "" + e.message)
                        continue
                    }
                    Logger.log("CONNECTION MANAGER", "PC connected from ${socket.inetAddress.hostAddress}")
                    stopListening()
                    connectionStateCallback?.onConnectionSuccessful(Mode.WIFI)
                } catch (e: SocketException) {
                    // Server socket closed by stopListening()
                    break
                } catch (e: Exception) {
                    Logger.log("CONNECTION MANAGER", "Accept error: ${e.message}")
                }
            }
        }.also { it.start() }
    }

    fun stopListening() {
        try {
            serverSocket?.close()
        } catch (_: Exception) { }
        serverSocket = null
        listenThread = null
    }

    fun sendDescriptor(descriptor: DeviceDescriptor) {
        CoroutineScope(Dispatchers.IO).launch {
            tcpConn?.send(descriptor.serialize())
        }
    }

    fun sendErrorReport(report: ErrorReport) {
        CoroutineScope(Dispatchers.IO).launch {
            tcpConn?.send(report.serialize())
        }
    }

    override fun onBytesReceived(buffer: ByteArray, bytes: Int) {
        onBytesReceivedCallback?.let { it(buffer, bytes) }
    }

    override fun onDisconnected() {
        CoroutineScope(Dispatchers.Main).launch {
            streamingEnabled = false
            connected.set(false)
            tcpConn?.close()
            connectionStateCallback?.onDisconnected()
        }
    }
}