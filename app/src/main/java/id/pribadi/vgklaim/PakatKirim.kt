package id.pribadi.vgklaim

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * PakatKirim v3 — sinyal tangkap paket MLBB via VPN TUN.
 *
 * Perbaikan dari v2:
 *   - Opcode parsing: setiap paket MLBB [totalLen:4B][opcode:4B][body] di-parse dan
 *     dicatat opcode-nya (hex) di file capture supaya gampang difilter
 *   - Packet boundary: TCP chunk bisa mengandung beberapa paket MLBB sekaligus
 *     (atau satu paket terpecah di dua chunk). Buffer per-arah menangani ini
 *   - Tail capture: reset() tidak langsung mematikan tangkap tapi memberi grace
 *     period 800ms supaya response server yang masih in-flight tetap tercatat
 *   - Marker: event marker ("TAP:xxx", "WAIT:xxx") bisa ditulis ke file capture
 *     dari Engine/BbcEngine untuk menandai titik aksi UI
 *   - Session info: IP+port server dicatat di header file capture
 *   - Packet counter per arah untuk referensi mudah
 */
object PakatKirim {

    @Volatile var siapTangkap = false
        private set
    @Volatile var labelAktif = ""
        private set

    private val lock = Any()
    private var captureUri: Uri? = null
    private var captureName: String = ""
    private val tsFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    // Tail capture: waktu reset() dipanggil — tangkap tetap jalan sampai graceMs habis
    @Volatile private var resetAt = 0L
    private const val GRACE_MS = 800L

    // Packet counter per arah (reset tiap file baru)
    private var cntCS = 0
    private var cntSC = 0

    // Buffer reassembly per arah — MLBB packet bisa terpotong TCP boundary
    private val bufCS = java.io.ByteArrayOutputStream(8192)
    private val bufSC = java.io.ByteArrayOutputStream(8192)

    // Timestamp awal capture (untuk relative timestamps di file)
    private var t0 = 0L

    private fun log(m: String) = AppLog.add("[PakatKirim] $m")

    // ----------------------------------------------------------------
    // Aktifkan mode tangkap
    // ----------------------------------------------------------------
    fun aktifkanTangkap(label: String) {
        labelAktif = label
        resetAt = 0L
        synchronized(lock) {
            if (captureUri == null) {
                try {
                    val stempel = tsFmt.format(Date())
                    val safeLbl = label.replace(" ", "_").replace("/", "-")
                    val name = "mlbb_capture_${safeLbl}_$stempel.txt"
                    val ctx = Engine.app
                    if (ctx != null) {
                        val cv = ContentValues()
                        cv.put(MediaStore.Downloads.DISPLAY_NAME, name)
                        cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        cv.put(MediaStore.Downloads.RELATIVE_PATH, "Download/VGKlaim")
                        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        if (uri != null) {
                            ctx.contentResolver.openOutputStream(uri, "w")?.use {
                                it.write(("# MLBB Packet Capture v3 — VPN TUN\n" +
                                    "# Label: $label\n" +
                                    "# Waktu: $stempel\n" +
                                    "# Format: [ARAH][#seq] +SIZE ts=+RELATIVEms op=OPCODE: hex\n" +
                                    "# Keterangan: op=XXXXXXXX (8 hex digit, big-endian 4 byte opcode MLBB)\n" +
                                    "#             op=frag (chunk lanjutan dari paket sebelumnya)\n" +
                                    "#             op=raw (chunk terlalu kecil untuk di-parse / bukan format MLBB)\n" +
                                    "# Marker: EVENT marker dari Engine/BbcEngine menandai aksi UI\n\n").toByteArray())
                            }
                            captureUri = uri
                            captureName = name
                            cntCS = 0
                            cntSC = 0
                            bufCS.reset()
                            bufSC.reset()
                            t0 = System.currentTimeMillis()
                            log("📁 File capture: Download/VGKlaim/$name")
                        } else {
                            log("⚠️ Gagal buat file capture (insert MediaStore null)")
                        }
                    }
                } catch (e: Throwable) {
                    log("⚠️ Gagal buat file capture: ${e.message}")
                }
            }
        }
        siapTangkap = true
        log("📡 Tangkap aktif — $label")
    }

