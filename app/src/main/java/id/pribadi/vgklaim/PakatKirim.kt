package id.pribadi.vgklaim

/**
 * PakatKirim – analisis paket MLBB dari netlog Clone Claim,
 * dan kirim perintah (hex paket) ke netcmd.txt Clone Claim.
 *
 * Opcode MLBB (4 byte LE, desimal 10 digit di hex):
 *   7000bbea = KLAIM_HADIAH (VG reward)
 *   7000b3ea = QUERY_STATUS
 *   7000b0ff = QUERY_LANJUTAN
 *   7000e399 = KONFIRMASI
 *
 * Format netcmd.txt: satu baris per paket, isi = hex string.
 *   Dibaca NetHook setiap 8 paket di game fd.
 *   NetHook decode hex → bytes → kirim via orig_send(gameFd, ...).
 *
 * Urutan seq:
 *   Byte 10-11 (index dari 0) paket hex = varint seq.
 *   Harus di-increment untuk setiap paket injeksi.
 */
object PakatKirim {
    private const val CLONE_PKG  = NetMon.CLONE_PKG
    private const val CMD_PATH   = "files/netcmd.txt"

    // Opcode MLBB (hex prefix 8 karakter = 4 byte LE)
    private const val OP_KLAIM   = "7000bbea"
    private const val OP_QUERY   = "7000b3ea"
    private const val OP_QUERY2  = "7000b0ff"
    private const val OP_KONFIRM = "7000e399"

    // Template paket injeksi (tambahkan varint seq di byte 10-11)
    private const val BUKA_PRE   = "7000bbea0101"
    private const val QUERY_PRE  = "7000b3ea0101"
    private const val QUERY2_PRE = "7000b0ff0101"
    private const val KLAIM_PRE  = "7000bbea0101"

    @Volatile var siapTangkap = false
    @Volatile var postSeqTertangkap: String? = null   // payload sesudah seq dari paket klaim asli

    // Seq terakhir yang terlihat di paket SEND ke game server
    @Volatile private var seqTerakhir = 0
    @Volatile private var gameFdTerakhir = -1

    // Log internal
    private fun log(m: String) = AppLog.add("[PakatKirim] $m")

    // ----------------------------------------------------------------
    // Dipanggil NetMon setiap baris baru
    // ----------------------------------------------------------------
    fun prosessBaris(b: NetMon.BarisLog) {
        if (!b.keGameServer) return   // hanya paket ke/dari port 10003
        if (b.hex.length < 20) return

        gameFdTerakhir = b.fd

        // Lacak seq dari SEND ke game server
        if (b.op == "SEND") {
            lacakSeq(b.hex)
        }

        // Tangkap paket klaim VG (opcode 7000bbea, >=40 byte)
        if (siapTangkap && b.op == "SEND" && b.hex.startsWith(OP_KLAIM) && b.hex.length >= 80) {
            tangkapKlaim(b.hex)
        }
    }

    // ----------------------------------------------------------------
    // Lacak seq dari byte 10-11 (varint) paket hex
    // ----------------------------------------------------------------
    private fun lacakSeq(hex: String) {
        try {
            // Byte 10 dan 11 (offset 20-23 dalam hex string, 2 char per byte)
            val b10 = hex.substring(20, 22).toInt(16)
            val b11 = hex.substring(22, 24).toInt(16)
            // Varint sederhana: jika b10 >= 0x80, lanjut ke byte berikutnya
            val seq = if (b10 and 0x80 != 0) {
                (b10 and 0x7F) or (b11 shl 7)
            } else {
                b10
            }
            seqTerakhir = seq
        } catch (_: Throwable) {}
    }

    // ----------------------------------------------------------------
    // Tangkap payload post-seq dari paket klaim asli untuk replay
    // ----------------------------------------------------------------
    private fun tangkapKlaim(hex: String) {
        // Simpan seluruh paket hex sebagai template
        postSeqTertangkap = hex
        siapTangkap = false
        log("Paket klaim VG tertangkap! Panjang hex: ${hex.length}")
    }

    // ----------------------------------------------------------------
    // Kirim 4 paket klaim VG ke Clone Claim via netcmd.txt
    // Harus dipanggil setelah paket klaim asli tertangkap atau
    // dengan template default.
    // ----------------------------------------------------------------
    fun kirimKlaimVG() {
        val seq = seqTerakhir + 1
        val seqHex = buildVarintHex(seq)

        // Gunakan paket tertangkap atau template default
        val paketKlaim = postSeqTertangkap
            ?: buildPaket(KLAIM_PRE, seqHex, "ea0101")  // template minimal

        val paket1 = buildPaket(BUKA_PRE,  buildVarintHex(seq),     "ea0101")
        val paket2 = buildPaket(QUERY_PRE, buildVarintHex(seq + 1),  "ea0101")
        val paket3 = buildPaket(QUERY2_PRE,buildVarintHex(seq + 2), "ff0101")
        val paket4 = paketKlaim

        val isi = listOf(paket1, paket2, paket3, paket4).joinToString("\n")
        tulisCmdFile(isi)
        log("Kirim 4 paket klaim VG (seq mulai $seq)")
    }

    // ----------------------------------------------------------------
    // Kirim raw hex paket ke netcmd.txt (bebas dipakai untuk inject)
    // ----------------------------------------------------------------
    fun kirimRaw(hexLines: String) {
        tulisCmdFile(hexLines)
        log("Kirim raw paket: ${hexLines.take(60)}…")
    }

    // ----------------------------------------------------------------
    // Tulis ke files/netcmd.txt di dalam Clone Claim via run-as
    // ----------------------------------------------------------------
    private fun tulisCmdFile(isi: String) {
        try {
            val proc = Runtime.getRuntime().exec(arrayOf(
                "run-as", CLONE_PKG, "sh", "-c",
                "cat > $CMD_PATH"
            ))
            proc.outputStream.bufferedWriter().use { it.write(isi) }
            proc.waitFor()
            log("netcmd.txt ditulis (${isi.length} char)")
        } catch (e: Throwable) {
            log("GAGAL tulis netcmd.txt: ${e.message}")
        }
    }

    // ----------------------------------------------------------------
    // Bangun hex paket: prefix + varint seq (2 byte) + suffix
    // ----------------------------------------------------------------
    private fun buildPaket(prefix: String, seqHex: String, suffix: String): String {
        // Isi byte 10-11 dengan seq, lalu lanjut suffix
        return prefix + seqHex + suffix
    }

    // ----------------------------------------------------------------
    // Encode integer ke varint hex 2 karakter (1-2 byte) seperti MLBB
    // ----------------------------------------------------------------
    private fun buildVarintHex(seq: Int): String {
        return if (seq < 0x80) {
            seq.toString(16).padStart(2, '0')
        } else {
            val b0 = (seq and 0x7F) or 0x80
            val b1 = (seq shr 7) and 0xFF
            b0.toString(16).padStart(2, '0') + b1.toString(16).padStart(2, '0')
        }
    }

    // ----------------------------------------------------------------
    // Reset state untuk sesi baru
    // ----------------------------------------------------------------
    fun reset() {
        siapTangkap = false
        postSeqTertangkap = null
        seqTerakhir = 0
        gameFdTerakhir = -1
        log("State di-reset")
    }

    // ----------------------------------------------------------------
    // Aktifkan mode tangkap paket klaim berikutnya
    // ----------------------------------------------------------------
    fun aktifkanTangkap() {
        siapTangkap = true
        log("Mode tangkap paket klaim aktif")
    }
}
