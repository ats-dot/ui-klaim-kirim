package id.pribadi.vgklaim

import android.net.VpnService
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/*
 * User-space TCP session for one MLBB → game-server connection.
 *
 * The VPN TUN loop hands raw IP/TCP packets here.  We:
 *   1. Run the TCP handshake with MLBB (forge SYN-ACK etc. via TUN writes).
 *   2. Maintain a real (protected) Socket to the actual game server.
 *   3. Bidirectionally proxy the byte streams.
 *   4. Track the MLBB application-level SEQ (byte[10]) so inject() uses
 *      the correct next value and patches the following real packet.
 *
 * Threading:
 *   - onPacket() is called from the TUN-reader thread.  It must NOT block.
 *   - server→MLBB forwarding runs on its own daemon thread.
 *   - inject() can be called from any thread.
 */
class MlbbTcpSession(
    val mlbbIp: Int,
    val mlbbPort: Int,
    val serverIp: Int,
    val serverPort: Int,
    /** true → track MLBB appSeq & support inject(); false → plain TCP pass-through */
    val gamePortOnly: Boolean = true,
    private val writeToTun: (ByteArray) -> Unit,
    private val vpnService: VpnService,
    private val onClosed: () -> Unit
) {
    companion object {
        private const val TAG = "MlbbSession"
        // Max sane MLBB game-protocol packet length (heuristic)
        private const val MAX_MLBB_PKT = 4096
    }

    // ─── TCP state machine ────────────────────────────────────────────────

    private enum class State { SYN_RCVD, ESTABLISHED, FIN_WAIT, CLOSED }

    @Volatile private var state = State.SYN_RCVD

    // Sequence numbers (32-bit wrapping, stored as Long to avoid sign issues)
    private var ourSeq  = (System.nanoTime() and 0xFFFFFFFFL)   // our ISN
    private var mlbbNextSeq = 0L  // next byte we expect from MLBB (cumulative ACK)

    // ─── Application-level SEQ tracking ──────────────────────────────────

    // Last MLBB-protocol appSeq (byte[10]) seen from MLBB's stream.
    private val lastAppSeq = AtomicInteger(-1)

    // After inject(): increment the NEXT outgoing real packet's byte[10] by 1
    // so the server never sees two packets with the same appSeq.
    // Jumlah seq yang perlu di-bump pada paket real MLBB berikutnya.
    // 0 = tidak ada bump. Bertambah 1 tiap inject/injectRaw dilakukan.
    @Volatile private var pendingSeqBump = 0

    // ─── Upstream socket to real game server ──────────────────────────────

    @Volatile private var serverSocket: Socket? = null
    @Volatile private var serverOut: OutputStream? = null
    @Volatile private var serverIn: InputStream? = null

    // ─── Closed flag ──────────────────────────────────────────────────────

    @Volatile private var closed = false

    // ─── Token capture / data intercept callbacks ─────────────────────────

    /** Invoked once per session when 924E session token is captured. */
    @Volatile var onSessionToken: ((token: ByteArray, serverIp: String) -> Unit)? = null

    /** Invoked for every data chunk received from server on a game-port session. */
    @Volatile var onServerData: ((data: ByteArray) -> Unit)? = null

    // ─── Stream buffer untuk 924E detection (mengatasi TCP fragmentation) ─
    // 924E packet bisa terpotong di dua input.read() — akumulasi stream supaya
    // scanner bisa menemukan opcode + body meskipun datang di chunk berbeda.
    private val srvBuf = java.io.ByteArrayOutputStream(32768)
    @Volatile private var found924E = false
    @Volatile private var srvFirstDump = false  // sudah dump hex pertama?

    // ─────────────────────────────────────────────────────────────────────
    // Public API
    // ─────────────────────────────────────────────────────────────────────

    fun isEstablished() = state == State.ESTABLISHED

    /**
     * Called by the TUN loop for every IP/TCP packet addressed to this session.
     * Must return quickly (no blocking I/O).
     */
    fun onPacket(pkt: ByteArray, len: Int) {
        if (closed) return
        with(IpTcpPacket) {
            when {
                isRst(pkt)                                   -> { close("RST dari MLBB"); return }
                isSyn(pkt) && !isAck(pkt)
                        && state == State.SYN_RCVD           -> handleSyn(pkt)
                // 3-way ACK — no payload, just complete handshake
                isAck(pkt) && !isPsh(pkt)
                        && state == State.SYN_RCVD           -> handleHandshakeAck()
                // Data (PSH+ACK or ACK with payload) while established
                state == State.ESTABLISHED
                        && payloadLen(pkt, len) > 0          -> handleData(pkt, len)
                // Pure ACK while established (server ACK received by MLBB): ignore
                isAck(pkt) && state == State.ESTABLISHED     -> { /* ack, skip */ }
                isFin(pkt) && state == State.ESTABLISHED     -> handleFin(pkt)
            }
        }
    }

    /**
     * Inject a raw MLBB-protocol packet (from MlbbPacketCrafter) into the
     * MLBB→Server direction.  byte[10] (appSeq) is patched here with the
     * correct next value.
     *
     * Returns false if the session is not yet established.
     */
    fun inject(pkt: ByteArray): Boolean {
        if (state != State.ESTABLISHED) return false
        val out = serverOut ?: return false

        val cur = lastAppSeq.get()
        val next = if (cur < 0) 0x01 else (cur + 1) and 0xFF

        val patched = pkt.copyOf()
        patched[10] = next.toByte()

        return try {
            synchronized(out) { out.write(patched) }
            pendingSeqBump += 1   // next real MLBB packet will get +1 bump
            Log.i(TAG, "Injected ${patched.size}B appSeq=$next port=$mlbbPort")
            true
        } catch (e: IOException) {
            Log.e(TAG, "inject write failed: $e")
            close("inject IOException: $e")
            false
        }
    }

    /**
     * Inject paket MLBB langsung tanpa patch appSeq byte[10].
     * Pakai ini kalau seq sudah di-embed manual di body (mis. klaim paket 2-byte seq).
     * Tiap call menambah pendingSeqBump sehingga paket real MLBB berikutnya naik 1.
     */
    fun injectRaw(pkt: ByteArray): Boolean {
        if (state != State.ESTABLISHED) return false
        val out = serverOut ?: return false
        return try {
            synchronized(out) { out.write(pkt) }
            // FIX v35: hanya bump untuk klaim-type (02 01 prefix di byte[8-9]).
            // BUG LAMA: bump naik untuk SEMUA inject termasuk topup non-klaim-type (a19a, cf63, a6f9) →
            // setelah topup inject (4 paket), pendingSeqBump=4 → MLBB klaim-type berikutnya seq naik 4 → server disconnect game.
            if (pkt.size >= 10 && pkt[8] == 0x02.toByte() && pkt[9] == 0x01.toByte()) {
                pendingSeqBump += 1
                Log.i(TAG, "injectRaw klaim-type ${pkt.size}B port=$mlbbPort (pendingBump=$pendingSeqBump)")
            } else {
                Log.i(TAG, "injectRaw non-klaim ${pkt.size}B port=$mlbbPort (pendingBump unchanged=$pendingSeqBump)")
            }
            true
        } catch (e: IOException) {
            Log.e(TAG, "injectRaw write failed: $e")
            close("injectRaw IOException: $e")
            false
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // TCP handlers
    // ─────────────────────────────────────────────────────────────────────

    private fun handleSyn(pkt: ByteArray) {
        val clientIsn = IpTcpPacket.tcpSeq(pkt)
        mlbbNextSeq = (clientIsn + 1) and 0xFFFFFFFFL

        // Connect to real game server on a separate thread so we don't
        // block the TUN loop.  MLBB's kernel will retransmit SYN if we're
        // slow; we respond only after the upstream connection is ready.
        thread(name = "mlbb-connect-$mlbbPort", isDaemon = true) {
            connectToServer()
        }
    }

    private fun connectToServer() {
        try {
            // v22: sesi game-port coba pakai pre-connected socket dulu (hindari TIME_WAIT).
            // Pre-connect dibuat di serverReadLoop() auth session saat server tutup koneksi.
            val preConSvc = if (gamePortOnly) vpnService as? MlbbVpnService else null

            val sock: Socket
            val preSock = preConSvc?.pendingGameSocket?.getAndSet(null)
                ?.takeIf { it.isConnected && !it.isClosed }

            sock = when {
                preSock != null -> {
                    // Pre-connect sudah siap — langsung pakai, skip handshake baru
                    AppLog.add("[VPN] ✅ Pre-connect dipakai langsung localPort=${preSock.localPort} port=$mlbbPort")
                    preSock
                }
                preConSvc != null -> {
                    // Poll hanya kalau pre-connect memang sedang jalan (flag=true),
                    // supaya sesi auth pertama (yang tidak punya pre-connect) langsung
                    // connect normal tanpa buang waktu 1500ms.
                    val isPending = preConSvc.preConnectPending.get()
                    if (!isPending) {
                        // Tidak ada pre-connect in-flight → koneksi normal langsung
                        AppLog.add("[VPN] Tidak ada pre-connect pending → normal connect port=$mlbbPort")
                        val s = Socket()
                        vpnService.protect(s)
                        s.connect(InetSocketAddress(InetAddress.getByName(IpTcpPacket.intToIp(serverIp)), serverPort), 8_000)
                        s
                    } else {
                        // Pre-connect sedang jalan — poll sampai ready atau flag clear (gagal)
                        var waited = 0
                        var candidate: Socket? = null
                        while (waited < 1_500 && !closed) {
                            Thread.sleep(10)
                            waited += 10
                            candidate = preConSvc.pendingGameSocket.getAndSet(null)
                                ?.takeIf { it.isConnected && !it.isClosed }
                            if (candidate != null) break
                            // Kalau flag sudah false (pre-connect selesai/gagal), ambil socket terakhir
                            if (!preConSvc.preConnectPending.get()) {
                                candidate = preConSvc.pendingGameSocket.getAndSet(null)
                                    ?.takeIf { it.isConnected && !it.isClosed }
                                break
                            }
                        }
                        if (candidate != null) {
                            AppLog.add("[VPN] ✅ Pre-connect dipakai setelah ${waited}ms localPort=${candidate.localPort} port=$mlbbPort")
                            candidate
                        } else {
                            // Pre-connect gagal/timeout → fallback normal connect
                            AppLog.add("[VPN] ⚠️ Pre-connect gagal/timeout ${waited}ms — fallback normal connect port=$mlbbPort")
                            val s = Socket()
                            vpnService.protect(s)
                            s.connect(InetSocketAddress(InetAddress.getByName(IpTcpPacket.intToIp(serverIp)), serverPort), 8_000)
                            s
                        }
                    }
                }
                else -> {
                    // Bukan game-port session (auth/BBC) — koneksi normal
                    val s = Socket()
                    vpnService.protect(s)
                    s.connect(InetSocketAddress(InetAddress.getByName(IpTcpPacket.intToIp(serverIp)), serverPort), 8_000)
                    s
                }
            }

            serverSocket = sock
            serverOut = sock.getOutputStream()
            serverIn  = sock.getInputStream()
            PakatKirim.logServerInfo(IpTcpPacket.intToIp(serverIp), serverPort)

            // Send SYN-ACK to MLBB
            val synAck = IpTcpPacket.craft(
                srcIp = serverIp, srcPort = serverPort,
                dstIp = mlbbIp,   dstPort = mlbbPort,
                seq = ourSeq, ack = mlbbNextSeq,
                flags = 0x12,   // SYN+ACK
                mssOpt = true
            )
            ourSeq = (ourSeq + 1) and 0xFFFFFFFFL
            writeToTun(synAck)
            Log.d(TAG, "SYN-ACK sent port=$mlbbPort server=${IpTcpPacket.intToIp(serverIp)}")

            // Start server-read thread
            thread(name = "mlbb-srvread-$mlbbPort", isDaemon = true) { serverReadLoop() }

        } catch (e: Exception) {
            Log.e(TAG, "Connect to server failed: $e")
            AppLog.add("[VPN] Gagal konek ke server port=$mlbbPort: $e")
            sendRst()
            close("connectToServer gagal: $e")
        }
    }

    private fun handleHandshakeAck() {
        state = State.ESTABLISHED
        Log.i(TAG, "ESTABLISHED port=$mlbbPort server:$serverPort game=$gamePortOnly")
        // v20: include serverPort so log bisa bedain port 10003 (game) vs 10200 (auth)
        val tag = if (gamePortOnly) "🎮 siap inject" else "auth/other"
        AppLog.add("[VPN] Sesi ESTABLISHED port=$mlbbPort → server:$serverPort [$tag]")
    }

    private fun handleData(pkt: ByteArray, len: Int) {
        val payload = IpTcpPacket.payload(pkt, len)
        mlbbNextSeq = (IpTcpPacket.tcpSeq(pkt) + payload.size) and 0xFFFFFFFFL

        // Transition to ESTABLISHED if we're still in SYN_RCVD
        // (data arrived before the pure ACK — that's fine)
        if (state == State.SYN_RCVD && serverOut != null) {
            state = State.ESTABLISHED
            Log.i(TAG, "ESTABLISHED (data-first) port=$mlbbPort server:$serverPort game=$gamePortOnly")
            val tag = if (gamePortOnly) "🎮 siap inject" else "auth/other"
            AppLog.add("[VPN] Sesi ESTABLISHED (data-first) port=$mlbbPort → server:$serverPort [$tag]")
        }

        // ACK the data
        sendAck()

        // Capture C→S — logCapture() cek isCapturing() internal (termasuk grace period)
        PakatKirim.logCapture("C→S", payload)

        // Parse / optionally patch application-level SEQ, then forward
        val patched = if (gamePortOnly) trackAndPatch(payload) else payload

        // Vektor B: injection Receiver ID di packet BBC Gift Send (op=70009b5e)
        // InjectionEngine.processClientPacket() scan opcode — kalau bukan target, return as-is
        val forward = if (gamePortOnly) {
            InjectionEngine.processClientPacket(patched, patched.size)
        } else {
            patched
        }

        try {
            val out = serverOut ?: return

            synchronized(out) { out.write(forward) }

        } catch (e: IOException) {
            Log.e(TAG, "Forward to server failed: $e")
            close("handleData forward failed: $e")
        }
    }

    private fun handleFin(pkt: ByteArray) {
        state = State.FIN_WAIT
        mlbbNextSeq = (mlbbNextSeq + 1) and 0xFFFFFFFFL
        sendAck()
        // Send our FIN+ACK
        val fin = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x11   // FIN+ACK
        )
        ourSeq = (ourSeq + 1) and 0xFFFFFFFFL
        writeToTun(fin)
        close("handleFin dari MLBB")
    }

    // ─────────────────────────────────────────────────────────────────────
    // Server read loop
    // ─────────────────────────────────────────────────────────────────────

    private fun serverReadLoop() {
        val input = serverIn ?: return
        val buf = ByteArray(8192)
        try {
            while (!closed) {
                val n = input.read(buf)
                if (n <= 0) {
                    if (!closed) {
                        // v22: kalau ini sesi game-port, langsung pre-connect ke server pakai
                        // socket fresh SEBELUM kirim FIN. Tujuannya: saat MLBB reconnect dengan
                        // port yang sama (TIME_WAIT di server), VPN sudah punya socket lain
                        // yang sudah ESTABLISHED → langsung pakai, tidak perlu handshake baru.
                        // Pre-connect pakai port ephemeral OS → dijamin berbeda dari auth session.
                        if (gamePortOnly) {
                            val captSrv  = serverIp
                            val captPort = serverPort
                            val svc = vpnService as? MlbbVpnService
                            svc?.preConnectPending?.set(true)
                            Thread {
                                try {
                                    val pre = Socket()
                                    vpnService.protect(pre)
                                    pre.connect(
                                        InetSocketAddress(
                                            InetAddress.getByName(IpTcpPacket.intToIp(captSrv)),
                                            captPort
                                        ), 3_000
                                    )
                                    AppLog.add("[VPN] ✅ Pre-connect ready → localPort=${pre.localPort} (server=$captPort)")
                                    // set socket DULU baru clear flag, supaya poll loop
                                    // bisa langsung getAndSet setelah preConnectPending=false
                                    svc?.pendingGameSocket?.set(pre)
                                    svc?.preConnectPending?.set(false)
                                } catch (e: Exception) {
                                    AppLog.add("[VPN] ⚠️ Pre-connect gagal: $e")
                                    svc?.preConnectPending?.set(false)
                                }
                            }.also { it.isDaemon = true }.start()
                        }
                        AppLog.add("[VPN] Server tutup koneksi port=$mlbbPort — kirim FIN ke MLBB")
                        sendFin()
                    }
                    break
                }
                // Forge a PSH+ACK from the game server to MLBB
                val data = buf.copyOf(n)
                val psh = IpTcpPacket.craft(
                    srcIp = serverIp, srcPort = serverPort,
                    dstIp = mlbbIp,   dstPort = mlbbPort,
                    seq = ourSeq, ack = mlbbNextSeq,
                    flags = 0x18,   // PSH+ACK
                    payload = data
                )
                ourSeq = (ourSeq + n) and 0xFFFFFFFFL
                writeToTun(psh)
                // Capture S→C — logCapture() cek isCapturing() internal (termasuk grace period)
                PakatKirim.logCapture("S→C", data)
                // VG Klaim intercept — scan 924E di SEMUA sesi Moonton
                // (924E datang dari koneksi game-server port 10003, S→C pertama)
                if (gamePortOnly) onServerData?.invoke(data)
                if (gamePortOnly) {
                    // v23: tangkap exception dari processServerPacket (mis. ZstdException)
                    // di sini supaya TIDAK naik ke catch luar yang kirim RST ke MLBB.
                    // Parse error ≠ network error — loop harus lanjut, bukan putus koneksi.
                    try {
                        InjectionEngine.processServerPacket(data, data.size)
                    } catch (e: Exception) {
                        AppLog.add("[VPN] ⚠️ processServerPacket err port=$mlbbPort (loop lanjut): ${e.message}")
                    }
                }
                scanFor924E(data)  // scan semua sesi
            }
        } catch (e: Exception) {
            if (!closed) {
                AppLog.add("[VPN] Server read exception port=$mlbbPort: $e — kirim RST ke MLBB")
                sendRst()
            }
        }
        close("serverReadLoop selesai port=$mlbbPort")
    }

    /**
     * Scan stream dari server untuk opcode 924E = 0x7000924E (session token delivery).
     *
     * Packet structure (88 bytes total, S→C, port 10003):
     *   [4B totalLen BE][4B opcode: 70 00 92 4e][body: 80 bytes]
     *   body[0]      = 0x01  (version)
     *   body[1]      = 0x0a  (protobuf LEN tag)
     *   body[2]      = 0x46  (tokenLen = 70 decimal)
     *   body[3..72]  = 70-byte ASCII session token
     *   body[73..77] = 01 90 1c 80 80 (constant trailer)
     *
     * FIX v4.8: ganti opcode E49E (tidak pernah ada di MLBB) → 924E (confirmed).
     * Token diambil langsung dari body[3..72], tanpa marker scan.
     * Akumulasi di srvBuf untuk mengatasi TCP fragmentation.
     */
    private fun scanFor924E(data: ByteArray) {
        if (found924E) return
        if (onSessionToken == null) {
            AppLog.add("[VPN] ⚠️ 924E scan: onSessionToken NULL — token tidak akan dicapture!")
            return
        }
        srvBuf.write(data)
        val buf = srvBuf.toByteArray()
        // v4.7 compat: dump tiap chunk sampai 1KB terkumpul
        if (!srvFirstDump) {
            val hex = data.joinToString(" ") { "%02x".format(it) }
            AppLog.add("[VPN] srv[$mlbbPort→$serverPort] +${data.size}B total=${buf.size}: $hex")
            if (buf.size >= 1024) srvFirstDump = true
        }
        if (buf.size < 12) return

        val serverIpStr = IpTcpPacket.intToIp(serverIp)
        // Brute-force: search opcode 70 00 92 4e di seluruh stream
        // i = posisi byte pertama opcode (harus ada 4 byte sebelumnya untuk pktLen)
        var i = 4
        while (i + 4 <= buf.size) {
            if (buf[i].toInt() and 0xFF == 0x70 &&
                buf[i+1].toInt() and 0xFF == 0x00 &&
                buf[i+2].toInt() and 0xFF == 0x92 &&
                buf[i+3].toInt() and 0xFF == 0x4e) {

                val pktStart = i - 4
                val pktLen = readInt32(buf, pktStart)
                val bodyStart = i + 4   // setelah 4-byte opcode
                val pktEnd = pktStart + pktLen

                if (pktEnd > buf.size) {
                    // Opcode ketemu tapi body belum penuh — tunggu data berikutnya
                    val have = buf.size - pktStart
                    AppLog.add("[VPN] 924E terdeteksi @ $serverIpStr, tunggu body ($have/$pktLen B)")
                    return  // srvBuf tetap — data berikutnya akan melengkapi
                }

                // body[0]=0x01, body[1..?]=varint field tag (1 atau 2 byte), lalu length byte
                // Kalau body[1] MSB set → 2-byte varint → length di body[3]
                // Kalau body[1] MSB clear → 1-byte varint → length di body[2]
                if (bodyStart + 3 > pktEnd) { i++; continue }
                val tagByte = buf[bodyStart + 1].toInt() and 0xFF
                val lenOffset = if ((tagByte and 0x80) != 0) bodyStart + 3 else bodyStart + 2
                if (lenOffset >= pktEnd) { i++; continue }
                val tokenLen = buf[lenOffset].toInt() and 0xFF
                val tokenStart = lenOffset + 1
                val tokenEnd = tokenStart + tokenLen

                if (tokenEnd > pktEnd) {
                    // Header ada tapi token terpotong — tunggu
                    AppLog.add("[VPN] 924E body ada, token belum lengkap ($tokenLen B needed, pktEnd=$pktEnd buf=${buf.size})")
                    return
                }

                val token = buf.copyOfRange(tokenStart, tokenEnd)
                val tokenStr = String(token, Charsets.ISO_8859_1)
                found924E = true
                AppLog.add("[VPN] 🔑 924E token captured! len=$tokenLen dari $serverIpStr: $tokenStr")
                onSessionToken?.invoke(token, serverIpStr)
                srvBuf.reset()
                return
            }
            i++
        }

        // Safety cap: 512KB tanpa 924E → berhenti scan (hindari OOM)
        if (srvBuf.size() > 524_288) {
            AppLog.add("[VPN] ⚠️ 512KB tanpa 924E — scan dihentikan")
            found924E = true
            srvBuf.reset()
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // MLBB appSeq tracking / injection-bump
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Scan [payload] for MLBB-protocol packet headers, track byte[10] (appSeq),
     * and if [pendingSeqBump] is set, increment the first found packet's appSeq
     * by 1 to avoid a collision with our last injected packet.
     *
     * Returns [payload] (possibly mutated in-place) so the caller can forward it.
     *
     * Heuristic: MLBB opcode top byte is always 0x70 (at payload offset 4).
     * We only handle the case where the first packet starts at offset 0 —
     * good enough for injection timing, since MLBB writes one protocol packet
     * per send() call and TCP usually keeps them in separate segments.
     */
    private fun trackAndPatch(payload: ByteArray): ByteArray {
        if (payload.size < 14) return payload
        // Quick sanity check: opcode top byte
        if (payload[4].toUByte().toInt() != 0x70) return payload

        val pktLen = readInt32(payload, 0)
        if (pktLen < 14 || pktLen > MAX_MLBB_PKT) return payload

        val bump = pendingSeqBump
        if (bump > 0) {
            val b8 = payload[8].toUByte().toInt()
            val b9 = payload[9].toUByte().toInt()
            if (b8 == 0x02 && b9 == 0x01) {
                // FIX v35: bump hanya untuk klaim-type (02 01) dan patch 2-byte BE [10-11] bukan 1 byte.
                // BUG LAMA: (1) bump dikonsumsi oleh paket non-klaim-type (topup, telemetry) → klaim-type berikutnya tidak di-bump → collision.
                // BUG LAMA: (2) patch hanya byte[10] → seq result salah (e.g. 0x2045+1 → 0x2145, harusnya 0x2046).
                val curSeq = ((payload[10].toUByte().toInt() shl 8) or payload[11].toUByte().toInt())
                val newSeq = (curSeq + bump) and 0xFFFF
                payload[10] = ((newSeq shr 8) and 0xFF).toByte()
                payload[11] = (newSeq and 0xFF).toByte()
                pendingSeqBump = 0
                Log.d(TAG, "klaim-type seq bumped 0x${"%04x".format(curSeq)} → 0x${"%04x".format(newSeq)} (+$bump)")
            }
            // non-klaim-type: pendingSeqBump tetap, tunggu paket klaim-type berikutnya
        }
        lastAppSeq.set(payload[10].toUByte().toInt())
        // Notify InjectionEngine tentang seq 2-byte terbaru untuk crafting klaim paket
        InjectionEngine.trackClientSeq(payload)
        return payload
    }

    private fun readInt32(b: ByteArray, off: Int) =
        (b[off].toUByte().toInt() shl 24) or (b[off+1].toUByte().toInt() shl 16) or
        (b[off+2].toUByte().toInt() shl 8) or b[off+3].toUByte().toInt()

    // ─────────────────────────────────────────────────────────────────────
    // ACK / RST helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun sendAck() {
        val ack = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x10   // ACK
        )
        writeToTun(ack)
    }

    private fun sendFin() {
        val fin = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x11   // FIN+ACK
        )
        ourSeq = (ourSeq + 1) and 0xFFFFFFFFL
        writeToTun(fin)
    }

    private fun sendRst() {
        val rst = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x04   // RST
        )
        writeToTun(rst)
    }

    // ─────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ─────────────────────────────────────────────────────────────────────

    fun close(reason: String = "unspecified") {
        if (closed) return
        closed = true
        state = State.CLOSED
        try { serverSocket?.close() } catch (_: Exception) {}
        AppLog.add("[VPN] Sesi port=$mlbbPort TUTUP: $reason")
        // v29: template capture dari session lama tidak valid di session baru.
        // Clear di sini supaya session berikutnya capture fresh templates.
        InjectionEngine.clearAllTemplates()
        onClosed()
        Log.d(TAG, "Session closed port=$mlbbPort reason=$reason")
    }
}
