package id.pribadi.vgklaim

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.provider.MediaStore
import java.text.Normalizer

// Proses Kirim BBC. Memakai mesin layar milik Engine (baca layar, ketuk, pindah server).
// Per server pengirim: (klaim dulu) -> cek diamond di lobby -> Top Up 500 Diamond -> cari akun penerima lewat ID
// -> Live Stream -> Tonton -> hadiah -> Yacht 1000 diamond -> kembali ke lobby -> server berikutnya.
object BbcEngine {

    // Server dilewati (bukan kesalahan): koin kurang atau level server belum cukup
    private class Skip(val why: String, val used: Boolean = false) : RuntimeException(why)

    @Volatile private var lastSkipUsed = false

    // Vanguard Coin minimal untuk membeli 500 Diamond di menu Top Up
    private const val VG_MIN = 500
    private var curName: String? = null

    private const val UNIT = 1000

    @Volatile private var finished = false
    @Volatile private var exhausted = false
    private var lastTarget = 0
    private val levelWarned = HashSet<String>()
    private var startLogged = false

    // Dibaca saat lobby baru terdeteksi (selagi menunggu popup): bar atas masih menampilkan diamond
    @Volatile private var seenLevel: Int? = null
    @Volatile private var seenDiamonds = -1

    // Verifikasi usia (Youth Care) di Kirim BBC: hanya di server pertama proses ini, dan sekali per akun (catatan di Prefs)
    @Volatile private var ageChecked = false
    @Volatile private var curFirstOfRun = false

    // ---------- jalan pintas ke Engine ----------

    private fun log(m: String) = Engine.log(m)
    private fun now(): Long = Engine.now()
    private fun sleepMs(ms: Long) = Engine.sleepMs(ms)
    private fun cap(r: Engine.Reg? = null): Scr = Engine.cap(r)
    private fun tapXY(x: Float, y: Float, why: String) = quickTap(x, y, why)
    private fun tapLine(l: Line, why: String) = quickTap(l.cx, l.cy, why)

    // Ketukan satu kali, langsung, tanpa jeda antar langkah dan tanpa diulang
    private fun quickTap(x: Float, y: Float, why: String) {
        Engine.alive()
        log("Ketuk: " + why + " @" + x.toInt() + "," + y.toInt())
        val svc = ClaimService.inst ?: throw Engine.Stop("Layanan Aksesibilitas tidak aktif")
        if (!svc.tap(x, y)) log("KETUKAN GAGAL (" + why + "): " + svc.lastGestureFail)
    }

    // Tekan Back lalu tunggu sampai isi layar berubah (maksimal 2 detik)
    private fun backAndWait(prevAll: String) {
        Engine.back()
        val t0 = now()
        while (now() - t0 < 2000) {
            Engine.alive()
            if (cap().all != prevAll) return
            sleepMs(40)
        }
    }

    private fun waitFor(maxMs: Long, pred: (Scr) -> Boolean): Scr? {
        val t0 = now()
        while (now() - t0 < maxMs) {
            Engine.alive()
            val s = cap()
            if (pred(s)) {
                log("    cocok di baca #" + Engine.readNo + ", " + (now() - t0) + " ms sejak mulai tunggu")
                return s
            }
            sleepMs(50)
        }
        return null
    }

    // ---------- data pesanan ----------

    fun validate(): String? {
        val id = Prefs.bbcId.trim()
        if (id.isEmpty() || !id.all { it.isDigit() }) return "Isi ID penerima dulu (angka)"
        val a = Prefs.bbcAmount
        if (a <= 0 || a % UNIT != 0) return "Isi Jumlah BBC dalam ribuan (mis. 20 untuk 20.000 BBC)"
        if (Prefs.bbcMatchNick && Prefs.bbcNick.trim().isEmpty()) return "Isi nick dulu, atau matikan Cocokkan nick"
        return null
    }

    fun bannerText(stopped: Boolean): String {
        if (finished) return "Selesai, " + Prefs.fmt(lastTarget) + " BBC terkirim"
        val s = Prefs.bbcPendSent
        val t = Prefs.bbcPendTarget
        if (exhausted) return "Server akun ini habis: terkirim " + Prefs.fmt(s) + " dari " + Prefs.fmt(t) + " BBC. Ganti akun lalu lanjutkan"
        return "Berhenti: terkirim " + Prefs.fmt(s) + " dari " + Prefs.fmt(t) + " BBC"
    }

    private fun setupOrder(): Boolean {
        val id = Prefs.bbcId.trim()
        val amt = Prefs.bbcAmount
        if (Prefs.bbcPendId == id && Prefs.bbcPendTarget > 0) {
            if (Prefs.bbcPendSent >= amt) {
                log("Pesanan ke ID " + id + " sudah terkirim " + Prefs.fmt(Prefs.bbcPendSent) + " BBC. Tidak ada yang dikirim")
                Prefs.bbcClearPending()
                return false
            }
            Prefs.bbcPendTarget = amt
            log("Melanjutkan pesanan ke ID " + id + ": terkirim " + Prefs.fmt(Prefs.bbcPendSent) + " dari " + Prefs.fmt(amt) + " BBC")
        } else {
            Prefs.bbcPendId = id
            Prefs.bbcPendTarget = amt
            Prefs.bbcPendSent = 0
            Prefs.bbcOrderKey = "o" + now()
            log("Pesanan baru ke ID " + id + ": 0 dari " + Prefs.fmt(amt) + " BBC")
        }
        lastTarget = amt
        return true
    }

    // ---------- level server (hanya dibaca saat memilih server berikutnya) ----------

    private fun rowLevel(s: Scr, row: Line): Int? {
        val band = s.lines.filter { Math.abs(it.cy - row.cy) < s.h * 0.035f }
        val right = band.maxByOrNull { it.r.right } ?: return null
        val tok = right.text.trim().split(Regex("\\s+")).lastOrNull() ?: return null
        val digits = tok.filter { it.isDigit() }
        if (digits.isEmpty() || digits.length > 3) return null
        return digits.toIntOrNull()
    }

    // Server bernomor di bawah "Mulai dari server" dianggap sudah terpakai dan tidak dikunjungi
    fun belowStart(name: String): Boolean {
        val st = Prefs.bbcStartFrom
        if (st <= 0) return false
        val v = name.filter { it.isDigit() }.toIntOrNull() ?: return false
        if (v >= st) return false
        if (!startLogged) {
            startLogged = true
            log("Server bernomor di bawah " + st + " dilewati (Mulai dari server)")
        }
        return true
    }

    fun levelOk(name: String, s: Scr, row: Line): Boolean {
        val min = Prefs.bbcMinLevel
        val lv = rowLevel(s, row)
        if (lv == null) {
            if (levelWarned.add(name)) log("Level server " + name + " tidak terbaca, dianggap memenuhi")
            return true
        }
        if (lv < min) {
            log("Server " + name + " dilewati: level " + lv + " (minimal " + min + ")")
            return false
        }
        return true
    }

    // Dipanggil Engine begitu lobby terdeteksi, sebelum popup ditutup. Level dan diamond dibaca di waktu tunggu ini
    fun onLobbyDetected() {
        try {
            seenLevel = lobbyLevel()
            seenDiamonds = lobbyDiamonds()
            log("Dibaca saat lobby muncul: level " + (seenLevel ?: "?") + ", diamond " + (if (seenDiamonds < 0) "?" else seenDiamonds.toString()))
        } catch (e: Engine.Stop) {
            throw e
        } catch (_: Throwable) {
            seenLevel = null
            seenDiamonds = -1
        }
        // Inject 3 klaim reward via TCP segera setelah lobby terdeteksi.
        // Fire-and-forget: server validasi eligibility, UI automation tetap jalan paralel.
        // Hanya di mode 0 (VG Klaim). Mode 1 (BBC Kirim) tidak perlu klaim di sini.
        if (Engine.mode == 0) VpnInjectorManager.injectKlaimAll()
    }

    // Level server yang sedang dimainkan: angka kecil di bawah nama pemain di pojok kiri atas lobby
    private fun lobbyLevel(): Int? {
        val s = cap(Engine.Reg(0.0f, 0.0f, 0.30f, 0.14f))
        val l = s.lines.firstOrNull {
            it.norm.isNotEmpty() && it.norm.length <= 3 && it.norm.all { c -> c.isDigit() } &&
                it.cx > s.w * 0.05f && it.cx < s.w * 0.17f && it.cy > s.h * 0.05f && it.cy < s.h * 0.11f
        } ?: return null
        return l.norm.toIntOrNull()
    }

    // ---------- alur utama ----------

    // Kalau berhenti karena masalah (bukan karena tombol Berhenti), simpan screenshot layar saat itu
    fun main() {
        try {
            run()
        } catch (e: Engine.Stop) {
            val m = e.message ?: ""
            if (m != "Dihentikan") captureProblem(m)
            throw e
        }
    }

    // Waktu terakhir masalah.png bergambar kotak area disimpan (supaya tidak ditimpa tangkapan polos)
    private var problemShotAt = 0L

    fun captureProblem(msg: String) {
        if (problemShotAt > 0L && now() - problemShotAt < 5000L) return
        try {
            val s = cap()
            if (saveShot(s.bmp, "masalah.png")) log("Screenshot masalah.png disimpan (Pictures/VGKlaim). Masalah: " + msg)
        } catch (_: Throwable) {
        }
    }

