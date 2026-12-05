// File: InjectionEngine.kt | Runtime: Android | Target: MLBB BBC gift packet (op=70009b5e)
// Vektor B: swap Receiver ID di packet gift final send sebelum diteruskan ke server
// Efek: server menerima request BBC gift dengan receiver ID berbeda → gift dikirim ke akun lain
package id.pribadi.vgklaim

import android.util.Log
import com.github.luben.zstd.Zstd
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/*
 * InjectionEngine: intercept dan modifikasi packet MLBB di layer TunProxy.
 *
 * Saat ini mendukung satu injection point:
 *   op=70009b5e  (C→S, 116–117B) — BBC Gift Final Send
 *   → Swap Receiver ID (10 byte ASCII, field tag 4b 0a) ke targetId
 *
 * Cara pakai:
 *   1. Set [targetReceiverId] sebelum inject berlangsung
 *   2. Daftarkan [onServerData] callback di MlbbTcpSession untuk data C→S
 *   3. Panggil [processClientPacket] di callback itu — terima ByteArray hasil modif
 *
 * Packet MLBB format:
 *   [totalLen: 4B BE][opcode: 4B BE][body...][80 80]
 */
object InjectionEngine {

    private const val TAG = "InjectionEngine"

    // Opcode BBC Gift Final Send (C→S)
    private val OPCODE_BBC_GIFT_SEND = byteArrayOf(0x70.toByte(), 0x00, 0x9b.toByte(), 0x5e)

    // Field tag Receiver ID di body packet
    // Dari decode capture 20261202_115601 line29 (confirmed user 12:03):
    //   4b 0a 32 31 39 31 35 30 33 39 35 30 → "2191503950" = TARGET PENERIMA BBC ← INI YANG DISWAP
    //   4c 0a 32 32 39 30 30 39 39 32 33 36 → "2293099236" = ID gift/transaksi internal (jangan disentuh)
    private val TAG_RECEIVER_ID = byteArrayOf(0x4b, 0x0a)

    // Field tag Sender ID (pengirim gift): 4c 0a + 10 byte ASCII = ID akun pengirim
    private val TAG_SENDER_ID = byteArrayOf(0x4c, 0x0a)

    // Panjang ID MLBB selalu 10 digit ASCII
    private const val ID_LEN = 10

    /**
     * Target receiver ID yang akan diinject. Set ini sebelum send flow berlangsung.
     * Harus tepat 10 karakter digit ASCII (mis. "2191503950").
     * null = injection dinonaktifkan, packet diteruskan apa adanya.
     */
    @Volatile var targetReceiverId: String? = null

    /**
     * Callback: dipanggil setiap kali inject berhasil dilakukan.
     * Parameter: (originalId: String, replacedId: String)
     */
    @Volatile var onInjected: ((original: String, replaced: String) -> Unit)? = null

    /**
     * Callback: dipanggil kalau packet adalah BBC send tapi inject dilewati
     * (targetReceiverId null, format salah, atau ID sama).
     */
    @Volatile var onSkipped: ((reason: String) -> Unit)? = null

    // ─── 2-byte session seq tracking (dari C→S paket MLBB) ───────────────────

    /**
     * Seq 2-byte terakhir yang dilihat dari C→S stream.
     * -1 = belum ada paket yang ditrack.
     * Diupdate dari MlbbTcpSession.trackAndPatch() tiap paket C→S lewat.
     */
    private val lastSeq2 = AtomicInteger(-1)

    /**
     * Dipanggil dari MlbbTcpSession.trackAndPatch() untuk tiap C→S payload.
     * Baca bytes [10][11] sebagai 2-byte BE seq counter.
     */
    fun trackClientSeq(data: ByteArray) {
        if (data.size < 12) return
        // Sanity: harus paket MLBB (opcode top byte = 0x70)
        if (data[4].toUByte().toInt() != 0x70) return
        // FIX: hanya paket 02 01 prefix (klaim-type) yang punya seq di byte[10][11].
        // Paket 01 xx (telemetry, e.g. 7000a14e) punya 1-byte counter di byte[9]
        // dan body tag di byte[10][11] — bukan seq. Kalau ikut ke-track, seq akan
        // ngaco dan injection ditolak server.
        if (data[8] != 0x02.toByte() || data[9] != 0x01.toByte()) return
        val hi = data[10].toUByte().toInt()
        val lo = data[11].toUByte().toInt()
        lastSeq2.set((hi shl 8) or lo)
    }

