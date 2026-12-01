package id.pribadi.vgklaim

/**
 * PakatKirim – logging dan analisis paket MLBB yang tertangkap VPN TUN.
 *
 * Paket dibaca oleh MlbbTcpSession, lalu diteruskan ke sini via logCapture().
 * Hasil log disimpan ke Downloads/VGKlaim/<label>_<timestamp>.txt
 *
 * Opcode MLBB (4 byte BE, bytes 4-7 dari payload setelah IP/TCP header):
 *   7000bbea = KLAIM_HADIAH (VG reward)
 *   7000b3ea = QUERY_STATUS
 *   7000bcea = ACK_KLAIM
 *   7000b0ff = QUERY_LANJUTAN
 *
 * Format paket MLBB: [totalLen:4BE][opcode:4BE][body...]
 */
object PakatKirim {

    // ----------------------------------------------------------------
    // State publik
    // ----------------------------------------------------------------
    @Volatile var siapTangkap: Boolean = false
        private set

    @Volatile var label: String = "KlaimVG"
        private set

    /** Payload mentah paket klaim yang tertangkap (untuk replay / analisis) */
    @Volatile var payloadTertangkap: ByteArray? = null
        private set

    // ----------------------------------------------------------------
    // Internal
    // ----------------------------------------------------------------
    private const val TAG      = "[PakatKirim]"
    private const val SAVE_DIR = "VGKlaim"

    // Opcode MLBB (bytes 4-7 big-endian)
    private const val OP_KLAIM  = 0x7000BBEAL
    private const val OP_QUERY  = 0x7000B3EAL
    private const val OP_ACK    = 0x7000BCEAL

    @Volatile private var writer: java.io.PrintWriter? = null
    @Volatile private var captureFile: java.io.File? = null

    var onLog: ((String) -> Unit)? = null

    // ----------------------------------------------------------------
    // API
    // ----------------------------------------------------------------

    /**
     * Aktifkan mode tangkap dengan label (dipanggil sebelum Engine.start).
     * @param lbl "KlaimVG" / "TopUpDM" / "KirimBBC"
     */
    fun aktifkanTangkap(lbl: String = "KlaimVG") {
        label = lbl
        payloadTertangkap = null
        siapTangkap = true
        bukaFile()
        log("Mode tangkap aktif — label=$lbl")
    }

    /**
     * Dipanggil oleh MlbbTcpSession setiap ada payload TCP.
     * @param dir  "C→S" atau "S→C"
     * @param data raw TCP payload bytes
     */
    fun logCapture(dir: String, data: ByteArray) {
        if (!siapTangkap || data.isEmpty()) return

        val ts  = System.currentTimeMillis()
        val hex = data.joinToString(" ") { "%02x".format(it) }
        val line = "[$dir] ts=$ts size=${data.size}: $hex"

        // Tulis ke file
        try { writer?.println(line); writer?.flush() } catch (_: Exception) {}

        // Tampilkan di log UI (truncated)
        val preview = hex.take(80) + if (hex.length > 80) "…" else ""
        AppLog.add("$TAG [$dir] +${data.size}B: $preview")
        onLog?.invoke(line)

        // Tangkap paket klaim VG dari C→S (opcode 7000bbea atau 7000b3ea)
        if (dir == "C→S" && data.size >= 8) {
            val opcode = readOpcode(data)
            if (opcode == OP_KLAIM || opcode == OP_QUERY) {
                payloadTertangkap = data.copyOf()
                siapTangkap = false
                log("✓ Paket tertangkap! opcode=${opcode.toString(16)} size=${data.size}")
                log("  File: ${captureFile?.name}")
            }
        }
    }

    /** Path absolut file capture saat ini */
    fun captureFilePath(): String = captureFile?.absolutePath ?: "(belum ada)"

    /**
     * Reset state untuk sesi klaim baru.
     */
    fun reset() {
        tutupFile()
        siapTangkap = false
        payloadTertangkap = null
        label = "KlaimVG"
        log("State di-reset")
    }

    // ----------------------------------------------------------------
    // File log di Downloads/VGKlaim/
    // ----------------------------------------------------------------
    private fun bukaFile() {
        try {
            tutupFile()
            // Android 10+ (API 29+): getExternalFilesDir tidak butuh permission apapun.
            // Android ≤9: pakai public Downloads (WRITE_EXTERNAL_STORAGE sudah ada di manifest maxSdk=28).
            val appCtx = Engine.app
            val dir = if (appCtx != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                java.io.File(appCtx.getExternalFilesDir(null), SAVE_DIR)
            } else {
                java.io.File(
                    android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS
                    ),
                    SAVE_DIR
                )
            }
            dir.mkdirs()
            val ts = java.text.SimpleDateFormat(
                "yyyyMMdd_HHmmss", java.util.Locale.getDefault()
            ).format(java.util.Date())
            val f = java.io.File(dir, "${label}_$ts.txt")
            writer = java.io.PrintWriter(java.io.FileWriter(f, true))
            captureFile = f
            log("Log → ${f.absolutePath}")
        } catch (e: Exception) {
            log("Gagal buka file log: ${e.message}")
        }
    }

    private fun tutupFile() {
        try { writer?.close() } catch (_: Exception) {}
        writer = null
    }

    // ----------------------------------------------------------------
    // Parse opcode dari payload MLBB: bytes [4..7] big-endian
    // ----------------------------------------------------------------
    private fun readOpcode(d: ByteArray): Long {
        if (d.size < 8) return 0L
        return ((d[4].toLong() and 0xFF) shl 24) or
               ((d[5].toLong() and 0xFF) shl 16) or
               ((d[6].toLong() and 0xFF) shl 8) or
               (d[7].toLong() and 0xFF)
    }

    private fun log(m: String) = AppLog.add("$TAG $m")
}
