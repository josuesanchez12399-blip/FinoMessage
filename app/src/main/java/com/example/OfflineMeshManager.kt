package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class OfflineMeshManager(
  private val context: Context,
  private val onEventToWeb: (JSONObject) -> Unit,
  private val onRequestPermissions: (scope: String, permissions: Array<String>) -> Unit,
  private val onLaunchDiscoverable: (Intent) -> Unit,
) {
  companion object {
    private const val TAG = "OfflineMeshManager"
    private val BT_UUID: UUID = UUID.fromString("9f4a8b10-6c2d-4e3f-9b5a-1d7e8c9f0a12")
    private const val BT_SERVICE_NAME = "FinoMessageBT"
    private const val LAN_TCP_PORT = 49154
    private const val LAN_UDP_PORT = 49155
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private val ioExecutor = Executors.newCachedThreadPool()

  private val bluetoothAdapter: BluetoothAdapter? by lazy {
    val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    bm?.adapter
  }

  private val wifiManager: WifiManager? by lazy {
    context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
  }

  private val wifiP2pManager: WifiP2pManager? by lazy {
    context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
  }
  private var wifiP2pChannel: WifiP2pManager.Channel? = null

  private var activeRoom: String = ""
  private var activeUser: String = ""
  private val running = AtomicBoolean(false)

  // Bluetooth state
  private var btServerSocket: BluetoothServerSocket? = null
  private val btConnections = ConcurrentHashMap<String, PeerLink>()
  private val discoveredBtDevices = ConcurrentHashMap<String, Pair<String, Boolean>>()
  private var btReceiverRegistered = false

  // Wi-Fi LAN / Hotspot / P2P TCP state
  private var tcpServerSocket: ServerSocket? = null
  private var udpSocket: DatagramSocket? = null
  private val tcpConnections = ConcurrentHashMap<String, PeerLink>()
  private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
  private var wifiP2pReceiverRegistered = false
  private val discoveredP2pPeers = ConcurrentHashMap<String, String>()

  private data class PeerLink(
    val id: String,
    val transport: String,
    val writer: BufferedWriter,
    val closeAction: () -> Unit,
  )

  private val btReceiver =
    object : BroadcastReceiver() {
      @SuppressLint("MissingPermission")
      override fun onReceive(ctx: Context?, intent: Intent?) {
        when (intent?.action) {
          BluetoothDevice.ACTION_FOUND -> {
            val device: BluetoothDevice? =
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
              } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
              }
            if (device != null && hasBtConnectPermission()) {
              val name = device.name ?: "Dispositivo BT"
              discoveredBtDevices[device.address] = Pair(name, device.bondState == BluetoothDevice.BOND_BONDED)
              emitBtDeviceList()
            }
          }
          BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
            emitEvent(JSONObject().put("type", "bt_scan_finished"))
          }
        }
      }
    }

  private val p2pReceiver =
    object : BroadcastReceiver() {
      @SuppressLint("MissingPermission")
      override fun onReceive(ctx: Context?, intent: Intent?) {
        val manager = wifiP2pManager ?: return
        val channel = wifiP2pChannel ?: return
        when (intent?.action) {
          WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
            if (hasWifiNearbyPermission()) {
              manager.requestPeers(channel) { peers ->
                discoveredP2pPeers.clear()
                peers.deviceList.forEach { d ->
                  discoveredP2pPeers[d.deviceAddress] = d.deviceName.ifBlank { d.deviceAddress }
                }
                emitP2pPeerList()
              }
            }
          }
          WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
            manager.requestConnectionInfo(channel) { info ->
              if (info != null && info.groupFormed) {
                if (info.isGroupOwner) {
                  emitEvent(
                    JSONObject()
                      .put("type", "wifi_status")
                      .put("status", "Grupo Wi-Fi Direct listo (Anfitrión)")
                  )
                } else {
                  val host = info.groupOwnerAddress?.hostAddress
                  if (!host.isNullOrBlank()) {
                    connectTcpPeer(host, LAN_TCP_PORT)
                    emitEvent(
                      JSONObject()
                        .put("type", "wifi_status")
                        .put("status", "Conectado a grupo Wi-Fi Direct ($host)")
                    )
                  }
                }
              }
            }
          }
        }
      }
    }

  private fun emitEvent(obj: JSONObject) {
    mainHandler.post { onEventToWeb(obj) }
  }

  fun hasBtPermissions(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
        PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    }
  }

  fun hasBtConnectPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  fun hasWifiNearbyPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    }
  }

  fun requiredBtPermissions(): Array<String> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
      )
    } else {
      arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
  }

  fun requiredWifiPermissions(): Array<String> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    } else {
      arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
  }

  fun getCapabilitiesJson(): String {
    val bt = bluetoothAdapter
    val wm = wifiManager
    return JSONObject()
      .put("hasBluetooth", bt != null)
      .put("bluetoothEnabled", bt?.isEnabled == true)
      .put("hasBtPermission", hasBtPermissions())
      .put("hasWifi", wm != null)
      .put("wifiEnabled", wm?.isWifiEnabled == true)
      .put("hasWifiPermission", hasWifiNearbyPermission())
      .put("localIp", getLocalIpv4Address() ?: "")
      .put("btPeerCount", btConnections.size)
      .put("wifiPeerCount", tcpConnections.size)
      .toString()
  }

  fun requestPermissionsForScope(scope: String) {
    when (scope) {
      "bluetooth" -> {
        if (hasBtPermissions()) {
          emitEvent(JSONObject().put("type", "permissions").put("scope", "bluetooth").put("granted", true))
        } else {
          onRequestPermissions("bluetooth", requiredBtPermissions())
        }
      }
      "wifi" -> {
        if (hasWifiNearbyPermission()) {
          emitEvent(JSONObject().put("type", "permissions").put("scope", "wifi").put("granted", true))
        } else {
          onRequestPermissions("wifi", requiredWifiPermissions())
        }
      }
    }
  }

  // ---------------- BLUETOOTH RFCOMM ----------------

  @SuppressLint("MissingPermission")
  fun startBluetoothNode(room: String, user: String) {
    activeRoom = room
    activeUser = user
    val adapter = bluetoothAdapter
    if (adapter == null) {
      emitEvent(JSONObject().put("type", "bt_status").put("status", "Este dispositivo no tiene Bluetooth").put("error", true))
      return
    }
    if (!hasBtPermissions()) {
      requestPermissionsForScope("bluetooth")
      return
    }
    if (!adapter.isEnabled) {
      emitEvent(JSONObject().put("type", "bt_status").put("status", "Activa el Bluetooth del teléfono para conectar").put("error", true))
      return
    }

    running.set(true)
    registerBtReceiverIfNeeded()
    seedBondedBtDevices()
    startBtServerLoop(adapter)
    emitEvent(JSONObject().put("type", "bt_status").put("status", "Bluetooth escuchando sala #$room"))
  }

  @SuppressLint("MissingPermission")
  private fun seedBondedBtDevices() {
    val adapter = bluetoothAdapter ?: return
    if (!hasBtConnectPermission()) return
    try {
      adapter.bondedDevices?.forEach { d ->
        discoveredBtDevices[d.address] = Pair(d.name ?: d.address, true)
      }
      emitBtDeviceList()
    } catch (e: SecurityException) {
      Log.w(TAG, "Bonded devices check denied", e)
    }
  }

  @SuppressLint("MissingPermission")
  fun scanBluetoothDevices() {
    val adapter = bluetoothAdapter ?: return
    if (!hasBtPermissions()) {
      requestPermissionsForScope("bluetooth")
      return
    }
    if (!adapter.isEnabled) {
      emitEvent(JSONObject().put("type", "bt_status").put("status", "Activa el Bluetooth primero").put("error", true))
      return
    }
    registerBtReceiverIfNeeded()
    seedBondedBtDevices()
    try {
      if (adapter.isDiscovering) adapter.cancelDiscovery()
      adapter.startDiscovery()
      emitEvent(JSONObject().put("type", "bt_status").put("status", "Buscando dispositivos Bluetooth cercanos…"))
    } catch (e: SecurityException) {
      Log.w(TAG, "BT discovery failed", e)
    }
  }

  @SuppressLint("MissingPermission")
  fun makeBluetoothDiscoverable() {
    if (!hasBtPermissions()) {
      requestPermissionsForScope("bluetooth")
      return
    }
    val intent =
      Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
        putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180)
      }
    onLaunchDiscoverable(intent)
  }

  @SuppressLint("MissingPermission")
  fun connectBluetoothDevice(address: String) {
    val adapter = bluetoothAdapter ?: return
    if (!hasBtConnectPermission()) {
      requestPermissionsForScope("bluetooth")
      return
    }
    ioExecutor.execute {
      try {
        if (adapter.isDiscovering) adapter.cancelDiscovery()
        val device = adapter.getRemoteDevice(address)
        val socket = device.createInsecureRfcommSocketToServiceRecord(BT_UUID)
        emitEvent(JSONObject().put("type", "bt_status").put("status", "Conectando con ${device.name ?: address}…"))
        socket.connect()
        handleBtSocket(socket)
      } catch (e: Exception) {
        Log.w(TAG, "BT connect error", e)
        emitEvent(
          JSONObject()
            .put("type", "bt_status")
            .put("status", "No se pudo conectar por Bluetooth. Asegúrate de que la otra app esté en modo Bluetooth.")
            .put("error", true)
        )
      }
    }
  }

  @SuppressLint("MissingPermission")
  private fun startBtServerLoop(adapter: BluetoothAdapter) {
    if (btServerSocket != null) return
    ioExecutor.execute {
      try {
        val server = adapter.listenUsingInsecureRfcommWithServiceRecord(BT_SERVICE_NAME, BT_UUID)
        btServerSocket = server
        while (running.get() && btServerSocket != null) {
          val socket = server.accept()
          if (socket != null) {
            handleBtSocket(socket)
          }
        }
      } catch (e: Exception) {
        if (running.get()) {
          Log.w(TAG, "BT server loop ended: ${e.message}")
        }
      } finally {
        try { btServerSocket?.close() } catch (_: Exception) {}
        btServerSocket = null
      }
    }
  }

  @SuppressLint("MissingPermission")
  private fun handleBtSocket(socket: BluetoothSocket) {
    val key = socket.remoteDevice?.address ?: UUID.randomUUID().toString()
    val remoteName =
      if (hasBtConnectPermission()) socket.remoteDevice?.name ?: key else key
    val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
    val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
    val link =
      PeerLink(id = key, transport = "bluetooth", writer = writer) {
        try { socket.close() } catch (_: Exception) {}
      }
    btConnections[key] = link
    emitPeerCountUpdate()
    emitEvent(JSONObject().put("type", "bt_status").put("status", "Enlazado por Bluetooth con $remoteName"))

    ioExecutor.execute {
      try {
        while (running.get()) {
          val line = reader.readLine() ?: break
          if (line.isNotBlank()) {
            emitEvent(
              JSONObject()
                .put("type", "mesh_frame")
                .put("transport", "bluetooth")
                .put("payload", line)
            )
          }
        }
      } catch (e: Exception) {
        Log.d(TAG, "BT socket closed: ${e.message}")
      } finally {
        btConnections.remove(key)
        link.closeAction()
        emitPeerCountUpdate()
      }
    }
  }

  private fun emitBtDeviceList() {
    val arr = JSONArray()
    discoveredBtDevices.forEach { (addr, pair) ->
      arr.put(
        JSONObject()
          .put("address", addr)
          .put("name", pair.first)
          .put("bonded", pair.second)
          .put("connected", btConnections.containsKey(addr))
      )
    }
    emitEvent(JSONObject().put("type", "bt_devices").put("devices", arr))
  }

  private fun registerBtReceiverIfNeeded() {
    if (btReceiverRegistered) return
    val filter =
      IntentFilter().apply {
        addAction(BluetoothDevice.ACTION_FOUND)
        addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
      }
    ContextCompat.registerReceiver(context, btReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    btReceiverRegistered = true
  }

  // ---------------- ZONA WI-FI (LAN + HOTSPOT + WI-FI DIRECT) ----------------

  fun startWifiLanNode(room: String, user: String) {
    activeRoom = room
    activeUser = user
    running.set(true)
    startTcpServerLoop()
    startUdpDiscoveryLoop()
    emitEvent(
      JSONObject()
        .put("type", "wifi_status")
        .put("status", "Zona Wi-Fi lista (${getLocalIpv4Address() ?: "red local"})")
    )
  }

  @SuppressLint("MissingPermission")
  fun startLocalHotspot() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
      emitEvent(
        JSONObject()
          .put("type", "wifi_status")
          .put("status", "Activa la Zona Wi-Fi desde los ajustes de tu teléfono")
          .put("error", true)
      )
      return
    }
    if (!hasWifiNearbyPermission()) {
      requestPermissionsForScope("wifi")
      return
    }
    val wm = wifiManager ?: return
    try {
      hotspotReservation?.close()
      wm.startLocalOnlyHotspot(
        object : WifiManager.LocalOnlyHotspotCallback() {
          override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) {
            hotspotReservation = reservation
            @Suppress("DEPRECATION")
            val ssid =
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                reservation?.softApConfiguration?.ssid ?: "FinoMessage-WiFi"
              } else {
                reservation?.wifiConfiguration?.SSID ?: "FinoMessage-WiFi"
              }
            @Suppress("DEPRECATION")
            val pass =
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                reservation?.softApConfiguration?.passphrase ?: ""
              } else {
                reservation?.wifiConfiguration?.preSharedKey ?: ""
              }
            emitEvent(
              JSONObject()
                .put("type", "hotspot_started")
                .put("ssid", ssid)
                .put("password", pass)
            )
            startWifiLanNode(activeRoom, activeUser)
          }

          override fun onFailed(reason: Int) {
            emitEvent(
              JSONObject()
                .put("type", "wifi_status")
                .put("status", "No se pudo crear Zona Wi-Fi automática (código $reason). Puedes usar la Zona Wi-Fi del sistema.")
                .put("error", true)
            )
          }
        },
        mainHandler,
      )
    } catch (e: Exception) {
      emitEvent(
        JSONObject()
          .put("type", "wifi_status")
          .put("status", "Usa la Zona Wi-Fi de Android o conéctate al mismo Wi-Fi sin internet.")
          .put("error", true)
      )
    }
  }

  fun stopLocalHotspot() {
    try {
      hotspotReservation?.close()
    } catch (_: Exception) {}
    hotspotReservation = null
    emitEvent(JSONObject().put("type", "hotspot_stopped"))
  }

  @SuppressLint("MissingPermission")
  fun discoverWifiDirectPeers() {
    if (!hasWifiNearbyPermission()) {
      requestPermissionsForScope("wifi")
      return
    }
    val manager = wifiP2pManager
    if (manager == null) {
      emitEvent(JSONObject().put("type", "wifi_status").put("status", "Wi-Fi Direct no disponible").put("error", true))
      return
    }
    if (wifiP2pChannel == null) {
      wifiP2pChannel = manager.initialize(context, Looper.getMainLooper(), null)
    }
    registerP2pReceiverIfNeeded()
    val channel = wifiP2pChannel ?: return
    manager.discoverPeers(
      channel,
      object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
          emitEvent(JSONObject().put("type", "wifi_status").put("status", "Buscando teléfonos cercanos por Wi-Fi Direct…"))
        }

        override fun onFailure(reason: Int) {
          emitEvent(
            JSONObject()
              .put("type", "wifi_status")
              .put("status", "Wi-Fi Direct ocupado ($reason). También puedes unirte por Zona Wi-Fi.")
          )
        }
      },
    )
  }

  @SuppressLint("MissingPermission")
  fun connectWifiDirectPeer(address: String) {
    if (!hasWifiNearbyPermission()) {
      requestPermissionsForScope("wifi")
      return
    }
    val manager = wifiP2pManager ?: return
    val channel = wifiP2pChannel ?: return
    val config = WifiP2pConfig().apply { deviceAddress = address }
    manager.connect(
      channel,
      config,
      object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
          emitEvent(JSONObject().put("type", "wifi_status").put("status", "Invitación Wi-Fi Direct enviada…"))
        }

        override fun onFailure(reason: Int) {
          emitEvent(JSONObject().put("type", "wifi_status").put("status", "No se pudo enlazar Wi-Fi Direct ($reason)").put("error", true))
        }
      },
    )
  }

  private fun emitP2pPeerList() {
    val arr = JSONArray()
    discoveredP2pPeers.forEach { (addr, name) ->
      arr.put(JSONObject().put("address", addr).put("name", name))
    }
    emitEvent(JSONObject().put("type", "p2p_peers").put("devices", arr))
  }

  private fun registerP2pReceiverIfNeeded() {
    if (wifiP2pReceiverRegistered) return
    val filter =
      IntentFilter().apply {
        addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
      }
    ContextCompat.registerReceiver(context, p2pReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    wifiP2pReceiverRegistered = true
  }

  private fun startTcpServerLoop() {
    if (tcpServerSocket != null) return
    ioExecutor.execute {
      try {
        val server = ServerSocket(LAN_TCP_PORT)
        tcpServerSocket = server
        while (running.get() && tcpServerSocket != null) {
          val client = server.accept()
          handleTcpSocket(client)
        }
      } catch (e: Exception) {
        if (running.get()) Log.d(TAG, "TCP server ended: ${e.message}")
      } finally {
        try { tcpServerSocket?.close() } catch (_: Exception) {}
        tcpServerSocket = null
      }
    }
  }

  private fun connectTcpPeer(ip: String, port: Int) {
    if (ip.isBlank() || ip == getLocalIpv4Address() || tcpConnections.containsKey(ip)) return
    ioExecutor.execute {
      try {
        val socket = Socket(ip, port)
        handleTcpSocket(socket)
      } catch (_: Exception) {}
    }
  }

  private fun handleTcpSocket(socket: Socket) {
    val ip = socket.inetAddress?.hostAddress ?: return
    if (tcpConnections.containsKey(ip)) {
      try { socket.close() } catch (_: Exception) {}
      return
    }
    val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
    val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
    val link =
      PeerLink(id = ip, transport = "wifi", writer = writer) {
        try { socket.close() } catch (_: Exception) {}
      }
    tcpConnections[ip] = link
    emitPeerCountUpdate()
    emitEvent(JSONObject().put("type", "wifi_status").put("status", "Conectado por Zona Wi-Fi ($ip)"))

    ioExecutor.execute {
      try {
        while (running.get()) {
          val line = reader.readLine() ?: break
          if (line.isNotBlank()) {
            emitEvent(
              JSONObject()
                .put("type", "mesh_frame")
                .put("transport", "wifi")
                .put("payload", line)
            )
          }
        }
      } catch (_: Exception) {
      } finally {
        tcpConnections.remove(ip)
        link.closeAction()
        emitPeerCountUpdate()
      }
    }
  }

  private fun startUdpDiscoveryLoop() {
    if (udpSocket != null) return
    // Listener thread
    ioExecutor.execute {
      try {
        val sock = DatagramSocket(LAN_UDP_PORT).apply { broadcast = true }
        udpSocket = sock
        val buf = ByteArray(1024)
        while (running.get() && udpSocket != null) {
          val packet = DatagramPacket(buf, buf.size)
          sock.receive(packet)
          val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
          val remoteIp = packet.address?.hostAddress ?: continue
          if (remoteIp != getLocalIpv4Address() && msg.startsWith("FINO_HELLO:")) {
            val parts = msg.split(":")
            val peerRoom = parts.getOrNull(1) ?: ""
            if (peerRoom == activeRoom) {
              connectTcpPeer(remoteIp, LAN_TCP_PORT)
            }
          }
        }
      } catch (_: Exception) {
      } finally {
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
      }
    }

    // Broadcast beacon thread
    ioExecutor.execute {
      while (running.get() && udpSocket != null) {
        try {
          val beacon = "FINO_HELLO:$activeRoom:$activeUser".toByteArray(Charsets.UTF_8)
          val broadcastAddresses = listOf("255.255.255.255", "192.168.43.255", "192.168.49.255")
          for (addr in broadcastAddresses) {
            try {
              val pkt = DatagramPacket(beacon, beacon.size, InetAddress.getByName(addr), LAN_UDP_PORT)
              udpSocket?.send(pkt)
            } catch (_: Exception) {}
          }
        } catch (_: Exception) {}
        try {
          Thread.sleep(3000)
        } catch (_: InterruptedException) {
          break
        }
      }
    }
  }

  // ---------------- BROADCAST & CLEANUP ----------------

  fun sendFrame(jsonLine: String) {
    val sanitized = jsonLine.replace("\n", " ").replace("\r", "")
    ioExecutor.execute {
      val allLinks = btConnections.values + tcpConnections.values
      allLinks.forEach { link ->
        try {
          synchronized(link.writer) {
            link.writer.write(sanitized)
            link.writer.newLine()
            link.writer.flush()
          }
        } catch (_: Exception) {
          if (link.transport == "bluetooth") btConnections.remove(link.id)
          else tcpConnections.remove(link.id)
          link.closeAction()
          emitPeerCountUpdate()
        }
      }
    }
  }

  private fun emitPeerCountUpdate() {
    emitEvent(
      JSONObject()
        .put("type", "peer_counts")
        .put("bt", btConnections.size)
        .put("wifi", tcpConnections.size)
    )
  }

  private fun getLocalIpv4Address(): String? {
    try {
      val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
      for (intf in interfaces) {
        if (!intf.isUp || intf.isLoopback) continue
        val addrs = intf.inetAddresses
        while (addrs.hasMoreElements()) {
          val addr = addrs.nextElement()
          if (addr is Inet4Address && !addr.isLoopbackAddress) {
            return addr.hostAddress
          }
        }
      }
    } catch (_: Exception) {}
    return null
  }

  fun stopAll() {
    running.set(false)
    try { btServerSocket?.close() } catch (_: Exception) {}
    btServerSocket = null
    btConnections.values.forEach { it.closeAction() }
    btConnections.clear()

    try { tcpServerSocket?.close() } catch (_: Exception) {}
    tcpServerSocket = null
    try { udpSocket?.close() } catch (_: Exception) {}
    udpSocket = null
    tcpConnections.values.forEach { it.closeAction() }
    tcpConnections.clear()

    stopLocalHotspot()
    emitPeerCountUpdate()
  }

  fun destroy() {
    stopAll()
    if (btReceiverRegistered) {
      try { context.unregisterReceiver(btReceiver) } catch (_: Exception) {}
      btReceiverRegistered = false
    }
    if (wifiP2pReceiverRegistered) {
      try { context.unregisterReceiver(p2pReceiver) } catch (_: Exception) {}
      wifiP2pReceiverRegistered = false
    }
  }
}
