package id.pribadi.vgklaim

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {
    private val buf = ArrayList<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // ── File session — save inject log ke Download/VGKlaim ──────────────────
    private var fileOs: java.io.OutputStream? = null
    private val tsFmtFile = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /**
     * Buka file log baru di Download/VGKlaim dengan nama:
     *   inject_log_{label}_{timestamp}.txt
     * Semua AppLog.add() selanjutnya juga ditulis ke file ini
     * sampai endFileSession() dipanggil.
     */
    @Synchronized
    fun startFileSession(ctx: Context, label: String) {
        // Tutup sesi sebelumnya kalau masih buka
        endFileSessionLocked()
        try {
            val stempel = tsFmtFile.format(Date())
            val safeLbl = label.replace(" ", "_").replace("/", "-")
            val name = "inject_log_${safeLbl}_${stempel}.txt"
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/VGKlaim")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                fileOs = ctx.contentResolver.openOutputStream(uri, "wa")
                val header = "# Inject TCP Log — $label\n" +
                    "# Start: $stempel\n" +
                    "# Format: HH:mm:ss.SSS [tag] pesan\n\n"
                fileOs?.write(header.toByteArray())
                fileOs?.flush()
                // Tambah ke buffer in-memory juga (tapi jangan loop lewat fileOs)
                val notif = fmt.format(Date()) + " [LOG] 📄 inject_log_${safeLbl}_${stempel}.txt"
                buf.add(notif)
                while (buf.size > 8000) buf.removeAt(0)
                fileOs?.write((notif + "\n").toByteArray())
                fileOs?.flush()
            } else {
                val warn = fmt.format(Date()) + " [LOG] ⚠️ Gagal buat inject log file (MediaStore null)"
                buf.add(warn)
            }
        } catch (e: Throwable) {
            val warn = fmt.format(Date()) + " [LOG] ⚠️ Gagal buat inject log file: ${e.message}"
            buf.add(warn)
        }
    }

    /** Flush dan tutup file session aktif. */
    @Synchronized
    fun endFileSession() = endFileSessionLocked()

    private fun endFileSessionLocked() {
        try { fileOs?.flush() } catch (_: Throwable) {}
        try { fileOs?.close() } catch (_: Throwable) {}
        fileOs = null
    }

    // ────────────────────────────────────────────────────────────────────────

    @Synchronized
    fun add(m: String) {
        val line = fmt.format(Date()) + " " + m
        buf.add(line)
        while (buf.size > 8000) buf.removeAt(0)
        // Mirror ke file kalau sesi aktif
        fileOs?.let { os ->
            try {
                os.write((line + "\n").toByteArray())
                os.flush()
            } catch (_: Throwable) {
                fileOs = null // reset stream kalau IO error
            }
        }
    }

    @Synchronized
    fun text(): String = if (buf.isEmpty()) "Belum ada log." else buf.joinToString("\n")

    @Synchronized
    fun clear() {
        buf.clear()
        // Jangan tutup file session saat clear — biarkan tetap jalan
    }
}