    private fun run() {
        val ctx = Engine.app ?: throw Engine.Stop("Aplikasi tidak siap")
        Engine.gamePkg = Engine.findGame(ctx) ?: throw Engine.Stop("Game MLBB tidak ditemukan. Pilih game di Pengaturan.")
        Engine.done.clear()
        Engine.skipped.clear()
        Engine.order.clear()
        Engine.cur = null
        Engine.acct = "-"
        Engine.lastClaimed = null
        Engine.firstPending = false
        Engine.total = 0
        Engine.doneCount = 0
        finished = false
        exhausted = false
        ageChecked = false
        curFirstOfRun = false
        levelWarned.clear()
        startLogged = false
        snapKey = ""

        if (!setupOrder()) {
            finished = true
            return
        }

        Engine.status = "Membuka game"
        log("Mulai kirim BBC. Game: " + Engine.gamePkg)
        Engine.launch()
        Engine.sleepS(6.0)
        Engine.awaitLobby(240)
        Engine.settleLobby()

        // ID akun dibaca dari layar Memuat Game (Role). Daftar Karakter TIDAK dibuka di awal: server awal diperkirakan
        // sama dengan server terakhir yang dipakai kirim BBC, dan nama server awal baru dibaca sesudah kiriman pertama.
        Engine.total = Prefs.serverCount
        var needLobby = false
        if (Engine.acct == "-") {
            Engine.status = "Membaca akun dan daftar server"
            log("ID akun tidak terbaca dari layar loading, membaca lewat Daftar Karakter")
            val ls = Engine.openServerList()
            val rc = Engine.readCurrent(ls) ?: throw Engine.Stop("Server awal tidak terbaca di Daftar Karakter")
            Engine.cur = rc
            CatatanLink.flush()
            needLobby = true
            if (Engine.acct == "-") log("Peringatan: ID akun tidak terbaca, server yang dipakai tidak diingat")
        } else {
            val tr = Prefs.bbcTry(Engine.acct)
            val last = Prefs.bbcLast(Engine.acct)
            if (tr == "!") {
                // Kiriman terakhir berhasil tapi proses berhenti sebelum nama servernya tercatat: server awal sudah terpakai
                Engine.status = "Membaca server awal"
                log("Kiriman terakhir belum tercatat, membaca nama server awal")
                val ls = Engine.openServerList()
                val rc = Engine.readCurrent(ls) ?: throw Engine.Stop("Server awal tidak terbaca di Daftar Karakter")
                Engine.cur = rc
                CatatanLink.flush()
                markUsed(rc, true)
                Prefs.bbcClearTry(Engine.acct)
                needLobby = true
            } else if (tr.isNotEmpty() && tr != "?") {
                Engine.cur = tr
                log("Melanjutkan di server " + tr + " (percobaan sebelumnya belum selesai)")
            } else if (tr == "?") {
                log("Melanjutkan di server awal (percobaan sebelumnya belum selesai)")
            } else if (last.isNotEmpty() && Engine.done.contains(last)) {
                Engine.cur = last
                log("Server awal diperkirakan " + last + " (server terakhir yang dipakai kirim BBC), dilewati")
            }
        }
        log("Akun " + Engine.acct + ", server yang sudah dipakai kirim BBC: " + Engine.done.size)

        var guard = 0
        while (true) {
            Engine.alive()
            var cur = Engine.cur
            if (cur != null && (Engine.done.contains(cur) || Engine.skipped.contains(cur))) {
                log("Server " + cur + " sudah dipakai, dilewati")
            } else {
                if (needLobby) {
                    Engine.backToLobby()
                    needLobby = false
                }
                val sent = sendOnServer(cur, guard == 0)
                if (cur == null) {
                    // Nama server awal baru diketahui sekarang
                    val ls = Engine.openServerList()
                    val rc = Engine.readCurrent(ls) ?: throw Engine.Stop("Server awal tidak terbaca di Daftar Karakter")
                    Engine.cur = rc
                    CatatanLink.flush()
                    cur = rc
                    needLobby = true
                    log("Server awal ternyata " + rc)
                    if (sent && Engine.done.contains(rc)) log("Peringatan: server " + rc + " sudah pernah dipakai kirim BBC sebelumnya")
                    if (Engine.acct != "-") Prefs.bbcClearTry(Engine.acct)
                    if (sent || lastSkipUsed) {
                        markUsed(rc, sent)
                    } else {
                        Engine.skipped.add(rc)
                        Engine.refreshCount()
                    }
                }
                if (finished) break
            }
            guard++
            if (guard > 80) throw Engine.Stop("Terlalu banyak server")
            // Semua server akun ini sudah terpakai/dilewati menurut ingatan (sama dengan syarat berhenti di Klaim VG):
            // tidak perlu membuka Daftar Karakter dan menggeser seluruh daftar hanya untuk memastikan
            Engine.refreshCount()
            if (Engine.total > 0 && Engine.doneCount >= Engine.total) {
                exhausted = true
                log("Semua " + Engine.total + " server akun ini sudah terpakai (dari ingatan), Daftar Karakter tidak dibuka. Terkirim " +
                    Prefs.fmt(Prefs.bbcPendSent) + " dari " + Prefs.fmt(Prefs.bbcPendTarget) + " BBC")
                break
            }
            val next = Engine.pickNext()
            if (next == null) {
                exhausted = true
                log("Server di akun ini habis. Terkirim " + Prefs.fmt(Prefs.bbcPendSent) + " dari " + Prefs.fmt(Prefs.bbcPendTarget) + " BBC")
                break
            }
            Engine.switchTo(next)
            Engine.cur = next
            needLobby = false
        }
        Engine.finishAction()
    }

    private fun markUsed(name: String, sent: Boolean = false) {
        Engine.done.add(name)
        if (Engine.acct != "-") {
            Prefs.bbcAddUsed(Engine.acct, name)
            Prefs.bbcSetLast(Engine.acct, name)
        }
        Engine.refreshCount()
        CatatanLink.report(name, null, "Sudah terpakai")
        if (sent) reportOrder(name, false)
    }

    // ---------- catatan pesanan untuk Catatan Cabang ----------
    private var snapKey = ""
    private var snapId = ""
    private var snapTarget = 0
    private var snapSent = 0

    private fun orderKey(): String {
        var k = Prefs.bbcOrderKey
        if (k.isBlank()) {
            k = "o" + now()
            Prefs.bbcOrderKey = k
        }
        return k
    }

    // Selama pesanan berjalan, data diambil dari Prefs. Sesudah selesai (Prefs sudah dibersihkan), dipakai salinan terakhir
    private fun reportOrder(server: String?, done: Boolean) {
        if (Prefs.bbcPendId.isNotBlank()) {
            snapKey = orderKey()
            snapId = Prefs.bbcPendId
            snapTarget = Prefs.bbcPendTarget
            snapSent = Prefs.bbcPendSent
        } else if (snapKey.isBlank()) {
            return
        }
        val sv = if (server != null && Engine.acct != "-") Engine.acct + " · server " + server.removePrefix("s") else null
        CatatanLink.order(snapKey, snapId, Prefs.bbcNick.trim(), snapTarget, snapSent, sv, done)
    }

    // ---------- satu server pengirim ----------

    private fun sendOnServer(name: String?, firstOfRun: Boolean): Boolean {
        val label = name ?: "(server awal)"
        curFirstOfRun = firstOfRun
        curName = name
        lastSkipUsed = false
        Engine.status = "Kirim BBC di " + label
        log("===== SERVER " + label + " (kirim BBC) =====")
        val t0 = now()
        Engine.serverT0 = t0
        if (Engine.acct != "-") Prefs.bbcSetTry(Engine.acct, name ?: "?")
        if (!Prefs.bbcClaimFirst && (seenDiamonds < 0 || (seenDiamonds == 0 && diaGuess))) {
            try {
                val v = confirmLobbyDiamonds()
                log("Diamond lobby dibaca ulang: " + (if (v < 0) "tetap tidak terbaca" else v.toString()))
                seenDiamonds = v
            } catch (e: Engine.Stop) {
                throw e
            } catch (_: Throwable) {
            }
        }
        CatatanLink.report(name, seenLevel, if (seenDiamonds >= UNIT) "1000 dm" else null)
        try {
            // Level dicek di lobby HANYA untuk server pertama di akun ini (server awal). Server berikutnya sudah dicek
            // dari Daftar Karakter saat dipilih, jadi tidak perlu membaca lobby lagi.
            if (firstOfRun) {
                val lv = seenLevel ?: lobbyLevel()
                if (lv == null) {
                    log("Level server awal di lobby tidak terbaca, dilanjutkan")
                } else {
                    log("Level server awal di lobby: " + lv)
                    if (lv < Prefs.bbcMinLevel) throw Skip("level " + lv + " (minimal " + Prefs.bbcMinLevel + ")")
                }
            }
            if (Prefs.bbcClaimFirst) {
                // Klaim dulu aktif: di server pertama akun ini, verifikasi usia (kalau saklarnya aktif) dikerjakan sebelum klaim
                if (!ageChecked) {
                    ageChecked = true
                    Engine.ageVerifyOnce()
                }
                Engine.status = "Klaim di " + label
                Engine.claimEvents()
                Engine.status = "Kirim BBC di " + label
            }
            ensureDiamonds()

            // Titik tangkap #8: Input Target ID BBC
            // Tangkap sinyal saat memasukkan ID target dan mencari akun penerima BBC
            PakatKirim.reset()
            PakatKirim.aktifkanTangkap("Input Target ID BBC")
            openFriendDialog()
            PakatKirim.marker("BUKA:Dialog_Tambah_Teman")
            typeId(Prefs.bbcId.trim())
            PakatKirim.marker("ISI:ID_Target_" + Prefs.bbcId.trim())
            // Tunggu dialog kembali (tombol Cari ID terlihat), catat daftar saran saat itu, lalu langsung ketuk
            val dlg = waitFor(6000) { sc -> sc.lines.any { it.norm.contains("cariid") } } ?: throw Engine.Stop("Dialog Cari ID tidak kembali sesudah mengisi ID")
            val cari = dlg.lines.first { it.norm.contains("cariid") }
            val before = firstRowSig(dlg)
            PakatKirim.marker("TAP:Cari_ID")
            quickTap(cari.cx, cari.cy, "Cari ID")
            val card = searchAndOpen(before, cari)
            PakatKirim.marker("BUKA:Profil_Target")
            openProfileFull(card)
            val first = Prefs.bbcPendSent == 0
            openLiveStream(if (first) "before.png" else null, true)
            PakatKirim.reset() // Reset sebelum sendYacht() yang punya capture point #7 sendiri

            // Vektor B: set receiver ID sebelum sendYacht() mengirim packet op=70009b5e
            // InjectionEngine akan swap Receiver ID di packet gift final send ke target ID ini
            val injectTarget = Prefs.bbcId.trim()
            if (injectTarget.length == 10 && injectTarget.all { it.isDigit() }) {
                InjectionEngine.targetReceiverId = injectTarget
                InjectionEngine.onInjected = { original, replaced ->
                    AppLog.add("[INJ] ✅ Receiver swap: $original → $replaced (packet dikirim ke server)")
                    // Reset SETELAH inject berhasil — bukan sebelum, karena 9b5e
                    // tiba di TUN setelah sendYacht() return (async VPN thread)
                    InjectionEngine.reset()
                }
                InjectionEngine.onSkipped = { reason ->
                    AppLog.add("[INJ] ⚠️ Skip inject: $reason")
                }
                AppLog.add("[INJ] Target receiver set: $injectTarget — siap intercept 9b5e")
            } else {
                AppLog.add("[INJ] ⚠️ bbcId tidak valid untuk inject ('$injectTarget') — inject dilewati")
                // Inject tidak aktif, reset langsung
                InjectionEngine.reset()
            }

            sendYacht()

            // Jangan reset di sini — kalau inject aktif, reset sudah dijadwalkan
            // di onInjected callback. Kalau inject tidak aktif, sudah di-reset di atas.
            val sentNow = Prefs.bbcPendSent + UNIT
            Prefs.bbcPendSent = sentNow
            // Catat segera supaya tidak hilang kalau proses berhenti sesudah ini
            if (name != null) {
                markUsed(name, true)
                if (Engine.acct != "-") Prefs.bbcClearTry(Engine.acct)
            } else if (Engine.acct != "-") {
                Prefs.bbcSetTry(Engine.acct, "!")
            }
            log("Kiriman berhasil di " + label + ": terkirim " + Prefs.fmt(sentNow) + " dari " + Prefs.fmt(Prefs.bbcPendTarget) + " BBC (" + ((now() - t0) / 1000) + " dtk)")
            // kembali ke profil
            Engine.back()
            if (sentNow >= Prefs.bbcPendTarget) {
                // Hanya pengiriman terakhir yang butuh halaman Zona Pribadi (untuk foto after); yang lain langsung ke lobi
                waitFor(4000) { isZonaPribadi(it) }
                openLiveStream("after.png", false)
                lastTarget = Prefs.bbcPendTarget
                reportOrder(null, true)
                Prefs.bbcClearPending()
                finished = true
                log("SELESAI. Pesanan " + Prefs.fmt(lastTarget) + " BBC terkirim ke ID " + Prefs.bbcId.trim())
            }
            toLobby()
            seenLevel = null
            seenDiamonds = -1
            return true
        } catch (e: Skip) {
            log("Server " + label + " dilewati: " + e.why)
            lastSkipUsed = e.used
            if (Engine.acct != "-" && name != null) Prefs.bbcClearTry(Engine.acct)
            if (name != null) {
                if (e.used) {
                    markUsed(name)
                } else {
                    Engine.skipped.add(name)
                    Engine.refreshCount()
                }
            }
            toLobby()
            seenLevel = null
            seenDiamonds = -1
            return false
        }
    }

    private var lastTonton: Pair<Float, Float>? = null

    // Ketuk lalu tunggu layar tujuan. Kalau belum muncul dalam 1 detik, baca ulang dan ketuk SATU kali lagi, lalu tunggu lebih lama
    // Halaman Zona Pribadi dikenali dari judulnya, ATAU dari dua tulisan menu kiri yang pasti terlihat: Profil dan Album.
    // Judul bisa tertimpa banner kustom milik pemain, tapi menu kiri tidak
    private fun isZonaPribadi(s: Scr): Boolean {
        if (s.has("zonapribadi")) return true
        val left = s.lines.filter { it.cx < s.w * 0.20f && it.cy < s.h * 0.5f }
        return left.any { it.norm.startsWith("profil") } && left.any { it.norm.contains("album") }
    }

