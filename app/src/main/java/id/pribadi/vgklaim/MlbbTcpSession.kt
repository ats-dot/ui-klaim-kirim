// MlbbTcpSession.kt — Proxy TCP satu koneksi MLBB port 10003
// Menghubungkan client (via TUN fd) ke server MLBB asli,
// membaca payload dua arah dan logging ke PakatKirim

package id.pribadi.vgklaim

import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class MlbbTcpSession(
    private val svc: MlbbVpnService,
    private val tunOut: FileOutputStream,
    private val clientIp: Int,
    private val clientPort: Int,
    private val serverIp: Int,
    private val serverPort: Int,
    private val clientInitSeq: Long            // SEQ dari paket SYN klien
) {
    // Seq kita (sisi server) — seed dari waktu agar tidak bentrok
    private var mySeq: Long = (System.currentTimeMillis() and 0xFFFFFFFFL)
    // Ack yang akan kita kirim balik ke klien
    @Volatile private var myAck: Long = 0L

    private var realSocket: Socket? = null
    private var realIn: InputStream? = null
    private val closed = AtomicBoolean(false)

    // ----------------------------------------------------------------
    // Handshake: tangani SYN → hubungkan ke server → kirim SYN-ACK
    // ----------------------------------------------------------------
    fun handleSyn() {
        try {
            val dstAddr = InetAddress.getByAddress(intToBytes(serverIp))
            val sock = Socket()
            svc.protect(sock)                           // bypass VPN loop
            sock.connect(InetSocketAddress(dstAddr, serverPort), 10_000)
            realSocket = sock
            realIn = sock.getInputStream()

            // SYN-ACK: ack = clientInitSeq + 1
            myAck = inc32(clientInitSeq)
            sendTcp(FLAG_SYN or FLAG_ACK, mySeq, myAck, null)
            mySeq = inc32(mySeq)

            // Thread baca dari server MLBB → kirim ke klien via TUN
            Thread({ serverReadLoop() }, "mlbb-s2c-$clientPort").apply {
                isDaemon = true; start()
            }

            AppLog.add("[VPN] Sesi TCP $clientPort→${intToIp(serverIp)}:$serverPort terbuka")
        } catch (e: Exception) {
            AppLog.add("[VPN] Gagal konek server: ${e.message}")
            close()
        }
    }

    // ----------------------------------------------------------------
    // Data dari klien (C→S): teruskan ke server MLBB asli + log
    // ----------------------------------------------------------------
    fun handleData(payload: ByteArray, seqNum: Long) {
        if (closed.get() || payload.isEmpty()) return
        try {
            if (PakatKirim.siapTangkap) PakatKirim.logCapture("C→S", payload)
            realSocket?.getOutputStream()?.also { it.write(payload); it.flush() }
            myAck = addLen32(seqNum, payload.size)
            sendTcp(FLAG_ACK, mySeq, myAck, null)
        } catch (e: Exception) {
            if (!closed.get()) AppLog.add("[VPN] data C→S error: ${e.message}")
            close()
        }
    }

    // ----------------------------------------------------------------
    // FIN dari klien
    // ----------------------------------------------------------------
    fun handleFin(seqNum: Long) {
        if (closed.get()) return
        try {
            myAck = inc32(seqNum)
            sendTcp(FLAG_FIN or FLAG_ACK, mySeq, myAck, null)
        } catch (_: Exception) {}
        close()
    }

    // ----------------------------------------------------------------
    // Loop baca data dari server MLBB → teruskan ke klien via TUN
    // ----------------------------------------------------------------
    private fun serverReadLoop() {
        val buf = ByteArray(32_768)
        try {
            val inp = realIn ?: return
            while (!closed.get()) {
                val len = inp.read(buf)
                if (len <= 0) break
                val data = buf.copyOf(len)
                if (PakatKirim.siapTangkap) {
                    try { PakatKirim.logCapture("S→C", data) } catch (_: Exception) {}
                }
                sendTcp(FLAG_PSH or FLAG_ACK, mySeq, myAck, data)
                mySeq = addLen32(mySeq, len)
            }
        } catch (e: Exception) {
            if (!closed.get()) AppLog.add("[VPN] data S→C error: ${e.message}")
        }
        // Server tutup koneksi
        if (!closed.get()) {
            try { sendTcp(FLAG_FIN or FLAG_ACK, mySeq, myAck, null) } catch (_: Exception) {}
            close()
        }
    }

    fun close() {
        if (closed.getAndSet(true)) return
        try { realSocket?.close() } catch (_: Exception) {}
        AppLog.add("[VPN] Sesi TCP $clientPort ditutup")
    }

    // ----------------------------------------------------------------
    // Bangun paket TCP + tulis ke TUN fd
    // ----------------------------------------------------------------
    private fun sendTcp(flags: Int, seq: Long, ack: Long, payload: ByteArray?) {
        val payLen = payload?.size ?: 0
        val pktLen = IP_HDR + TCP_HDR + payLen
        val pkt = ByteArray(pktLen)

        // ---- IP header (20 bytes) ----
        pkt[0]  = 0x45.toByte()           // version=4, IHL=5
        pkt[1]  = 0x00.toByte()           // DSCP/ECN
        setU16(pkt, 2, pktLen)
        setU16(pkt, 4, 0)                 // ID
        setU16(pkt, 6, 0x4000)            // DF flag
        pkt[8]  = 64.toByte()             // TTL
        pkt[9]  = 6.toByte()              // TCP
        setU16(pkt, 10, 0)               // checksum placeholder
        setI32(pkt, 12, serverIp)         // src = server
        setI32(pkt, 16, clientIp)         // dst = client
        setU16(pkt, 10, ipChecksum(pkt))

        // ---- TCP header (20 bytes) ----
        val t = IP_HDR
        setU16(pkt, t,     serverPort)    // src port
        setU16(pkt, t + 2, clientPort)    // dst port
        setU32(pkt, t + 4, seq)           // seq
        setU32(pkt, t + 8, ack)           // ack
        pkt[t + 12] = 0x50.toByte()       // data offset = 5 (20 bytes)
        pkt[t + 13] = flags.toByte()
        setU16(pkt, t + 14, 65535)        // window
        setU16(pkt, t + 16, 0)           // checksum placeholder
        setU16(pkt, t + 18, 0)           // urgent

        payload?.copyInto(pkt, IP_HDR + TCP_HDR)

        setU16(pkt, t + 16, tcpChecksum(pkt, payLen))

        try {
            synchronized(tunOut) { tunOut.write(pkt); tunOut.flush() }
        } catch (e: Exception) {
            if (!closed.get()) AppLog.add("[VPN] tunOut error: ${e.message}")
        }
    }

    // ---- IP checksum ----
    private fun ipChecksum(pkt: ByteArray): Int {
        var s = 0L
        for (i in 0 until 10 step 2)
            s += (((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)).toLong()
        // skip bytes 10-11 (checksum field itself)
        for (i in 12 until IP_HDR step 2)
            s += (((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)).toLong()
        while (s shr 16 != 0L) s = (s and 0xFFFF) + (s shr 16)
        return (s.inv() and 0xFFFF).toInt()
    }

    // ---- TCP checksum dengan pseudo-header ----
    private fun tcpChecksum(pkt: ByteArray, payLen: Int): Int {
        val tcpLen = TCP_HDR + payLen
        // pseudo-header: srcIP(4) dstIP(4) zero(1) proto(1) tcpLen(2)
        val ph = ByteArray(12 + tcpLen)
        setI32(ph, 0, serverIp)
        setI32(ph, 4, clientIp)
        ph[8] = 0; ph[9] = 6
        setU16(ph, 10, tcpLen)
        pkt.copyInto(ph, 12, IP_HDR, IP_HDR + tcpLen)

        var s = 0L
        var i = 0
        while (i < ph.size - 1) {
            s += (((ph[i].toInt() and 0xFF) shl 8) or (ph[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (ph.size % 2 != 0) s += (ph.last().toInt() and 0xFF).toLong() shl 8
        while (s shr 16 != 0L) s = (s and 0xFFFF) + (s shr 16)
        return (s.inv() and 0xFFFF).toInt()
    }

    // ---- Helper byte manipulation ----
    private fun setU16(b: ByteArray, o: Int, v: Int) {
        b[o]     = ((v shr 8) and 0xFF).toByte()
        b[o + 1] = (v and 0xFF).toByte()
    }
    private fun setI32(b: ByteArray, o: Int, v: Int) {
        b[o]     = ((v shr 24) and 0xFF).toByte()
        b[o + 1] = ((v shr 16) and 0xFF).toByte()
        b[o + 2] = ((v shr 8) and 0xFF).toByte()
        b[o + 3] = (v and 0xFF).toByte()
    }
    private fun setU32(b: ByteArray, o: Int, v: Long) = setI32(b, o, v.toInt())
    private fun inc32(v: Long)                  = (v + 1L) and 0xFFFFFFFFL
    private fun addLen32(v: Long, n: Int)       = (v + n.toLong()) and 0xFFFFFFFFL
    private fun intToBytes(v: Int)              = byteArrayOf(
        (v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()
    )
    private fun intToIp(v: Int) =
        "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"

    companion object {
        private const val IP_HDR   = 20
        private const val TCP_HDR  = 20
        private const val FLAG_FIN = 0x01
        private const val FLAG_SYN = 0x02
        private const val FLAG_RST = 0x04
        private const val FLAG_PSH = 0x08
        private const val FLAG_ACK = 0x10
    }
}
