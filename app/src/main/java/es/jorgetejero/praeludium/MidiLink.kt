package es.jorgetejero.praeludium

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Conexión con el órgano: por cable MIDI-USB, por Bluetooth (WIDI) o por Wi-Fi
 * (cajita ESP32 «Organo-Praeludium», TCP 192.168.4.1:5008, bytes MIDI tal cual).
 */
class MidiLink(
    ctx: Context,
    private val onInput: (ByteArray, Int, Int, Long) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onDeviceAdded: (MidiDeviceInfo) -> Unit,
    private val onConnected: () -> Unit,
    private val onDisconnected: () -> Unit
) {
    companion object {
        const val WIFI_HOST = "192.168.4.1"
        const val WIFI_PORT = 5008
        const val WIFI_SSID = "Organo-Praeludium"
        const val WIFI_LABEL = "Cajita Wi-Fi"
        /** Latido para la cajita: si deja de llegar, ella manda silencio al órgano. */
        private const val HEARTBEAT_MS = 400L
    }

    val manager = ctx.getSystemService(Context.MIDI_SERVICE) as MidiManager
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val handler = Handler(Looper.getMainLooper())
    private val sendLock = Any()

    private var device: MidiDevice? = null
    @Volatile private var inPort: MidiInputPort? = null
    private var outPort: MidiOutputPort? = null
    var connectedName: String? = null
        private set
    /** true si la desconexión la ha pedido el usuario (no hay que avisar ni reconectar). */
    @Volatile var userClosed = false
        private set

    // ---- Wi-Fi
    @Volatile private var wifiSocket: Socket? = null
    @Volatile private var wifiQueue: LinkedBlockingQueue<ByteArray>? = null
    @Volatile private var wifiNetwork: Network? = null
    @Volatile private var wifiConnecting = false
    /** Cambia en cada conexión o cierre: los hilos de una conexión vieja se paran solos. */
    @Volatile private var wifiGen = 0

    val isConnected: Boolean get() = inPort != null || wifiSocket != null
    val isWifi: Boolean get() = wifiSocket != null

    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            onInput(msg, offset, count, timestamp)
        }
    }

    init {
        @Suppress("DEPRECATION")
        manager.registerDeviceCallback(object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(info: MidiDeviceInfo) {
                this@MidiLink.onDeviceAdded(info)
            }

            override fun onDeviceRemoved(info: MidiDeviceInfo) {
                if (device != null && device?.info?.id == info.id) {
                    close()
                    onStatus("Se ha cortado la conexión con el órgano")
                    onDisconnected()
                }
            }
        }, handler)

        // Si la tablet pierde la Wi-Fi de la cajita, se avisa enseguida.
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    if (network == wifiNetwork) wifiFailed(wifiGen)
                }
            })
        } catch (e: Exception) { }
    }

    @Suppress("DEPRECATION")
    fun available(): List<MidiDeviceInfo> =
        manager.devices.filter { it.inputPortCount > 0 || it.outputPortCount > 0 }

    fun nameOf(info: MidiDeviceInfo): String {
        val p = info.properties
        return p.getString(MidiDeviceInfo.PROPERTY_NAME)
            ?: p.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
            ?: "Dispositivo MIDI"
    }

    fun open(info: MidiDeviceInfo) {
        close()
        val name = nameOf(info)
        onStatus("Conectando con $name…")
        manager.openDevice(info, { d -> attach(d, name) }, handler)
    }

    @SuppressLint("MissingPermission")
    fun openBle(bt: BluetoothDevice, label: String) {
        close()
        onStatus("Conectando con $label…")
        try {
            manager.openBluetoothDevice(bt, { d -> attach(d, label) }, handler)
        } catch (e: Exception) {
            onStatus("No se pudo conectar con $label")
        }
    }

    private fun attach(d: MidiDevice?, name: String) {
        if (d == null) {
            onStatus("No se pudo conectar con $name")
            return
        }
        device = d
        val info = d.info
        try {
            if (info.outputPortCount > 0) {
                outPort = d.openOutputPort(0)
                outPort?.connect(receiver)
            }
            if (info.inputPortCount > 0) {
                inPort = d.openInputPort(0)
            }
        } catch (e: Exception) { }
        if (inPort == null) {
            onStatus("$name está ocupado por otra app (cierra Midi Voyager u otras)")
            return
        }
        connectedName = name
        userClosed = false
        onStatus("Conectado: $name")
        onConnected()
    }

    // ================================================================== Wi-Fi

    /** Red Wi-Fi a la que está conectada la tablet (la de la cajita no tiene internet). */
    @Suppress("DEPRECATION")
    private fun findWifi(): Network? =
        cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }

    /** Conecta con la cajita ESP32. Debe llamarse desde el hilo principal. */
    fun openWifi() {
        if (wifiConnecting) return
        close()
        wifiConnecting = true
        val gen = ++wifiGen
        onStatus("Conectando con la $WIFI_LABEL…")
        Thread {
            var socket: Socket? = null
            try {
                val net = findWifi() ?: throw NoWifi()
                // La conexión va siempre por la Wi-Fi, aunque la tablet tenga datos móviles.
                socket = net.socketFactory.createSocket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(WIFI_HOST, WIFI_PORT), 4000)
                val s = socket
                val q = LinkedBlockingQueue<ByteArray>()
                handler.post {
                    if (gen != wifiGen) {
                        try { s.close() } catch (e: Exception) { }
                        return@post
                    }
                    wifiConnecting = false
                    wifiSocket = s
                    wifiQueue = q
                    wifiNetwork = net
                    connectedName = WIFI_LABEL
                    userClosed = false
                    startWifiThreads(s, q, gen)
                    onStatus("Conectado: $WIFI_LABEL")
                    onConnected()
                }
            } catch (e: Exception) {
                try { socket?.close() } catch (x: Exception) { }
                handler.post {
                    if (gen != wifiGen) return@post
                    wifiConnecting = false
                    onStatus(
                        if (e is NoWifi) "Conecta la tablet a la Wi-Fi «$WIFI_SSID»"
                        else "No encuentro la $WIFI_LABEL. ¿Está enchufada y la tablet en la Wi-Fi «$WIFI_SSID»?"
                    )
                }
            }
        }.start()
    }

    private class NoWifi : Exception()

    private fun startWifiThreads(s: Socket, q: LinkedBlockingQueue<ByteArray>, gen: Int) {
        // Escritura: todo lo que manda la app, y un latido (FE) cuando no hay nada que mandar.
        Thread {
            try {
                val out = s.getOutputStream()
                val ping = byteArrayOf(0xFE.toByte())
                while (gen == wifiGen) {
                    val b = q.poll(HEARTBEAT_MS, TimeUnit.MILLISECONDS)
                    out.write(b ?: ping)
                    while (true) {
                        val more = q.poll() ?: break
                        out.write(more)
                    }
                    out.flush()
                }
            } catch (e: Exception) {
                wifiFailed(gen)
            }
        }.start()
        // Lectura: lo que toca el órgano (para grabar y ver los registros).
        Thread {
            try {
                val inp = s.getInputStream()
                val buf = ByteArray(512)
                while (gen == wifiGen) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (n > 0) onInput(buf, 0, n, System.nanoTime())
                }
            } catch (e: Exception) { }
            wifiFailed(gen)
        }.start()
    }

    private fun wifiFailed(gen: Int) {
        handler.post {
            if (gen != wifiGen || wifiSocket == null) return@post
            closeWifi()
            onStatus("Se ha cortado la conexión con el órgano")
            onDisconnected()
        }
    }

    private fun closeWifi() {
        wifiGen++
        wifiConnecting = false
        val s = wifiSocket
        wifiSocket = null
        wifiQueue = null
        wifiNetwork = null
        try { s?.close() } catch (e: Exception) { }
    }

    // ================================================================== envío y cierre

    fun send(b: ByteArray) {
        val q = wifiQueue
        if (q != null) {
            q.offer(b.copyOf())
            return
        }
        val port = inPort ?: return
        synchronized(sendLock) {
            try {
                port.send(b, 0, b.size)
            } catch (e: Exception) { }
        }
    }

    fun close(byUser: Boolean = false) {
        if (byUser) userClosed = true
        closeWifi()
        synchronized(sendLock) {
            try { outPort?.disconnect(receiver) } catch (e: Exception) { }
            try { outPort?.close() } catch (e: Exception) { }
            try { inPort?.close() } catch (e: Exception) { }
            try { device?.close() } catch (e: Exception) { }
            outPort = null
            inPort = null
            device = null
            connectedName = null
        }
    }
}
