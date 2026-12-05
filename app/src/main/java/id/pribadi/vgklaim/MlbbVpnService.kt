// MlbbVpnService.kt — VPN TUN khusus MLBB (com.mobile.legends)
// Hanya paket dari/ke port 10003 (game server) yang diproses.
// Referensi arsitektur: PCAPdroid CaptureService.java (addAllowedApplication)

package id.pribadi.vgklaim

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MlbbVpnService : VpnService() {

    companion object {
        const val MLBB_PKG   = "com.mobile.legends"
        const val GAME_PORT  = 10003
        const val ACTION_START = "id.pribadi.vgklaim.START_VPN"
        const val ACTION_STOP  = "id.pribadi.vgklaim.STOP_VPN"
        private const val VPN_ADDR = "10.0.0.2"       // TUN interface address
        private const val MTU      = 32767

        @Volatile var instance: MlbbVpnService? = null

        // v22: Pre-connect socket — diisi saat sesi auth selesai, dipakai sesi game berikutnya
        val pendingGameSocket  = AtomicReference<Socket?>(null)
        val preConnectPending  = AtomicBoolean(false)
    }

    private var tun: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)
    private val sessions = ConcurrentHashMap<String, MlbbTcpSession>()
    private var readerThread: Thread? = null

    // ----------------------------------------------------------------
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture()
            ACTION_STOP  -> stopCapture()
        }
        return START_STICKY
    }

    // ----------------------------------------------------------------
    private fun startCapture() {
        if (running.getAndSet(true)) return
        instance = this

        try {
            val builder = Builder()
                .setMtu(MTU)
                .addAddress(VPN_ADDR, 32)
                .addRoute("0.0.0.0", 0)      // semua traffic → TUN
                .setSession("VGKlaim")

            try {
                builder.addAllowedApplication(MLBB_PKG)
            } catch (e: Exception) {
                AppLog.add("[VPN] MLBB tidak terinstal: ${e.message}")
                running.set(false)
                instance = null
                stopSelf()
                return
            }

            val fd = builder.establish()
            if (fd == null) {
                AppLog.add("[VPN] Gagal membuka TUN interface")
                running.set(false)
                instance = null
                stopSelf()
                return
            }
            tun = fd
            VpnManager.setRunning(true)
            AppLog.add("[VPN] Aktif — hanya traffic MLBB port $GAME_PORT yang dicatat")

            val tunOut = FileOutputStream(fd.fileDescriptor)
            readerThread = Thread({
                packetLoop(FileInputStream(fd.fileDescriptor), tunOut)
            }, "vpn-reader").also { it.isDaemon = true; it.start() }

        } catch (e: Exception) {
            AppLog.add("[VPN] Start error: ${e.message}")
            running.set(false)
            instance = null
            stopSelf()
        }
    }

    // ----------------------------------------------------------------
    private fun packetLoop(tunIn: FileInputStream, tunOut: FileOutputStream) {
        val buf = ByteArray(MTU)
        while (running.get()) {
            try {
                val len = tunIn.read(buf)
                if (len < 20) continue
                handlePacket(buf, len, tunOut)
            } catch (e: Exception) {
                if (running.get()) AppLog.add("[VPN] Baca paket error: ${e.message}")
                break
            }
        }
    }

    // ----------------------------------------------------------------
    private fun handlePacket(buf: ByteArray, len: Int, tunOut: FileOutputStream) {
        val version = (buf[0].toInt() and 0xFF) shr 4
        if (version != 4) return                             // IPv4 only

        val ipHdrLen = (buf[0].toInt() and 0x0F) * 4
        val proto    = buf[9].toInt() and 0xFF
        if (proto != 6) return                               // TCP only
        if (len < ipHdrLen + 20) return

        val srcIp   = getI32(buf, 12)
        val dstIp   = getI32(buf, 16)
        val srcPort = getU16(buf, ipHdrLen)
        val dstPort = getU16(buf, ipHdrLen + 2)

        // Hanya port game MLBB
        if (dstPort != GAME_PORT && srcPort != GAME_PORT) return

        val seqNum  = getU32(buf, ipHdrLen + 4)
        val tcpOff  = ((buf[ipHdrLen + 12].toInt() and 0xFF) shr 4) * 4
        val flags   = buf[ipHdrLen + 13].toInt() and 0xFF
        val payStart = ipHdrLen + tcpOff
        val payload  = if (len > payStart) buf.copyOfRange(payStart, len) else ByteArray(0)

        val key = "$srcIp:$srcPort→$dstIp:$dstPort"

        val isSyn = (flags and 0x02) != 0
        val isAck = (flags and 0x10) != 0
        val isFin = (flags and 0x01) != 0
        val isRst = (flags and 0x04) != 0

        when {
            isRst -> {
                sessions.remove(key)?.close()
            }
            isSyn && !isAck -> {
                // Koneksi baru: buat sesi proxy
                val sess = MlbbTcpSession(
                    svc        = this,
                    tunOut     = tunOut,
                    clientIp   = srcIp,
                    clientPort = srcPort,
                    serverIp   = dstIp,
                    serverPort = dstPort,
                    clientInitSeq = seqNum
                )
                sessions[key] = sess
                sess.handleSyn()
            }
            isFin -> {
                sessions.remove(key)?.handleFin(seqNum)
            }
            payload.isNotEmpty() -> {
                sessions[key]?.handleData(payload, seqNum)
            }
        }
    }

    // ----------------------------------------------------------------
    fun stopCapture() {
        if (!running.getAndSet(false)) return
        sessions.values.forEach { it.close() }
        sessions.clear()
        readerThread?.interrupt()
        readerThread = null
        tun?.close()
        tun = null
        VpnManager.setRunning(false)
        instance = null
        AppLog.add("[VPN] Dihentikan")
        stopSelf()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    // expose protect() untuk MlbbTcpSession
    fun protect(socket: java.net.Socket): Boolean =
        protect(socket.fileDescriptor.fd)

    // ----------------------------------------------------------------
    private fun getU16(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun getI32(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or
        ((b[o + 1].toInt() and 0xFF) shl 16) or
        ((b[o + 2].toInt() and 0xFF) shl 8) or
        (b[o + 3].toInt() and 0xFF)

    private fun getU32(b: ByteArray, o: Int) = getI32(b, o).toLong() and 0xFFFFFFFFL
}