    /**
     * Return seq 2-byte berikutnya untuk digunakan di klaim paket.
     * Fallback ke 0x0010 kalau belum ada paket yang ditrack.
     */
    fun nextSeq2(): Int {
        val cur = lastSeq2.get()
        return if (cur < 0) 0x0010 else (cur + 1) and 0xFFFF
    }

    // ─── S→C klaim response watcher ──────────────────────────────────────────

    // Opcode S→C response yang menandakan server memproses klaim request
    private val KLAIM_RESPONSE_OPCODES = mapOf(
        0x7000a19b to "HadiahPembaruan",
        0x7000cf82 to "VgCoinSupply",
        0x7000fb94 to "VerifikasiUsia",
        0x7000a7f9 to "TopUpKonfirmasi",    // S→C ack setelah C→S 7000a6f9 (beli diamond)
        0x7000859a to "AdvServerPergi"      // S→C ack setelah C→S 7000849a (tap Pergi advance server)
    )

    /** Set ke true saat S→C op=7000a7f9 (TopUp diamond konfirmasi) diterima */
    val topUpConfirmed = AtomicBoolean(false)
    fun clearTopUpFlag() = topUpConfirmed.set(false)
    fun isTopUpConfirmed() = topUpConfirmed.get()

    /** Set ke true saat S→C op=7000859a (AdvServer Pergi ack) diterima */
    val advServerPergiConfirmed = AtomicBoolean(false)
    fun clearAdvServerPergiFlag() = advServerPergiConfirmed.set(false)
    fun isAdvServerPergiConfirmed() = advServerPergiConfirmed.get()

    /**
     * Reassembly buffer untuk Zstd bundle yang terfragmentasi lintas TCP reads.
     * Diisi saat header 10xx len xxx ditemukan tapi data tidak cukup (len > available).
     * Dibersihkan di awal processServerPacket berikutnya dengan menggabungkannya
     * dengan data baru.
     */
    @Volatile private var zstdReassemblyBuf: ByteArray? = null