    // ----------------------------------------------------------------
    // Cek apakah masih boleh capture (termasuk grace period)
    // ----------------------------------------------------------------
    private fun isCapturing(): Boolean {
        if (siapTangkap) return true
        val r = resetAt
        if (r > 0 && System.currentTimeMillis() - r < GRACE_MS) return true
        return false
    }

    // ----------------------------------------------------------------
    // Dipanggil MlbbTcpSession untuk setiap chunk data
    // ----------------------------------------------------------------
    fun logCapture(dir: String, data: ByteArray) {
        if (!isCapturing()) return
        val ts = System.currentTimeMillis()
        val relMs = ts - t0

        // Parse MLBB packet boundaries dan opcode
        val packets = parsePackets(dir, data)

        // AppLog: ringkas
        val opcodes = packets.joinToString(",") { it.opcodeStr }
        AppLog.add("[VPN][$dir][${labelAktif}] +${data.size}B ($opcodes)")

        // File capture: satu baris per MLBB packet (bukan per TCP chunk)
        synchronized(lock) {
            try {
                val uri = captureUri ?: return
                val ctx = Engine.app ?: return
                ctx.contentResolver.openOutputStream(uri, "wa")?.use { out ->
                    for (pkt in packets) {
                        val seq = if (dir == "C→S") ++cntCS else ++cntSC
                        val hex = pkt.raw.joinToString(" ") { "%02x".format(it) }
                        out.write("[$dir][#$seq] +${pkt.raw.size}B ts=+${relMs}ms op=${pkt.opcodeStr}: $hex\n".toByteArray())
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    // ----------------------------------------------------------------
    // Parse MLBB packet boundaries dari TCP chunk
    // Format MLBB: [totalLen:4B BE][opcode:4B BE][body...]
    // Satu TCP chunk bisa mengandung beberapa paket, atau satu paket
    // terpecah di beberapa chunk
    // ----------------------------------------------------------------
    private data class ParsedPkt(val raw: ByteArray, val opcodeStr: String)

    private fun parsePackets(dir: String, data: ByteArray): List<ParsedPkt> {
        val result = ArrayList<ParsedPkt>()
        val buf = if (dir == "C→S") bufCS else bufSC

        // Tambah data baru ke buffer
        buf.write(data)
        val all = buf.toByteArray()
        var pos = 0

        while (pos < all.size) {
            // Butuh minimal 8 byte untuk header (4 len + 4 opcode)
            if (all.size - pos < 8) {
                // Sisa: simpan di buffer untuk chunk berikutnya
                break
            }
            val pktLen = readInt32(all, pos)
            // Sanity check: pktLen harus wajar (8..65536)
            if (pktLen < 8 || pktLen > 65536) {
                // Bukan format MLBB atau data corrupt — flush sisa sebagai raw
                result.add(ParsedPkt(all.copyOfRange(pos, all.size), "raw"))
                pos = all.size
                break
            }
            if (pos + pktLen > all.size) {
                // Paket belum lengkap — simpan di buffer untuk chunk berikutnya
                break
            }
            // Paket lengkap
            val opcode = readInt32(all, pos + 4)
            val opcodeHex = "%08x".format(opcode)
            result.add(ParsedPkt(all.copyOfRange(pos, pos + pktLen), opcodeHex))
            pos += pktLen
        }

        // Simpan sisa yang belum lengkap ke buffer
        buf.reset()
        if (pos < all.size) {
            buf.write(all, pos, all.size - pos)
        }

        // Kalau nggak ada paket ter-parse sama sekali (data terlalu kecil), flush sebagai raw
        if (result.isEmpty() && data.isNotEmpty()) {
            result.add(ParsedPkt(data, "raw"))
        }

        return result
    }

    private fun readInt32(b: ByteArray, off: Int) =
        (b[off].toInt() and 0xFF shl 24) or (b[off+1].toInt() and 0xFF shl 16) or
        (b[off+2].toInt() and 0xFF shl 8) or (b[off+3].toInt() and 0xFF)

    // ----------------------------------------------------------------
    // Event marker — tulis ke file capture dari Engine/BbcEngine
    // Contoh: PakatKirim.marker("TAP:Konfirmasi")
    //         PakatKirim.marker("WAIT:lobby")
    // ----------------------------------------------------------------
    fun marker(event: String) {
        if (!isCapturing()) return
        val relMs = System.currentTimeMillis() - t0
        synchronized(lock) {
            try {
                val uri = captureUri ?: return
                val ctx = Engine.app ?: return
                ctx.contentResolver.openOutputStream(uri, "wa")?.use {
                    it.write("[EVENT] ts=+${relMs}ms $event\n".toByteArray())
                }
            } catch (_: Throwable) {}
        }
    }

    // ----------------------------------------------------------------
    // Catat info koneksi server di file capture
    // ----------------------------------------------------------------
    fun logServerInfo(serverIp: String, serverPort: Int) {
        if (!isCapturing()) return
        synchronized(lock) {
            try {
                val uri = captureUri ?: return
                val ctx = Engine.app ?: return
                ctx.contentResolver.openOutputStream(uri, "wa")?.use {
                    it.write("# Server: $serverIp:$serverPort\n".toByteArray())
                }
            } catch (_: Throwable) {}
        }
    }

    // ----------------------------------------------------------------
    // Reset — grace period 800ms supaya response in-flight tetap tercatat
    // ----------------------------------------------------------------
    fun reset() {
        if (siapTangkap) {
            siapTangkap = false
            resetAt = System.currentTimeMillis()
            // Flush buffer sisa (incomplete packets)
            synchronized(lock) {
                flushBuf("C→S", bufCS)
                flushBuf("S→C", bufSC)
            }
        } else {
            resetAt = 0L
        }
        labelAktif = ""
        synchronized(lock) {
            // Jangan null-kan captureUri selama grace period — logCapture masih butuh
            if (resetAt == 0L) {
                captureUri = null
                captureName = ""
            } else {
                // Schedule null setelah grace
                val uri = captureUri
                if (uri != null) {
                    Thread {
                        Thread.sleep(GRACE_MS + 50)
                        synchronized(lock) {
                            if (!siapTangkap) {
                                captureUri = null
                                captureName = ""
                            }
                        }
                    }.apply { isDaemon = true; start() }
                }
            }
        }
        log("State di-reset (grace ${GRACE_MS}ms)")
    }

    // Flush sisa buffer yang belum jadi paket lengkap
    private fun flushBuf(dir: String, buf: java.io.ByteArrayOutputStream) {
        if (buf.size() == 0) return
        val leftover = buf.toByteArray()
        buf.reset()
        try {
            val uri = captureUri ?: return
            val ctx = Engine.app ?: return
            val relMs = System.currentTimeMillis() - t0
            val hex = leftover.joinToString(" ") { "%02x".format(it) }
            val seq = if (dir == "C→S") ++cntCS else ++cntSC
            ctx.contentResolver.openOutputStream(uri, "wa")?.use {
                it.write("[$dir][#$seq] +${leftover.size}B ts=+${relMs}ms op=flush: $hex\n".toByteArray())
            }
        } catch (_: Throwable) {}
    }

    // ----------------------------------------------------------------
    // Nama file capture aktif (kosong jika belum ada)
    // ----------------------------------------------------------------
    fun captureFilePath(): String? = synchronized(lock) { if (captureName.isEmpty()) null else "Download/VGKlaim/$captureName" }
}