    private fun tapRetry(x: Float, y: Float, why: String, ready: (Scr) -> Boolean, waitMs: Long, failMsg: String): Scr {
        quickTap(x, y, why)
        val r = waitFor(1000) { ready(it) }
        if (r != null) return r
        val c = cap()
        if (ready(c)) return c
        log("Belum terbuka setelah 1 detik, mengetuk sekali lagi: " + why)
        quickTap(x, y, why + " (ulang)")
        return waitFor(waitMs) { ready(it) } ?: throw Engine.Stop(failMsg)
    }

    // Tangani popup di lobby sampai layar bersih (popup biasa, popup gelap tanpa tombol, Mastery Code, dialog Keluar, dan lainnya)
    private fun clearLobbyPopups(): Scr {
        for (i in 0 until 10) {
            Engine.alive()
            val s = cap()
            if (Engine.popups(s)) continue
            if (Engine.darkPopupX(s)) continue
            return s
        }
        return cap()
    }

    // Ketuk sebuah titik di lobby setelah layar dipastikan bebas popup. Kalau layar tujuan tidak terbuka, periksa popup:
    // ada popup berarti ketukan tadi terhalang, popup ditangani lalu ketuk lagi; tidak ada popup berarti berhenti dengan sebab jelas
    private fun openFromLobby(fx: Float, fy: Float, why: String, ready: (Scr) -> Boolean, failMsg: String, known: Scr? = null): Scr {
        for (attempt in 0 until 3) {
            val lob = if (known != null) known else clearLobbyPopups()
            val x = lob.w * fx
            val y = lob.h * fy
            quickTap(x, y, why)
            val r1 = waitFor(1000) { ready(it) }
            if (r1 != null) return r1
            val s0 = cap()
            if (ready(s0)) return s0
            // Belum terbuka: kalau ada popup, tangani dulu lalu ketuk lagi
            if (Engine.popups(s0) || Engine.darkPopupX(s0) || s0.has("bintangkeberuntungan", "penawarankhusus")) {
                log("Ketukan terhalang popup, popup ditangani lalu mengetuk lagi")
                clearLobbyPopups()
                continue
            }
            log("Belum terbuka setelah 1 detik, mengetuk sekali lagi: " + why)
            quickTap(x, y, why + " (ulang)")
            val r2 = waitFor(5000) { ready(it) }
            if (r2 != null) return r2
            val s1 = cap()
            if (!(Engine.popups(s1) || Engine.darkPopupX(s1) || s1.has("bintangkeberuntungan", "penawarankhusus"))) throw Engine.Stop(failMsg)
            log("Ketukan terhalang popup, popup ditangani lalu mengetuk lagi")
            clearLobbyPopups()
        }
        throw Engine.Stop(failMsg)
    }

    // ---------- diamond ----------

    // Ikon di kiri sebuah angka: biru = diamond, emas = Vanguard Coin
    private fun blueIconLeftOf(s: Scr, l: Line): Boolean {
        val ix = (l.r.left - s.w * 0.014f).toInt()
        var rr = 0
        var bb = 0
        var n = 0
        for (dy in intArrayOf(-6, 0, 6)) {
            for (dx in intArrayOf(-6, 0, 6)) {
                val x = ix + dx
                val y = l.cy.toInt() + dy
                if (x < 0 || y < 0 || x >= s.bmp.width || y >= s.bmp.height) continue
                val c = s.bmp.getPixel(x, y)
                rr += (c shr 16) and 255
                bb += c and 255
                n++
            }
        }
        if (n == 0) return false
        return (bb - rr) / n > 20
    }

    // Slot kedua bar atas lobby (angka di x sekitar 0,67) berganti ikon: biru = diamond, bintang emas = Vanguard Coin.
    // Koin emas di slot pertama (x sekitar 0,60) adalah Battle Points dan tidak pernah dibaca.
    // Angka dibaca sebagai diamond HANYA kalau ikon di kirinya biru. Bintang atau ikon tidak jelas = diamond tidak diketahui (-1).
    // true kalau hasil lobbyDiamonds terakhir (0) hanya tebakan dari area angka yang kosong, bukan angka yang terbaca
    @Volatile private var diaGuess = false

    private fun lobbyDiamonds(): Int {
        diaGuess = false
        val s = cap(Engine.R_TOP)
        val nums = s.lines.filter {
            it.norm.isNotEmpty() && it.norm.length <= 6 && it.norm.all { c -> c.isDigit() } &&
                it.cx > s.w * 0.655f && it.cx < s.w * 0.74f
        }
        val l = nums.maxByOrNull { it.cx }
        if (l != null) {
            val ic = slot2Icon(s, l)
            if (ic == 2) {
                log("Slot kedua lobby menampilkan bintang (Vanguard Coin), diamond tidak terlihat")
                return -1
            }
            if (ic == 0 && !blueIconLeftOf(s, l)) {
                log("Ikon di kiri angka slot kedua tidak dikenali sebagai diamond, tidak dipakai")
                return -1
            }
            return l.norm.toIntOrNull() ?: -1
        }
        // Tidak ada angka: dianggap diamond 0 hanya kalau ikon diamond biru terlihat di area itu
        val blue = blueCount(s)
        if (blue >= 20) {
            log("Diamond lobby: area angka kosong atau huruf O (titik biru ikon=" + blue + "), dianggap 0")
            diaGuess = true
            return 0
        }
        log("Diamond lobby tidak terbaca (area angka kosong, titik biru ikon=" + blue + ")")
        return -1
    }

    // 1 = diamond (biru), 2 = bintang Vanguard Coin (emas), 0 = tidak jelas. Dilihat di kiri angka slot kedua
    private fun slot2Icon(s: Scr, l: Line, quiet: Boolean = false): Int =
        iconKind(s, (l.r.left - s.w * 0.045f).toInt(), (l.r.left - s.w * 0.005f).toInt(),
            (l.cy - s.h * 0.035f).toInt(), (l.cy + s.h * 0.035f).toInt(), quiet)

    // Jumlah titik biru dan emas pada pembacaan ikon terakhir (untuk log kalibrasi)
    private var iconBlue = 0
    private var iconGold = 0

    // Ikon slot kedua di LOBI dilihat di wilayah yang mengikuti letak angka tapi dilebarkan ke kanan: dari 4,5% di kiri
    // sampai 2,5% di kanan sisi kiri kotak angka. Letak bintang bergeser antar HP (di Realme bintang berada di kiri angka,
    // di iQOO kotak angka bisa ikut memuat bintang), dan wilayah selebar ini memuat bintang di kedua keadaan.
    // Angka putih yang ikut terhitung hanya menambah titik biru; bintang tetap dikenali dari titik emasnya
    private fun lobbyIcon(s: Scr, l: Line): Int =
        iconKind(s, (l.r.left - s.w * 0.045f).toInt(), (l.r.left + s.w * 0.025f).toInt(),
            (l.cy - s.h * 0.035f).toInt(), (l.cy + s.h * 0.035f).toInt(), true)

