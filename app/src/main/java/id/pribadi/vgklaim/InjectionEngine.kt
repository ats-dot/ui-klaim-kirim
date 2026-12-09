// File: InjectionEngine.kt | Runtime: Android | Target: MLBB BBC gift packet (op=70009b5e)
// Vektor B: swap Receiver ID di packet gift final send sebelum diteruskan ke server
// Efek: server menerima request BBC gift dengan receiver ID berbeda → gift dikirim ke akun lain
package id.pribadi.vgklaim

import android.util.Log
import com.github.luben.zstd.Zstd
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
        // FIX v35: updateAndGet agar lastSeq2 benar-benar naik tiap call.
        // BUG LAMA: get()+1 tidak pernah store kembali → setiap craft* dapat seq SAMA (S+1) → server reject semua setelah pertama.
        val before = lastSeq2.get()
        val next = lastSeq2.updateAndGet { cur ->
            if (cur < 0) 0x0010 else (cur + 1) and 0xFFFF
        }
        AppLog.add("[SEQ2] lastSeq2: 0x${"%04x".format(if (before < 0) -1 else before)} → next: 0x${"%04x".format(next)}")
        return next
    }

    // ─── TopUp varint seq tracking (dari C→S paket 01-prefix) ───────────────

    /**
     * Seq varint terakhir dari C→S paket TopUp/regular (prefix 01).
     * -1 = belum ada. Diupdate lewat captureClientTemplate() per opcode.
     * Berbeda dari lastSeq2 yang tracking paket klaim-type (02 01 prefix).
     */
    private val lastTopupSeq = AtomicInteger(-1)

    /** Decode varint protobuf (1 atau 2 byte) dari [data] mulai [offset]. -1 jika invalid. */
    private fun readVarint(data: ByteArray, offset: Int): Int {
        if (offset >= data.size) return -1
        val b0 = data[offset].toUByte().toInt()
        return if (b0 and 0x80 == 0) {
            b0
        } else {
            if (offset + 1 >= data.size) return -1
            val b1 = data[offset + 1].toUByte().toInt()
            (b0 and 0x7F) or (b1 shl 7)
        }
    }

    private fun trackTopupSeq(data: ByteArray, seqOffset: Int) {
        val seq = readVarint(data, seqOffset)
        if (seq >= 0) lastTopupSeq.set(seq)
    }

    /** Return seq TopUp berikutnya. Fallback 1 kalau belum ada yang ditrack. */
    fun nextTopupSeq(): Int {
        // FIX v35: updateAndGet agar lastTopupSeq naik tiap call.
        // BUG LAMA: get()+1 tidak store kembali → cf63×2 dan a6f9 dapat seq SAMA (T+1) → server reject.
        val before = lastTopupSeq.get()
        val next = lastTopupSeq.updateAndGet { cur ->
            if (cur < 0) 1 else cur + 1
        }
        AppLog.add("[SEQ-TOPUP] lastTopupSeq: $before → next: $next (0x${"%04x".format(next)})")
        return next
    }

    /** Encode int ke varint protobuf: 1 byte jika < 128, 2 byte jika 128–16383. */
    fun encodeVarint(value: Int): ByteArray = if (value < 128) {
        byteArrayOf(value.toByte())
    } else {
        byteArrayOf((value and 0x7F or 0x80).toByte(), (value ushr 7).toByte())
    }

    /**
     * Patch seq varint di [template] pada [seqOffset] dengan [newSeq].
     * Handle perubahan panjang varint (1↔2 byte): rebuild array + fix frameLen header.
     * frameLen header di byte[0..3] (4B BE) = total ukuran paket termasuk header.
     */
    fun patchSeqInTemplate(template: ByteArray, seqOffset: Int, newSeq: Int): ByteArray {
        val oldB0 = template[seqOffset].toUByte().toInt()
        val oldLen = if (oldB0 and 0x80 == 0) 1 else 2
        val newBytes = encodeVarint(newSeq)
        val newLen = newBytes.size
        val sizeDelta = newLen - oldLen

        // No-op kalau nilai sama persis
        if (sizeDelta == 0 && template[seqOffset] == newBytes[0] &&
            (newLen == 1 || template[seqOffset + 1] == newBytes[1])) {
            return template.copyOf()
        }

        val result = ByteArray(template.size + sizeDelta)
        System.arraycopy(template, 0, result, 0, seqOffset)
        System.arraycopy(newBytes, 0, result, seqOffset, newLen)
        System.arraycopy(
            template, seqOffset + oldLen,
            result, seqOffset + newLen,
            template.size - seqOffset - oldLen
        )
        // Fix frameLen header (bytes 0–3, 4B BE) — harus == total ukuran paket
        if (sizeDelta != 0) {
            val newFrameLen = result.size
            result[0] = (newFrameLen ushr 24).toByte()
            result[1] = (newFrameLen ushr 16).toByte()
            result[2] = (newFrameLen ushr  8).toByte()
            result[3] = (newFrameLen and 0xFF).toByte()
        }
        return result
    }

    // ─── S→C klaim response watcher ──────────────────────────────────────────

    // Opcode S→C response yang menandakan server memproses klaim request.
    // v31 fix (dari pcap Masukan advance server + TopUp):
    //   - 7000a7f9 TIDAK ADA di pcap — hapus (spekulasi lama yang salah).
    //   - 7000a39c = GenericSuccessAck: muncul di KEDUA alur (TopUp dan AdvServer claim success).
    //   - 7000859a = AdvServerKlaim: response setelah C→S 7000849a (bukan "Pergi" ack).
    //   - 7000a79c = DiamondCredit: S→C setelah TopUp berhasil (3× untuk 500DM, 565DM, 1000DM).
    //   - 7000ad9c / 7000b99c = claim ack/data dari advance server.
    //   - 7000cf95 = ack setelah C→S 7000ce95 server selection.
    private val KLAIM_RESPONSE_OPCODES = mapOf(
        0x7000a19b to "HadiahPembaruan",
        0x7000cf82 to "VgCoinSupply",
        0x7000fb94 to "VerifikasiUsia",
        0x7000a39c to "GenericSuccessAck",  // ← SUCCESS DETECTOR: TopUp DAN AdvServer claim
        0x7000859a to "AdvServerKlaim",     // S→C claim response setelah C→S 7000849a
        0x7000a79c to "DiamondCredit",      // S→C diamond credited (3×, setelah TopUp)
        0x7000ad9c to "AdvServerKlaimAck1", // S→C ack #1 setelah claim 849a
        0x7000b99c to "AdvServerKlaimData", // S→C claim data dari advance server
        0x7000fc98 to "AdvServerToken",     // S→C token (setelah C→S 7000fb98)
        0x7000cf95 to "AdvServerSelectAck", // S→C ack setelah C→S 7000ce95 server selection
        0x7000bcea to "BbcEntityGiftAck",   // S→C ACK setelah C→S 7000bbea — berisi gift_ref
        0x7000b4ea to "BbcEntityGiftResult" // S→C result setelah C→S 7000b3ea confirm
    )

    /** Set ke true saat S→C op=7000a39c (GenericSuccessAck) diterima dalam konteks TopUp. */
    val topUpConfirmed = AtomicBoolean(false)
    fun clearTopUpFlag() = topUpConfirmed.set(false)
    fun isTopUpConfirmed() = topUpConfirmed.get()

    /**
     * Set ke true saat S→C op=7000a39c (GenericSuccessAck) atau 7000859a (AdvServerKlaim)
     * diterima setelah C→S 7000849a (klaim advance server) dikirim.
     * v31: opcode yang benar adalah 7000849a (bukan 7000869a Pergi, bukan 7000d495 switch).
     */
    val advServerKlaimConfirmed = AtomicBoolean(false)
    fun clearAdvServerKlaimFlag() = advServerKlaimConfirmed.set(false)
    fun isAdvServerKlaimConfirmed() = advServerKlaimConfirmed.get()

    /**
     * Timestamp (System.currentTimeMillis()) saat C→S 7000849a terakhir dikirim via inject.
     * 0L = belum pernah dikirim. Dipakai untuk disambiguasi 7000a39c (TopUp vs AdvServer).
     */
    val advKlaimSentTime = AtomicLong(0L)

    /**
     * Timestamp (System.currentTimeMillis()) saat C→S 7000a6f9 (TopUp buy) terakhir dikirim.
     * 0L = belum pernah. Dipakai untuk disambiguasi 7000a39c (TopUp vs AdvServer).
     */
    val topupBuySentTime = AtomicLong(0L)

    /**
     * v34: Set ke true saat S→C op=7000cf95 (AdvServerSelectAck) diterima setelah C→S 7000ce95 injected.
     * Dipakai di injectAdvServerKlaimFull() untuk menunggu server konfirmasi selection
     * sebelum kirim 849a klaim — tanpa wait ini ML freeze karena state server salah.
     */
    val cf95SelectAckReceived = AtomicBoolean(false)
    fun clearCf95Flag() = cf95SelectAckReceived.set(false)
    fun isCf95Received() = cf95SelectAckReceived.get()

    // ─── v27: Template capture untuk full TCP ────────────────────────────────

    /**
     * S→C op=7000fc98: advance server token (80 ASCII bytes, base64).
     * Dicapture dari traffic dan digunakan untuk patch [capturedPergiTemplate].
     * Token berubah tiap sesi → update setiap kali 7000fc98 diterima.
     */
    @Volatile var capturedFc98Token: ByteArray? = null
        private set

    /**
     * C→S op=7000869a: "Pergi" advance server.
     * Dicapture dari traffic MLBB saat user mengetuk Pergi via UI.
     * Dipakai sebagai template untuk replay TCP — token lama di-patch
     * dengan [capturedFc98Token] dari sesi aktif sebelum inject.
     */
    private val capturedPergiTemplateRef = AtomicReference<ByteArray?>(null)
    val capturedPergiTemplate: ByteArray? get() = capturedPergiTemplateRef.get()
    val hasPergiTemplate: Boolean get() = capturedPergiTemplateRef.get() != null

    /**
     * C→S top-up templates: captured dari traffic MLBB saat user beli diamond via UI.
     * Dipakai untuk replay TCP sequence (best-effort, bergantung pada sesi aktif).
     * 7000a19a = open charge; 7000cf63 = charge step (×3); 7000a6f9 = purchase request.
     */
    private val capturedTopupOpenRef   = AtomicReference<ByteArray?>(null) // 7000a19a
    private val capturedTopupChargeRef = AtomicReference<ByteArray?>(null) // 7000cf63
    private val capturedTopupBuyRef    = AtomicReference<ByteArray?>(null) // 7000a6f9
    val capturedTopupOpen:   ByteArray? get() = capturedTopupOpenRef.get()
    val capturedTopupCharge: ByteArray? get() = capturedTopupChargeRef.get()
    val capturedTopupBuy:    ByteArray? get() = capturedTopupBuyRef.get()
    val hasTopupTemplates: Boolean
        get() = capturedTopupOpenRef.get() != null &&
                capturedTopupChargeRef.get() != null &&
                capturedTopupBuyRef.get() != null

    /** UID pengirim yang ter-capture dari traffic BBC gift send (op=70009b5e). Long, -1 jika belum ada. */
    val capturedBbcSenderUid = AtomicLong(-1L)

    /** BBC entity gift state — set saat bcea/b4ea diterima dari server. */
    val bbcGiftRefReceived    = AtomicBoolean(false)
    val bbcGiftRef            = AtomicLong(-1L)
    val bbcGiftResultReceived = AtomicBoolean(false)
    fun clearBbcGiftState() {
        bbcGiftRefReceived.set(false)
        bbcGiftRef.set(-1L)
        bbcGiftResultReceived.set(false)
    }

    /**
     * v31: Advance server templates — capture dari traffic C→S.
     *
     * 7000fb98 = auth token request (19B, dikirim bersamaan dengan Pergi).
     * 7000ce95 = server selection (~100B, berisi daftar 4 IP advance server).
     *            Dikirim ~2.1s setelah Pergi. BUKAN Play Store IAP.
     * 7000849a = CLAIM request (23B, klaim-type 02 01 prefix, seq di byte[10-11]).
     *            Dikirim ~300ms setelah server selection ack (7000cf95).
     *
     * Template ce95 dan 849a dipakai untuk injectAdvServerKlaimFull().
     */
    private val capturedFb98TemplateRef   = AtomicReference<ByteArray?>(null) // 7000fb98
    private val capturedCe95TemplateRef   = AtomicReference<ByteArray?>(null) // 7000ce95
    private val capturedKlaim849aRef      = AtomicReference<ByteArray?>(null) // 7000849a
    val capturedFb98Template:  ByteArray? get() = capturedFb98TemplateRef.get()
    val capturedCe95Template:  ByteArray? get() = capturedCe95TemplateRef.get()
    val capturedKlaim849a:     ByteArray? get() = capturedKlaim849aRef.get()
    val hasAdvServerKlaimTemplates: Boolean
        get() = capturedCe95TemplateRef.get() != null &&
                capturedKlaim849aRef.get() != null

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
            0x7000a39c -> {
                // GenericSuccessAck: muncul di KEDUA alur.
                // Disambiguasi via timestamp: opcode mana yang terakhir dikirim?
                val now = System.currentTimeMillis()
                val advAge  = advKlaimSentTime.get().let  { if (it > 0) now - it else Long.MAX_VALUE }
                val topAge  = topupBuySentTime.get().let { if (it > 0) now - it else Long.MAX_VALUE }
                val WINDOW  = 15_000L  // 15 detik window
                when {
                    advAge  <= WINDOW && advAge  <= topAge -> {
                        advServerKlaimConfirmed.set(true)
                        AppLog.add("[INJ] 7000a39c → AdvServer CLAIM SUCCESS ✅ (${advAge}ms after 849a)")
                    }
                    topAge <= WINDOW -> {
                        topUpConfirmed.set(true)
                        AppLog.add("[INJ] 7000a39c → TopUp PURCHASE SUCCESS ✅ (${topAge}ms after a6f9)")
                    }
                    else -> {
                        // Tidak ada inject baru-baru ini — set keduanya untuk safety
                        advServerKlaimConfirmed.set(true)
                        topUpConfirmed.set(true)
                        AppLog.add("[INJ] 7000a39c → SUCCESS (konteks tidak diketahui — set kedua flag)")
                    }
                }
            }
            0x7000859a -> {
                // AdvServerKlaim response: spesifik untuk 849a claim, pasti AdvServer
                advServerKlaimConfirmed.set(true)
                AppLog.add("[INJ] 7000859a → AdvServer CLAIM CONFIRMED ✅")
            }
            0x7000cf95 -> {
                // v34: AdvServerSelectAck — server konfirmasi ce95 selection
                // Set flag agar injectAdvServerKlaimFull() bisa lanjut kirim 849a
                cf95SelectAckReceived.set(true)
                AppLog.add("[INJ] 7000cf95 → AdvServerSelectAck ✅ — siap kirim 849a klaim")
            }
            0x7000a79c -> {
                AppLog.add("[INJ] 7000a79c → Diamond credited (TopUp)")
            }
            0x7000fc98 -> captureAdvServerToken(data, offset + 8, offset + frameLen)
            0x7000bcea -> {
                // BBC entity gift ACK — extract gift_ref dari protobuf body field 3 (tag 0x18, varint)
                val giftRef = extractProtoVarint(data, offset + 8, offset + frameLen, 0x18)
                if (giftRef >= 0) {
                    bbcGiftRef.set(giftRef.toLong())
                    bbcGiftRefReceived.set(true)
                    AppLog.add("[BBC] 7000bcea ✅ gift_ref=$giftRef")
                } else {
                    AppLog.add("[BBC] 7000bcea WARNING: gift_ref tidak ditemukan di body")
                }
            }
            0x7000b4ea -> {
                bbcGiftResultReceived.set(true)
                AppLog.add("[BBC] 7000b4ea ✅ BBC entity gift berhasil diterima")
            }
        }
    }

    /**
     * Extract 82-char base64url token dari body S→C op=7000fc98.
     * Scan untuk 82 consecutive chars yang valid base64url: [A-Za-z0-9+/=_-].
     * v31 fix: pcap menunjukkan token 82 char (bukan 80) dengan charset base64url
     * (mengandung '_' 0x5F dan '-' 0x2D — BUKAN standard base64 '+' '/' saja).
     * Token disimpan ke [capturedFc98Token] untuk referensi (tidak di-patch ke 849a).
     */
    private fun captureAdvServerToken(data: ByteArray, bodyStart: Int, bodyEnd: Int) {
        for (i in bodyStart until bodyEnd - 81) {
            var ok = true
            for (j in 0 until 82) {
                val b = data[i + j].toInt() and 0xFF
                // Valid base64url: A-Z (41-5A) a-z (61-7A) 0-9 (30-39)
                //   standard: + (2B) / (2F) = (3D)
                //   url-safe:  - (2D) _ (5F)
                if (!((b in 0x41..0x5A) || (b in 0x61..0x7A) || (b in 0x30..0x39) ||
                      b == 0x2B || b == 0x2F || b == 0x3D || b == 0x2D || b == 0x5F)) {
                    ok = false; break
                }
            }
            if (ok) {
                capturedFc98Token = data.copyOfRange(i, i + 82)
                AppLog.add("[INJ] S→C 7000fc98 AdvServerToken captured (82B base64url) @ body+${i - bodyStart}")
                return
            }
        }
        AppLog.add("[INJ] S→C 7000fc98 AdvServerToken: token 82B tidak ditemukan (bodyLen=${bodyEnd - bodyStart})")
    }

    /**
     * Capture C→S packet template untuk replay TCP (advance server & top-up).
     * Dipanggil dari processClientPacket() sebelum early-return untuk non-BBC packets.
     *
     * v31 changes:
     *   - Hapus 7000d495 (bukan advance server confirm, itu physical server migration 200+B)
     *   - Tambah 7000fb98 (auth token request — dikirim bersamaan dengan Pergi)
     *   - Tambah 7000ce95 (server selection — 4 IP advance server, ~100B)
     *   - Tambah 7000849a (CLAIM request — klaim-type 02 01, seq di byte[10-11])
     */
    private fun captureClientTemplate(opInt: Int, data: ByteArray, len: Int) {
        when (opInt) {
            0x7000fb98 -> {
                // Auth token request (19B) — dikirim game bersamaan dengan Pergi (869a).
                // Dicapture untuk replay injectAdvServerKlaimFull() headless.
                capturedFb98TemplateRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000fb98 captured: auth token request ${len}B")
            }
            0x7000869a -> {
                // Pergi: KLAIM-TYPE prefix 02 01 di byte[8-9], seq 2-byte BE di byte[10-11].
                // JANGAN trackTopupSeq — Pergi bukan topup-type (01-prefix)!
                // lastSeq2 sudah diupdate otomatis oleh trackClientSeq() di MlbbTcpSession.
                capturedPergiTemplateRef.set(data.copyOf(len))
                val seqAt1011 = if (len >= 12) ((data[10].toUByte().toInt() shl 8) or data[11].toUByte().toInt()) else -1
                AppLog.add("[INJ] C→S 7000869a captured: Pergi template ${len}B seq=$seqAt1011 (klaim-type 02 01)")
            }
            0x7000ce95 -> {
                // Server selection (~100B): berisi 4 IP advance server.
                // Dikirim ~2.1s setelah Pergi (869a). Dicapture untuk replay headless.
                // BUKAN Play Store IAP — lihat ANALISA.md Section I.
                // Simpan ulang setiap kali (IP list mungkin berubah antar sesi).
                capturedCe95TemplateRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000ce95 captured: server selection ${len}B (IP list advance server)")
            }
            0x7000849a -> {
                // CLAIM request (23B): klaim-type 02 01 prefix, seq 2-byte BE di byte[10-11].
                // Dikirim ~300ms setelah server selection ack (7000cf95).
                // INI adalah opcode klaim yang benar — bukan 7000869a Pergi.
                capturedKlaim849aRef.set(data.copyOf(len))
                val seqAt1011 = if (len >= 12) ((data[10].toUByte().toInt() shl 8) or data[11].toUByte().toInt()) else -1
                AppLog.add("[INJ] C→S 7000849a captured: CLAIM template ${len}B seq=$seqAt1011 (klaim-type 02 01)")
            }
            0x7000d495 -> {
                // Physical server migration (selalu >200B, berisi 9-10 IP server).
                // BUKAN advance server confirm — lihat MASALAH_DAN_PERCOBAAN.md Masalah 6.
                // Hanya log untuk monitoring, TIDAK set flag apapun.
                AppLog.add("[INJ] C→S 7000d495 seen: physical server migration ${len}B (abaikan — bukan adv server confirm)")
            }
            0x7000a19a -> {
                // Open: prefix 01 01 (extra byte), seq varint di byte 10
                trackTopupSeq(data, 10)
                capturedTopupOpenRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000a19a captured: TopUp Open ${len}B seq=${lastTopupSeq.get()}")
            }
            0x7000cf63 -> {
                // Charge: prefix 01, seq varint di byte 9
                // Simpan HANYA yang pertama — charge ke-2/3/4 punya seq counter berbeda
                // dan lebih tidak standar (charge ke-4 mengandung "NULL"). Charge ke-1
                // adalah yang paling bersih dan aman untuk direplay.
                trackTopupSeq(data, 9)
                if (capturedTopupChargeRef.get() == null) {
                    capturedTopupChargeRef.set(data.copyOf(len))
                    AppLog.add("[INJ] C→S 7000cf63 captured: Charge template ${len}B seq=${lastTopupSeq.get()} (first)")
                }
            }
            0x7000a6f9 -> {
                // Buy: prefix 01, seq varint di byte 9
                trackTopupSeq(data, 9)
                capturedTopupBuyRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000a6f9 captured: TopUp Buy ${len}B seq=${lastTopupSeq.get()}")
            }
        }
    }

    /**
     * Craft packet Pergi (7000869a) untuk replay TCP injection.
     * Ambil [capturedPergiTemplate], patch token lama dengan [capturedFc98Token]
     * dari sesi aktif (kalau ada dan ditemukan dalam template).
     * Return null kalau template belum dicapture.
     *
     * Strategi patch: scan template untuk 82 consecutive base64url chars → replace.
     * Kalau token tidak ditemukan atau [capturedFc98Token] null: replay as-is (best effort).
     * Note: 7000869a hanya 17B — biasanya tidak mengandung token; patch as-is saja.
     */
    fun craftPergiReplay(): ByteArray? {
        val template = capturedPergiTemplateRef.get() ?: return null
        val newToken = capturedFc98Token
        val result = template.copyOf()
        if (newToken != null && newToken.size == 82) {
            val tokenOffset = findBase64Token(result, 8)
            if (tokenOffset >= 0) {
                System.arraycopy(newToken, 0, result, tokenOffset, 82)
                AppLog.add("[INJ] Pergi replay: token 82B patched @ offset $tokenOffset")
            } else {
                AppLog.add("[INJ] Pergi replay: token 82B tidak ditemukan di template (normal — 869a hanya 17B), replay as-is")
            }
        } else {
            AppLog.add("[INJ] Pergi replay: capturedFc98Token null atau bukan 82B, replay as-is")
        }
        // Patch seq klaim-type (2-byte BE) di byte[10-11].
        // Pergi adalah klaim-type (02 01 prefix) — BUKAN varint/topup-type.
        // patchSeqInTemplate() TIDAK dipakai di sini (itu untuk varint TopUp-type).
        if (result.size >= 12) {
            val newSeq = nextSeq2()
            result[10] = ((newSeq shr 8) and 0xFF).toByte()
            result[11] = (newSeq and 0xFF).toByte()
            AppLog.add("[INJ] Pergi replay: seq patched bytes[10-11] = $newSeq (0x${"%04x".format(newSeq)}) klaim-type BE")
        }
        return result
    }

    /**
     * Craft packet KLAIM (7000849a) untuk replay TCP injection.
     * Ambil [capturedKlaim849a] template, patch seq di byte[10-11] seperti craftPergiReplay().
     * Return null kalau template belum dicapture.
     *
     * 7000849a adalah klaim-type (02 01 prefix, 23B total).
     * TIDAK ada token yang perlu di-patch — cukup update seq.
     * Ini adalah opcode klaim NYATA untuk advance server (bukan 7000869a Pergi).
     */
    fun craftKlaim849aReplay(): ByteArray? {
        val template = capturedKlaim849aRef.get() ?: return null
        val result = template.copyOf()
        if (result.size >= 12) {
            val newSeq = nextSeq2()
            result[10] = ((newSeq shr 8) and 0xFF).toByte()
            result[11] = (newSeq and 0xFF).toByte()
            AppLog.add("[INJ] Klaim849a replay: seq patched bytes[10-11] = $newSeq (0x${"%04x".format(newSeq)}) klaim-type BE")
        }
        return result
    }

    /**
     * v34: craft ce95 dengan seq terbaru (klaim-type, bytes[10-11] 2-byte big-endian).
     *
     * BUG LAMA: svc.injectRaw(ce95Template) mengirim template mentah dengan seq STALE
     * dari sesi sebelumnya. Server melihat seq duplikat/mundur → kirim error response
     * → MLBB freeze, semua operasi gagal (klaim, topup, advance server).
     *
     * FIX v34: patch bytes[10-11] dengan nextSeq2() sebelum inject, sama persis dengan
     * craftPergiReplay() dan craftKlaim849aReplay().
     */
    fun craftCe95Replay(): ByteArray? {
        val template = capturedCe95TemplateRef.get() ?: return null
        val result = template.copyOf()
        if (result.size >= 12) {
            val newSeq = nextSeq2()
            result[10] = ((newSeq shr 8) and 0xFF).toByte()
            result[11] = (newSeq and 0xFF).toByte()
            AppLog.add("[INJ] Ce95 replay: seq patched bytes[10-11] = $newSeq (0x${"%04x".format(newSeq)}) klaim-type BE")
        }
        return result
    }

    /**
     * v34: craft cf63 charge dengan seq terbaru (topup-type, varint bytes[9-10]).
     *
     * BUG LAMA: svc.inject(charge) hanya patch byte[10] satu byte (dari lastAppSeq counter
     * MlbbTcpSession) — SALAH untuk topup-type yang pakai varint 2-byte di bytes[9-10].
     * Byte[9] tidak pernah diupdate → stale high byte → seq salah → server reject → ML freeze.
     *
     * FIX v34: pakai patchSeqInTemplate(offset=9) untuk patch varint bytes[9-10] dengan benar,
     * lalu kirim via injectRaw() (bukan inject() lama).
     */
    fun craftChargeReplay(): ByteArray? {
        val template = capturedTopupChargeRef.get() ?: return null
        val newSeq = nextTopupSeq()
        val patched = patchSeqInTemplate(template, 9, newSeq)
        AppLog.add("[INJ] Charge replay: seq patched varint[9-10] = $newSeq (0x${"%04x".format(newSeq)}) topup-type")
        return patched
    }

    // ─── BBC entity gift craft ────────────────────────────────────────────

    /**
     * Craft packet 7000bbea — BBC entity gift setup.
     * body protobuf: 08 [uid_penerima varint] 10 [item_type varint] 18 [qty varint]
     */
    fun craftBbcSetup(receiverUid: Long, itemType: Int, qty: Int): ByteArray {
        val body = encodeProtoField(1, receiverUid) +
                   encodeProtoField(2, itemType.toLong()) +
                   encodeProtoField(3, qty.toLong())
        return buildBbcFrame(0x7000bbea.toInt(), body)
    }

    /**
     * Craft packet 7000b3ea — BBC entity gift confirm.
     * body protobuf: 08 [uid_pengirim] 10 [uid_penerima] 18 [gift_ref] 20 [item_type] 28 [qty]
     */
    fun craftBbcConfirm(senderUid: Long, receiverUid: Long, giftRef: Long, itemType: Int, qty: Int): ByteArray {
        val body = encodeProtoField(1, senderUid) +
                   encodeProtoField(2, receiverUid) +
                   encodeProtoField(3, giftRef) +
                   encodeProtoField(4, itemType.toLong()) +
                   encodeProtoField(5, qty.toLong())
        return buildBbcFrame(0x7000b3ea.toInt(), body)
    }

    private fun buildBbcFrame(opcode: Int, body: ByteArray): ByteArray {
        val totalLen = 8 + body.size + 2  // 4B len + 4B opcode + body + 2B 80 80 terminator
        val frame = ByteArray(totalLen)
        frame[0] = (totalLen ushr 24).toByte()
        frame[1] = (totalLen ushr 16).toByte()
        frame[2] = (totalLen ushr  8).toByte()
        frame[3] = (totalLen and 0xFF).toByte()
        frame[4] = (opcode ushr 24).toByte()
        frame[5] = (opcode ushr 16).toByte()
        frame[6] = (opcode ushr  8).toByte()
        frame[7] = (opcode and 0xFF).toByte()
        System.arraycopy(body, 0, frame, 8, body.size)
        frame[totalLen - 2] = 0x80.toByte()
        frame[totalLen - 1] = 0x80.toByte()
        return frame
    }

    /** Encode satu protobuf field (wire type 0 varint): tag + value. */
    private fun encodeProtoField(fieldNum: Int, value: Long): ByteArray =
        encodeULongVarint((fieldNum * 8).toLong()) + encodeULongVarint(value)

    /** Encode unsigned long sebagai protobuf varint (little-endian 7-bit groups). */
    private fun encodeULongVarint(value: Long): ByteArray {
        var v = value
        val bytes = mutableListOf<Byte>()
        while (v and 0x7FL.inv() != 0L) {
            bytes.add(((v and 0x7F) or 0x80).toByte())
            v = v ushr 7
        }
        bytes.add(v.toByte())
        return bytes.toByteArray()
    }

    // Scan protobuf body data dalam rentang start..end untuk field tag byte yang cocok dengan 'tag',
    // return varint yang langsung mengikutinya, atau -1 jika tidak ditemukan.
    private fun extractProtoVarint(data: ByteArray, start: Int, end: Int, tag: Int): Int {
        var pos = start
        while (pos < end - 1) {
            if (data[pos].toInt() and 0xFF == tag) {
                return readVarint(data, pos + 1)
            }
            pos++
        }
        return -1
    }

    /** Scan [data] mulai [startOffset] untuk 82 consecutive valid base64url bytes. Return offset atau -1. */
    private fun findBase64Token(data: ByteArray, startOffset: Int): Int {
        for (i in startOffset until data.size - 81) {
            var ok = true
            for (j in 0 until 82) {
                val b = data[i + j].toInt() and 0xFF
                // base64url: A-Z a-z 0-9 + / = - _
                if (!((b in 0x41..0x5A) || (b in 0x61..0x7A) || (b in 0x30..0x39) ||
                      b == 0x2B || b == 0x2F || b == 0x3D || b == 0x2D || b == 0x5F)) {
                    ok = false; break
                }
            }
            if (ok) return i
        }
        return -1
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

        // v27: Capture C→S templates sebelum early-return (advance server & top-up)
        val opInt4 = ((data[4].toUByte().toInt() shl 24) or
                      (data[5].toUByte().toInt() shl 16) or
                      (data[6].toUByte().toInt() shl  8) or
                       data[7].toUByte().toInt())
        captureClientTemplate(opInt4, data, len)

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
            senderId.toLongOrNull()?.let { capturedBbcSenderUid.set(it) }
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
        lastTopupSeq.set(-1)
    }

    /**
     * v29: Clear semua template saat TCP session baru dimulai (RST / reconnect).
     *
     * Bug di v28: template dari session-1 tetap tersimpan saat MLBB switch server
     * (RST + new TCP). Session-2 punya seq counter yang dimulai dari awal (~7),
     * sedangkan template Buy dari session-1 punya seq ~401. Server menolak Buy
     * dengan "Parameter protokol Error (-2)".
     *
     * Fix: clear semua template + reset lastTopupSeq setiap kali session TCP ditutup.
     * Template baru akan dicapture di session-2 saat MLBB buka layar top-up.
     *
     * Dipanggil dari MlbbTcpSession.close() — terjadi pada RST, FIN, atau exception.
     */
    fun clearAllTemplates() {
        capturedPergiTemplateRef.set(null)
        capturedFb98TemplateRef.set(null)
        capturedCe95TemplateRef.set(null)
        capturedKlaim849aRef.set(null)
        capturedTopupOpenRef.set(null)
        capturedTopupChargeRef.set(null)
        capturedTopupBuyRef.set(null)
        lastTopupSeq.set(-1)
        advKlaimSentTime.set(0L)
        topupBuySentTime.set(0L)
        AppLog.add("[INJ] v31: Templates cleared (TCP session closed → menunggu capture baru)")
    }
}
