package id.pribadi.vgklaim

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * VpnService that intercepts MLBB game-server traffic on port 10003.
 *
 * Routes:
 *   148.153.196.0/24  — game server cluster 1
 *   164.52.0.0/16     — game server cluster 2
 *
 * Only TCP port 10003 packets are proxied; everything else is passed through
 * the TUN interface unchanged (they'll be dropped since we don't route the
 * real traffic, so we route ONLY Moonton subnets and nothing else — all
 * other traffic continues through the device's default interface).
 *
 * Architecture:
 *   TUN read loop → IpTcpPacket dispatcher → MlbbTcpSession per flow
 *   MlbbTcpSession.writeToTun() → TUN write (synchronized)
 */
class MlbbVpnService : VpnService() {

    companion object {
        private const val TAG = "MlbbVpnService"
        const val ACTION_START = "id.pribadi.vgklaim.VPN_START"
        const val ACTION_STOP  = "id.pribadi.vgklaim.VPN_STOP"
        const val NOTIF_CHANNEL = "mlbb_vpn"
        const val NOTIF_ID = 0xBBC

        // The TUN address assigned to us (source IP MLBB's packets use inside TUN)
        const val TUN_ADDRESS = "10.1.0.2"
        const val TUN_PREFIX  = 32

        const val GAME_PORT = 10003
        // Port BBC/gift server — Live Stream gift dikirim lewat port ini
        const val BBC_PORT  = 30190

        // Package name of MLBB (all regions use this)
        const val MLBB_PKG = "com.mobile.legends"

        // Singleton reference used by VpnInjectorManager
        @Volatile var instance: MlbbVpnService? = null

        // Session token captured from E49E opcode — used for VG Klaim via VPN
        @Volatile var capturedSessionToken: ByteArray? = null
        @Volatile var capturedServerIp: String? = null
    }

    private var tunFd: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)

    // v22: Pre-connected socket untuk game connection setelah auth session tutup.
    // serverReadLoop() isi ini saat server tutup auth conn, connectToServer() konsumsi.
    // AtomicReference supaya thread-safe tanpa lock tambahan.
    val pendingGameSocket  = AtomicReference<Socket?>(null)
    // true selama thread pre-connect masih jalan (belum selesai atau gagal).
    // connectToServer() pakai ini untuk memutuskan apakah perlu poll atau langsung connect normal.
    val preConnectPending  = AtomicBoolean(false)

    // Active TCP sessions keyed by (mlbbIp, mlbbPort, serverIp)
    private val sessions = ConcurrentHashMap<Long, MlbbTcpSession>()

    // TUN write lock — multiple threads (serverReadLoops) write to TUN
    private val tunLock = Any()
    private var tunOut: FileOutputStream? = null

    // Diagnostic counters
    private val tunRxTotal     = AtomicLong(0)
    private val tunRxTcp       = AtomicLong(0)
    private val firstPktLogged = AtomicBoolean(false)

    // ConnectivityManager for setUnderlyingNetworks
    private lateinit var cm: ConnectivityManager
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    // ─────────────────────────────────────────────────────────────────────
    // Service lifecycle
    // ─────────────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        instance = this
        cm = getSystemService(ConnectivityManager::class.java)
        createNotifChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopVpn(); return START_NOT_STICKY }
            else        -> startVpn()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopVpn()
        if (instance === this) instance = null
    }

    override fun onRevoke() {
        stopVpn()
    }

    // ─────────────────────────────────────────────────────────────────────
    // VPN setup
    // ─────────────────────────────────────────────────────────────────────

    private fun startVpn() {
        if (running.getAndSet(true)) return
        Log.i(TAG, "Starting VPN")
        AppLog.add("[VPN] Memulai interceptor...")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, buildNotif(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, buildNotif())
        }

        // Set underlying network first so VPN inherits VALIDATED/INTERNET capability
        // This prevents MLBB from avoiding VPN due to "no validated internet" status
        val activeNet = cm.activeNetwork
        if (activeNet != null) {
            setUnderlyingNetworks(arrayOf(activeNet))
            val caps = cm.getNetworkCapabilities(activeNet)
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false
            AppLog.add("[VPN] Underlying network: ${if (validated) "VALIDATED ✓" else "not validated"}")
        } else {
            AppLog.add("[VPN] Tidak ada jaringan aktif!")
        }

        val builder = Builder()
            .setSession("MLBB Interceptor")
            .addAddress(TUN_ADDRESS, TUN_PREFIX)
            .setMtu(1500)
            .addDnsServer("8.8.8.8")

        // ── Specific-route approach ──────────────────────────────────────────
        // Hanya IP Moonton/game server yang masuk TUN.
        // MLBB bisa loading normal (CDN/HTTP tidak disentuh), sinyal app lain aman.
        // Semua app yang connect ke IP ini lewat TUN — tapi hanya MLBB yang ke sana.
        val gameRoutes = listOf(
            "148.153.0.0"   to 16,   // Moonton primary
            "164.52.0.0"    to 16,   // Moonton secondary
            "103.62.54.0"   to 24,   // Tencent Jakarta MLBB
            "216.133.157.0" to 24,   // Zenlayer Jakarta MLBB
            "156.59.161.0"  to 24,   // Zenlayer Jakarta MLBB
            "103.157.33.0"  to 24,   // Jakarta MLBB
            "115.84.125.0"  to 24,   // Moonton CDN
            "157.185.147.0" to 24,   // Moonton
            "158.140.170.0" to 24,   // Kandidat BBC gift server (ditemukan embedded di S→C srv[30190], 2 Des 2026)
        )
        gameRoutes.forEach { (ip, prefix) ->
            try { builder.addRoute(ip, prefix) } catch (_: Exception) {}
        }
        // Exclude diri sendiri supaya protected socket kita tidak loop ke TUN
        try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}
        AppLog.add("[VPN] Filter: ${gameRoutes.size} Moonton subnet → TUN, app lain normal")

        try {
            val fd = builder.establish() ?: run {
                Log.e(TAG, "establish() returned null — VPN permission not granted?")
                AppLog.add("[VPN] Gagal: izin VPN belum diberikan?")
                running.set(false)
                return
            }
            tunFd = fd
            enforceFdBlocking(fd)        // TUN fd mungkin non-blocking → paksa blocking
            tunOut = FileOutputStream(fd.fileDescriptor)

            // Keep underlying network updated if network changes (WiFi ↔ cellular)
            netCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    setUnderlyingNetworks(arrayOf(network))
                    AppLog.add("[VPN] Underlying network updated (network change)")
                }
                override fun onLost(network: Network) {
                    setUnderlyingNetworks(null)
                    AppLog.add("[VPN] Underlying network lost")
                }
            }
            cm.registerDefaultNetworkCallback(netCallback!!)

            thread(name = "mlbb-tun-reader", isDaemon = true) { tunReadLoop(fd) }
            // Background diagnostic: log packet counts every 10s regardless of traffic
            thread(name = "mlbb-tun-diag", isDaemon = true) {
                while (running.get()) {
                    Thread.sleep(10_000L)
                    if (!running.get()) break
                    val total = tunRxTotal.get()
                    val tcp   = tunRxTcp.get()
                    val sesi  = sessions.size
                    val game  = sessions.values.count { it.gamePortOnly }
                    AppLog.add("[VPN] TUN rx: $total pkt total, $tcp TCP, $sesi sesi ($game game)")
                }
            }
            Log.i(TAG, "VPN established, TUN up")
            AppLog.add("[VPN] TUN aktif — BUKA MLBB lalu Ganti Server. Counter tiap 10 detik.")
        } catch (e: Exception) {
            Log.e(TAG, "VPN start failed: $e")
            AppLog.add("[VPN] Gagal start: $e")
            running.set(false)
        }
    }

    private fun stopVpn() {
        if (!running.getAndSet(false)) return
        Log.i(TAG, "Stopping VPN")
        netCallback?.let { cb ->
            try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {}
            netCallback = null
        }
        AppLog.add("[VPN] Berhenti — ${sessions.size} sesi ditutup")
        sessions.values.forEach { it.close() }
        sessions.clear()
        try { tunFd?.close() } catch (_: Exception) {}
        tunFd = null
        tunOut = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ─────────────────────────────────────────────────────────────────────
    // TUN read loop
    // ─────────────────────────────────────────────────────────────────────

    private fun tunReadLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val buf = ByteArray(32768)
        var pktCount = 0L
        try {
            while (running.get()) {
                val n = input.read(buf)
                when {
                    n > 0 -> {
                        pktCount++
                        tunRxTotal.incrementAndGet()
                        handleTunPacket(buf, n)
                    }
                    n == 0 -> {
                        // Non-blocking fd: tidak ada paket saat ini. Yield sebentar lalu coba lagi.
                        // Seharusnya tidak terjadi setelah enforceFdBlocking().
                        Thread.yield()
                    }
                    else -> {
                        // n < 0: EOF atau fd ditutup
                        AppLog.add("[VPN] TUN read n=$n setelah $pktCount pkt — fd ditutup/EOF, loop berhenti")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.add("[VPN] TUN read exception setelah $pktCount pkt: ${e.javaClass.simpleName}: $e")
            if (running.get()) Log.e(TAG, "TUN read error: $e")
        }
        // Diagnostic saat loop exit — bantu debug kalau masih 0 pkt
        if (pktCount == 0L) {
            AppLog.add("[VPN] ⚠️ Loop exit: 0 pkt! fd non-blocking atau MLBB bypass VPN.")
        }
        AppLog.add("[VPN] tunReadLoop exit — $pktCount pkt total dibaca")
        Log.i(TAG, "TUN read loop ended after $pktCount packets")
    }

    /**
     * Paksa TUN fd ke BLOCKING mode.
     * Android VpnService.Builder.establish() kadang returns fd dalam O_NONBLOCK state.
     * Kalau non-blocking, FileInputStream.read() langsung return -1 (EAGAIN) → loop exit diam-diam.
     */
    private fun enforceFdBlocking(fd: ParcelFileDescriptor) {
        try {
            // Android public SDK: Os.fcntlInt (bukan fcntl) untuk F_GETFL / F_SETFL
            val flags = Os.fcntlInt(fd.fileDescriptor, OsConstants.F_GETFL, 0)
            if (flags and OsConstants.O_NONBLOCK != 0) {
                Os.fcntlInt(fd.fileDescriptor, OsConstants.F_SETFL, flags and OsConstants.O_NONBLOCK.inv())
                AppLog.add("[VPN] TUN fd: non-blocking → BLOCKING ✓ (flags=0x${flags.toString(16)})")
            } else {
                AppLog.add("[VPN] TUN fd: sudah blocking (flags=0x${flags.toString(16)})")
            }
        } catch (e: Exception) {
            AppLog.add("[VPN] Set blocking gagal (lanjut): $e")
        }
    }

    private fun handleTunPacket(buf: ByteArray, len: Int) {
        // Log very first packet ever received
        if (firstPktLogged.compareAndSet(false, true)) {
            val proto = if (buf.size > 9) (buf[9].toInt() and 0xFF) else -1
            AppLog.add("[VPN] 🎯 Paket PERTAMA masuk TUN! proto=$proto len=$len")
        }

        with(IpTcpPacket) {
            if (!isTcp(buf)) {
                val proto = if (buf.size > 9) (buf[9].toInt() and 0xFF) else -1
                // ── UDP interceptor untuk BBC Gift (port 30190) ───────────────
                if (proto == 17 && buf.size >= 28) {
                    val udpSrcPort = ((buf[20].toInt() and 0xFF) shl 8) or (buf[21].toInt() and 0xFF)
                    val udpDstPort = ((buf[22].toInt() and 0xFF) shl 8) or (buf[23].toInt() and 0xFF)
                    val udpPayloadLen = len - 28
                    // LOG SEMUA UDP — diagnosa port/IP yang dipakai gift 9b5e
                    if (udpPayloadLen >= 8) {
                        val srvIpForLog = IpTcpPacket.intToIp(IpTcpPacket.dstIp(buf))
                        val opHexUdp = buf.slice(32..35).joinToString("") { "%02x".format(it) }
                        AppLog.add("[VPN] 📦 UDP $udpSrcPort→$srvIpForLog:$udpDstPort len=$udpPayloadLen op=$opHexUdp")
                    }
                    if (udpDstPort == BBC_PORT) {
                        handleUdpBbcGift(buf, len, udpSrcPort, udpDstPort)
                    }
                }
                return   // skip UDP / ICMP selain yang sudah ditangani atas
            }
            tunRxTcp.incrementAndGet()

            val dstPort  = dstPort(buf)
            val srcPort  = srcPort(buf)
            val mlbbIp   = srcIp(buf)
            val mlbbPort = srcPort
            val srvIp    = dstIp(buf)
            val srvPort  = dstPort
            val isGame   = (dstPort == GAME_PORT || dstPort == BBC_PORT)

            val key = sessionKey(mlbbIp, mlbbPort, srvIp)

            val session = sessions.getOrPut(key) {
                val srvIpStr = IpTcpPacket.intToIp(srvIp)
                Log.d(TAG, "New session mlbb:$mlbbPort → $srvIpStr:$srvPort (game=$isGame)")
                // Log SEMUA koneksi baru (bukan hanya port 10003) untuk diagnosa
                AppLog.add("[VPN] Sesi baru: port $mlbbPort → $srvIpStr:$srvPort${if (isGame) " 🎮" else ""}")
                MlbbTcpSession(
                    mlbbIp = mlbbIp, mlbbPort = mlbbPort,
                    serverIp = srvIp, serverPort = srvPort,
                    gamePortOnly = isGame,
                    writeToTun = ::writeToTun,
                    vpnService = this@MlbbVpnService,
                    onClosed = { sessions.remove(key) }
                ).also { newSess ->
                    // Assign ke SEMUA sesi — E49E bisa datang dari koneksi lobby/auth
                    newSess.onSessionToken = { token, ip ->
                        capturedSessionToken = token
                        capturedServerIp = ip
                        AppLog.add("[VPN] 🔑 Token tersimpan dari $ip! Siap Auto Klaim VG.")
                    }
                }
            }

            session.onPacket(buf, len)
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // UDP BBC Gift interceptor
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Intercept UDP datagram ke port 30190 (BBC Gift / Live Stream gift).
     * Extract payload, scan opcode 9b5e, swap Receiver ID jika InjectionEngine aktif,
     * lalu forward ke server via protected DatagramSocket.
     *
     * buf = raw IP datagram dari TUN (IP header 20B + UDP header 8B + payload)
     */
    private fun handleUdpBbcGift(buf: ByteArray, len: Int, @Suppress("UNUSED_PARAMETER") srcPort: Int, dstPort: Int) {
        // IP header = 20 bytes, UDP header = 8 bytes → payload mulai offset 28
        val payloadOffset = 28
        if (len < payloadOffset + 1) return  // datagram terlalu pendek

        val payloadLen = len - payloadOffset
        val payload = buf.copyOfRange(payloadOffset, payloadOffset + payloadLen)

        // Ambil server IP dari IP header (offset 16–19)
        val srvIpInt = IpTcpPacket.dstIp(buf)
        val srvIpStr = IpTcpPacket.intToIp(srvIpInt)

        // Log hex payload untuk diagnosa opcode
        val hexPreview = payload.take(16).joinToString(" ") { "%02x".format(it) }
        val opHex = if (payloadLen >= 8) payload.slice(4..7).joinToString("") { "%02x".format(it) } else "????"
        AppLog.add("[VPN] 📡 UDP→$srvIpStr:$dstPort len=$payloadLen op=$opHex | $hexPreview")

        // Scan & patch via InjectionEngine (sama seperti TCP path)
        val patched = InjectionEngine.processClientPacket(payload, payloadLen)

        // Log capture untuk diagnosa
        PakatKirim.logCapture("C→S[UDP]", patched)

        if (!patched.contentEquals(payload)) {
            // Receiver ID berhasil di-swap
            AppLog.add("[INJ] ✅ Receiver swap via UDP → $srvIpStr:$dstPort")
        }

        // Forward ke server via protected DatagramSocket
        // (bypass TUN agar tidak loop kembali)
        try {
            val sock = DatagramSocket()
            protect(sock)   // bypass VPN untuk socket ini
            val addr = InetAddress.getByName(srvIpStr)
            val pkt = DatagramPacket(patched, patched.size, addr, dstPort)
            sock.send(pkt)
            sock.close()
        } catch (e: Exception) {
            AppLog.add("[VPN] UDP forward error: $e")
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // TUN write (called from multiple threads)
    // ─────────────────────────────────────────────────────────────────────

    fun writeToTun(pkt: ByteArray) {
        synchronized(tunLock) {
            try {
                tunOut?.write(pkt)
            } catch (e: Exception) {
                if (running.get()) Log.e(TAG, "TUN write failed: $e") else Unit
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Injection entry point (called from VpnInjectorManager)
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Find the first established session toward any Moonton server and
     * inject [pkt] (a raw MLBB protocol packet from MlbbPacketCrafter).
     * Returns true if at least one session accepted the packet.
     */
    fun inject(pkt: ByteArray): Boolean {
        var injected = false
        for (session in sessions.values) {
            if (session.gamePortOnly && session.isEstablished()) {
                if (session.inject(pkt)) {
                    injected = true
                    AppLog.add("[VPN] Packet dikirim ke server (${pkt.size} byte)")
                    break   // inject into the first live game session only
                }
            }
        }
        if (!injected) {
            val gameSessions = sessions.values.count { it.gamePortOnly }
            Log.w(TAG, "inject: no established game session (${sessions.size} total, $gameSessions game)")
            if (gameSessions == 0) {
                AppLog.add("[VPN] Inject gagal: belum ada sesi port 10003 — masuk MLBB & Ganti Server setelah VPN aktif")
            } else {
                AppLog.add("[VPN] Inject gagal: $gameSessions sesi game ada tapi belum ESTABLISHED (masih handshake)")
            }
        }
        return injected
    }

    /**
     * Inject paket tanpa patch appSeq (paket dengan seq sudah di-embed, mis. klaim 3 reward).
     * Return true kalau berhasil dikirim ke sesi game aktif.
     */
    fun injectRaw(pkt: ByteArray): Boolean {
        for (session in sessions.values) {
            if (session.gamePortOnly && session.isEstablished()) {
                if (session.injectRaw(pkt)) {
                    AppLog.add("[VPN] Raw packet dikirim (${pkt.size}B)")
                    return true
                }
            }
        }
        // v20: diagnostic detail — tampilkan state tiap sesi supaya root cause jelas
        val diag = if (sessions.isEmpty()) "kosong" else
            sessions.values.joinToString(", ") {
                "p${it.mlbbPort}→${it.serverPort}(g=${it.gamePortOnly},e=${it.isEstablished()})"
            }
        AppLog.add("[VPN] injectRaw gagal: tidak ada sesi game ESTABLISHED. Sesi[${sessions.size}]: $diag")
        return false
    }

    /**
     * Find an established TCP session connected to [subnetAddr]/[maskBits].
     * Used to find the BBC entity gift session (158.140.170.0/24).
     * [subnetAddr] adalah Int signed Kotlin, e.g. 0x9E8CAA00.toInt() untuk 158.140.170.0
     */
    fun findSessionByServerSubnet(subnetAddr: Int, maskBits: Int): MlbbTcpSession? {
        val mask = if (maskBits >= 32) -1 else (-1 shl (32 - maskBits))
        val subnet = subnetAddr and mask
        return sessions.values.firstOrNull { sess ->
            sess.isEstablished() && (sess.serverIp and mask) == subnet
        }
    }

    /**
     * Poll sampai ada sesi game-port (10003) yang ESTABLISHED, atau timeout.
     * Dipanggil dari KlaimTCP sebelum inject agar tidak gagal race.
     */
    fun waitForEstablishedGameSession(timeoutMs: Long = 8_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var waited = 0L
        while (System.currentTimeMillis() < deadline) {
            if (sessions.values.any { it.gamePortOnly && it.isEstablished() }) {
                if (waited > 0) AppLog.add("[VPN] Sesi game ESTABLISHED setelah ${waited}ms wait")
                return true
            }
            Thread.sleep(200)
            waited += 200
        }
        val diag = if (sessions.isEmpty()) "kosong" else
            sessions.values.joinToString(", ") {
                "p${it.mlbbPort}→${it.serverPort}(g=${it.gamePortOnly},e=${it.isEstablished()})"
            }
        AppLog.add("[VPN] waitForEstablishedGameSession TIMEOUT ${timeoutMs}ms. Sesi[${sessions.size}]: $diag")
        return false
    }

    fun isRunning() = running.get()

    /** Return the first established game-port session, or null. */
    fun getActiveGameSession(): MlbbTcpSession? =
        sessions.values.firstOrNull { it.gamePortOnly && it.isEstablished() }

    // ─────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun sessionKey(mlbbIp: Int, mlbbPort: Int, srvIp: Int): Long =
        (mlbbIp.toLong() and 0xFFFFFFFFL shl 32) or
        ((mlbbPort.toLong() and 0xFFFFL) shl 16) or
        (srvIp.toLong() and 0xFFFFL)   // low 16 bits of server IP — enough to distinguish

    private fun createNotifChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                NOTIF_CHANNEL, "MLBB VPN", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Background interceptor" }
            getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(ch)
        }
    }

    private fun buildNotif(): Notification {
        val stopIntent = Intent(this, MlbbVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val pi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, NOTIF_CHANNEL)
            .setContentTitle("MLBB Interceptor aktif")
            .setContentText("Mengintersep port 10003")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .addAction(Notification.Action.Builder(null, "Stop", pi).build())
            .setOngoing(true)
            .build()
    }
}