    /**
     * Dipanggil dari MlbbTcpSession.serverReadLoop() untuk tiap S→C data chunk.
     * Scan untuk opcode response klaim dan log hasilnya ke AppLog.
     *
     * v16: ZstdBlk skip diganti dengan decompression — isi bundle di-parse untuk
     * mendeteksi 7000a7f9 (TopUp ACK) dan opcode lain yang sebelumnya terlewat.
     */
    fun processServerPacket(data: ByteArray, len: Int) {
        if (len < 1) return

        // ── Reassembly: gabung buffer fragment sebelumnya dengan data baru ──
        // Ketika Zstd bundle terpotong lintas TCP reads (len bundel > bytes tersedia),
        // sisa data disimpan ke zstdReassemblyBuf dan dilanjutkan di call berikutnya.
        val effective: ByteArray
        val effectiveLen: Int
        val pending = zstdReassemblyBuf
        if (pending != null) {
            effective = pending + data.copyOf(len)
            effectiveLen = effective.size
            zstdReassemblyBuf = null
            AppLog.add("[INJ] ZstdBlk reassembled: ${pending.size}B + ${len}B = ${effectiveLen}B")
        } else {
            effective = if (len == data.size) data else data.copyOf(len)
            effectiveLen = len
        }

        if (effectiveLen < 8) return
        var offset = 0
        while (offset + 8 <= effectiveLen) {

            // --- ZSTD PREFIXED BLOCK: [10][len:3B BE][28 B5 2F FD ...compressed...] ---
            // v14: false-parse sebagai frameLen 268MB → break
            // v15: skip seluruh block → 7000a7f9 di dalam tidak pernah dilihat
            // v16: decompress → parse inner frames → topUpConfirmed.set(true) ✅
            // v16.1 fix 1: Zstd.decompress() butuh exact dstSize; decompressedSize() deprecated
            //              → pakai decompressByteArray() + buffer-doubling loop
            // v16.1 fix 2: TCP fragmentation (bundel > 1 TCP read) → reassembly buffer
            if (effective[offset] == 0x10.toByte() &&
                offset + 7 < effectiveLen &&
                effective[offset + 4] == 0x28.toByte() &&
                effective[offset + 5] == 0xB5.toByte() &&
                effective[offset + 6] == 0x2F.toByte() &&
                effective[offset + 7] == 0xFD.toByte()) {

                val zstdLen = ((effective[offset + 1].toUByte().toInt() shl 16) or
                               (effective[offset + 2].toUByte().toInt() shl  8) or
                                effective[offset + 3].toUByte().toInt())

                if (zstdLen <= 0) {
                    // Header tidak valid, lewati 4-byte prefix
                    AppLog.add("[INJ] ZstdBlk invalid len=$zstdLen offset=$offset — skip header")
                    offset += 4
                    continue
                }

                // v25 fix: zstdLen dari 3-byte MLBB prefix adalah ukuran DECOMPRESSED,
                // bukan ukuran compressed. Gunakan zstdFrameCompressedSize() untuk mencari
                // ukuran frame compressed yang sebenarnya dari header Zstd frame.
                // Dulu: available < zstdLen → over-buffer, lalu srcLen salah → "Src size is incorrect"
                val srcOffset   = offset + 4
                val srcAvail    = effectiveLen - srcOffset
                val actualFrameSize = zstdFrameCompressedSize(effective, srcOffset, srcAvail)
                if (actualFrameSize < 0) {
                    // Frame tidak lengkap atau parse error → buffer dan tunggu packet berikutnya
                    AppLog.add("[INJ] ZstdBlk fragment: dstHint=$zstdLen have=$srcAvail, buffering ${effectiveLen - offset}B")
                    zstdReassemblyBuf = effective.copyOfRange(offset, effectiveLen)
                    break
                }

                // Frame lengkap — decompress dengan buffer-growing loop
                // v16.2 fix: decompressByteArray() di beberapa versi luben-zstd THROW ZstdException
                //            bukan return error code → wajib catch, bukan cuma cek Zstd.isError().
                //   "Destination buffer too small" → buffer estimate kecil → double & retry
                // (Src size is incorrect sudah tidak mungkin karena kita pakai actualFrameSize)
                val compressed = effective.copyOfRange(srcOffset, srcOffset + actualFrameSize)
                var dstSize = maxOf(zstdLen, 4096)  // zstdLen = decompressed size hint
                var decompressed: ByteArray? = null
                var decompError: String? = null
                while (dstSize <= 32_000_000) {
                    val dst = ByteArray(dstSize)
                    try {
                        val r = Zstd.decompressByteArray(dst, 0, dstSize, compressed, 0, compressed.size)
                        if (!Zstd.isError(r)) {
                            decompressed = dst.copyOf(r.toInt()); break
                        } else {
                            val errName = Zstd.getErrorName(r)
                            if (errName.contains("too small", ignoreCase = true)) dstSize *= 2
                            else { decompError = errName; break }
                        }
                    } catch (e: com.github.luben.zstd.ZstdException) {
                        val msg = e.message ?: "ZstdException"
                        if (msg.contains("too small", ignoreCase = true) ||
                            msg.contains("Destination", ignoreCase = true)) {
                            dstSize *= 2  // buffer kecil → coba lagi
                        } else {
                            decompError = msg; break  // Src size incorrect / lainnya → skip
                        }
                    }
                }
                if (decompressed != null) {
                    AppLog.add("[INJ] ZstdBlk decomp offset=$offset compLen=$actualFrameSize dstHint=$zstdLen decompLen=${decompressed.size}")
                    parseFrames(decompressed, decompressed.size)
                } else {
                    val errMsg = decompError ?: "exceeded 32MB (last dstSize=${dstSize / 1_000_000}MB)"
                    AppLog.add("[INJ] ZstdBlk decomp ERROR offset=$offset compLen=$actualFrameSize dstHint=$zstdLen: $errMsg")
                }
                offset += 4 + actualFrameSize
                continue
            }

            // --- ZSTD BARE MAGIC (28 B5 2F FD) di awal frame — stop parse ---
            if (effective[offset]     == 0x28.toByte() &&
                effective[offset + 1] == 0xB5.toByte() &&
                effective[offset + 2] == 0x2F.toByte() &&
                effective[offset + 3] == 0xFD.toByte()) break

            // --- VALIDASI: MLBB frame normal dimulai dengan 0x00 ---
            if (effective[offset] != 0x00.toByte()) { offset++; continue }

            // Baca totalLen frame (4B BE, sudah include 8B header)
            val frameLen = ((effective[offset].toUByte().toInt()     shl 24) or
                            (effective[offset + 1].toUByte().toInt() shl 16) or
                            (effective[offset + 2].toUByte().toInt() shl  8) or
                             effective[offset + 3].toUByte().toInt())
            if (frameLen < 8 || offset + frameLen > effectiveLen) break

            val opInt = ((effective[offset + 4].toUByte().toInt() shl 24) or
                         (effective[offset + 5].toUByte().toInt() shl 16) or
                         (effective[offset + 6].toUByte().toInt() shl  8) or
                          effective[offset + 7].toUByte().toInt())

            checkKlaimOpcode(opInt, effective, offset, frameLen)
            offset += frameLen
        }
    }

