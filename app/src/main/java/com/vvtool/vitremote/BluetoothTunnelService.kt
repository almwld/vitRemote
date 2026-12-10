package com.vvtool.vitremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Transparent RFCOMM-to-TCP tunnel.
 *
 * Target: RFCOMM server -> 127.0.0.1:8080 (existing HTTP/WebSocket server).
 * Controller: 127.0.0.1:8081 -> RFCOMM client -> target RFCOMM server.
 *
 * The WebView therefore uses the same HTTP/WebSocket protocol over Bluetooth,
 * without requiring Wi-Fi or changing the H.264/control protocol.
 */
class BluetoothTunnelService : Service() {
    companion object {
        const val ACTION_SERVER = "com.vvtool.vitremote.BT_SERVER"
        const val ACTION_CLIENT = "com.vvtool.vitremote.BT_CLIENT"
        const val EXTRA_DEVICE = "device_address"
        const val LOCAL_PORT = 8081
        val SERVICE_UUID: UUID = UUID.fromString("8f2d6e40-7a3b-4c91-a5e8-564954524d31")
        @Volatile var runningMode: String? = null

        fun startServer(context: android.content.Context) {
            val i = Intent(context, BluetoothTunnelService::class.java).setAction(ACTION_SERVER)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }
        fun startClient(context: android.content.Context, address: String) {
            val i = Intent(context, BluetoothTunnelService::class.java)
                .setAction(ACTION_CLIENT).putExtra(EXTRA_DEVICE, address)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }
    }

    private val closed = AtomicBoolean(false)
    private val sockets = CopyOnWriteArrayList<Closeable>()
    @Volatile private var btServer: BluetoothServerSocket? = null
    @Volatile private var tcpServer: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(2, notification())
        val action = intent?.action
        if (action == ACTION_SERVER) {
            runningMode = "server"
            Thread({ runBluetoothServer() }, "vit-bt-server").start()
        } else if (action == ACTION_CLIENT) {
            val address = intent.getStringExtra(EXTRA_DEVICE)
            if (address.isNullOrBlank()) { stopSelf(startId); return START_NOT_STICKY }
            runningMode = "client"
            Thread({ runLocalProxy(address) }, "vit-bt-proxy").start()
        } else {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel("bt_tunnel", "Bluetooth remote connection", NotificationManager.IMPORTANCE_LOW)
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "bt_tunnel")
            else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("vitRemote Bluetooth")
            .setContentText("Bluetooth data tunnel active")
            .setOngoing(true).build()
    }

    @Suppress("MissingPermission")
    private fun runBluetoothServer() {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return stopSelf()
        try {
            val server = adapter.listenUsingRfcommWithServiceRecord("vitRemote", SERVICE_UUID)
            btServer = server
            while (!closed.get()) {
                val remote = try { server.accept() } catch (_: Exception) { break }
                sockets.add(remote)
                Thread({
                    try { bridge(remote, Socket("127.0.0.1", 8080)) }
                    catch (_: Exception) { try { remote.close() } catch (_: Exception) {}; sockets.remove(remote) }
                }, "vit-bt-peer").start()
            }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    @Suppress("MissingPermission")
    private fun runLocalProxy(address: String) {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return stopSelf()
        val device = try { adapter.getRemoteDevice(address) } catch (_: Exception) { return stopSelf() }
        try {
            val local = ServerSocket(LOCAL_PORT, 8, InetAddress.getByName("127.0.0.1"))
            tcpServer = local
            while (!closed.get()) {
                val incoming = try { local.accept() } catch (_: Exception) { break }
                sockets.add(incoming)
                Thread({
                    try {
                        val remote = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                        sockets.add(remote)
                        remote.connect()
                        bridge(incoming, remote)
                    } catch (_: Exception) {
                        try { incoming.close() } catch (_: Exception) {}
                    }
                }, "vit-bt-client").start()
            }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun bridge(left: Socket, right: BluetoothSocket) = bridgeStreams(left, right)

    private fun bridge(left: BluetoothSocket, right: Socket) = bridgeStreams(left, right)

    private fun bridgeStreams(left: Socket, right: BluetoothSocket) {
        val ended = AtomicBoolean(false)
        fun finish() {
            if (ended.compareAndSet(false, true)) {
                try { left.close() } catch (_: Exception) {}
                try { right.close() } catch (_: Exception) {}
                sockets.remove(left); sockets.remove(right)
            }
        }
        val a = Thread({ try { left.getInputStream().copyTo(right.outputStream); right.outputStream.flush() } catch (_: Exception) {} finally { finish() } }, "vit-bt-up")
        val b = Thread({ try { right.inputStream.copyTo(left.getOutputStream()); left.shutdownOutput() } catch (_: Exception) {} finally { finish() } }, "vit-bt-down")
        a.start(); b.start()
        try { a.join(); b.join() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); finish() }
    }

    private fun copy(from: Socket, to: Socket) {
        try { from.getInputStream().copyTo(to.getOutputStream()); to.shutdownOutput() } catch (_: Exception) {}
    }

    private fun bridgeStreams(left: java.net.Socket, right: java.net.Socket) {
        try {
            val a = Thread({ copy(left, right) }, "vit-bt-up")
            val b = Thread({ copy(right, left) }, "vit-bt-down")
            a.start(); b.start()
            a.join(); b.join()
        } catch (_: Exception) {
        } finally {
            try { left.close() } catch (_: Exception) {}
            try { right.close() } catch (_: Exception) {}
            sockets.remove(left); sockets.remove(right)
        }
    }

    private fun bridgeStreams(left: BluetoothSocket, right: Socket) {
        val ended = AtomicBoolean(false)
        fun finish() {
            if (ended.compareAndSet(false, true)) {
                try { left.close() } catch (_: Exception) {}
                try { right.close() } catch (_: Exception) {}
                sockets.remove(left); sockets.remove(right)
            }
        }
        val a = Thread({ try { left.inputStream.copyTo(right.getOutputStream()); right.shutdownOutput() } catch (_: Exception) {} finally { finish() } }, "vit-bt-up")
        val b = Thread({ try { right.getInputStream().copyTo(left.outputStream); left.outputStream.flush() } catch (_: Exception) {} finally { finish() } }, "vit-bt-down")
        a.start(); b.start()
        try { a.join(); b.join() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); finish() }
    }

    override fun onDestroy() {
        closed.set(true)
        try { btServer?.close() } catch (_: Exception) {}
        try { tcpServer?.close() } catch (_: Exception) {}
        sockets.forEach { try { it.close() } catch (_: Exception) {} }
        sockets.clear()
        runningMode = null
        super.onDestroy()
    }
}
