package id.pribadi.vgklaim

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * NetMon – monitor jaringan via Clone Claim (clone.claim.and.gift).
 *
 * Cara kerja (sama dengan Auto up lvl membaca Clone up lvl):
 * 1. Pakai `run-as clone.claim.and.gift sh -c 'tail -n 0 -F files/netlog.txt'`
 *    melalui Shizuku Shell atau Runtime.exec() (butuh Shizuku / ADB).
 * 2. Setiap baris dikirim ke antrian [antre] untuk diproses PakatKirim.
 * 3. Semua baris juga masuk AppLog supaya bisa dilihat di UI.
 *
 * Format baris netlog: ms|pid|op|fd|tujuan|panjang|tag|hex|ascii
 *   op  = SEND / RECV / CONNECT / CLOSE
 *   tujuan = "IP:port" (misalnya "103.116.27.14:10003" untuk game server)
 *   tag = paket baris ke berapa sejak proses
 *   hex = data hex lengkap (maks 8192 byte → 16384 karakter hex)
 */
object NetMon {
    const val CLONE_PKG = "clone.claim.and.gift"
    private const val PORT_GAME = 10003

    @Volatile var aktif = false
        private set
    @Volatile var statusTeks = "Tidak aktif"
        private set
    @Volatile var jumlahBaris = 0
        private set

    private val berjalan = AtomicBoolean(false)
    private var proses: Process? = null
    private var thread: Thread? = null

    // Callback dipanggil tiap baris baru diterima (dari thread NetMon)
    var onBaris: ((baris: BarisLog) -> Unit)? = null

    // ----------------------------------------------------------------
    // Data class hasil parse satu baris netlog
    // ----------------------------------------------------------------
    data class BarisLog(
        val ms: Long,
        val pid: Int,
        val op: String,       // SEND/RECV/CONNECT/CLOSE
        val fd: Int,
        val tujuan: String,   // "IP:port"
        val panjang: Int,
        val tag: Int,
        val hex: String,
        val ascii: String,
        val keGameServer: Boolean   // true jika tujuan port == 10003 & op SEND/RECV
    )

    // ----------------------------------------------------------------
    // Start monitoring
    // ----------------------------------------------------------------
    fun mulai(ctx: Context) {
        if (berjalan.getAndSet(true)) return
        aktif = true
        statusTeks = "Memulai…"
        AppLog.add("[NetMon] Memulai koneksi ke Clone Claim ($CLONE_PKG)")

        thread = Thread({
            coba(ctx)
        }, "NetMon-reader").also { it.isDaemon = true; it.start() }
    }

    fun berhenti() {
        berjalan.set(false)
        aktif = false
        statusTeks = "Tidak aktif"
        try { proses?.destroy() } catch (_: Throwable) {}
        proses = null
        thread?.interrupt()
        thread = null
        AppLog.add("[NetMon] Dihentikan")
    }

    // ----------------------------------------------------------------
    // Loop baca – dijalankan di thread terpisah
    // ----------------------------------------------------------------
    private fun coba(ctx: Context) {
        // Coba bersihkan dulu, buat file kalau belum ada
        try {
            val prep = Runtime.getRuntime().exec(arrayOf(
                "run-as", CLONE_PKG, "sh", "-c",
                "mkdir -p files; [ -f files/netlog.txt ] || : > files/netlog.txt"
            ))
            prep.waitFor()
        } catch (e: Throwable) {
            AppLog.add("[NetMon] GAGAL prep: ${e.message}")
        }

        while (berjalan.get()) {
            var proc: Process? = null
            var br: BufferedReader? = null
            try {
                statusTeks = "Terhubung"
                AppLog.add("[NetMon] Menjalankan tail pada netlog Clone Claim…")
                proc = Runtime.getRuntime().exec(arrayOf(
                    "run-as", CLONE_PKG, "sh", "-c",
                    "tail -n 0 -F files/netlog.txt 2>/dev/null"
                ))
                proses = proc
                br = BufferedReader(InputStreamReader(proc.inputStream), 65536)

                var baris = br.readLine()
                while (berjalan.get() && baris != null) {
                    prosessBaris(baris)
                    baris = br.readLine()
                }
                AppLog.add("[NetMon] Stream berakhir, coba ulang…")
            } catch (e: InterruptedException) {
                break
            } catch (e: Throwable) {
                if (!berjalan.get()) break
                AppLog.add("[NetMon] ERROR: ${e.message}")
                statusTeks = "Error: ${e.message?.take(60)}"
            } finally {
                try { br?.close() } catch (_: Throwable) {}
                try { proc?.destroy() } catch (_: Throwable) {}
            }
            if (berjalan.get()) {
                Thread.sleep(2000) // jeda sebelum reconnect
            }
        }
        aktif = false
        statusTeks = "Berhenti"
    }

    // ----------------------------------------------------------------
    // Parse satu baris netlog
    // Format: ms|pid|op|fd|tujuan|panjang|tag|hex|ascii
    // ----------------------------------------------------------------
    private fun prosessBaris(raw: String) {
        jumlahBaris++
        // Tampilkan ke AppLog dengan prefix [NET]
        AppLog.add("[NET] $raw")

        val parts = raw.split("|")
        if (parts.size < 9) return

        try {
            val ms     = parts[0].trim().toLongOrNull() ?: return
            val pid    = parts[1].trim().toIntOrNull() ?: 0
            val op     = parts[2].trim()
            val fd     = parts[3].trim().toIntOrNull() ?: 0
            val tujuan = parts[4].trim()
            val panjang = parts[5].trim().toIntOrNull() ?: 0
            val tag    = parts[6].trim().toIntOrNull() ?: 0
            val hex    = parts[7].trim()
            val ascii  = parts[8].trim()

            val port = tujuan.substringAfterLast(":").toIntOrNull() ?: 0
            val keGame = port == PORT_GAME && (op == "SEND" || op == "RECV")

            val b = BarisLog(ms, pid, op, fd, tujuan, panjang, tag, hex, ascii, keGame)
            onBaris?.invoke(b)

            // Teruskan ke PakatKirim untuk analisis
            PakatKirim.prosessBaris(b)

        } catch (_: Throwable) {}
    }
}