    /**
     * Scan buffer untuk menemukan ukuran frame Zstd yang ter-compress secara aktual.
     *
     * Format MLBB S→C: [0x10][3B: decompressedSize BE][Zstd frame: 28 B5 2F FD + data...]
     * Field 3B adalah ukuran DECOMPRESSED, bukan compressed.
     * Fungsi ini mem-parse header Zstd untuk menemukan ukuran compressed yang sebenarnya.
     *
     * @param data   buffer sumber
     * @param srcOffset offset ke byte pertama Zstd magic (0x28 0xB5 0x2F 0xFD)
     * @param srcLen jumlah byte tersedia dari srcOffset
     * @return ukuran frame compressed dalam byte (termasuk magic), atau -1 jika data
     *         tidak cukup / bukan frame Zstd yang valid
     */
    private fun zstdFrameCompressedSize(data: ByteArray, srcOffset: Int, srcLen: Int): Int {
        if (srcLen < 10) return -1
        var pos = srcOffset
        val end = srcOffset + srcLen

        // Verifikasi Zstd magic (little-endian 0xFD2FB528 → bytes: 28 B5 2F FD)
        if (pos + 4 > end) return -1
        if (data[pos]   != 0x28.toByte() || data[pos+1] != 0xB5.toByte() ||
            data[pos+2] != 0x2F.toByte() || data[pos+3] != 0xFD.toByte()) return -1
        pos += 4

        // Frame Header Descriptor (FHD)
        if (pos >= end) return -1
        val fhd         = data[pos++].toUByte().toInt()
        val fcsFlag     = (fhd shr 6) and 0x3   // Frame Content Size presence flag
        val singleSeg   = (fhd and 0x20) != 0   // Single_Segment_flag
        val hasChecksum = (fhd and 0x04) != 0   // Content_Checksum_flag
        val dictIdFlag  = fhd and 0x3            // Dictionary_ID_flag

        // Window_Descriptor (1 byte) — tidak ada jika Single_Segment_flag = 1
        if (!singleSeg) { if (pos >= end) return -1; pos++ }

        // Dictionary_ID (0, 1, 2, atau 4 byte tergantung dictIdFlag)
        val dictIdSize = when (dictIdFlag) { 1 -> 1; 2 -> 2; 3 -> 4; else -> 0 }
        if (pos + dictIdSize > end) return -1
        pos += dictIdSize

        // Frame_Content_Size (0, 1, 2, 4, atau 8 byte tergantung fcsFlag + singleSeg)
        val fcsSize = when (fcsFlag) {
            0    -> if (singleSeg) 1 else 0
            1    -> 2
            2    -> 4
            else -> 8
        }
        if (pos + fcsSize > end) return -1
        pos += fcsSize

        // Scan blok-blok data hingga menemukan Last_Block = 1
        // Setiap block header: 3 byte
        //   bit 0        = Last_Block
        //   bit 2-1      = Block_Type (0=Raw, 1=RLE, 2=Compressed, 3=Reserved)
        //   bit 23-3     = Block_Size
        while (true) {
            if (pos + 3 > end) return -1   // tidak cukup untuk block header
            val bh = (data[pos].toUByte().toInt()) or
                     (data[pos+1].toUByte().toInt() shl 8) or
                     (data[pos+2].toUByte().toInt() shl 16)
            val lastBlock = bh and 1
            val blockType = (bh shr 1) and 3
            val blockSize = bh ushr 3
            pos += 3

            when (blockType) {
                0 -> { // Raw_Block: blockSize byte verbatim
                    if (pos + blockSize > end) return -1
                    pos += blockSize
                }
                1 -> { // RLE_Block: 1 byte payload (decoded = blockSize bytes)
                    if (pos >= end) return -1
                    pos += 1
                }
                2 -> { // Compressed_Block: blockSize byte Huffman/etc
                    if (pos + blockSize > end) return -1
                    pos += blockSize
                }
                else -> return -1  // Reserved → frame tidak valid
            }
            if (lastBlock != 0) break
        }

        // Content Checksum (4 byte, opsional)
        if (hasChecksum) {
            if (pos + 4 > end) return -1
            pos += 4
        }

        return pos - srcOffset   // ukuran frame compressed yang sebenarnya
    }

