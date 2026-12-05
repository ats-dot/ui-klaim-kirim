// InjectionEngine.kt — Parse paket server MLBB, detect state, inject TCP ke server
// v24: Zstd bundle decompression, 3-klaim sequence, ganti server builder
// Semua error Zstd di-isolate agar tidak mempengaruhi network loop utama (v23)

package id.pribadi.vgklaim

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object InjectionEngine {

    // ----------------------------------------------------------------
    // State flags (atomic, shared dengan UI thread)
    // ----------------------------------------------------------------
    val topUpConfirmed        = AtomicBoolean(false)
    private val advPergiConfirmed   = AtomicBoolean(false)
    private val gantiServerConfirmed = AtomicBoolean(false)

    // UID pemain — diisi setelah diketahui dari paket auth/login
    @Volatile var currentUid: Long = 0L

    // Output stream sesi TCP aktif — diset oleh MlbbTcpSession saat konek
    private val activeOutRef = AtomicReference<OutputStream?>(null)

    fun setActiveOutput(out: OutputStream?) { activeOutRef.set(out) }

    // ----------------------------------------------------------------
    // Flag helpers
    // ----------------------------------------------------------------
    fun clearAdvServerPergiFlag()    { advPergiConfirmed.set(false) }
    fun isAdvServerPergiConfirmed()  = advPergiConfirmed.get()
    fun clearGantiServerFlag()       { gantiServerConfirmed.set(false) }
    fun isGantiServerConfirmed()     = gantiServerConfirmed.get()

    // ----------------------------------------------------------------
    // Entry point: paket dari server → klien
    // Dipanggil dari serverReadLoop() dengan try-catch terpisah (v23)
    // ----------------------------------------------------------------
    fun processServerPacket(data: ByteArray) {
        if (data.size < 8) return
        // Deteksi Zstd bundle: byte[0]=0x10, byte[4..7]=magic Zstd 0x28 B5 2F FD
        if (data.size > 12 &&
            data[0] == 0x10.toByte() &&
            data[4] == 0x28.toByte() && data[5] == 0xB5.toByte() &&
            data[6] == 0x2F.toByte() && data[7] == 0xFD.toByte()
        ) {
            try { processZstdBundle(data) } catch (e: Exception) {
                AppLog.add("[INJ] Zstd outer: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
            }
        } else {
            checkServerOp(readOpcode(data, 0), data)
        }
    }

    // ----------------------------------------------------------------
    // Entry point: paket dari klien → server (logging C→S opcode)
    // ----------------------------------------------------------------
    fun processClientPacket(data: ByteArray) {
        if (data.size < 8) return
        when (readOpcode(data, 0)) {
            0x7000ad9aL -> AppLog.add("[INJ] C→S GantiServer")
            0x7000849aL -> AppLog.add("[INJ] C→S Pergi")
            0x7000a6f9L -> AppLog.add("[INJ] C→S TopUp req")
            0x7000a09bL -> AppLog.add("[INJ] C→S HadiahPembaruan req")
            0x7000ce82L -> AppLog.add("[INJ] C→S VgCoinSupply req")
            0x7000fa94L -> AppLog.add("[INJ] C→S VerifikasiUsia req")
        }
    }

    // ----------------------------------------------------------------
    // Decompress Zstd bundle dan parse setiap MLBB packet di dalamnya
    // Format bundle: 0x10 [3B len BE] [4B Zstd magic] [compressed...]
    // ----------------------------------------------------------------
    private fun processZstdBundle(data: ByteArray) {
        // 3 bytes panjang compressed (big-endian) di offset 1..3
        val compLen = ((data[1].toLong() and 0xFF) shl 16) or
                      ((data[2].toLong() and 0xFF) shl 8) or
                      (data[3].toLong() and 0xFF)
        if (compLen <= 0 || 4 + compLen > data.size) return

        val compressed = data.copyOfRange(4, (4 + compLen).toInt())
        val decompressed = decompressZstd(compressed) ?: return

        // Parse stream MLBB packet: [totalLen:4B BE][opcode:4B BE][body...]
        var pos = 0
        while (pos + 8 <= decompressed.size) {
            val pktLen = readU32(decompressed, pos).toInt()
            if (pktLen < 8 || pos + pktLen > decompressed.size) break
            val op = readOpcode(decompressed, pos + 4)
            AppLog.add("[INJ] Zstd op=0x${op.toString(16)}")
            checkServerOp(op, decompressed.copyOfRange(pos, pos + pktLen))
            pos += pktLen
        }
    }

    // ----------------------------------------------------------------
    // Dekompresi Zstd dengan retry jika buffer terlalu kecil (v23)
    // Returns null jika data invalid/corrupt — tidak throw
    // ----------------------------------------------------------------
    private fun decompressZstd(src: ByteArray): ByteArray? {
        val hint = try {
            val s = Zstd.decompressedSize(src)
            if (s in 1L..20_000_000L) s.toInt() else 65_536
        } catch (_: Exception) { 65_536 }

        var bufSize = hint
        for (attempt in 0..3) {
            val dst = ByteArray(bufSize)
            try {
                val n = Zstd.decompressByteArray(dst, 0, bufSize, src, 0, src.size)
                if (Zstd.isError(n)) {
                    val err = Zstd.getErrorName(n)
                    if ("too_small" in err.lowercase() || "too small" in err.lowercase()) {
                        bufSize = (bufSize * 2).coerceAtMost(20_000_000)
                        continue
                    }
                    AppLog.add("[INJ] Zstd skip ($err)")
                    return null
                }
                return dst.copyOf(n.toInt())
            } catch (e: ZstdException) {
                val msg = e.message ?: ""
                when {
                    "too small" in msg.lowercase() -> {
                        bufSize = (bufSize * 2).coerceAtMost(20_000_000)
                        continue
                    }
                    "incorrect" in msg.lowercase() ||
                    "invalid"   in msg.lowercase() ||
                    "corrupt"   in msg.lowercase() ||
                    "prefix"    in msg.lowercase() -> {
                        AppLog.add("[INJ] Zstd skip (${msg.take(60)})")
                        return null
                    }
                    else -> {
                        AppLog.add("[INJ] Zstd err attempt=$attempt (${msg.take(60)})")
                        return null
                    }
                }
            }
        }
        AppLog.add("[INJ] Zstd max retry, bufSize=$bufSize")
        return null
    }

    // ----------------------------------------------------------------
    // Periksa opcode S→C dan update state flag
    // ----------------------------------------------------------------
    private fun checkServerOp(op: Long, data: ByteArray) {
        when (op) {
            // TopUp diamond ACK
            0x7000a7f9L -> { topUpConfirmed.set(true);        AppLog.add("[INJ] S→C TopUp ACK ✓") }
            0x7000b29cL ->                                    AppLog.add("[INJ] S→C Diamond credit")
            // Pergi (pindah server) ACK
            0x7000859aL -> { advPergiConfirmed.set(true);     AppLog.add("[INJ] S→C Pergi ACK ✓") }
            // Ganti server ACK
            0x7000ae9aL -> { gantiServerConfirmed.set(true);  AppLog.add("[INJ] S→C GantiServer ACK ✓") }
            // KlaimTCP ACK sequence
            0x7000a19bL ->                                    AppLog.add("[INJ] S→C HadiahPembaruan ACK")
            0x7000cf82L ->                                    AppLog.add("[INJ] S→C VgCoinSupply ACK")
            0x7000fb94L ->                                    AppLog.add("[INJ] S→C VerifikasiUsia ACK")
        }
    }

    // ----------------------------------------------------------------
    // KlaimTCP: inject 3 paket klaim ke server secara berurutan
    // Urutan: HadiahPembaruan → VgCoinSupply → VerifikasiUsia
    // actIds: array 3 activity ID sesuai event aktif
    // ----------------------------------------------------------------
    fun doKlaimTCP(uid: Long, actIds: LongArray) {
        if (actIds.size < 3) {
            AppLog.add("[INJ] doKlaimTCP: butuh 3 actId, dapat ${actIds.size}")
            return
        }
        val opcodes = longArrayOf(0x7000a09bL, 0x7000ce82L, 0x7000fa94L)
        val names   = arrayOf("HadiahPembaruan", "VgCoinSupply", "VerifikasiUsia")
        for (i in 0..2) {
            val body = buildKlaimBody(actIds[i], uid)
            val pkt  = buildMlbbPacket(opcodes[i], body)
            injectToServer(pkt)
            AppLog.add("[INJ] Klaim[$i] ${names[i]} actId=0x${actIds[i].toString(16)}")
            if (i < 2) Thread.sleep(600L)
        }
    }

    // ----------------------------------------------------------------
    // Ganti server builder
    // Phase 1: buildGantiServer("81;2221", seqLo, seqHi)         → probe
    // Phase 2: buildGantiServer("81;2221;90", seqLo, seqHi)      → switch
    // ----------------------------------------------------------------
    fun buildGantiServer(str: String, seqLo: Byte, seqHi: Byte): ByteArray {
        val s = str.toByteArray(Charsets.US_ASCII)
        val bodyInner = byteArrayOf(
            0x01, 0x01, seqLo, seqHi,
            0x45, (s.size + 4).toByte(),
            0x70, 0x40,
            s.size.toByte(),
            *s,
            0x80.toByte(), 0x80.toByte()
        )
        val totalLen = 8 + bodyInner.size
        val pkt = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        pkt.putInt(totalLen)
        pkt.putInt(0x7000ad9a.toInt())
        pkt.put(bodyInner)
        return pkt.array()
    }

    // ----------------------------------------------------------------
    // Inject raw bytes ke server via active output stream
    // ----------------------------------------------------------------
    fun injectToServer(data: ByteArray) {
        try {
            val out = activeOutRef.get()
            if (out != null) {
                out.write(data)
                out.flush()
            } else {
                AppLog.add("[INJ] inject: tidak ada sesi aktif")
            }
        } catch (e: Exception) {
            AppLog.add("[INJ] inject error: ${e.message}")
        }
    }

    // ----------------------------------------------------------------
    // Builders
    // ----------------------------------------------------------------
    private fun buildKlaimBody(activityId: Long, uid: Long): ByteArray {
        val actVi = varint(activityId)
        val uidVi = varint(uid)
        val body  = ByteArray(2 + actVi.size + 2 + uidVi.size)
        var i = 0
        body[i++] = 0x08
        actVi.copyInto(body, i); i += actVi.size
        body[i++] = 0x10
        uidVi.copyInto(body, i)
        return body
    }

    private fun buildMlbbPacket(opcode: Long, body: ByteArray): ByteArray {
        val totalLen = 8 + body.size
        val pkt = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        pkt.putInt(totalLen)
        pkt.putInt(opcode.toInt())
        pkt.put(body)
        return pkt.array()
    }

    // Protobuf varint encoding
    private fun varint(v: Long): ByteArray {
        val buf = ByteArray(10)
        var x = v; var n = 0
        do {
            var b = (x and 0x7F).toByte()
            x = x ushr 7
            if (x != 0L) b = (b.toInt() or 0x80).toByte()
            buf[n++] = b
        } while (x != 0L)
        return buf.copyOf(n)
    }

    // ----------------------------------------------------------------
    // Byte helpers
    // ----------------------------------------------------------------
    // opcode di offset: bytes [o..o+3] big-endian → Long (unsigned)
    private fun readOpcode(d: ByteArray, offset: Int): Long =
        ((d[offset].toLong()     and 0xFF) shl 24) or
        ((d[offset+1].toLong()   and 0xFF) shl 16) or
        ((d[offset+2].toLong()   and 0xFF) shl 8)  or
        (d[offset+3].toLong()    and 0xFF)

    private fun readU32(d: ByteArray, offset: Int): Long =
        ((d[offset].toLong()     and 0xFF) shl 24) or
        ((d[offset+1].toLong()   and 0xFF) shl 16) or
        ((d[offset+2].toLong()   and 0xFF) shl 8)  or
        (d[offset+3].toLong()    and 0xFF)
}