    private fun iconKind(s: Scr, x0: Int, x1: Int, y0: Int, y1: Int, quiet: Boolean): Int {
        var blue = 0
        var gold = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                if (x >= 0 && y >= 0 && x < s.bmp.width && y < s.bmp.height) {
                    val c = s.bmp.getPixel(x, y)
                    val r = (c shr 16) and 255
                    val g = (c shr 8) and 255
                    val b = c and 255
                    if (b > 140 && b - r > 50) blue++
                    else if (r > 170 && g > 120 && b < 100 && r - b > 100) gold++
                }
                x += 3
            }
            y += 3
        }
        iconBlue = blue
        iconGold = gold
        if (!quiet) log("Ikon slot kedua: biru=" + blue + " emas=" + gold)
        // Latar bar atas kebiruan, jadi titik biru selalu banyak (sekitar 290 saat ikon bintang, 360 saat diamond).
        // Pembeda yang sebenarnya adalah emas: bintang punya titik emas (sekitar 40 sampai 50), diamond tidak (0)
        return when {
            gold >= 20 -> 2
            blue >= 15 && gold < 10 -> 1
            else -> 0
        }
    }

    // Jumlah titik biru di sekitar ikon diamond (x 0,625-0,675 lebar, y 0,015-0,10 tinggi)
    private fun blueCount(s: Scr): Int {
        val x0 = (s.bmp.width * 0.625f).toInt()
        val x1 = (s.bmp.width * 0.675f).toInt()
        val y0 = (s.bmp.height * 0.015f).toInt()
        val y1 = (s.bmp.height * 0.10f).toInt()
        var n = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                if (x >= 0 && y >= 0 && x < s.bmp.width && y < s.bmp.height) {
                    val c = s.bmp.getPixel(x, y)
                    val r = (c shr 16) and 255
                    val b = c and 255
                    if (b > 140 && b - r > 50) n++
                }
                x += 3
            }
            y += 3
        }
        return n
    }

    // Pembacaan diamond saat lobby baru muncul sering salah: bar atas belum tergambar penuh (ikon belum ada, angka kosong), atau popup
    // berikutnya (Hero Guide) mulai menutupi lobi (titik biru ikon ratusan). Akibatnya diamond 1000 terbaca "tidak terbaca" atau 0,
    // lalu bot membuka Top Up dan server dianggap sudah terpakai. Di sini lobi dibersihkan dari popup, lalu bar dibaca ulang
    // (maks 4 dtk). Angka yang terbaca jelas langsung diterima; tebakan 0 harus muncul 2 kali berturut-turut. -1 = tetap tidak terbaca
    private fun confirmLobbyDiamonds(): Int {
        val t0 = now()
        var guessPrev = false
        while (now() - t0 < 4000L) {
            Engine.alive()
            val sc = cap()
            if (Engine.popups(sc)) {
                guessPrev = false
                continue
            }
            val v = lobbyDiamonds()
            if (v < 0) {
                guessPrev = false
                sleepMs(200)
                continue
            }
            if (!diaGuess || guessPrev) return v
            guessPrev = true
            sleepMs(200)
        }
        return -1
    }

    internal fun seenLevelValue(): Int? = seenLevel
    internal fun seenDiamondsValue(): Int = seenDiamonds

    // Diamond di bar atas halaman Event (Hadiah): angka di slot ketiga (x sekitar 0,88), dihitung HANYA kalau ikon di kirinya biru.
    // Dipakai Klaim VG saat diamond di lobby tidak terbaca (slot lobby menampilkan bintang). -1 = tidak terbaca atau ikon bukan diamond
    internal fun eventDiamonds(): Int {
        return try {
            var v = -1
            for (attempt in 0 until 2) {
                val s = cap(Engine.R_TOP)
                val l = s.lines.filter {
                    it.norm.isNotEmpty() && it.norm.length <= 6 && it.norm.all { c -> c.isDigit() } &&
                        it.cx > s.w * 0.84f && it.cx < s.w * 0.94f
                }.maxByOrNull { it.cx }
                if (l != null && slot2Icon(s, l) == 1) {
                    v = l.norm.toIntOrNull() ?: -1
                    break
                }
                if (attempt == 0) sleepMs(400)
            }
            log("Diamond di halaman Event: " + (if (v < 0) "tidak terbaca" else v.toString()))
            v
        } catch (e: Engine.Stop) {
            throw e
        } catch (_: Throwable) {
            -1
        }
    }

    // Jumlah Vanguard Coin: angka di slot kedua bar atas lobby, HANYA kalau ikon di kirinya bintang emas.
    // Koin emas di slot pertama adalah Battle Points dan tidak dibaca.
    // Setelah kembali dari halaman Event, ikon slot kedua berganti ke bintang (VG), tapi tidak selalu langsung:
    // di log terlihat masih diamond sekitar 2 detik sesudah kembali. Jadi dibaca berulang (tiap 0,5 dtk, maksimal 10 dtk)
    // sampai bintang muncul. -1 = bintang tidak muncul atau angka tidak terbaca
    internal fun lobbyVgNow(): Int {
        return try {
            var t0 = now()
            var v = -1
            var lastIcon = -1
            var lastNum = ""
            var popupTries = 0
            var lastFull = 0L
            var lastLong = ""
            while (now() - t0 < 10_000L) {
                val s = cap(Engine.R_TOP)
                // Popup (Hadiah Top Up Pertama, Pilih Hero) menutupi lobi: tutup dulu, lalu waktu baca dihitung ulang
                if (popupTries < 6 && s.has("topuppertama", "pilihhero", "topupsekar", "bintangkeberuntungan")) {
                    popupTries++
                    log("Popup menutupi lobi saat membaca VG, ditutup dulu (" + popupTries + ")")
                    Engine.popups(cap())
                    t0 = now()
                    continue
                }
                // Angka diambil dari deret angka (huruf tempelan dari bintang diabaikan). Batas kanan 72,5% supaya tanda +
                // (sekitar 73%) yang kadang terbaca "1" tidak ikut. Kalau beberapa, pilih deret terpanjang.
                // Baris yang digabung OCR (Battle Points + Vanguard Coin dalam satu baris, terjadi kalau Battle Points panjang)
                // DIPECAH per kata dulu, supaya angka Battle Points di kiri tidak pernah dianggap VG. Angka 5 digit atau lebih
                // di slot ini dianggap salah baca (Vanguard Coin tidak sebesar itu) dan diabaikan
                val dig = Regex("\\d{1,6}")
                var l: Line? = null
                var digits = ""
                for (ln0 in s.lines) {
                    val cands = if (ln0.parts.size > 1) ln0.parts else listOf(ln0)
                    for (ln in cands) {
                        if (ln.cx <= s.w * 0.655f || ln.cx >= s.w * 0.725f) continue
                        val m = dig.findAll(ln.norm).maxByOrNull { it.value.length } ?: continue
                        if (m.value.length >= 5) {
                            if (m.value != lastLong) {
                                lastLong = m.value
                                log("Angka " + m.value.length + " digit di slot kedua (" + m.value + ") diabaikan, kemungkinan Battle Points, bukan Vanguard Coin")
                            }
                            continue
                        }
                        if (m.value.length > digits.length || (m.value.length == digits.length && l != null && ln.cx < l.cx)) {
                            l = ln
                            digits = m.value
                        }
                    }
                }
                var icon = 0
                if (l != null) {
                    icon = lobbyIcon(s, l)
                    lastNum = digits
                }
                if (icon != lastIcon) {
                    lastIcon = icon
                    val nm = when (icon) {
                        1 -> "diamond"
                        2 -> "bintang"
                        else -> if (l == null) "angka tidak terbaca" else "ikon tidak jelas"
                    }
                    log("Slot kedua lobby: " + nm + " (" + (now() - t0) + " ms setelah mulai membaca)" +
                        (if (l != null) ", biru=" + iconBlue + " emas=" + iconGold + ", teks \"" + l.norm + "\"" else ""))
                }
                // Dialog Keluar (hadiah gratis belum diklaim) menggelapkan bilah atas dan menutupi lobi, jadi bintang tak
                // terbaca. Tutup dulu (Back), lalu waktu baca dihitung ulang. Hanya dicek kalau bintang belum terbaca
                // sesudah 0,7 dtk, jadi jalur normal tidak melambat
                if (icon != 2 && popupTries < 6 && now() - t0 > 700L && now() - lastFull > 900L) {
                    lastFull = now()
                    val f = cap()
                    if (f.has("hadiahgratis") || f.has("belumdiklaimhariini")) {
                        popupTries++
                        log("Dialog Keluar menutupi lobi saat membaca VG, ditutup dulu (" + popupTries + ")")
                        Engine.popups(f)
                        t0 = now()
                        continue
                    }
                }
                if (icon == 2 && l != null) {
                    v = trimPlus(s, l, digits).toIntOrNull() ?: -1
                    break
                }
            }
            if (v >= 0) {
                log("Vanguard Coin di lobby: " + v)
            } else {
                log("Vanguard Coin di lobby: tidak dicatat (bintang tidak muncul dalam 10 dtk" +
                    (if (lastNum.isNotEmpty()) ", angka terakhir " + lastNum else "") + ")")
            }
            v
        } catch (e: Engine.Stop) {
            throw e
        } catch (_: Throwable) {
            -1
        }
    }

    // Tanda "+" emas di kanan angka VG kadang terbaca menyatu dengan angkanya ("430" jadi "4301"). Dicari dari warna emasnya di sisi
    // kanan angka (mulai 3,5% lebar dari awal angka, supaya bintang di kiri tidak terhitung). Kalau tepi kanan baris angka sudah
    // masuk ke area "+", angkanya dibaca ulang dari tangkapan yang sama, dipotong tepat sebelum "+". Tanpa "+" emas, batas cadangannya
    // 4,8% lebar dari awal angka (angka 6 digit hanya butuh sekitar 4,4%). Jarak angka ke "+" nyaris sama di iQOO dan Realme
    private fun trimPlus(s: Scr, l: Line, digits: String): String {
        return try {
            val w = s.w
            val h = s.h
            val bm = s.bmp
            val x0 = (l.r.left + w * 0.035f).toInt().coerceIn(0, w - 1)
            val x1 = (l.r.left + w * 0.09f).toInt().coerceIn(x0 + 1, w)
            val y0 = (l.cy - h * 0.03f).toInt().coerceIn(0, h - 1)
            val y1 = (l.cy + h * 0.03f).toInt().coerceIn(y0 + 1, h)
            var plusLeft = -1
            var x = x0
            while (x < x1 && plusLeft < 0) {
                var gold = 0
                var y = y0
                while (y < y1) {
                    val c = bm.getPixel(x, y)
                    val r = (c shr 16) and 255
                    val g = (c shr 8) and 255
                    val b = c and 255
                    if (r > 180 && g > 130 && b < 110 && r - b > 100) gold++
                    y += 2
                }
                if (gold >= 3) plusLeft = x
                x++
            }
            val cutX = if (plusLeft >= 0) (plusLeft - w * 0.010f).toInt() else (l.r.left + w * 0.048f).toInt()
            if (l.r.right <= cutX) return digits
            val rc = Rect(
                (l.r.left - w * 0.01f).toInt().coerceAtLeast(0), (l.cy - h * 0.04f).toInt().coerceAtLeast(0),
                cutX.coerceIn(1, w), (l.cy + h * 0.04f).toInt().coerceAtMost(h)
            )
            if (rc.width() < 8 || rc.height() < 8) return digits
            val lines = Ocr.read(bm, rc, 100)
            val dig = Regex("\\d{1,6}")
            var best = ""
            if (lines != null) {
                for (ln in lines) {
                    val m = dig.findAll(ln.norm).maxByOrNull { it.value.length } ?: continue
                    if (m.value.length > best.length) best = m.value
                }
            }
            if (best.isEmpty()) {
                log("Angka VG bergabung dengan tanda +, dibaca ulang tanpa hasil; memakai angka semula " + digits)
                return digits
            }
            log("Angka VG bergabung dengan tanda +, dibaca ulang: " + digits + " menjadi " + best +
                " (batas x=" + cutX + (if (plusLeft >= 0) ", + emas di x=" + plusLeft else ", batas cadangan") + ")")
            best
        } catch (_: Throwable) {
            digits
        }
    }

    // Vanguard Coin tidak terbaca: simpan masalah.png dengan kotak area yang dibaca (kuning = angka slot kedua,
    // biru muda = ikon di kiri angka, ungu = seluruh bar atas) dan catat teks yang terbaca di bar atas beserta posisinya
    internal fun vgProblemShot() {
        try {
            val s = cap()
            val w = s.bmp.width.toFloat()
            val h = s.bmp.height.toFloat()
            val nums = s.lines.filter {
                it.cy < h * 0.14f && it.norm.isNotEmpty() && it.norm.length <= 8 && it.norm.any { c -> c.isDigit() } &&
                    it.cx > w * 0.655f && it.cx < w * 0.725f
            }
            val l = nums.minByOrNull { it.cx }
            val ix0: Float
            val ix1: Float
            val iy0: Float
            val iy1: Float
            if (l != null) {
                ix0 = l.r.left - w * 0.045f
                ix1 = l.r.left + w * 0.025f
                iy0 = l.cy - h * 0.035f
                iy1 = l.cy + h * 0.035f
            } else {
                ix0 = w * 0.625f
                ix1 = w * 0.675f
                iy0 = h * 0.015f
                iy1 = h * 0.10f
            }
            val sb = StringBuilder()
            for (t in s.lines) {
                if (t.cy < h * 0.14f) sb.append(t.norm).append('@').append((t.cx * 100f / w).toInt()).append("% ")
            }
            log("Area dibaca untuk VG: angka slot kedua x 65,5% sampai 74% lebar; ikon x " + (ix0 * 100f / w).toInt() + "% sampai " +
                (ix1 * 100f / w).toInt() + "%, y " + (iy0 * 100f / h).toInt() + "% sampai " + (iy1 * 100f / h).toInt() + "% tinggi")
            log("Teks terbaca di bar atas (teks@posisi x): " + (if (sb.isEmpty()) "tidak ada" else sb.toString().trim()))
            val b = s.bmp.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(b)
            val p = Paint()
            p.style = Paint.Style.STROKE
            p.strokeWidth = 4f
            p.color = 0xFFB060FF.toInt()
            c.drawRect(0f, 0f, w, h * 0.14f, p)
            p.color = 0xFFFFE000.toInt()
            c.drawRect(w * 0.655f, 0f, w * 0.74f, h * 0.14f, p)
            p.color = 0xFF00E5FF.toInt()
            c.drawRect(ix0, iy0, ix1, iy1, p)
            if (saveShot(b, "masalah.png")) log("Screenshot masalah.png disimpan (Pictures/VGKlaim), kotak kuning = area angka, biru muda = area ikon")
            problemShotAt = now()
        } catch (_: Throwable) {
        }
    }

    // Pita merah "Top Up Pertama" di pojok kanan atas kartu: ada = bonus pembelian pertama kartu itu belum terpakai
    private fun firstBadge(t: Scr, card: Line): Boolean {
        val x0 = (card.cx + t.w * 0.055f).toInt()
        val x1 = (card.cx + t.w * 0.120f).toInt()
        val y0 = (card.cy - t.h * 0.045f).toInt()
        val y1 = (card.cy + t.h * 0.030f).toInt()
        var red = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                if (x >= 0 && y >= 0 && x < t.bmp.width && y < t.bmp.height) {
                    val c = t.bmp.getPixel(x, y)
                    val r = (c shr 16) and 255
                    val g = (c shr 8) and 255
                    val bl = c and 255
                    if (r > 170 && g < 90 && bl < 90) red++
                }
                x += 3
            }
            y += 3
        }
        return red >= 40
    }

    private fun ensureDiamonds() {
        if (Prefs.bbcClaimFirst) {
            // Klaim dulu aktif: akun ini belum diklaim, jadi belum punya diamond. Bar atas lobby juga sudah berganti ke bintang
            log("Klaim dulu aktif, cek Vanguard Coin dulu sebelum Top Up")
            checkVgForTopUp()
        } else {
            val d = if (seenDiamonds >= 0) seenDiamonds else lobbyDiamonds()
            if (d >= UNIT) {
                log("Diamond di lobby: " + d + ", tidak perlu Top Up")
                return
            }
            log("Diamond di lobby: " + (if (d < 0) "tidak terbaca (dicek lagi di halaman Top Up)" else d.toString()) + ", ke menu Top Up")
        }
        // Titik tangkap #6: TopUp DM (saat flow BBC)
        PakatKirim.reset()
        PakatKirim.aktifkanTangkap("TopUp DM")
        try {
            for (round in 0 until 2) {
                if (buyDiamonds() == 0) return
                if (round == 1) throw Skip("Vanguard Coin belum cukup untuk kirim BBC")
                log("Vanguard Coin tidak cukup, kembali ke lobby lalu klaim dulu")
                Engine.backToLobby()
                // Klaim dulu mati: verifikasi usia hanya di server pertama proses ini, saat ketahuan Vanguard Coin kurang.
                // Di server ke-3/4 dan seterusnya tidak dilakukan (biasanya hanya lupa klaim di server itu)
                if (curFirstOfRun && !ageChecked) {
                    ageChecked = true
                    Engine.ageVerifyOnce()
                }
                Engine.claimEvents()
                checkVgForTopUp()
            }
            throw Skip("Vanguard Coin belum cukup untuk kirim BBC")
        } finally {
            PakatKirim.reset()
        }
    }

    // Dipanggil sesudah klaim, saat sudah kembali di lobby: baca Vanguard Coin sebelum membuka menu Top Up.
    // Kurang dari 500 = server dilewati tanpa membuka menu Top Up, dan VG-nya dicatat di Catatan Cabang.
    // Tidak terbaca = berhenti dengan masalah.png (kotak kuning = area angka, biru muda = area ikon)
    private fun checkVgForTopUp() {
        val v = lobbyVgNow()
        if (v < 0) {
            vgProblemShot()
            throw Engine.Stop("Vanguard Coin tidak terbaca di slot kedua lobi (bintang tidak muncul). Lihat masalah.png: kotak kuning = area angka, biru muda = area ikon")
        }
        if (v < VG_MIN) {
            CatatanLink.report(curName, null, v.toString() + " VG")
            throw Skip("Vanguard Coin " + v + " kurang dari " + VG_MIN + ", Top Up tidak dibuka")
        }
        log("Vanguard Coin " + v + " cukup untuk Top Up")
    }

    private fun isTopUp(s: Scr): Boolean = s.has("keuntungantopup") && s.has("ganti")

    private fun rpMode(s: Scr): Boolean = Regex("rp[0-9]{4,}").containsMatchIn(s.all)

    // 0 = berhasil (diamond 1000 sudah masuk dan kembali di lobby), 1 = Vanguard Coin tidak cukup (masih di menu Top Up)
    // Dipakai Klaim VG (saklar Topup): satu kali alur Top Up di server ini, memakai alur yang sama dengan Kirim BBC.
    // Koin kurang atau bonus sudah terpakai hanya dicatat di log lalu lanjut pindah server; kegagalan lain menghentikan proses
    internal fun topUpOnly(): Boolean {
        Engine.status = "Topup di server ini"
        // Titik tangkap #6: TopUp DM
        PakatKirim.reset()
        PakatKirim.aktifkanTangkap("TopUp DM")
        try {
            val r = buyDiamonds()
            if (r != 0) {
                log("Topup dilewati: Vanguard Coin belum cukup")
                Engine.backToLobby()
                return false
            }
            return true
        } catch (e: Skip) {
            log("Topup dilewati: " + e.why)
            Engine.backToLobby()
            return false
        } finally {
            PakatKirim.reset()
        }
        // Kegagalan lain (menu tidak terbuka, harga tidak terbaca, dan sebagainya) sengaja tidak ditangkap: sama seperti Kirim BBC,
        // proses berhenti dengan pesan dan masalah.png supaya penyebabnya terlihat
    }

    // Baris angka harga 500 di dialog "Pemberitahuan Sistem" (area sedikit dilebarkan dari sebelumnya)
    // Baris harga di dialog "Pemberitahuan Sistem" (Harga: [koin] 500 Lanjutkan?). OCR kadang menggabungkan "Harga", angka, dan
    // "Lanjutkan?" jadi satu baris, atau menempelkan huruf dari ikon koin di depan angka, jadi cukup mengandung "500" di baris harga
    // (angka lain seperti 1500, 2500, 5000, 1000 ditolak)
    private fun priceLine(d: Scr): Line? =
        d.lines.firstOrNull {
            it.cx > d.w * 0.34f && it.cx < d.w * 0.70f && it.cy > d.h * 0.40f && it.cy < d.h * 0.58f &&
                it.norm.contains("500") && !it.norm.contains("1500") && !it.norm.contains("2500") &&
                !it.norm.contains("5000") && !it.norm.contains("1000")
        }

    // Untuk diagnosa: teks yang terbaca di bagian tengah dialog
    private fun dialogDump(d: Scr): String =
        d.lines.filter { it.cx > d.w * 0.25f && it.cx < d.w * 0.75f && it.cy > d.h * 0.20f && it.cy < d.h * 0.80f }
            .joinToString(" | ") { it.norm + "@" + (it.cx / d.w * 100).toInt() + "," + (it.cy / d.h * 100).toInt() }

    // Diamond di bar atas halaman Top Up (slot ketiga, sekitar 88% lebar). Angka yang masih berhitung naik bisa terbaca sebagian
    private fun topDiamonds(s: Scr): Int {
        var best = -1
        val dig = Regex("\\d{1,6}")
        for (ln in s.lines) {
            if (ln.cy > s.h * 0.12f || ln.cx < s.w * 0.84f || ln.cx > s.w * 0.90f) continue
            val m = dig.findAll(ln.norm).maxByOrNull { it.value.length } ?: continue
            val v = m.value.toIntOrNull() ?: continue
            if (v > best) best = v
        }
        return best
    }

    private fun buyDiamonds(): Int {
        // v28: kalau semua template TCP top-up ada (open+charge+buy), inject full sequence tanpa UI.
        // MLBB akan freeze saat inject (normal), tidak perlu UI — cukup tunggu 7000a39c.
        // injectTopupSequence() kirim 7000a19a → 7000cf63×4 → 7000a6f9 (4 charge, sesuai PCAP).
        // v31: cek Prefs.viaTcp — kalau OFF, selalu pakai UI (sambil capture template).
        if (Prefs.viaTcp && VpnInjectorManager.hasTopupTemplates()) {
            log("TopUp via TCP sequence (template tersedia, skip UI)")
            InjectionEngine.clearTopUpFlag()
            val injected = VpnInjectorManager.injectTopupSequence()
            if (injected) {
                var diaTcp = -1
                val tTcp = now()
                var tcpOk = false
                while (now() - tTcp < 15_000L) {
                    Engine.alive()
                    if (InjectionEngine.isTopUpConfirmed()) {
                        AppLog.add("[BBC] TopUp TCP dikonfirmasi (7000a39c) ts=${now()-tTcp}ms")
                        tcpOk = true
                        break
                    }
                    val c = cap()
                    val dv = topDiamonds(c)
                    if (dv > diaTcp) diaTcp = dv
                    if (dv >= 1000 || c.has("memperolehhadiah")) {
                        AppLog.add("[BBC] TopUp TCP dikonfirmasi via OCR diamond=$dv ts=${now()-tTcp}ms")
                        tcpOk = true
                        break
                    }
                    if (c.has("tidakcukup") || c.has("tidakberhasil") || c.has("gagal")) {
                        AppLog.add("[BBC] TopUp TCP: popup gagal terdeteksi ts=${now()-tTcp}ms")
                        return 1
                    }
                    Thread.sleep(200)
                }
                if (tcpOk) {
                    log("TopUp berhasil via TCP, diamond terakhir $diaTcp")
                    return 0
                }
                // Timeout — server mungkin butuh game state top-up, fallback ke UI
                log("TopUp TCP 15s timeout, fallback ke UI navigation")
            }
        }

        var t = openFromLobby(0.730f, 0.054f, "tanda + di lobby (Top Up)", { isTopUp(it) }, "Menu Top Up tidak terbuka")
        // Pengaman: bar atas halaman Top Up menampilkan diamond dengan jelas. Kalau sudah 1000 atau lebih (bacaan di lobi salah),
        // tidak ada yang dibeli dan server tidak dianggap terpakai
        val have = topDiamonds(t)
        if (have >= UNIT) {
            log("Diamond di halaman Top Up sudah " + have + " (1000 atau lebih), tidak membeli")
            seenDiamonds = have
            Engine.backToLobby()
            return 0
        }
        // Harga harus dalam Vanguard Coin (mode diamond menampilkan harga Rupiah "Rp ..."). Ketuk Ganti, tunggu 1 detik;
        // kalau harganya belum berubah, ketuk SATU kali lagi (ketukan pertama bisa terabaikan saat halaman masih beranimasi)
        if (rpMode(t)) {
            val g = t.lines.firstOrNull { it.norm == "ganti" } ?: t.find("ganti") ?: throw Engine.Stop("Tombol Ganti tidak terbaca di menu Top Up")
            tapLine(g, "Ganti (harga Vanguard Coin)")
            val ok1 = waitFor(1000) { !rpMode(it) && isTopUp(it) }
            if (ok1 != null) {
                t = ok1
            } else {
                val c = cap()
                if (!rpMode(c) && isTopUp(c)) {
                    t = c
                } else {
                    val g2 = c.lines.firstOrNull { it.norm == "ganti" } ?: g
                    log("Harga belum berubah setelah 1 detik, mengetuk Ganti sekali lagi")
                    tapLine(g2, "Ganti (ulang, harga belum berubah)")
                    t = waitFor(4000) { !rpMode(it) && isTopUp(it) } ?: throw Engine.Stop("Harga masih Rupiah setelah mengetuk Ganti dua kali")
                }
            }
        }
        val card = t.lines.firstOrNull { it.norm == "500diamond" }
            ?: t.lines.firstOrNull { it.norm.length == 10 && lev(it.norm, "500diamond") <= 1 }
            ?: throw Engine.Stop("Kartu 500 Diamond tidak ketemu di menu Top Up")
        if (!firstBadge(t, card)) throw Skip("bonus Top Up Pertama 500 Diamond sudah terpakai", true)
        val cx500 = card.cx + t.w * 0.034f
        val cy500 = card.cy + t.h * 0.12f
        PakatKirim.marker("TAP:kartu_500_Diamond")
        quickTap(cx500, cy500, "kartu 500 Diamond")
        var d = waitFor(1000) { it.has("pemberitahuansistem", "lanjutkan", "tidakcukup") }
        if (d == null) {
            log("Dialog harga belum muncul setelah 1 detik, mengetuk kartu sekali lagi")
            quickTap(cx500, cy500, "kartu 500 Diamond (ulang)")
            d = waitFor(2500) { it.has("pemberitahuansistem", "lanjutkan", "tidakcukup") }
        }
        if (d == null || (d.has("tidakcukup") && !d.has("lanjutkan"))) {
            log("Dialog harga tidak muncul: Vanguard Coin tidak cukup")
            return 1
        }
        // Angka harga bisa belum terbaca saat dialog masih beranimasi: tunggu sampai terbaca (maksimal 2,5 detik) sebelum memutuskan
        var price = priceLine(d)
        if (price == null) {
            val dp = waitFor(2500) { priceLine(it) != null || (it.has("tidakcukup") && !it.has("lanjutkan")) }
            if (dp != null) {
                if (priceLine(dp) == null) {
                    log("Dialog harga tidak muncul: Vanguard Coin tidak cukup")
                    return 1
                }
                d = dp
                price = priceLine(dp)
            }
        }
        if (price == null) {
            log("Dialog harga terbaca: " + dialogDump(d))
            throw Engine.Stop("Harga di dialog bukan 500, tidak dikonfirmasi")
        }
        val kb = d.lines.firstOrNull { it.norm == "konfirmasi" } ?: d.find("konfirmasi") ?: throw Engine.Stop("Tombol Konfirmasi tidak terbaca")
        // Bersihkan flag TCP sebelum konfirmasi — harus bersih dulu biar tidak false-positive
        InjectionEngine.clearTopUpFlag()
        // v28: kalau template charge+buy ada, inject 7000cf63×4 + 7000a6f9 via TCP (tidak tap UI).
        // UI sudah buka layar TopUp → 7000a19a sudah dikirim alami → JANGAN inject Open lagi.
        // hasTopupConfirmTemplates() cukup cek charge+buy saja (bukan Open).
        // Run pertama (template belum ada): tap UI → 7000cf63 & 7000a6f9 dicapture → run berikutnya TCP.
        // v32: gated by Prefs.viaTcp — kalau Via TCP off, selalu tap UI meskipun template sudah ada.
        val useTcpKonfirmasi = Prefs.viaTcp && VpnInjectorManager.hasTopupConfirmTemplates()
        if (useTcpKonfirmasi) {
            log("Konfirmasi TopUp via TCP (7000cf63×4 + 7000a6f9, skip UI tap)")
            VpnInjectorManager.injectTopupConfirm() // hanya Charge×4 + Buy, Open sudah via UI
        } else {
            PakatKirim.marker("TAP:Konfirmasi_500DM")
            tapLine(kb, "Konfirmasi (500 Diamond)")  // UI tap → capture template untuk run berikutnya
        }
        // v26: deteksi via TCP — tunggu S→C op=7000a39c (TopUpKonfirmasi) dari InjectionEngine.
        // Root cause timeout: game session port 10003 IDLE selama TopUp UI aktif (MLBB freeze
        // game traffic saat IAP). 7000a39c baru tiba setelah sesi aktif kembali (balik ke lobby).
        // Timeout dinaikkan ke 10 detik. Kalau masih timeout, asumsikan berhasil (Konfirmasi
        // sudah ditap → server sudah proses) dan lanjut, kecuali ada popup error eksplisit.
        var res: Scr? = null
        var diaSeen = -1
        val tRes = now()
        while (now() - tRes < 10_000L) {
            Engine.alive()
            if (InjectionEngine.isTopUpConfirmed()) {
                AppLog.add("[BBC] TopUp dikonfirmasi via TCP (7000a39c) ts=${now() - tRes}ms")
                res = cap()
                break
            }
            val c = cap()
            if (c.has("tidakcukup") || c.has("memperolehhadiah")) {
                AppLog.add("[BBC] TopUp dikonfirmasi via OCR popup ts=${now() - tRes}ms")
                res = c
                break
            }
            val dv = topDiamonds(c)
            if (dv > diaSeen) diaSeen = dv
            if (dv >= 1000) {
                AppLog.add("[BBC] TopUp dikonfirmasi via OCR diamond=$dv ts=${now() - tRes}ms")
                res = c
                break
            }
        }
        if (res == null) {
            // 10 detik habis — game session mungkin idle selama IAP, 7000a39c belum tiba.
            // Cek satu kali lagi; kalau layar tidak ada error eksplisit, lanjut (asumsi berhasil).
            val finalScr = cap()
            if (finalScr.has("tidakcukup") || finalScr.has("tidakberhasil") || finalScr.has("gagal")) {
                throw Engine.Stop("Pembelian gagal: popup error terdeteksi setelah timeout 10 detik")
            }
            if (finalScr.has("memperolehhadiah")) {
                AppLog.add("[BBC] TopUp dikonfirmasi via OCR (terlambat, 10s) diamond terakhir $diaSeen")
                res = finalScr
            } else {
                // Tidak ada error, tidak ada popup sukses — game session idle selama IAP.
                // Konfirmasi sudah ditap → server sudah proses. Lanjut.
                AppLog.add("[BBC] TopUp: 10s timeout, 7000a39c tidak terdeteksi (sesi idle IAP) — asumsi berhasil. diamond terakhir $diaSeen")
                res = finalScr
            }
        }
        val resFinal: Scr = res
        if (resFinal.has("tidakcukup")) return 1
        if (!resFinal.has("memperolehhadiah")) log("Diamond sudah " + diaSeen + " (pembelian diproses), popup hadiah belum terlihat, dilanjutkan")
        // Hasil pembelian: ketuk OK dan X hanya setelah terlihat di layar. Begitu halaman Top Up bersih (tanpa popup),
        // langsung keluar tanpa menunggu popup kedua (kadang memang tidak muncul)
        var okTapped = false
        var closed = 0
        var okAt = 0L
        var xAt = 0L
        var lastAct = now()
        var first = true
        val tEnd = now() + 10000
        while (now() < tEnd) {
            Engine.alive()
            val s2 = if (first) resFinal else cap()
            first = false
            if (s2.has("memperolehhadiah")) {
                // OK diketuk SEKALI; popup butuh waktu untuk hilang, jadi ketuk lagi hanya kalau masih terlihat setelah 1,2 detik
                if (okTapped && now() - okAt < 1200L) {
                    sleepMs(60)
                    continue
                }
                val o2 = Engine.okBtn(s2)
                quickTap(o2?.cx ?: (s2.w * 0.5f), o2?.cy ?: (s2.h * 0.893f), "OK (Memperoleh Hadiah)")
                okTapped = true
                okAt = now()
                lastAct = now()
            } else if (s2.has("pilihhadiah", "topupsekarang", "skindeluxe")) {
                if (closed > 0 && now() - xAt < 1000L) {
                    sleepMs(60)
                    continue
                }
                quickTap(s2.w * 0.858f, s2.h * 0.076f, "tutup X (popup Top Up)")
                closed++
                xAt = now()
                lastAct = now()
            } else if ((okTapped || closed >= 1) && isTopUp(s2)) {
                break
            } else {
                // Layar belum dikenali (peralihan): tunggu sebentar, jangan lebih dari 2 detik
                if (now() - lastAct > 2000) break
                sleepMs(50)
            }
        }
        log("Top Up 500 Diamond selesai")
        Engine.backToLobby()
        return 0
    }

    // ---------- Squad, cari akun, profil ----------

    // Cara lama: ketuk banner squad popup di (0.933, 0.681) → squad screen terbuka → tekan Back → kembali ke lobby.
    // Setelah interaksi ini, notifikasi squad biasanya hilang karena dianggap sudah dilihat.
    // Dipakai sebagai fallback kalau ketuk orang+ di posisi squad (0.906, 0.437) gagal
    // (terjadi kalau tap kena squad popup body bukan tombol orang+, sehingga d495 terkirim tapi dialog tidak render).
    private fun dismissSquadPopupOldWay() {
        val s0 = cap()
        if (!s0.has("squadtersedia")) {
            log("Cara lama: popup sudah tidak terdeteksi, tidak perlu dismiss")
            return
        }
        log("Cara lama: ketuk banner squad di (0.933, 0.681) untuk buka squad screen")
        tapXY(s0.w * 0.933f, s0.h * 0.681f, "banner Squad (cara lama)")
        // Tunggu squad screen terbuka (keluar dari state lobby)
        val onSquad = waitFor(3000) { !Engine.isLobby(it) || it.has("squadbattle", "bergabung", "siap") }
        if (onSquad != null) {
            log("Squad screen terbuka, tekan Back untuk kembali ke lobby")
            backAndWait(onSquad.all)
        } else {
            log("Squad screen tidak terbuka dalam 3 detik — mungkin tap meleset atau sudah balik ke lobby")
        }
        // Tunggu kembali ke lobby
        val backInLobby = waitFor(5000) { Engine.isLobby(it) && !Engine.eventOpen(it) }
        if (backInLobby != null) {
            if (!backInLobby.has("squadtersedia"))
                log("Cara lama berhasil: popup Sekarang Squad Tersedia sudah hilang")
            else
                log("Cara lama selesai: popup masih ada, tetap lanjut coba ketuk orang+ posisi normal (0.893, 0.679)")
        } else {
            log("Cara lama: tidak kembali ke lobby dalam 5 detik setelah Back")
        }
    }

    // Satu bacaan layar untuk memastikan lobby, lalu buka dialog Tambahkan Teman.
    // Kalau popup "Sekarang Squad Tersedia" terdeteksi, ketuk orang+ di posisi squad (0.906, 0.437).
    // Kalau itu gagal (tap kena popup body bukan tombol, sehingga tambahkanteman tidak muncul di OCR),
    // pakai cara lama: buka squad screen via (0.933, 0.681) → Back → coba ketuk orang+ posisi normal.
    private fun openFriendDialog() {
        // Tunggu lobi siap. Popup seperti Bonus Login / Hero Guide langsung ditutup dan timer diulang.
        // Squad popup tidak ditunggu hilang — kalau terdeteksi, langsung ketuk orang+ di posisi squad.
        var tWait = now()
        var popTries = 0
        var ready: Scr? = null
        while (now() - tWait < 8000L) {
            Engine.alive()
            val c = cap()
            if ((c.has("tambahkanteman") && c.has("cariid")) ||
                (Engine.isLobby(c) && !Engine.eventOpen(c) && !c.has("masterycode") && !c.has("squadtersedia"))) {
                ready = c
                break
            }
            // Squad popup hadir di lobi — ketuk orang+ di koordinat yang terlihat saat popup aktif.
            // Tombol orang+ berada di rel(0.906, 0.437) saat squad popup hadir, bukan di posisi normal (0.893, 0.679).
            // Kalau gagal (tambahkanteman tidak muncul), fallback ke cara lama: buka squad screen lalu Back.
            if (c.has("squadtersedia") && Engine.isLobby(c) && !Engine.eventOpen(c)) {
                log("Popup Sekarang Squad Tersedia ada di lobi, mengetuk orang+ di posisi squad (0.906, 0.437)")
                try {
                    openFromLobby(0.906f, 0.437f, "ikon orang + (tambah teman, ada squad popup)",
                        { it.has("tambahkanteman") }, "Dialog Tambahkan Teman tidak terbuka (ada squad popup)")
                    return
                } catch (e: Engine.Stop) {
                    // Tap kena squad popup body (bukan tombol orang+): d495 terkirim tapi dialog tak tampil.
                    // Pakai cara lama: ketuk banner squad → Back → popup hilang → ketuk orang+ posisi normal.
                    log("Gagal buka friend dialog dari posisi squad (${e.message}). Pakai cara lama: buka squad screen lalu Back")
                    dismissSquadPopupOldWay()
                    openFromLobby(0.893f, 0.679f, "ikon orang + (tambah teman, setelah cara lama squad)",
                        { it.has("tambahkanteman") }, "Dialog Tambahkan Teman tidak terbuka setelah cara lama squad")
                    return
                }
            }
            if (popTries < 6 && (Engine.popups(c) || Engine.darkPopupX(c))) {
                popTries++
                tWait = now()
                continue
            }
            sleepMs(50)
        }
        val s = ready ?: throw Engine.Stop("Lobby tidak siap untuk membuka dialog teman")
        if (s.has("tambahkanteman") && s.has("cariid")) return
        openFromLobby(0.893f, 0.679f, "ikon orang + (tambah teman)", { it.has("tambahkanteman") }, "Dialog Tambahkan Teman tidak terbuka")
    }

    // Isi ID, tutup papan ketik dengan OK (Back membatalkan isian), lalu pastikan ID benar-benar tampil di kotak
    // sebelum Cari ID diketuk. Kalau tidak tampil, isi ulang sekali; kalau tetap tidak, berhenti (jangan cari kosong)
    private fun typeId(id: String) {
        for (round in 0 until 2) {
            fillId(id)
            if (waitFor(1800) { it.all.contains(id.take(7)) } != null) return
            log("ID belum terlihat di kotak pencarian, mengisi ulang")
        }
        throw Engine.Stop("ID tidak terisi di kotak pencarian. Pencarian dibatalkan")
    }

    private fun fillId(id: String) {
        val s0 = cap()
        val box = s0.lines.firstOrNull { it.norm.contains("ketukuntuk") }
        quickTap(box?.cx ?: (s0.w * 0.298f), box?.cy ?: (s0.h * 0.222f), "kotak ID")
        val svc = ClaimService.inst ?: throw Engine.Stop("Layanan Aksesibilitas tidak aktif")
        // Isi seluruh ID sekaligus begitu papan ketik siap (ulangi tiap 0,2 detik, maksimal 4 detik)
        var r = ""
        var retapped = false
        val t0 = now()
        while (now() - t0 < 4000) {
            Engine.alive()
            r = svc.inputText(id)
            if (r == "OK" || r.contains("jendela=0")) break
            if (!retapped && now() - t0 > 1000) {
                retapped = true
                log("Papan ketik belum siap setelah 1 detik, mengetuk kotak ID sekali lagi")
                quickTap(box?.cx ?: (s0.w * 0.298f), box?.cy ?: (s0.h * 0.222f), "kotak ID (ulang)")
            }
            sleepMs(200)
        }
        log("Isi ID lewat Aksesibilitas: " + r)
        if (r == "OK") {
            commitKeyboard(svc)
            return
        }
        log("Pengisian otomatis gagal, mengetik lewat tombol angka papan ketik")
        if (typeByKeyboard(id)) {
            sleepMs(300)
            if (cap().all.contains(id)) {
                log("ID terisi lewat papan ketik")
                closeKeyboard()
                return
            }
            log("ID yang diketik belum terbaca di layar")
        }
        throw Engine.Stop("Tidak bisa mengisi kotak ID. Kirim log ke Claude")
    }

    // Langsung ketuk OKE di kanan atas papan ketik (tanpa jeda), cadangan: tutup papan ketik
    // Papan ketik dianggap tampil kalau jendela IME terlihat, atau (cadangan) terbaca dari layar
    private fun keyboardUp(svc: ClaimService?, s: Scr, digits: Boolean = true): Boolean {
        if (svc != null && svc.keyboardVisible()) return true
        return (digits && digitKeys(s) != null) || s.has("bahasaindonesia") || (s.has("indonesia") && (s.has("tambahkanteman") || s.has("cariid")))
    }

    private fun okLine(s: Scr): Line? =
        s.lines.firstOrNull { (it.norm == "oke" || it.norm == "ok" || it.norm == "selesai") && it.cx > s.w * 0.80f && it.cy < s.h * 0.45f }

    private fun waitKeyboardGone(svc: ClaimService, ms: Long): Boolean {
        val t0 = now()
        while (now() - t0 < ms) {
            Engine.alive()
            if (!svc.keyboardVisible()) return true
            sleepMs(50)
        }
        return false
    }

    // Simpan isian dan tutup papan ketik dengan tombol OK di bilah putih di atas papan ketik. Back TIDAK dipakai karena
    // membatalkan isian (ID terhapus). Papan ketik dianggap terbuka selama tombol OK di bilah itu terbaca di layar
    // (deteksi jendela papan ketik tidak andal di semua HP). Ketukan pertama lewat node Aksesibilitas (cepat),
    // sisanya lewat OK yang terbaca dari layar. Papan ketik harus benar-benar tertutup sebelum Cari ID diketuk
    private fun commitKeyboard(svc: ClaimService) {
        for (attempt in 0 until 3) {
            Engine.alive()
            if (attempt == 0 && svc.clickInputOk()) {
                log("Ketuk: OKE (selesai mengisi ID)")
            } else {
                // Tidak ada tombol OK dalam beberapa detik berarti memang tidak ada papan ketik yang perlu ditutup
                val s = waitFor(if (attempt == 0) 2500L else 1200L) { okLine(it) != null } ?: return
                val ok = okLine(s) ?: return
                tapLine(ok, "OKE (selesai mengisi ID)")
            }
            if (waitFor(1800) { okLine(it) == null && it.has("cariid") } != null) return
            log("Papan ketik belum tertutup, mencoba lagi")
        }
        throw Engine.Stop("Papan ketik tidak tertutup setelah mengetuk OK")
    }

    private fun pressOke() {
        val s = cap()
        val ok = s.lines.firstOrNull { (it.norm == "oke" || it.norm == "ok" || it.norm == "selesai") && it.cx > s.w * 0.80f && it.cy < s.h * 0.45f }
        if (ok != null) quickTap(ok.cx, ok.cy, "OKE (selesai mengisi ID)") else closeKeyboard()
    }

    private fun isLightKey(c: Int): Boolean {
        val r = (c shr 16) and 255
        val g = (c shr 8) and 255
        val b = c and 255
        val mx = maxOf(r, maxOf(g, b))
        val mn = minOf(r, minOf(g, b))
        return mx > 120 && mx - mn < 45
    }

    // Letak tombol angka 1..0 di papan ketik, dicari dari bentuk tombol (baris tombol terang pertama di bawah bilah atas).
    // Mengembalikan 10 titik pusat (urutan 1,2,...,9,0) atau null kalau papan ketik tidak terlihat.
    private fun digitKeys(s: Scr): List<Pair<Float, Float>>? {
        val bmp = s.bmp
        val w = bmp.width
        val h = bmp.height
        var y = (h * 0.30f).toInt()
        var bandStart = -1
        var bandEnd = -1
        while (y < (h * 0.95f).toInt()) {
            var cnt = 0
            var tot = 0
            var x = 0
            while (x < w) {
                if (isLightKey(bmp.getPixel(x, y))) cnt++
                tot++
                x += 6
            }
            val frac = cnt.toFloat() / tot
            if (frac > 0.35f) {
                if (bandStart < 0) bandStart = y
                bandEnd = y
            } else if (bandStart >= 0) {
                break
            }
            y += 3
        }
        if (bandStart < 0 || bandEnd - bandStart < h * 0.03f) return null
        // Garis di bagian atas tombol (di atas angka) supaya angka tidak memotong tombol
        val yl = bandStart + ((bandEnd - bandStart) * 0.18f).toInt()
        val runs = ArrayList<IntArray>()
        var start = -1
        var x = 0
        while (x < w) {
            if (isLightKey(bmp.getPixel(x, yl))) {
                if (start < 0) start = x
            } else if (start >= 0) {
                if (x - start > w * 0.03f) runs.add(intArrayOf(start, x))
                start = -1
            }
            x += 2
        }
        if (start >= 0 && w - start > w * 0.03f) runs.add(intArrayOf(start, w))
        if (runs.size != 10) {
            log("Baris tombol angka tidak terdeteksi (terbaca " + runs.size + " tombol)")
            return null
        }
        val yc = (bandStart + bandEnd) / 2f
        return runs.map { Pair((it[0] + it[1]) / 2f, yc) }
    }

    private fun typeByKeyboard(id: String): Boolean {
        val keys = digitKeys(cap())
        if (keys == null) {
            log("Papan ketik tidak terlihat")
            return false
        }
        for (ch in id) {
            if (!ch.isDigit()) {
                log("Karakter " + ch + " bukan angka, tidak bisa diketik")
                return false
            }
            val idx = if (ch == '0') 9 else ch - '1'
            val p = keys[idx]
            tapXY(p.first, p.second, "ketik " + ch)
        }
        return true
    }

    // Papan ketik layar penuh (lanskap) menutupi dialog: tutup dengan tombol OKE di kanan atas, atau Back
    private fun closeKeyboard() {
        for (i in 0 until 4) {
            val s = cap()
            val kb = keyboardUp(ClaimService.inst, s)
            if (!kb) return
            val ok = s.lines.firstOrNull { (it.norm == "oke" || it.norm == "ok" || it.norm == "selesai") && it.cx > s.w * 0.80f && it.cy < s.h * 0.45f }
            if (ok != null) tapLine(ok, "OKE (tutup papan ketik)") else Engine.back()
            sleepMs(600)
        }
    }

    // Baris teratas hasil pencarian (nama, tanpa level dan status online)
    private fun rowCands(s: Scr): List<Line> = s.lines.filter {
        it.cy > s.h * 0.27f && it.cy < s.h * 0.46f && it.cx > s.w * 0.20f && it.cx < s.w * 0.72f &&
            !it.norm.contains("terakhir") && !it.norm.contains("online") && it.norm.length >= 2 &&
            !it.norm.all { c -> c.isDigit() }
    }.sortedBy { it.r.left }

    private fun firstRowSig(s: Scr): String = rowCands(s).joinToString("|") { it.norm }

    // Cari ID sudah diketuk. Tunggu daftar berubah; kalau belum berubah setelah 1 detik, ketuk Cari ID SATU kali lagi.
    // Lalu baca hasil teratas, ketuk akun itu (ulang sekali setelah 1 detik), dan kembalikan layar kartu profil
    private fun searchAndOpen(beforeSig: String, cari: Line): Scr {
        var ch = waitFor(1000) { firstRowSig(it) != beforeSig }
        if (ch == null) {
            log("Hasil pencarian belum berubah setelah 1 detik, mengetuk Cari ID sekali lagi")
            quickTap(cari.cx, cari.cy, "Cari ID (ulang)")
            ch = waitFor(9000) { firstRowSig(it) != beforeSig } ?: throw Engine.Stop("Hasil pencarian tidak berubah: ID tidak ditemukan atau Cari ID tidak terketuk")
        }
        val fin = cap()
        val texts = rowCands(fin).map { it.text }
        log("Hasil teratas pencarian: " + texts.joinToString(" | "))
        if (Prefs.bbcMatchNick && !nickMatch(texts, Prefs.bbcNick)) {
            throw Engine.Stop("Nick hasil teratas (" + texts.joinToString(" ") + ") tidak cocok dengan " + Prefs.bbcNick.trim() + ". Pengiriman dihentikan")
        }
        // Kartu profil dianggap terbuka kalau dialog pencarian (tombol Cari ID dan Cari Nama) sudah tidak terlihat
        return tapRetry(fin.w * 0.417f, fin.h * 0.361f, "akun hasil teratas", { sc -> !sc.has("cariid") && !sc.has("carinama") }, 6500,
            "Kartu profil tidak terbuka setelah mengetuk akun (dialog pencarian masih terlihat)")
    }

    private fun openProfileFull(card: Scr) {
        // Kartu profil kadang punya animasi masuk (mis. bingkai emas saat pemilik baru dapat skin) yang membuat ketukan
        // pertama diabaikan. Ketuk lagi SELAMA kartunya masih terlihat (empat ikon di sisi kanan) dan halamannya belum
        // terbuka, maksimal 6 ketukan. Kalau kartu sudah hilang tapi halaman belum dikenali, tunggu tanpa mengetuk
        val px = card.w * 0.717f
        val py = card.h * 0.736f
        var prof: Scr? = null
        var taps = 0
        val tP = now()
        while (prof == null && taps < 6 && now() - tP < 14000L) {
            Engine.alive()
            quickTap(px, py, "ikon pencarian (profil lengkap)" + (if (taps > 0) " (ulang " + taps + ")" else ""))
            taps++
            prof = waitFor(1200) { isZonaPribadi(it) }
            if (prof == null) {
                val c = cap()
                if (isZonaPribadi(c)) {
                    prof = c
                } else if (!Engine.cardUp(c)) {
                    log("Kartu profil sudah tidak terlihat tapi halaman belum dikenali, menunggu tanpa mengetuk")
                    prof = waitFor(6000) { isZonaPribadi(it) }
                    break
                } else {
                    log("Kartu profil masih terbuka, ketukan ke-" + taps + " belum membuka halaman")
                }
            }
        }
        if (prof == null) throw Engine.Stop("Halaman Zona Pribadi tidak terbuka (setelah " + taps + " ketukan)")
        if (Prefs.bbcMatchNick) {
            // Judul "Zona Pribadi <nick>" dan nama besar di bawahnya; kata "Zona Pribadi" dan "Pengaturan" dibuang
            val head = prof.lines.filter { it.cy < prof.h * 0.22f && it.cx > prof.w * 0.15f }.map { it.text }
            if (!nickInText(head, Prefs.bbcNick)) {
                throw Engine.Stop("Nick di Zona Pribadi (" + head.joinToString(" ") + ") tidak cocok dengan " + Prefs.bbcNick.trim() + ". Pengiriman dihentikan")
            }
        }
    }

    // Buka menu Live Stream, tunggu sampai tombol Tonton terlihat (halaman sudah lengkap). Langsung ketuk Tonton (kalau diminta),
    // lalu simpan screenshot dari layar yang sudah terbaca itu (before.png / after.png)
    private fun openLiveStream(shotName: String?, thenTonton: Boolean) {
        val s = waitFor(6000) { sc -> sc.lines.any { it.norm.contains("livestream") && it.cx < sc.w * 0.20f } } ?: throw Engine.Stop("Menu Live Stream tidak terbaca")
        val l = s.lines.first { it.norm.contains("livestream") && it.cx < s.w * 0.20f }
        quickTap(l.cx, l.cy, "menu Live Stream")
        if (waitFor(1000) { it.has("catatanlivestream") } == null) {
            val c1 = cap()
            if (!c1.has("catatanlivestream")) {
                log("Halaman Live Stream belum terbuka setelah 1 detik, mengetuk menu sekali lagi")
                quickTap(l.cx, l.cy, "menu Live Stream (ulang)")
            }
        }
        var page: Scr? = null
        var tn: Line? = null
        val t0 = now()
        while (now() - t0 < 8000) {
            Engine.alive()
            val c = cap()
            val t = c.lines.filter { it.norm == "tonton" && it.cx > c.w * 0.60f }.maxByOrNull { it.cy }
            if (c.has("catatanlivestream") && t != null) {
                page = c
                tn = t
                break
            }
            sleepMs(60)
        }
        if (page == null || tn == null) throw Engine.Stop("Tombol Tonton tidak terlihat di halaman Live Stream")
        if (thenTonton) {
            lastTonton = Pair(tn.cx, tn.cy)
            quickTap(tn.cx, tn.cy, "Tonton")
        }
        if (shotName != null && saveShot(page.bmp, shotName)) log("Screenshot " + shotName + " disimpan (Pictures/VGKlaim)")
        if (shotName == "before.png" || shotName == "after.png") {
            reportOrder(null, false)
            val k = if (Prefs.bbcPendId.isNotBlank()) orderKey() else snapKey
            if (k.isNotBlank()) CatatanLink.photo(k, if (shotName == "before.png") "before" else "after", page.bmp)
        }
    }

    private fun panelDiamonds(s: Scr): Int? {
        val l = s.lines.firstOrNull {
            it.cy > s.h * 0.88f && it.cx > s.w * 0.40f && it.cx < s.w * 0.65f && it.norm.isNotEmpty() &&
                it.norm.length <= 6 && it.norm.all { c -> c.isDigit() }
        }
        return l?.norm?.toIntOrNull()
    }

    // ---------- kirim Yacht ----------

    // Titik ketuk ikon Yacht di panel hadiah. Ada dua susunan panel: dengan nama item ("Yacht", "Airplane" tampil),
    // atau hanya harga di bawah tiap ikon (5000, 1000, 250). Mengembalikan null kalau panel belum terbuka
    private fun yachtPoint(s: Scr): Pair<Float, Float>? {
        if (s.has("airplane")) {
            val y = s.lines.firstOrNull { it.norm == "yacht" } ?: s.find("yacht")
            if (y != null) return Pair(y.cx, y.cy - s.h * 0.055f)
        }
        val row = s.lines.filter { it.cx > s.w * 0.50f && it.cy > s.h * 0.55f && it.cy < s.h * 0.82f && it.norm.length <= 7 }
        val p1 = row.firstOrNull { it.norm.endsWith("1000") } ?: return null
        val p5 = row.firstOrNull { it.norm.endsWith("5000") } ?: return null
        val p2 = row.firstOrNull { it.norm.endsWith("250") } ?: return null
        if (!(p5.cx < p1.cx && p1.cx < p2.cx)) return null
        return Pair(p1.cx, p1.cy - s.h * 0.086f)
    }

    // Nama item kadang tidak tampil di dialog ("Kirim  ke Streamer!"). Kenali Yacht dari baris Harga 1000
    private fun yachtDialogByPrice(d: Scr): Boolean {
        if (!d.has("harga")) return false
        return d.lines.any {
            it.norm.endsWith("1000") && it.cx > d.w * 0.50f && it.cx < d.w * 0.75f && it.cy > d.h * 0.50f && it.cy < d.h * 0.76f
        }
    }

    // Harga yang terbaca di dialog selain 1000 (bukan Yacht): baris angka murni di wilayah harga
    private fun otherPrice(d: Scr): String? {
        if (!d.has("harga")) return null
        return d.lines.firstOrNull {
            it.cx > d.w * 0.50f && it.cx < d.w * 0.75f && it.cy > d.h * 0.50f && it.cy < d.h * 0.76f &&
                it.norm.length in 1..6 && it.norm.all { ch -> ch.isDigit() } && it.norm != "1000"
        }?.norm
    }

    private fun sendYacht() {
        // Titik tangkap #7: Kirim BBC (Yacht 1000 diamond)
        PakatKirim.reset()
        PakatKirim.aktifkanTangkap("Kirim BBC")
        try {
            sendYachtInner()
        } finally {
            PakatKirim.reset()
        }
    }

    private fun sendYachtInner() {
        var ch = waitFor(1000) { it.has("trendingpoint") }
        if (ch == null) {
            val tp = lastTonton
            if (tp != null && !cap().has("trendingpoint")) {
                log("Halaman Channel belum terbuka setelah 1 detik, mengetuk Tonton sekali lagi")
                quickTap(tp.first, tp.second, "Tonton (ulang)")
            }
            ch = waitFor(6500) { it.has("trendingpoint") } ?: throw Engine.Stop("Halaman Channel tidak terbuka")
        }
        var g = tapRetry(ch.w * 0.866f, ch.h * 0.946f, "ikon hadiah", { yachtPoint(it) != null }, 6000, "Daftar hadiah (Yacht) tidak muncul")
        var yp = yachtPoint(g) ?: throw Engine.Stop("Ikon Yacht tidak terbaca")
        // Panel hadiah naik dengan animasi: ketuk Yacht hanya kalau posisinya sama di dua bacaan berturut-turut (panel sudah diam)
        val tStable = now()
        while (now() - tStable < 4000L) {
            Engine.alive()
            val c = cap()
            val p2 = yachtPoint(c) ?: continue
            val stable = Math.abs(p2.first - yp.first) < c.w * 0.004f && Math.abs(p2.second - yp.second) < c.h * 0.006f
            g = c
            yp = p2
            if (stable) break
        }
        val before = panelDiamonds(g)
        // Dua kemungkinan yang tidak pernah muncul bersamaan: dialog Beri Hadiah (level cukup) atau tulisan
        // "Mencapai Lv ... untuk mengirim!" tanpa dialog (level kurang, server dilewati)
        var d = tapRetry(yp.first, yp.second, "Yacht (1000 diamond)", { it.has("berihadiah") || it.has("mencapailv") }, 4000, "Dialog Beri Hadiah tidak muncul")
        if (d.has("mencapailv") && !d.has("berihadiah")) throw Skip("level server belum cukup (Mencapai Lv ... untuk mengirim)")
        // Dialog muncul dengan animasi: judulnya terbaca duluan, isinya menyusul. Konfirmasi baru boleh diketuk kalau
        // "Beri Hadiah" DAN "Harga 1000" sama-sama terbaca. Dibaca ulang sampai itu terpenuhi (maks 4 detik)
        val tD = now()
        while (!yachtDialogByPrice(d) && now() - tD < 4000L) {
            Engine.alive()
            val bad = otherPrice(d)
            if (bad != null) throw Engine.Stop("Dialog Beri Hadiah bukan Yacht (harga " + bad + "), tidak dikonfirmasi")
            val c = cap()
            if (c.has("berihadiah")) d = c
        }
        if (!d.has("berihadiah") || !yachtDialogByPrice(d)) {
            log("Dialog Beri Hadiah belum terbaca lengkap. Teks tengah dialog: " + dialogDump(d))
            throw Engine.Stop("Dialog Beri Hadiah tidak menampilkan Beri Hadiah dan Harga 1000, tidak dikonfirmasi")
        }
        val kb = d.lines.filter { it.norm == "konfirmasi" && it.cy > d.h * 0.60f }.firstOrNull() ?: d.find("konfirmasi") ?: throw Engine.Stop("Tombol Konfirmasi hadiah tidak terbaca")
        PakatKirim.marker("TAP:Konfirmasi_Yacht_BBC")
        quickTap(kb.cx, kb.cy, "Konfirmasi (kirim Yacht)")
        val after = waitFor(5000) { !it.has("berihadiah") } ?: throw Engine.Stop("Dialog Beri Hadiah belum tertutup setelah Konfirmasi")
        log("Diamond di panel hadiah: sebelum " + (before ?: -1) + ", sesudah " + (panelDiamonds(after) ?: -1))
    }

    // ---------- kembali ke lobby ----------

    private fun toLobby() {
        val t0 = now()
        var backs = 0
        for (i in 0 until 12) {
            Engine.alive()
            val s = cap()
            if (s.has("masterycode")) {
                Engine.waitMasteryCode()
                continue
            }
            // Kartu profil singkat (muncul di lobi sesudah Back dari akun target) ditutup dengan ketukan di luar kartu
            if (Engine.cardUp(s)) {
                Engine.closeProfileCard(s)
                continue
            }
            val lobby = Engine.isLobby(s) && !Engine.eventOpen(s)
            if (lobby && !s.has("seasonsaatini", "telahmengirimkanlike", "tambahkanteman", "hadiahgratis", "belumdiklaimhariini")) {
                log("Kembali ke lobi selesai: " + (now() - t0) + " ms, Back " + backs + "x")
                return
            }
            backs++
            backAndWait(s.all)
        }
        Engine.backToLobby()
    }

    // ---------- pencocokan nick ----------

    private fun normNick(t: String): String {
        val d = Normalizer.normalize(t, Normalizer.Form.NFD)
        // Huruf yang mirip rupa dianggap sama (1 I l, 0 O, 5 S, 8 B) supaya salah baca OCR tidak menggagalkan pencocokan
        return d.replace(Regex("\\p{M}+"), "").lowercase().filter { it.isLetterOrDigit() }.map { ch ->
            when (ch) {
                '1', 'l' -> 'i'
                '0' -> 'o'
                '5' -> 's'
                '8' -> 'b'
                else -> ch
            }
        }.joinToString("")
    }

    private fun lev(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + (if (a[i - 1] == b[j - 1]) 0 else 1))
                prev = tmp
            }
        }
        return dp[b.length]
    }

    // Cari nick di dalam teks yang bercampur kata lain: kata judul dibuang, lalu cocokkan sebagian tulisan (kemiripan minimal 80%)
    private fun nickInText(texts: List<String>, want: String): Boolean {
        val b = normNick(want)
        if (b.length < 2) return true
        val hay = normNick(texts.joinToString(" ")).replace("zonapribadi", "").replace("pengaturan", "")
        if (hay.contains(b)) return true
        for (len in maxOf(2, b.length - 1)..(b.length + 1)) {
            var i = 0
            while (i + len <= hay.length) {
                val sub = hay.substring(i, i + len)
                val sim = 1.0 - lev(sub, b).toDouble() / maxOf(sub.length, b.length)
                if (sim >= 0.8) return true
                i++
            }
        }
        return false
    }

    // Tanpa memperhatikan aksen dan huruf besar-kecil; kemiripan minimal 80%
    private fun nickMatch(texts: List<String>, want: String): Boolean {
        val b = normNick(want)
        if (b.isEmpty()) return true
        val joined = normNick(texts.joinToString(""))
        if (b.length >= 3 && joined.contains(b)) return true
        for (t in texts) {
            val a = normNick(t)
            if (a.length < 2) continue
            val sim = 1.0 - lev(a, b).toDouble() / maxOf(a.length, b.length)
            if (sim >= 0.8) return true
        }
        return false
    }

    // ---------- screenshot before / after ----------

    // Simpan tangkapan layar apa adanya (untuk mencari penyebab popup yang muncul di tengah klaim)
    internal fun saveEventShot(s: Scr, name: String) {
        try {
            val b = s.bmp.copy(Bitmap.Config.ARGB_8888, false)
            if (saveShot(b, name)) log("Screenshot " + name + " disimpan (Pictures/VGKlaim)")
        } catch (_: Throwable) {
        }
    }

    private fun saveShot(bmp: Bitmap, name: String): Boolean {
        val ctx = Engine.app ?: return false
        try {
            val res = ctx.contentResolver
            try {
                // Hapus nama polos dan juga salinan bernomor milik sendiri (mis. "before (3).png") supaya tidak menumpuk
                val dot = name.lastIndexOf('.')
                val stem = if (dot > 0) name.substring(0, dot) else name
                val ext = if (dot > 0) name.substring(dot) else ""
                res.delete(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "(" + MediaStore.Images.Media.DISPLAY_NAME + "=? OR " + MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?) AND " +
                        MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?",
                    arrayOf(name, stem + " (%)" + ext, "Pictures/VGKlaim%")
                )
            } catch (_: Throwable) {
            }
            val cv = ContentValues()
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name)
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/VGKlaim")
            val uri = res.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return false
            res.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return true
        } catch (e: Throwable) {
            log("Gagal menyimpan " + name + ": " + e.javaClass.simpleName)
            return false
        }
    }
}