    /**
     * Parse stream MLBB frame plain (tanpa Zstd) — dipanggil untuk:
     *   1. Konten hasil decompress dari ZstdBlk (isi bundle S→C)
     *   2. (Opsional) reuse dari processServerPacket untuk inner frames
     *
     * Tidak handle ZstdBlk — decompressed content tidak boleh nested Zstd lagi.
     */
    private fun parseFrames(data: ByteArray, len: Int) {
        if (len < 8) return
        var offset = 0
        while (offset + 8 <= len) {
            // Guard bare Zstd magic (seharusnya tidak ada di decompressed content)
            if (data[offset]     == 0x28.toByte() &&
                data[offset + 1] == 0xB5.toByte() &&
                data[offset + 2] == 0x2F.toByte() &&
                data[offset + 3] == 0xFD.toByte()) break

            if (data[offset] != 0x00.toByte()) { offset++; continue }

            val frameLen = ((data[offset].toUByte().toInt()     shl 24) or
                            (data[offset + 1].toUByte().toInt() shl 16) or
                            (data[offset + 2].toUByte().toInt() shl  8) or
                             data[offset + 3].toUByte().toInt())
            if (frameLen < 8 || offset + frameLen > len) break

            val opInt = ((data[offset + 4].toUByte().toInt() shl 24) or
                         (data[offset + 5].toUByte().toInt() shl 16) or
                         (data[offset + 6].toUByte().toInt() shl  8) or
                          data[offset + 7].toUByte().toInt())

            checkKlaimOpcode(opInt, data, offset, frameLen)
            offset += frameLen
        }
    }

    /** Log dan set flag jika opInt termasuk KLAIM_RESPONSE_OPCODES. */
    private fun checkKlaimOpcode(opInt: Int, data: ByteArray, offset: Int, frameLen: Int) {
        val name = KLAIM_RESPONSE_OPCODES[opInt] ?: return
        val end = minOf(offset + frameLen, offset + 24)
        val bodyHex = data.slice(offset until end).joinToString(" ") { "%02x".format(it) }
        AppLog.add("[INJ] S→C KlaimResp $name op=0x${"%08x".format(opInt)} frameLen=$frameLen offset=$offset | $bodyHex")
        Log.i(TAG, "Klaim response $name op=0x${"%08x".format(opInt)} frameLen=$frameLen")
        when (opInt) {
            0x7000a7f9 -> topUpConfirmed.set(true)
            0x7000859a -> advServerPergiConfirmed.set(true)
        }
    }

    // ─── Stats ────────────────────────────────────────────────────────────

    @Volatile var injectCount = 0
        private set
    @Volatile var skipCount = 0
        private set

    // ─── Core: process satu packet dari client ────────────────────────────

    /**
     * Terima raw packet [data] (byte slice, offset 0, length len) dari C→S stream.
     * Return:
     *   - ByteArray yang dimodif kalau inject berhasil
     *   - data.copyOf(len) tanpa modif kalau packet bukan target atau inject dilewati
     *
     * Caller (MlbbTcpSession) harus pass data yang sudah di-frame sebagai
     * satu MLBB packet lengkap — bukan raw TCP stream. Lihat catatan di bawah
     * tentang framing.
     */
    fun processClientPacket(data: ByteArray, len: Int): ByteArray {
        // Minimal size: 4 (totalLen) + 4 (opcode) + minimal body
        if (len < 10) return data.copyOf(len)

        // LOG SEMUA OPCODE yang masuk ke TCP path — untuk diagnosa lokasi 9b5e
        val opHex = data.slice(4..7).joinToString("") { "%02x".format(it) }
        val hexPrev = data.take(16).joinToString(" ") { "%02x".format(it) }
        AppLog.add("[INJ] TCP pkt len=$len op=$opHex | $hexPrev")

        // Cek opcode di byte 4–7
        if (!matchOpcode(data, OPCODE_BBC_GIFT_SEND)) return data.copyOf(len)

        AppLog.add("[INJ] Packet BBC send terdeteksi (${len}B) — cek receiver ID")
        Log.d(TAG, "BBC gift send packet detected, len=$len")

        val target = targetReceiverId
        if (target == null) {
            skip("targetReceiverId belum di-set")
            return data.copyOf(len)
        }
        if (target.length != ID_LEN || !target.all { it.isDigit() }) {
            skip("targetReceiverId tidak valid: '$target' (harus 10 digit)")
            return data.copyOf(len)
        }

        // Scan body (mulai byte 8) cari field tag 4b 0a
        // body = data[8 .. len-3] (len-2 adalah 80 80 terminator)
        val bodyStart = 8
        val bodyEnd   = len - 2  // exclude terminator 80 80

        val receiverTagIdx = findSequence(data, TAG_RECEIVER_ID, bodyStart, bodyEnd)
        if (receiverTagIdx < 0) {
            skip("field tag 4b 0a (receiver) tidak ditemukan di body")
            return data.copyOf(len)
        }

        // ID start: 2 byte setelah tag (skip 4b 0a)
        val receiverIdStart = receiverTagIdx + 2
        val receiverIdEnd   = receiverIdStart + ID_LEN

        if (receiverIdEnd > bodyEnd) {
            skip("receiver ID field melampaui batas packet")
            return data.copyOf(len)
        }

        // Baca original receiver ID
        val originalId = String(data, receiverIdStart, ID_LEN, Charsets.US_ASCII)

        // Kalau sudah sama, nggak perlu modif
        if (originalId == target) {
            skip("receiver ID sudah '$target' — tidak perlu diubah")
            return data.copyOf(len)
        }

        // Log sender ID juga (untuk debug)
        val senderTagIdx = findSequence(data, TAG_SENDER_ID, bodyStart, bodyEnd)
        if (senderTagIdx >= 0 && senderTagIdx + 2 + ID_LEN <= bodyEnd) {
            val senderId = String(data, senderTagIdx + 2, ID_LEN, Charsets.US_ASCII)
            AppLog.add("[INJ] Sender: $senderId | Original receiver: $originalId → Inject: $target")
        } else {
            AppLog.add("[INJ] Original receiver: $originalId → Inject: $target")
        }

        // Buat copy packet, ganti 10 byte receiver ID
        // totalLen TIDAK berubah — kita ganti 10 byte dengan 10 byte
        val modified = data.copyOf(len)
        val targetBytes = target.toByteArray(Charsets.US_ASCII)
        System.arraycopy(targetBytes, 0, modified, receiverIdStart, ID_LEN)

        injectCount++
        onInjected?.invoke(originalId, target)
        Log.i(TAG, "Injected: receiver $originalId → $target (packet ${len}B, inject #$injectCount)")

        return modified
    }

    // ─── Helpers ─────────────────────────────────────────────────────────

    /**
     * Cek apakah opcode di byte [4..7] dari [data] cocok dengan [expected].
     */
    private fun matchOpcode(data: ByteArray, expected: ByteArray): Boolean {
        if (data.size < 8) return false
        return data[4] == expected[0] &&
               data[5] == expected[1] &&
               data[6] == expected[2] &&
               data[7] == expected[3]
    }

    /**
     * Cari sequence [needle] dalam [haystack] antara offset [from]..[until].
     * Return index pertama dimana needle ditemukan, atau -1.
     */
    private fun findSequence(
        haystack: ByteArray,
        needle: ByteArray,
        from: Int,
        until: Int
    ): Int {
        val end = until - needle.size
        for (i in from..end) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) { match = false; break }
            }
            if (match) return i
        }
        return -1
    }

    private fun skip(reason: String) {
        skipCount++
        Log.d(TAG, "Inject skip: $reason")
        onSkipped?.invoke(reason)
    }

    // ─── Reset ───────────────────────────────────────────────────────────

    fun reset() {
        targetReceiverId = null
        injectCount = 0
        skipCount = 0
        lastSeq2.set(-1)
    }
}
