package id.pribadi.vgklaim

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.PowerManager

object Engine {
    @Volatile var running = false
    @Volatile var status = "Berhenti"
    @Volatile var total = 0
    @Volatile var doneCount = 0
    // 0 = VG Klaim, 1 = Kirim BBC
    @Volatile var mode = 0

    internal class Stop(msg: String) : RuntimeException(msg)

    internal var app: Context? = null
    private var thread: Thread? = null
    private var wl: PowerManager.WakeLock? = null
    private var lastShot = 0L
    private var lastActive = 0L
    internal var serverT0 = 0L
    internal var gamePkg = ""

    internal val order = ArrayList<String>()
    internal val done = HashSet<String>()
    internal val skipped = HashSet<String>()
    internal var cur: String? = null

    // Kode server di daftar game: huruf s + angka (contoh s57094).
    // Nomor "Katelvira N" sengaja tidak dipakai (bisa salah ketik).
    private val SRV = Regex("s[0-9]{4,6}")
    private var flip = 0
    private var capN = 0
    @Volatile internal var readNo = 0
    private var gapSumMs = 0L
    private var gapN = 0
    private var capShotMs = 0L
    private var capOcrMs = 0L
    private var areaN = 0
    private var areaShotMs = 0L
    private var areaOcrMs = 0L
    private var lastW = 0
    private var lastH = 0
    private var blindX = -1f
    private var blindY = -1f
    private var blindWhy = ""
    private var topupTaps = 0
    private var topupBlockUntil = 0L
    private var lastTapX = -1000f
    private var lastTapY = -1000f
    private var lastTapT = 0L
    private var lastTapWhy = ""
    private var minGap = 170L   // dinaikkan otomatis (345, lalu 420) kalau sistem menolak interval pendek
    private var darkTaps = 0

    // TAHAP 1: area baca (pecahan layar: kiri, atas, kanan, bawah). Langkah yang sudah dikenal
    // hanya membaca area kecil, bukan seluruh layar. Angka dari screenshot layar 2400x1080.
    internal class Reg(val x0: Float, val y0: Float, val x1: Float, val y1: Float)

    private val R_MENU = Reg(0.04f, 0.08f, 0.27f, 0.99f)   // daftar menu kiri halaman Hadiah
    private val R_EVT = Reg(0.04f, 0.0f, 0.62f, 1.0f)      // judul halaman + menu kiri + judul besar (cek halaman Hadiah terbuka)
    private val R_PANEL = Reg(0.38f, 0.05f, 1.0f, 1.0f)    // panel kanan Hadiah (Klaim, Pergi, koin)
    internal val R_OK = Reg(0.20f, 0.60f, 0.80f, 1.0f)      // tombol OK / ketuk untuk lanjut
    private val R_PROFIL = Reg(0.0f, 0.10f, 0.46f, 1.0f)   // ID akun + tab kiri layar Profil
    private val R_AKUN = Reg(0.62f, 0.10f, 1.0f, 0.95f)    // tombol kanan Pengaturan Akun
    internal val R_SERVER = Reg(0.12f, 0.12f, 0.88f, 0.88f) // daftar karakter, tombol emas, popup sistem
    internal val R_BOTTOM = Reg(0.0f, 0.80f, 1.0f, 1.0f)    // strip bawah: Memuat Game + menu lobby
    internal val R_TOP = Reg(0.0f, 0.0f, 1.0f, 0.14f)
    private val R_ROLE = Reg(0.55f, 0.0f, 1.0f, 0.09f)     // "Role: ID akun" di kanan atas layar Memuat Game
    private val R_ACCID = Reg(0.70f, 0.12f, 1.0f, 0.20f)  // "Account ID" di Pengaturan Akun
    private val R_ID = Reg(0.20f, 0.14f, 0.50f, 0.26f)     // baris "ID: ... (kode server)" di Profil, dibaca resolusi penuh       // strip atas: judul halaman (Pusat Bantuan)
    internal var acct: String = "-"
    internal var firstPending = false
    internal var lastClaimed: String? = null

    // Ambang pembacaan warna koin x20 (jumlah piksel); lihat log "Koin x20: emas=..., titik merah=..."
    // Diuji pada screenshot: belum/siap = 15.000-18.000 piksel emas, sudah diklaim = ~2.500 (hanya lencana centang);
    // titik merah koin siap = ~69 piksel, selain itu 0.
    private val GOLD_MIN = 7000
    private val RED_MIN = 25
    private val GRAY_MIN = 10000
    private var lastXx = -999f
    private var lastXy = -999f
    private var xRepeat = 0
    private var xBlockUntil = 0L

    // Posisi koin x20 di halaman Masukan Advance Server (persen layar). Perkiraan dari screenshot.
    private val COIN_X = 0.773f
    private val COIN_Y = 0.537f
    // Lencana kuning angka romawi I di halaman "Keuntungan Vanguard" (persen layar, sama di dua ukuran screenshot).
    // Panel menu ini dibaca dari x 26% supaya tulisan "Klaim lain kali 0h 0j 0m" di kiri bawah panel ikut terbaca
    private val BENEFIT_X = 0.459f
    private val BENEFIT_Y = 0.712f
    private val R_BENEFIT = Reg(0.26f, 0.08f, 0.92f, 0.99f)

    // Ikon petir (tab "Hadiah") di sisi kiri layar Event, persen layar dari screenshot.
    // Posisinya hampir sama dengan ikon Event di lobby.
    private val PETIR_X = 0.063f
    private val PETIR_Y = 0.51f

    fun start(ctx: Context, m: Int = 0): String? {
        Prefs.init(ctx)
        if (running) return "Sudah berjalan"
        if (Prefs.serverCount < 2) return "Isi Jumlah server dulu (angka 2 atau lebih)"
        if (ClaimService.inst == null) return "Aktifkan dulu Aksesibilitas Klaim & Kirim (tab Pengaturan)"
        if (m == 1) {
            val err = BbcEngine.validate()
            if (err != null) return err
        }
        mode = m
        app = ctx.applicationContext
        Matcher.reload(ctx.applicationContext)
        frameSig = null
        frameChangedAt = 0L
        running = true
        status = "Berjalan"
        val fe = KeepAliveService.start(ctx.applicationContext)
        if (fe != null) log("Layanan latar gagal dimulai (" + fe + "). Klaim tetap jalan tanpa layanan latar.")
        else log("Layanan latar dimulai (notifikasi Klaim & Kirim berjalan)")
        total = 0
        doneCount = 0
        lastActive = now()
        thread = Thread { runMain() }.also {
            it.isDaemon = true
            it.start()
        }
        return null
    }

    fun stop() {
        running = false
        status = "Berhenti"
        thread?.interrupt()
        app?.let { KeepAliveService.stop(it) }
    }

    // Gaya titik melayang hasil Diagnosa: 0 tanpa titik, 1 putih 14dp, 2 putih kecil 2dp,
    // 3 hampir transparan (5%), 4 transparan penuh
    private fun applyPerf() {
        val m = if (Prefs.dotAuto) Prefs.dotStyle else 0
        if (m >= 1) {
            ClaimService.inst?.dot(m)
            log("Titik melayang gaya " + m + " aktif (" + dotName(m) + ")")
        }
    }

    private fun releasePerf() {
        ClaimService.inst?.dot(0)
    }

    private fun dotName(m: Int): String = when (m) {
        1 -> "putih 14 dp"
        2 -> "putih kecil 2 dp"
        3 -> "putih hampir transparan 5%"
        4 -> "1 piksel tanpa warna"
        5 -> "14 dp tanpa warna"
        else -> "tanpa titik"
    }

    private fun runMain() {
        val ctx = app ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VGKlaim:klaim")
            wl?.acquire(3L * 60 * 60 * 1000)
        } catch (_: Throwable) {
        }
        try {
            applyPerf()
            if (mode == 1) {
                BbcEngine.main()
                status = "Selesai"
                showBanner(false)
            } else {
                main()
                status = "Selesai"
                log("SELESAI. Server terklaim hari ini: " + doneCount + " dari " + total)
                showBanner(false)
            }
        } catch (e: Stop) {
            status = "Berhenti"
            log("Berhenti: " + e.message)
            if (mode == 0 && e.message != "Dihentikan") BbcEngine.captureProblem(e.message ?: "")
            showBanner(true)
        } catch (e: InterruptedException) {
            status = "Berhenti"
            log("Dihentikan")
            showBanner(true)
        } catch (e: Throwable) {
            status = "Error"
            log("Error: " + e.toString())
            showBanner(true)
        } finally {
            // Catatan Cabang dikirim di latar belakang: tunggu antreannya habis (maks 3 detik) supaya catatan terakhir tidak hilang
            try {
                CatatanLink.drain(3000L)
            } catch (_: Throwable) {
            }
            running = false
            releasePerf()
            app?.let { KeepAliveService.stop(it) }
            try {
                wl?.release()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun now(): Long = System.currentTimeMillis()

    internal fun log(m: String) = AppLog.add(m)

    internal fun alive() {
        if (!running) throw Stop("Dihentikan")
        if (now() - lastActive > 20 * 60_000L) throw Stop("20 menit tanpa aktivitas")
    }

    internal fun sleepMs(ms: Long) {
        var left = ms
        while (left > 0) {
            if (!running) throw Stop("Dihentikan")
            val s = if (left > 200) 200L else left
            val t0 = now()
            Thread.sleep(s)
            val dt = now() - t0
            if (dt > s + 2500L) {
                log("Peringatan: proses tertahan " + dt + " ms saat menunggu " + s + " ms (mungkin dibekukan/dibatasi sistem, cek pengaturan baterai)")
            }
            left -= s
        }
    }

    internal fun sleepS(sec: Double) = sleepMs((sec * 1000).toLong())

    private fun speed(): Double = Prefs.speed.toDouble().coerceIn(1.0, 3.0)

    private fun rect(b: Bitmap, r: Reg): Rect {
        val x0 = (b.width * r.x0).toInt().coerceIn(0, b.width - 40)
        val y0 = (b.height * r.y0).toInt().coerceIn(0, b.height - 40)
        val x1 = (b.width * r.x1).toInt().coerceIn(x0 + 32, b.width)
        val y1 = (b.height * r.y1).toInt().coerceIn(y0 + 32, b.height)
        return Rect(x0, y0, x1, y1)
    }

    private fun setBlind(x: Float, y: Float, why: String) {
        blindX = x
        blindY = y
        blindWhy = why
    }

    private fun clearBlind() {
        blindX = -1f
    }

    // Screenshot + OCR. reg = null: baca layar penuh. reg diisi: baca hanya area itu (lebih cepat).
    // ---------- Deteksi layar beku (Mobile Legends lag/crash) ----------
    // Layar dibandingkan lewat titik contoh. Hitungan beku direset oleh perubahan layar APA PUN, jadi lag yang masih
    // bergerak (bilah memuat, animasi) tidak pernah terhitung. Hanya berhenti kalau layar benar-benar diam selama batas
    private var frameSig: IntArray? = null
    private var frameChangedAt = 0L

    private fun trackFrame(bmp: Bitmap) {
        if (!running) return
        try {
            val w = bmp.width
            val h = bmp.height
            val cols = 24
            val rows = 14
            val sig = IntArray(cols * rows)
            var k = 0
            for (j in 0 until rows) {
                val y = (h - 1) * (j + 1) / (rows + 1)
                for (i in 0 until cols) {
                    val x = (w - 1) * (i + 1) / (cols + 1)
                    val c = bmp.getPixel(x, y)
                    sig[k++] = (((c shr 16) and 255) * 3 + ((c shr 8) and 255) * 6 + (c and 255)) / 10
                }
            }
            val ref = frameSig
            var changed = ref == null
            if (ref != null) {
                var diff = 0
                for (n in sig.indices) {
                    val d = sig[n] - ref[n]
                    if (d > 10 || d < -10) diff++
                }
                changed = diff >= 2
            }
            if (changed) {
                frameSig = sig
                frameChangedAt = now()
            }
        } catch (_: Throwable) {
        }
    }

    private fun checkFrozen() {
        if (!running) return
        val sec = Prefs.lagSec
        if (sec <= 0 || frameChangedAt == 0L) return
        val lim = (if (sec < 20) 20 else sec) * 1000L
        val idle = now() - frameChangedAt
        if (idle <= lim) return
        frameChangedAt = now()
        val msg = "Mobile Legends sedang lag/crash (layar tidak berubah " + (idle / 1000L) + " detik)"
        log(msg)
        try {
            BbcEngine.captureProblem(msg)
        } catch (_: Throwable) {
        }
        throw Stop(msg)
    }

    internal fun cap(reg: Reg? = null): Scr {
        var tries = 0
        var recovered = false
        var blindDone = false
        var lastLoop = now()
        var rateHits = 0
        while (true) {
            alive()
            val svc = ClaimService.inst ?: throw Stop("Aksesibilitas mati")
            val gap = minGap - (now() - lastShot)
            if (gap > 0) sleepMs(gap)
            val startAt = now()
            if (lastShot > 0L && startAt - lastShot < 3000L) {
                gapSumMs += startAt - lastShot
                gapN++
            }
            lastShot = startAt
            val t1 = now()
            if (tries > 0 && t1 - lastLoop > 8000L) {
                log("Peringatan: jeda antar percobaan screenshot " + (t1 - lastLoop) + " ms (normalnya sekitar 4000). Proses mungkin ditahan sistem")
            }
            lastLoop = t1
            val bmp = svc.shot()
            val t2 = now()
            if (bmp != null) {
                lastW = bmp.width
                lastH = bmp.height
                trackFrame(bmp)
                checkFrozen()
                val rc = if (reg != null) rect(bmp, reg) else null
                var lines = Ocr.read(bmp, rc)
                if (lines == null) {
                    log("OCR gagal, mencoba lagi")
                    lines = Ocr.read(bmp, rc)
                    if (lines == null) log("OCR gagal dua kali, layar dianggap kosong")
                }
                val t3 = now()
                readNo++
                log("    baca #" + readNo + ": screenshot " + (t2 - t1) + " ms, OCR " + (t3 - t2) + " ms (" + (if (reg == null) "layar penuh" else "area") + "), " + (lines?.size ?: 0) + " baris")
                if (reg == null) {
                    capN++
                    capShotMs += t2 - t1
                    capOcrMs += t3 - t2
                } else {
                    areaN++
                    areaShotMs += t2 - t1
                    areaOcrMs += t3 - t2
                }
                if (tries > 0) log("Screenshot pulih setelah " + tries + " kegagalan berturut-turut")
                if (t3 - t1 > 3000L) {
                    log("Baca layar lambat: " + (t3 - t1) + " ms (screenshot " + (t2 - t1) + ", OCR " + (t3 - t2) + ")")
                }
                return Scr(bmp, lines ?: emptyList())
            }
            if (svc.lastShotError.startsWith("kode 3") && rateHits < 5) {
                rateHits++
                val nextGap = if (minGap < 345L) 345L else if (minGap < 420L) 420L else minGap
                if (nextGap != minGap) {
                    minGap = nextGap
                    log("Jeda screenshot dinaikkan ke " + nextGap + " ms (sistem menolak interval pendek)")
                }
                sleepMs(120)
                continue
            }
            tries++
            if (tries == 3) {
                log("Screenshot gagal 3 kali berturut-turut (alasan terakhir: " + svc.lastShotError + ")")
                if (blindX >= 0f && !blindDone && lastW > 0) {
                    blindDone = true
                    tapXY(lastW * blindX, lastH * blindY, blindWhy)
                }
            }
            if (tries == 6 && !recovered) {
                recovered = true
                log("Percobaan pemulihan: membawa Klaim & Kirim ke depan sebentar, lalu membuka game lagi")
                try {
                    val c = app
                    if (c != null) {
                        val i = Intent(c, MainActivity::class.java)
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        svc.startActivity(i)
                    }
                    sleepS(2.0)
                    launch()
                    sleepS(3.0)
                } catch (e: Stop) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Throwable) {
                    log("Pemulihan gagal: " + e.javaClass.simpleName)
                }
            }
            if (tries >= 12) {
                throw Stop("Screenshot terus gagal 12 kali berturut-turut. Alasan terakhir: " + svc.lastShotError + ". Lihat baris 'Screenshot GAGAL' di atas.")
            }
            sleepS(1.0)
        }
    }

    private fun resetStats() {
        gapSumMs = 0L
        gapN = 0
        capN = 0
        capShotMs = 0L
        capOcrMs = 0L
        areaN = 0
        areaShotMs = 0L
        areaOcrMs = 0L
    }

    private fun statLine(): String {
        val nf = if (capN == 0) 1 else capN
        val na = if (areaN == 0) 1 else areaN
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / 1048576L
        return "layar penuh rata-rata " + ((capShotMs + capOcrMs) / nf) + " ms (screenshot " + (capShotMs / nf) +
            ", OCR " + (capOcrMs / nf) + ") x " + capN +
            "; area kecil rata-rata " + ((areaShotMs + areaOcrMs) / na) + " ms (screenshot " + (areaShotMs / na) +
            ", OCR " + (areaOcrMs / na) + ") x " + areaN +
            "; jarak antar baca rata-rata " + (gapSumMs / (if (gapN == 0) 1 else gapN)) + " ms (jeda minimal " + minGap + " ms)" +
            "; memori " + used + "/" + (rt.maxMemory() / 1048576L) + " MB"
    }

    // Jeda setelah ketukan sesuai pengaturan (milidetik). 0 berarti tanpa jeda.
    private fun stepWait() {
        val ms = Prefs.stepMs.toLong().coerceIn(0L, 3000L)
        if (ms > 0L) sleepMs(ms)
    }

    // repeat=true: ketukan berulang di titik sama memang disengaja (tidak dianggap dobel)
    internal fun tapXY(x: Float, y: Float, why: String, repeat: Boolean = false) {
        alive()
        val dt = now() - lastTapT
        if (!repeat && dt < 700L && why == lastTapWhy && Math.abs(x - lastTapX) < 60f && Math.abs(y - lastTapY) < 60f) {
            log("Ketukan dobel dibatalkan (" + why + ", " + dt + " ms setelah ketukan di titik sama)")
            sleepMs(150)
            return
        }
        log("Ketuk: " + why + " @" + x.toInt() + "," + y.toInt())
        val svc = ClaimService.inst
        if (svc == null) {
            log("KETUKAN GAGAL (" + why + "): aksesibilitas mati")
            return
        }
        var ok = svc.tap(x, y)
        if (!ok && svc.lastGestureFail != "timeout") {
            log("Ketukan gagal (" + why + "): " + svc.lastGestureFail + ". Mengulang sekali")
            sleepMs(300)
            ok = svc.tap(x, y)
        }
        if (!ok) log("KETUKAN GAGAL (" + why + "): " + svc.lastGestureFail)
        lastTapX = x
        lastTapY = y
        lastTapT = now()
        lastTapWhy = why
        lastActive = now()
        stepWait()
    }

    internal fun tapLine(l: Line, why: String) = tapXY(l.cx, l.cy, why)

    // v27: tap tanpa stepWait — untuk dismiss cepat (tutup X, back dari popup)
    internal fun tapXYFast(x: Float, y: Float, why: String) {
        alive()
        log("Ketuk (fast): $why @${x.toInt()},${y.toInt()}")
        val svc = ClaimService.inst
        if (svc == null) {
            log("KETUKAN GAGAL ($why): aksesibilitas mati")
            return
        }
        var ok = svc.tap(x, y)
        if (!ok && svc.lastGestureFail != "timeout") {
            sleepMs(200)
            ok = svc.tap(x, y)
        }
        if (!ok) log("KETUKAN GAGAL ($why): ${svc.lastGestureFail}")
        lastTapX = x; lastTapY = y; lastTapT = now(); lastTapWhy = why; lastActive = now()
        // Tidak ada stepWait() — caller bertanggung jawab menunggu jika perlu
    }

    internal fun back() {
        ClaimService.inst?.back()
        lastActive = now()
        stepWait()
    }

    /**
     * v27: Back tanpa stepWait — untuk dismissal cepat (kembali dari popup, ketuk X).
     * Digunakan saat kita tidak perlu menunggu animasi selesai sebelum aksi berikutnya
     * (misalnya setelah konfirmasi TCP, atau ketika polling OCR yang mendeteksi perubahan).
     */
    internal fun backFast() {
        ClaimService.inst?.back()
        lastActive = now()
        // Tidak ada stepWait() — caller bertanggung jawab menunggu jika perlu
    }

    internal fun doSwipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long, why: String) {
        val svc = ClaimService.inst
        if (svc == null) {
            log("GESERAN GAGAL (" + why + "): aksesibilitas mati")
            return
        }
        val ts = now()
        var ok = svc.swipe(x1, y1, x2, y2, ms)
        log("    geser (" + why + "): " + (now() - ts) + " ms (durasi " + ms + " ms)" + (if (ok) "" else ", gagal"))
        if (!ok && svc.lastGestureFail != "timeout") {
            log("Geseran gagal (" + why + "): " + svc.lastGestureFail + ". Mengulang sekali")
            sleepS(0.3)
            ok = svc.swipe(x1, y1, x2, y2, ms)
        }
        if (!ok) log("GESERAN GAGAL (" + why + "): " + svc.lastGestureFail)
    }

    private fun doSwipeHold(x1: Float, y1: Float, x2: Float, y2: Float, moveMs: Long, holdMs: Long, why: String) {
        val svc = ClaimService.inst
        if (svc == null) {
            log("GESERAN GAGAL (" + why + "): aksesibilitas mati")
            return
        }
        val ts = now()
        var ok = svc.swipeHold(x1, y1, x2, y2, moveMs, holdMs)
        log("    geser tahan (" + why + "): " + (now() - ts) + " ms (geser " + moveMs + " ms, tahan " + holdMs + " ms)" + (if (ok) "" else ", gagal"))
        if (!ok && svc.lastGestureFail != "timeout") {
            log("Geseran gagal (" + why + "): " + svc.lastGestureFail + ". Mengulang sekali")
            sleepMs(300)
            ok = svc.swipeHold(x1, y1, x2, y2, moveMs, holdMs)
        }
        if (!ok) log("GESERAN GAGAL (" + why + "): " + svc.lastGestureFail)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        doSwipe(x1, y1, x2, y2, 380, "geser menu")
        sleepMs(450)
    }

    // Posisi tulisan Event di pembacaan lobi terakhir (untuk memastikan lobi sudah berhenti bergeser sebelum Event diketuk)
    private var lobbyEvX = -1f
    private var lobbyEvY = -1f
    private var lobbyEvT = 0L

    internal fun isLobby(s: Scr): Boolean {
        val keys = Prefs.lobbyKeys.split(",").map { Ocr.norm(it) }.filter { it.isNotEmpty() }
        val n = keys.count { s.all.contains(it) }
        val ok = n >= Prefs.lobbyMin
        if (ok) {
            val e = s.exact("event")
            if (e != null) {
                lobbyEvX = e.cx
                lobbyEvY = e.cy
                lobbyEvT = now()
            }
        }
        return ok
    }

    // Tanda halaman Event sendiri (menu kirinya): nama menu klaim dan judul berita. Dua tanda atau lebih = halaman Event
    private val EVENT_MARKS = listOf(
        "vanguardcoinsupply", "masukanadvanceserver", "hadiahpembaruan", "hadiahkemenangan", "hadiahrank",
        "pestaakhirpekan", "verifikasiusia", "karnavalpromo", "festivalpemuda", "bonusgratis", "farmpals", "mainbareng", "cobamodebaru"
    )

    internal fun eventMarks(s: Scr): Int = EVENT_MARKS.count { s.all.contains(it) }

    // "pembaruan"/"pembaharuan" juga cocok dengan banner notifikasi "Pembaruan Fitur Galeri" yang nongol
    // permanen di pojok kiri bawah lobby (bukan halaman event sungguhan) — itu bikin eventOpen() salah
    // positif terus-menerus di lobby normal, sehingga kode berulang kali menekan Back (bukan ketuk avatar)
    // dan Back itulah yang memicu dialog "Keluar". Dikecualikan di sini dengan cek "fiturgaleri".
    internal fun eventOpen(s: Scr): Boolean =
        s.has("vanguardcoin", "coinsupply", "masukanadvance") ||
        ((s.has("pembaruan") || s.has("pembaharuan")) && !s.has("fiturgaleri"))

    // Nama server yang sah: hanya nomor dalam rentang Pengaturan (awalnya s57092 sampai s57115).
    // OCR yang kehilangan satu digit (misalnya s5094) diperbaiki kalau hanya ada SATU nomor dalam rentang yang cocok.
    private fun fixSrv(raw: String): String? {
        val lo = Prefs.serverMin
        val hi = Prefs.serverMax
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return null
        val len = lo.toString().length
        if (digits.length == len) {
            val n = digits.toIntOrNull() ?: return null
            return if (n in lo..hi) "s" + digits else null
        }
        if (digits.length == len - 1) {
            val cands = LinkedHashSet<Int>()
            for (i in 0..digits.length) {
                for (d in 0..9) {
                    val v = (digits.substring(0, i) + d + digits.substring(i)).toIntOrNull() ?: continue
                    if (v in lo..hi) cands.add(v)
                }
            }
            if (cands.size == 1) return "s" + cands.first()
        }
        return null
    }

    internal fun serverNums(s: Scr): LinkedHashMap<String, Line> {
        // Baris di atas judul "Semua Server" (bagian "Server Saat Ini") tidak ikut dihitung
        val hdr = s.find("semuaserver")
        val minY: Float = hdr?.cy ?: -1f
        val sorted = s.lines
            .filter { it.cy > minY && it.cy > s.h * 0.17f && it.cy < s.h * 0.70f && SRV.containsMatchIn(it.norm) }
            .sortedWith(compareBy({ (it.cy / 40f).toInt() }, { it.cx }))
        val m = LinkedHashMap<String, Line>()
        for (l in sorted) {
            val raw = SRV.find(l.norm)?.value ?: continue
            val k = fixSrv(raw) ?: continue
            if (!m.containsKey(k)) m[k] = l
        }
        return m
    }

    internal fun isServerList(s: Scr): Boolean =
        s.has("serversaatini") || serverNums(s).size >= 3

    internal fun readCurrent(s: Scr): String? {
        val h = s.find("serversaatini")
        if (h != null) {
            val h2 = s.find("semuaserver")
            val maxY: Float = h2?.cy ?: (h.cy + s.h * 0.15f)
            val c = s.lines
                .filter { it.cy > h.cy && it.cy < maxY }
                .sortedBy { it.cy }
                .mapNotNull { l -> SRV.find(l.norm)?.value?.let { v -> fixSrv(v) } }
                .firstOrNull()
            if (c != null) return c
        }
        val m = Regex("serversaatini(?:[0-9]{4,6})?(s[0-9]{4,6})").find(s.all)
        return m?.groupValues?.get(1)?.let { v -> fixSrv(v) }
    }

    private fun setAccount(id: String, from: String) {
        if (id == acct) return
        acct = id
        done.clear()
        if (mode == 1) {
            done.addAll(Prefs.bbcUsed(acct))
            log("Akun terbaca dari " + from + ": ID " + acct + " (server yang sudah dipakai kirim BBC: " + done.size + ")")
        } else {
            done.addAll(Prefs.doneToday(acct))
            refreshCount()
            log("Akun terbaca dari " + from + ": ID " + acct + " (server selesai hari ini: " + done.size + ")")
        }
        CatatanLink.flush()
    }

    // Layar Profil menulis "ID: 2281758175 (57102)" -> (ID akun, kode server saat ini)
    private fun parseProfile(s: Scr): Pair<String, String>? = parseProfileLines(s.lines)

    private fun parseProfileLines(lines: List<Line>): Pair<String, String>? {
        val re = Regex("([0-9]{6,12})\\s*\\(\\s*([0-9]{4,6})\\s*\\)")
        for (l in lines) {
            val m = re.find(l.text) ?: continue
            return Pair(m.groupValues[1], "s" + m.groupValues[2])
        }
        return null
    }

    private fun readProfileInfo(s: Scr) {
        val lo = parseProfile(s)
        val hiLines = Ocr.read(s.bmp, rect(s.bmp, R_ID), 100)
        val hi = if (hiLines != null) parseProfileLines(hiLines) else null
        if (hi != null && lo != null && hi != lo) {
            log("Baca Profil: resolusi penuh " + hi.first + " (" + hi.second + ") beda dengan baca cepat " + lo.first + " (" + lo.second + "). Memakai resolusi penuh")
        }
        val p = hi ?: lo ?: return
        setAccount(p.first, "Profil")
        val lc = lastClaimed
        if (lc != null && lc != p.second) {
            log("Peringatan: server di Profil " + p.second + " tidak sama dengan yang baru diklaim (" + lc + "). Pergantian server mungkin gagal, " + lc + " dicatat belum selesai.")
            done.remove(lc)
            Prefs.removeDone(lc, acct)
            refreshCount()
        }
        lastClaimed = null
        cur = p.second
    }

    // Role di layar Memuat Game = ID akun (sama dengan ID di Profil)
    private fun parseRole(lines: List<Line>): String? {
        val re = Regex("(?i)role\\D{0,4}([0-9]{6,12})")
        for (l in lines) {
            val m = re.find(l.text) ?: continue
            return m.groupValues[1]
        }
        return null
    }

    private fun readRole(s: Scr): Boolean {
        val l = Ocr.read(s.bmp, rect(s.bmp, R_ROLE), 100) ?: return false
        val id = parseRole(l) ?: return false
        setAccount(id, "layar Memuat Game (Role)")
        return true
    }

    // "Account ID: ..." di layar Pengaturan Akun, dibaca resolusi penuh di strip tipis.
    // Kalau ID sudah diketahui dari layar loading, hanya dicocokkan (beda = peringatan di log).
    private fun readAccountId(s: Scr) {
        val hi = Ocr.read(s.bmp, rect(s.bmp, R_ACCID), 100)
        val txt = if (hi != null) hi.joinToString("") { it.norm } else ""
        val re = Regex("accountid([0-9]{6,12})")
        val m = re.find(txt) ?: re.find(s.all) ?: return
        val id = m.groupValues[1]
        if (acct == "-") {
            setAccount(id, "Pengaturan Akun")
        } else if (acct != id) {
            log("Peringatan: ID dari layar loading (" + acct + ") beda dengan Account ID di Pengaturan Akun (" + id + ")")
        }
    }

    // Layar Pengaturan Akun: ada tombol "Pusat Akun"/"Ganti Akun", atau judul "PENGATURAN AKUN" di bagian atas.
    // (Di layar Profil, "Pengaturan Akun" hanyalah tab di sisi kiri bawah.)
    internal fun isAccount(s: Scr): Boolean {
        if (s.has("pusatakun", "gantiakun")) return true
        return s.lines.any { it.norm.contains("pengaturanakun") && it.cy < s.h * 0.12f }
    }

    // Tab menuju Pengaturan Akun di layar Profil (namanya "Akun" di versi lama, "Pengaturan Akun" di versi baru)
    private fun akunTab(a: Scr): Pair<Float, Float> {
        val l = a.lines.firstOrNull { it.norm.contains("pengaturanakun") && it.cx < a.w * 0.25f }
            ?: a.lines.firstOrNull { it.norm == "pengaturan" && it.cx < a.w * 0.25f && it.cy > a.h * 0.5f }
            ?: a.lines.firstOrNull { it.norm == "akun" && it.cx < a.w * 0.25f && it.cy > a.h * 0.5f }
        return if (l != null) Pair(l.cx, l.cy) else Pair(a.w * 0.105f, a.h * 0.745f)
    }

    // Popup besar "Fitur ... Telah Hadir!" di tengah layar: tidak punya tombol X, hanya bisa ditutup dengan Back.
    // Tooltip kecil di bagian atas ("Fitur Riwayat Like telah hadir.") tidak dihitung: Back pada tooltip bisa keluar dari Profil.
    private fun featurePopup(s: Scr): Boolean =
        s.lines.any { it.norm.contains("telahhadir") && it.cy > s.h * 0.15f && it.cy < s.h * 0.55f }

    internal fun isProfile(s: Scr): Boolean =
        s.has("youthcare", "kartunama") || (s.has("album") && s.has("riwayat"))

    // Panah kembali di pojok kiri atas (persen layar, dari screenshot)
    internal fun tapArrow(s: Scr) {
        val x = if (isServerList(s)) 0.16f else 0.097f
        tapXY(s.w * x, s.h * 0.045f, "panah kembali")
    }

    // Ketuk template X, tapi berhenti kalau X yang sama diketuk berulang tanpa hasil
    internal fun tapX(s: Scr): Boolean {
        if (now() < xBlockUntil) return false
        val x = Matcher.findPrefix(s, "x") ?: return false
        if (Math.abs(x.x - lastXx) < 40f && Math.abs(x.y - lastXy) < 40f) xRepeat++
        else {
            xRepeat = 0
            lastXx = x.x
            lastXy = x.y
        }
        if (xRepeat >= 2) {
            xBlockUntil = now() + 60000L
            xRepeat = 0
            log("Template X cocok di titik yang sama berulang kali tanpa menutup apa pun. X diabaikan 60 detik (template X mungkin terlalu longgar, potong ulang lebih rapat).")
            return false
        }
        tapXYFast(x.x, x.y, "tutup X") // v27: fast, tidak ada stepWait
        return true
    }

    // true kalau sudah ada popup yang muncul (dan ditangani) sejak mulai menunggu lobby.
    // Kalau sudah ada, waktu tunggu lobby tidak dipakai lagi (popupnya sudah keluar sebelum lobby).
    @Volatile private var popupSeen = false

    internal fun popups(s: Scr): Boolean {
        val r = popupsRaw(s)
        if (r) popupSeen = true
        return r
    }

    // Popup "Mastery Code": menutupi lobby, tanpa tombol X, tidak bisa ditutup dengan Back, hilang sendiri dalam beberapa detik.
    // Jangan mengetuk apa pun; tunggu sampai tulisannya hilang (maksimal 6 detik).
    internal fun waitMasteryCode() {
        log("Popup Mastery Code (tanpa tombol, hilang sendiri): menunggu tanpa mengetuk")
        val tw = now()
        while (now() - tw < 6000L) {
            alive()
            if (!cap().has("masterycode")) return
        }
        log("Popup Mastery Code masih terlihat setelah 6 detik")
    }

    // Popup "Hero Guide" (Want to gain an edge? / set the pace? / control the battlefield?), semua varian role.
    // Ditutup lewat X di pojok kanan atas. Tombol GO dan empat tombol biru TIDAK disentuh (membuka halaman panduan)
    // Popup ini muncul berurutan (satu per role) tiap kali ditutup. Karena itu X diketuk 3 kali berturut-turut tanpa membaca layar
    // di antaranya (membaca layar tiap ketukan lebih lambat). Kalau masih terlihat sesudah 3 ketukan, putaran berikutnya mengetuk lagi
    internal fun closeHeroGuide(s: Scr): Boolean {
        if (!s.has("startbylearningyourhero")) return false
        for (i in 0 until 3) {
            tapXY(s.w * 0.845f, s.h * 0.12f, "tutup X (popup Hero Guide) " + (i + 1) + "/3", true)
            if (i < 2) {
                // Popup ini hilang begitu X terketuk. Ketukan berikutnya tanpa melihat layar jatuh di lobi, tepat di strip
                // pengumuman dan tombol kamera (x 85%, y 12%), dan membuka menu Rekam/Video Saya. Jadi sebelum mengetuk lagi,
                // layar dibaca: lanjut mengetuk HANYA kalau popup Hero Guide masih terlihat. Popup berikutnya (role lain)
                // yang muncul belakangan ditangani putaran baca berikutnya
                sleepMs(150)
                if (!cap().has("startbylearningyourhero")) break
            }
        }
        return true
    }

    // Dialog "Pilih Hero" (muncul kalau tombol Top Up Sekarang di popup Hadiah Top Up Pertama terketuk): menelan semua ketukan,
    // termasuk ketukan di X popup di belakangnya. X-nya ada di kanan atas judul dialog (sekitar 80% lebar layar).
    // Diketuk sekali lalu ditunggu sampai hilang; kalau masih ada, Back sekali. Maksimal 2 percobaan beruntun
    private var heroDlgTaps = 0

    internal fun closePilihHero(s: Scr): Boolean {
        val t = s.find("pilihhero") ?: return false
        if (heroDlgTaps >= 2) {
            heroDlgTaps = 0
            log("Dialog Pilih Hero tidak menutup setelah 2 percobaan")
            return false
        }
        heroDlgTaps++
        log("Dialog Pilih Hero muncul dan menelan ketukan, ditutup dengan X-nya")
        tapXY(s.w * 0.80f, t.cy, "tutup X (dialog Pilih Hero)", true)
        val t0 = now()
        var gone = false
        while (now() - t0 < 1500L) {
            alive()
            if (!cap().has("pilihhero")) {
                gone = true
                break
            }
        }
        if (gone) {
            heroDlgTaps = 0
        } else {
            log("Dialog Pilih Hero masih terlihat, dicoba Back sekali")
            back()
            sleepMs(300)
        }
        popupSeen = true
        return true
    }

    private var luckyTaps = 0
    private var luckyBlockUntil = 0L

    private fun popupsRaw(s: Scr): Boolean {
        if (resourceFailPopup(s)) return true
        // Popup "Announcement" (muncul saat ganti server atau baru buka game): judul "Announcement",
        // body berisi "Update Versi" atau pemberitahuan lain, tombol "Got it" di bawah.
        // Footer "Saya telah membaca..." bisa memicu cek loading screen di awaitLobby, makanya
        // loading check sudah diperbaiki. Di sini popup ini ditangani sedini mungkin.
        if (s.has("announcement", "updateversi") && s.has("gotit")) {
            log("Popup Announcement muncul, mengetuk Got it")
            val btn = s.exact("gotit")
            if (btn != null) tapLine(btn, "Got it (Announcement)")
            else tapXY(s.w * 0.5f, s.h * 0.90f, "Got it (Announcement, posisi tetap)")
            sleepMs(500)
            return true
        }
        if (closeCamMenu(s)) return true
        if (leaveVideoPages(s)) return true
        if (s.has("masterycode")) {
            waitMasteryCode()
            return true
        }
        if (closeHeroGuide(s)) return true
        if (s.has("pilihhero") && closePilihHero(s)) return true
        if (s.has("bonuslogin") && !eventOpen(s) && !isLobby(s)) {
            log("Layar Bonus Login 9 Hari muncul, ditutup tanpa klaim")
            // v27: backFast() — tidak ada stepWait, respon lebih cepat
            if (flip++ % 2 == 0) tapArrow(s) else backFast()
            return true
        }
        // Popup "Bintang Keberuntungan (Super)" / penawaran khusus: judul di bagian atas, atau tulisan "Penawaran khusus" di
        // pita bawahnya. X emas ada di posisi yang sama dengan popup Top Up. Maksimal 3 ketukan, lalu diabaikan 60 detik
        val lk = s.find("bintangkeberuntungan")
        val lp = s.find("penawarankhusus")
        if ((lk != null && lk.cy < s.h * 0.2f) || (lp != null && lp.cy > s.h * 0.85f)) {
            if (now() < luckyBlockUntil) return false
            if (luckyTaps >= 3) {
                luckyBlockUntil = now() + 60_000L
                luckyTaps = 0
                log("Popup Bintang Keberuntungan tidak menutup setelah 3 ketukan X. Diabaikan 60 detik (cek posisi X: 85,6% / 9%)")
                return false
            }
            luckyTaps++
            tapXY(s.w * 0.856f, s.h * 0.09f, "tutup X (popup Bintang Keberuntungan)")
            waitPromoGone()
            return true
        }
        luckyTaps = 0
        val tu = s.find("hadiahtopup")
        if (tu != null && tu.cy < s.h * 0.18f) {
            if (now() < topupBlockUntil) return false
            if (topupTaps >= 3) {
                topupBlockUntil = now() + 60_000L
                topupTaps = 0
                log("Popup Hadiah Top Up Pertama tidak menutup setelah 3 ketukan X. Diabaikan 60 detik (cek posisi X: 85,6% / 7,4%)")
                return false
            }
            topupTaps++
            tapXY(s.w * 0.856f, s.h * 0.09f, "tutup X (Hadiah Top Up Pertama; tidak mengetuk Top Up Sekarang)")
            return true
        }
        topupTaps = 0
        if (tapX(s)) return true
        for (k in listOf("ketukuntukmelanjutkan", "ketukuntuk")) {
            val l = s.find(k)
            if (l != null) {
                tapLine(l, "lanjut")
                return true
            }
        }
        for (k in listOf("konfirmasi", "ok", "berikutnya", "lewati", "lanjut")) {
            val l = s.exact(k)
            if (l != null) {
                tapLine(l, k)
                return true
            }
        }
        if (s.has("hadiahselamatdatang", "datanguntukmu")) {
            val l = s.exact("klaim")
            if (l != null) {
                tapLine(l, "Klaim hadiah selamat datang")
                return true
            }
        }
        return false
    }

    // Popup "System Notice: Loading resources failed. Some resources are probably missing. Do you want to restart the game and
    // re-extract the resources?" Muncul saat layar Memuat Game, sebelum lobby. Ketuk Confirm (game restart dan ekstrak ulang resource).
    // Dibaca di area tengah layar (popup tidak masuk strip bawah). Tombol Confirm = emas, di kanan; Cancel = biru, di kiri.
    private var resFailLast = 0L
    private var resFailTaps = 0

    internal fun resourceFailPopup(s: Scr): Boolean {
        if (!s.has("loadingresourcesfailed", "probablymissing", "reextracttheresources", "restartthegameandreextract")) return false
        val b = s.exact("confirm")
        if (b != null) {
            resFailTaps++
            log("Popup System Notice (Loading resources failed) muncul saat memuat game, ketuk Confirm (" + resFailTaps + ")")
            tapLine(b, "Confirm (Loading resources failed)")
        } else {
            // Tulisan Confirm tidak terbaca: tombol emas ada di kanan bawah dialog (sekitar 60% lebar, 67% tinggi)
            resFailTaps++
            log("Popup System Notice terlihat tapi tulisan Confirm tidak terbaca, ketuk posisi tombol (" + resFailTaps + ")")
            tapXY(s.w * 0.60f, s.h * 0.67f, "Confirm (posisi tetap, Loading resources failed)")
        }
        popupSeen = true
        lastActive = now()
        sleepMs(1500)
        return true
    }

    // Cek popup di atas hanya tiap ~1,2 detik supaya OCR area tengah tidak memperlambat loop loading
    private fun checkResourceFail(): Boolean {
        if (now() - resFailLast < 1200L) return false
        resFailLast = now()
        return resourceFailPopup(cap(R_SERVER))
    }

    internal fun awaitLobby(maxSec: Int, needLoad: Boolean = false): Scr {
        // Titik tangkap #1: dari awal masuk (atau sesudah Ganti Server) sampai lobby terdeteksi.
        // Ini nyakup handshake auth (10200), token sesi 924E (10003), dan broadcast awal.
        PakatKirim.reset()
        PakatKirim.aktifkanTangkap("Masuk-GantiServer ke Lobby")
        popupSeen = false
        val t0 = now()
        var okCount = 0
        var relaunched = 0
        var quietLogged = false
        var loadLogged = false
        var loadSeen = false
        var roleTries = 0
        var lastBonusCheck = 0L
        var lastWaitLog = 0L
        val quietMs = 15_000L
        while (now() - t0 < maxSec * 1000L) {
            // Baca hanya strip bawah layar: cukup untuk mengenali "Memuat Game" dan menu lobby
            var s = cap(R_BOTTOM)
            lastActive = now()
            val elapsed = now() - t0
            if (elapsed > 60_000L + relaunched * 60_000L && relaunched < 2) {   // v20: 60s, 120s (was 100s, 200s)
                relaunched++
                log("Lobby belum muncul, membuka game lagi (" + relaunched + "/2)")
                launch()
                sleepS(5.0)
                continue
            }
            // Layar loading ("Memuat Game..." + tulisan persyaratan di bawahnya): jangan diketuk.
            // Popup Announcement juga punya "sayatelahmembaca" di footer, tapi dia punya "gotit" —
            // eksklusi !gotit mencegah false-positive: popup Announcement tidak akan dianggap loading screen.
            if (s.has("memuatgame", "sayatelahmembaca") && !s.has("gotit")) {
                okCount = 0
                loadSeen = true
                if (checkResourceFail()) continue
                if (acct == "-" && roleTries < 4) {
                    roleTries++
                    readRole(s)
                }
                if (!loadLogged) {
                    log("Game sedang memuat (tidak mengetuk apa pun)")
                    loadLogged = true
                }
                sleepMs(400)
                continue
            }
            // Setelah ganti server: lobby lama bisa terlihat sebentar sebelum game restart
            val tooEarly = needLoad && !loadSeen && elapsed < 25_000L
            if (isLobby(s) && !tooEarly) {
                okCount++
                if (okCount >= 2) {
                    log("Lobby terdeteksi — tunggu UI selesai load (4.5 detik)...")
                    sleepMs(4_500L)   // v20: lobby keywords muncul sebelum spinner hilang — tunggu UI interaktif
                    log("Lobby siap")
                    PakatKirim.reset()
                    BbcEngine.onLobbyDetected()
                    return s
                }
                sleepMs(250)
                continue
            }
            okCount = 0
            // Layar Bonus Login 9 Hari bisa muncul sebelum lobby (langsung setelah ganti server / buka game).
            // "klaim" muncul di strip bawah (tombol di tiap kartu, y≈85%). Konfirmasi layar penuh setiap 2 detik.
            // Langsung ketuk Back tanpa menunggu quietMs — layar ini hanya tampil setelah game selesai load.
            if (s.has("klaim") && now() - lastBonusCheck > 2000L) {
                lastBonusCheck = now()
                val full = cap()
                if (full.has("bonuslogin") && !isLobby(full)) {
                    log("Layar Bonus Login 9 Hari terdeteksi sebelum lobby, menutup dengan Back")
                    backFast() // v27: backFast() — tidak ada stepWait
                    loadSeen = true
                    sleepMs(600)
                    continue
                }
            }
            if (elapsed < quietMs || tooEarly) {
                // Game masih memuat: jangan mengetuk apa pun
                if (!quietLogged) {
                    log("Game sedang loading, menunggu (tidak mengetuk apa pun)")
                    quietLogged = true
                }
                // Log periodik tiap 10 detik supaya tidak keliatan diam/macet
                if (now() - lastWaitLog > 10_000L) {
                    log("Masih nunggu game selesai load... (${elapsed / 1000}s dari ${maxSec}s maks)")
                    lastWaitLog = now()
                }
                if (checkResourceFail()) continue
                sleepMs(400)
                continue
            }
            // Strip bawah tidak cukup mengenali layar: baca layar penuh
            s = cap()
            // Layar loading masih muncul di baca penuh (quietMs terlewat tapi game belum selesai load)
            if (s.has("memuatgame") || (s.has("sayatelahmembaca") && !s.has("gotit"))) {
                log("Masih memuat game (layar penuh terdeteksi), tunggu lagi...")
                loadSeen = true
                sleepMs(800)
                continue
            }
            // OCR membaca panel floating VGKlaim sendiri (bukan layar game)
            // — terjadi ketika titik melayang ter-expand dan menutupi MLBB
            if (s.all.contains("kirimbbcklaimvg") || s.all.contains("logberanda")) {
                log("OCR baca panel VGKlaim sendiri (panel floating aktif?) — buka MLBB ke depan...")
                launch()
                sleepMs(1500)
                continue
            }
            if (isLobby(s) && !eventOpen(s) && !isServerList(s)) {
                okCount++
                if (okCount >= 2) {
                    log("Lobby terdeteksi")
                    PakatKirim.reset()
                    BbcEngine.onLobbyDetected()
                    return s
                }
                sleepMs(250)
                continue
            }
            if (!popups(s)) {
                log("Menunggu layar dikenali... teks: " + s.all.take(200))
                sleepMs(500)
            }
        }
        throw Stop("Lobby tidak terdeteksi (jalankan Diagnosa di tab Log dan kirim lognya)")
    }

    private fun lum(c: Int): Int {
        val r = (c shr 16) and 255
        val g = (c shr 8) and 255
        val b = c and 255
        return (r * 30 + g * 59 + b * 11) / 100
    }

    internal fun maxLum(bmp: Bitmap, r: Rect): Int {
        var m = 0
        val x0 = r.left.coerceIn(0, bmp.width - 1)
        val x1 = r.right.coerceIn(x0 + 1, bmp.width)
        val y0 = r.top.coerceIn(0, bmp.height - 1)
        val y1 = r.bottom.coerceIn(y0 + 1, bmp.height)
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val l = lum(bmp.getPixel(x, y))
                if (l > m) m = l
                x += 2
            }
            y += 2
        }
        return m
    }

    // Popup apa pun menggelapkan lobby di belakangnya. Kalau tulisan "Event" di lobby tampak redup,
    // ketuk X di pojok kanan atas (x 85,6%, y 9%, pas untuk popup Top Up Pertama dan Bintang Keberuntungan).
    private var darkSince = 0L
    private var darkMiss = 0
    private var darkBacks = 0
    private var cardBacks = 0

    // Menu kecil dari tombol kamera melayang di kanan atas (Rekam, Tutup, Video Saya)
    private fun camMenuOpen(s: Scr): Boolean =
        s.lines.any { it.norm == "rekam" && it.cx > s.w * 0.80f && it.cy < s.h * 0.30f }

    // Tutup menu itu dengan Back; kalau masih terlihat, ketuk tombol kameranya (membuka dan menutup menu)
    internal fun closeCamMenu(s: Scr): Boolean {
        if (!camMenuOpen(s)) return false
        log("Menu tombol kamera (Rekam, Tutup, Video Saya) terbuka, ditutup dengan Back")
        back()
        lastActive = now()
        val t0 = now()
        var c = cap()
        while (now() - t0 < 1500L && camMenuOpen(c)) {
            alive()
            c = cap()
        }
        if (camMenuOpen(c)) {
            log("Menu kamera masih terbuka, mengetuk tombol kameranya untuk menutup")
            tapXY(c.w * 0.889f, c.h * 0.102f, "tombol kamera (tutup menu)", true)
            waitScreenChange(c.all)
        }
        return true
    }

    private fun isVideoPage(s: Scr): Boolean = pageTitle(s).contains("videosaya") || s.has("panduansorotan")

    private fun isCatatanDialog(s: Scr): Boolean = s.has("otorisasitampilanavatarkustom", "datapertandinganmu")

    // Halaman Video Saya, Panduan Sorotan, dan dialog Catatan terbuka karena salah ketuk: keluar. Dialog Catatan
    // (persetujuan unggah data pertandingan ke luar negeri) DIBATALKAN, tidak disetujui
    internal fun leaveVideoPages(s: Scr): Boolean {
        if (isCatatanDialog(s)) {
            log("Dialog Catatan (unggah data pertandingan) terbuka: dibatalkan, tidak disetujui")
            val b = s.exact("batal")
            if (b != null) tapLine(b, "Batal (dialog Catatan)") else back()
            waitScreenChange(s.all)
            return true
        }
        if (isVideoPage(s)) {
            log("Halaman Video Saya terbuka (salah ketuk), keluar dengan Back")
            back()
            lastActive = now()
            waitScreenChange(s.all)
            return true
        }
        return false
    }

    private val CARD_ICON_Y = floatArrayOf(0.5032f, 0.5801f, 0.6574f, 0.7356f)
    private val CARD_RING_R = doubleArrayOf(0.90, 0.97)

    // Kartu profil singkat (muncul di lobi sesudah Back dari akun target) dikenali dari empat ikon bundar di sisi kanannya:
    // susunan, obrolan, tambah teman, pencarian. Ikon itu tetap dan tidak pernah berubah (beda dengan angka dan tulisan di
    // kartu), dan posisinya dalam persen layar, jadi sama di iQOO dan Realme. Tiap ikon dicek dari cincin hijau-biru di
    // pinggirnya (16 titik) dan gambar terang di dalamnya. Cukup 3 dari 4 ikon
    internal fun cardUp(s: Scr): Boolean {
        val bm = s.bmp
        val w = bm.width
        val h = bm.height
        val cx = w * 0.7167f
        val r = h * 0.0287f
        val hsv = FloatArray(3)
        var found = 0
        for (i in CARD_ICON_Y.indices) {
            if (i == 2 && found == 0) return false
            val cy = h * CARD_ICON_Y[i]
            var ring = 0
            for (k in 0 until 16) {
                val a = Math.PI * 2.0 * k / 16.0
                var ok = false
                for (rr in CARD_RING_R) {
                    val x = (cx + Math.cos(a) * r * rr).toInt()
                    val y = (cy + Math.sin(a) * r * rr).toInt()
                    if (x in 0 until w && y in 0 until h) {
                        android.graphics.Color.colorToHSV(bm.getPixel(x, y), hsv)
                        if (hsv[0] in 173f..202f && hsv[1] > 0.40f && hsv[2] > 0.35f) {
                            ok = true
                            break
                        }
                    }
                }
                if (ok) ring++
            }
            if (ring < 12) continue
            var light = 0
            var tot = 0
            val rad = (r * 0.6f).toInt()
            var dy = -rad
            while (dy <= rad) {
                var dx = -rad
                while (dx <= rad) {
                    if (dx * dx + dy * dy <= rad * rad) {
                        tot++
                        val x = (cx + dx).toInt()
                        val y = (cy + dy).toInt()
                        if (x in 0 until w && y in 0 until h) {
                            android.graphics.Color.colorToHSV(bm.getPixel(x, y), hsv)
                            if (hsv[2] > 0.70f && hsv[1] < 0.50f) light++
                        }
                    }
                    dx += 3
                }
                dy += 3
            }
            if (tot > 0 && light * 100 >= tot * 8) found++
        }
        return found >= 3
    }

    // Tutup kartu profil singkat dengan ketukan di luar kartu (titik X lama). Kartu sudah terkonfirmasi lewat 4 ikon, jadi
    // ketukan itu mendarat di lapisan gelap dan tidak bisa mengenai ikon video di bawahnya. Sesudah ketukan, layar dibaca
    // sampai ikon hilang (tanpa jeda tetap; ketukan kedua hanya kalau 3 pembacaan berturut-turut masih menampilkan kartu,
    // supaya tidak jatuh di lobi yang sedang memudar). Percobaan ke-3 memakai Back, ke-4 berhenti dengan pesan.
    // Back sendirian tidak menutup kartu ini
    internal fun closeProfileCard(s: Scr): Boolean {
        popupSeen = true
        cardBacks++
        if (cardBacks > 3) {
            cardBacks = 0
            val msg = "Kartu profil singkat di lobi tidak bisa ditutup (ketuk di luar 2x dan Back). Periksa layar, lalu mulai lagi"
            log(msg)
            throw Stop(msg)
        }
        val t0 = now()
        if (cardBacks <= 2) {
            log("Kartu profil singkat terbuka di lobi (dikenali dari 4 ikon), ketuk di luar kartu " + cardBacks + "/2")
            tapXY(s.w * 0.856f, s.h * 0.09f, "tutup kartu profil (di luar kartu)", true)
        } else {
            log("Kartu profil singkat belum tertutup, memakai Back")
            back()
        }
        var still = 0
        while (still < 3) {
            alive()
            val c = cap(R_TOP)
            if (!cardUp(c)) {
                cardBacks = 0
                log("Kartu profil singkat tertutup (" + (now() - t0) + " ms)")
                return true
            }
            still++
        }
        return true
    }

    // Sesudah mengetuk X popup promo: baca layar sampai tulisan judul popup hilang (maks 3 pembacaan berturut-turut yang masih
    // menampilkannya). Mencegah ketukan X kedua jatuh di lobi yang sedang memudar, tempat ikon video berada
    private fun waitPromoGone() {
        var n = 0
        while (n < 3) {
            alive()
            val c = cap(R_TOP)
            val hu = c.find("hadiahtopup")
            val still = (hu != null && hu.cy < c.h * 0.18f) || c.has("bintangkeberuntungan", "penawarankhusus", "topupsekarang", "skindeluxe")
            if (!still) return
            n++
        }
    }

    internal fun darkPopupX(s: Scr): Boolean {
        if (closeCamMenu(s)) {
            popupSeen = true
            return true
        }
        if (cardUp(s)) return closeProfileCard(s)
        cardBacks = 0
        if (!isLobby(s)) return false
        val ev = s.exact("event") ?: return false
        val m = maxLum(s.bmp, ev.r)
        if (m >= 175) {
            darkTaps = 0
            darkSince = 0L
            darkMiss = 0
            darkBacks = 0
            return false
        }
        if (s.has("masterycode")) {
            waitMasteryCode()
            popupSeen = true
            return true
        }
        if (closeHeroGuide(s)) {
            popupSeen = true
            return true
        }
        // Dialog "Pilih Hero" menelan ketukan di X popup belakangnya: tutup dulu dialog itu
        if (s.has("pilihhero") && closePilihHero(s)) {
            popupSeen = true
            return true
        }
        // Dialog "Keluar" (Kamu masih memiliki hadiah gratis yang belum diklaim hari ini) muncul KARENA
        // sebuah ketukan Back di lobby — jadi menutupnya cukup 1x Back lagi (bukan tombol Klaim: itu malah
        // membuka halaman Bonus Login 9 Hari, bukan menutup dialog). Sebelumnya loop ini memanggil back()
        // lalu langsung continue tanpa menunggu dialognya benar-benar hilang; pembacaan layar berikutnya
        // masih menangkap teks dialog yang sama (transisi belum selesai) dan back() dipanggil LAGI — back
        // kedua inilah yang memicu ulang dialog Keluar di lobby, jadi tampak seperti loop tanpa akhir.
        // Fix: tunggu teks layar berubah dulu sebelum keluar dari fungsi ini, supaya tidak ada back() ganda.
        if (s.has("hadiahgratis", "belumdiklaimhariini")) {
            log("Dialog Keluar (hadiah gratis belum diklaim) ditutup dengan Back")
            back()
            waitScreenChange(s.all)
            popupSeen = true
            return true
        }
        if (now() < topupBlockUntil) return false
        // Titik X di kanan atas berdekatan dengan tombol kamera melayang, jadi TIDAK diketuk tanpa bukti ada popup promo
        // yang punya X di situ. Tanpa bukti, hanya baca layar lagi (Hero Guide dan popup lain dikenali lewat jalurnya sendiri)
        val hu = s.find("hadiahtopup")
        val evidence = (hu != null && hu.cy < s.h * 0.18f) || s.has("bintangkeberuntungan", "penawarankhusus", "topupsekarang", "skindeluxe")
        if (!evidence) {
            if (darkSince == 0L) darkSince = now()
            darkMiss++
            // Empat pembacaan berturut-turut tetap gelap tanpa popup yang dikenali: Back (maks 2x), lalu satu ketukan X cadangan.
            // Lobi yang baru berhenti memudar (sesudah popup hilang) terang lagi sebelum itu, jadi tidak di-Back
            if (darkMiss >= 4) {
                darkMiss = 0
                if (darkBacks < 2) {
                    darkBacks++
                    log("Lobi gelap dan popupnya tidak dikenali, ditutup dengan Back " + darkBacks + "/2. Teks layar: " + s.all.take(100))
                    back()
                    waitScreenChange(s.all)
                    return true
                }
                if (darkTaps < 1) {
                    darkTaps++
                    log("Lobi masih gelap sesudah Back 2x, ketukan X cadangan")
                    tapXY(s.w * 0.856f, s.h * 0.09f, "tutup X (cadangan)", true)
                    return true
                }
            }
            if (now() - darkSince > 6000L) {
                darkSince = 0L
                val msg = "Lobi gelap lebih dari 6 detik dan popupnya tidak dikenali (tidak ada yang diketuk). Periksa layar, lalu mulai lagi. Teks layar: " + s.all.take(140)
                log(msg)
                throw Stop(msg)
            }
            return true
        }
        darkSince = 0L
        // Maksimal 3 ketukan X (tanpa jeda tambahan, tanpa dibatalkan penjaga ketukan dobel). Kalau popup masih ada,
        // bot BERHENTI dengan pesan supaya Anda yang memeriksa layarnya.
        if (darkTaps >= 3) {
            darkTaps = 0
            val msg = "Popup di lobby tidak bisa ditutup setelah 3 ketukan X. Periksa layar, lalu mulai lagi"
            log(msg)
            throw Stop(msg)
        }
        darkTaps++
        val promo = s.has("bintangkeberuntungan") || s.has("penawarankhusus")
        log("Lobby tampak gelap (kecerahan teks Event " + m + ")" + (if (promo) ", popup promo layar penuh" else ", kemungkinan ada popup") + ", ketukan X " + darkTaps + "/3")
        tapXY(s.w * 0.856f, s.h * 0.09f, "tutup X (popup)", true)
        popupSeen = true
        waitPromoGone()
        return true
    }

    // Waktu tunggu lobby (milidetik) HANYA dipakai kalau lobby langsung muncul setelah loading tanpa popup apa pun.
    // Kalau popup (misalnya Bonus Login 9 Hari) sudah muncul dan ditutup sebelum lobby, tidak menunggu lagi:
    // cukup tutup popup yang masih terlihat, lalu lanjut.
    internal fun settleLobby() {
        if (popupSeen) {
            log("Popup sudah muncul sebelum lobby, waktu tunggu lobby dilewati")
            closeRemainingPopups()
            return
        }
        val calm = Prefs.lobbyWait.toLong().coerceIn(0L, 30_000L)
        log("Lobby langsung muncul tanpa popup, menunggu paling lama " + calm + " ms untuk popup")
        val t0 = now()
        while (now() - t0 < calm) {
            val s = cap()
            if (popups(s) || darkPopupX(s)) {
                // Popup pertama sudah muncul dan ditutup: tidak menunggu lagi, hanya periksa popup susulan
                log("Popup muncul dan ditutup, waktu tunggu lobby selesai")
                closeRemainingPopups()
                return
            }
        }
    }

    // Tutup popup susulan yang langsung muncul setelah popup sebelumnya. Selesai kalau satu pemeriksaan bersih.
    internal fun closeRemainingPopups() {
        var guard = 0
        while (guard < 4) {
            guard++
            val s = cap()
            if (!(popups(s) || darkPopupX(s))) return
            sleepMs(300)
        }
    }

    internal fun backToLobby() {
        var promoX = 0
        for (i in 0 until 12) {
            val s = cap()
            // Kartu profil singkat menggelapkan lobi sehingga layar tidak dikenali sebagai lobi: periksa lewat ikonnya lebih dulu
            if (cardUp(s)) {
                closeProfileCard(s)
                continue
            }
            if (isLobby(s) && !eventOpen(s) && !isServerList(s)) {
                if (darkPopupX(s)) continue
                return
            }
            // Popup promo Top Up ("Top Up Sekarang" / "Skin Deluxe") sering muncul sesudah beli. Back sering diabaikan,
            // jadi tutup lewat X emas di pojok kanan atas (posisi tetap). Dua kali saja, sisanya cara biasa
            if (promoX < 2 && s.has("topupsekarang", "skindeluxe")) {
                promoX++
                tapXY(s.w * 0.858f, s.h * 0.076f, "tutup X (popup Top Up)")
                waitScreenChange(s.all)
                continue
            }
            if (!isServerList(s) && tapX(s)) {
                // X sudah diketuk
            } else if (i % 2 == 0 && (eventOpen(s) || isAccount(s) || isProfile(s) || isServerList(s))) {
                tapArrow(s)
            } else {
                back()
            }
            // Satu aksi saja, lalu tunggu layar berubah dan tenang. Aksi diulang (panah lagi atau Back) hanya kalau dalam
            // 1,3 dtk layar belum berubah. Supaya Back tidak jatuh di lobi (memunculkan dialog Keluar)
            waitScreenSettled(s.all)
        }
        throw Stop("Gagal kembali ke lobby")
    }

    internal fun findGame(ctx: Context): String? {
        val saved = Prefs.pkg
        if (saved.isNotEmpty()) return saved
        var best: String? = null
        var bestScore = 0
        for ((pkg, label) in listApps(ctx, true)) {
            val l = label.lowercase()
            var sc = 0
            if (pkg == "com.mobile.legends") sc += 100
            if (l.contains("mobile legends")) sc += 50
            if (l.contains("mlbb")) sc += 40
            if (l.contains("advance")) sc += 20
            if (sc > bestScore) {
                bestScore = sc
                best = pkg
            }
        }
        return best
    }

    fun listApps(ctx: Context, all: Boolean): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val res = pm.queryIntentActivities(i, 0)
        val out = ArrayList<Pair<String, String>>()
        for (r in res) {
            val pkg = r.activityInfo.packageName
            val label = r.loadLabel(pm).toString()
            if (pkg == ctx.packageName) continue
            out.add(Pair(pkg, label))
        }
        out.sortBy { it.second.lowercase() }
        if (all) return out
        val f = out.filter {
            val l = it.second.lowercase()
            l.contains("legends") || l.contains("mlbb") || it.first.contains("legends") || it.first.contains("moonton")
        }
        return if (f.isEmpty()) out else f
    }

    internal fun launch() {
        val ctx = app ?: return
        val i = ctx.packageManager.getLaunchIntentForPackage(gamePkg)
            ?: throw Stop("Tidak bisa membuka " + gamePkg)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val svc = ClaimService.inst
        if (svc != null) svc.startActivity(i) else ctx.startActivity(i)
        lastActive = now()
    }


    // Geser pelan supaya daftar tidak "meluncur" dan melewatkan baris
    private fun slowSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        doSwipe(x1, y1, x2, y2, 700, "geser daftar server")
        sleepS(0.8)
    }

    private class Step(val scr: Scr, val moved: Boolean, val lost: Boolean)

    private var scrollNo = 0

    // Tinggi satu baris server (piksel), dari jarak antar baris yang terbaca
    private fun rowH(s: Scr): Float {
        val ys = serverNums(s).values.map { it.cy }.sorted()
        if (ys.size < 2) return s.h * 0.08f
        val d = ArrayList<Float>()
        for (i in 1 until ys.size) d.add(ys[i] - ys[i - 1])
        d.sort()
        return d[d.size / 2].coerceIn(s.h * 0.05f, s.h * 0.12f)
    }

    private fun rangeText(m: Map<String, Line>): String {
        val k = m.keys.toList()
        return if (k.isEmpty()) "kosong" else if (k.size == 1) k[0] else k[0] + " sampai " + k[k.size - 1] + " (" + k.size + " baris)"
    }

    private var styleIdx = 0

    // Gaya geser. xf = posisi x (pecahan lebar layar). Gaya pertama meniru gerakan jari pada rekaman:
    // di sisi kanan daftar (x sekitar 78%), cepat (sekitar 0,2 detik), naik sekitar 20% tinggi layar.
    private class Sty(val ms: Long, val rows: Float, val name: String, val xf: Float, val hold: Long = 0L, val hard: Boolean = false, val y0f: Float = -1f, val y1f: Float = -1f)

    // Protokol dari video contoh: (1) geseran pelan menggeser daftar 0,6 baris sampai baris ke-5 penuh;
    // (2) geseran KERAS (sekitar 6 baris dalam 0,18 detik, jari ditahan di ujung) memuat baris ke-6 dst;
    // (3) sesudah itu geseran pelan sudah cukup sampai baris terakhir.
    // Geser cepat meniru auto clicker yang terbukti berhasil memuat baris baru di game ini:
    // satu garis lurus di x 77%, dari y 53% ke y 8% layar, 200 ms, tanpa tahan.
    // true setelah daftar mentok: dipakai oleh alur lama (nilainya tidak lagi menentukan apa pun)
    private var hardNext = false

    // Geser cepat dari Pengaturan (hanya manual)
    private fun fastStyle(): Sty {
        val xf = Prefs.swipeX / 100f
        val y0 = Prefs.swipeStart / 100f
        val y1 = minOf(Prefs.swipeEnd / 100f, y0 - 0.1f)
        return Sty(
            Prefs.swipeHardMs.toLong(), 0f,
            "geser cepat (" + Prefs.swipeStart + "% ke " + Prefs.swipeEnd + "%, " + Prefs.swipeHardMs + "ms)",
            xf, 0L, true, y0, y1
        )
    }

    // Geser daftar ke ATAS (pelan) dan buktikan daftarnya bergerak. moved=false = sudah di paling atas.
    // Geser ke bawah memakai scrollNext.
    private fun scrollStep(s: Scr, forward: Boolean, tag: String, maxTry: Int = 3): Step {
        val before = serverNums(s)
        val rh = rowH(s)
        var cur2 = s
        for (attempt in 0 until maxTry) {
            val y0 = s.h * 0.38f
            val d = minOf(3.0f * rh, s.h * 0.90f - y0)
            doSwipe(s.w * 0.77f, y0, s.w * 0.79f, y0 + d, 300, "geser daftar ke atas")
            sleepMs(450)
            scrollNo++
            val after = serverNums(cap(R_SERVER).also { cur2 = it })
            if (after.isEmpty() || before.isEmpty()) continue
            val c = after.keys.firstOrNull { before.containsKey(it) }
            val grew = after.keys.any { !before.containsKey(it) }
            val shift = if (c != null) Math.abs(before[c]!!.cy - after[c]!!.cy) else 9999f
            if (c == null || grew || shift >= rh * 0.4f) {
                log("Geseran " + scrollNo + " (" + tag + "): ke atas, terlihat " + rangeText(after))
                return Step(cur2, true, false)
            }
        }
        return Step(cur2, false, false)
    }

    // ===== Geser maju untuk mencari server =====
    // Daftar baru hanya berisi 5 baris. Geseran pertama = geser cepat manual (Pengaturan) yang memuat server baru.
    // Sesudahnya HANYA geser pelan. Geser cepat tidak pernah dipakai lagi pada daftar yang sama.
    // Tiap layar: maksimal 2 server baru dan minimal 1 server lama (patokan). Server baru = server yang tidak
    // ada di layar sebelum geseran. Selesai kalau semua server (Jumlah server dikurangi satu) sudah terlihat.
    // tanpa server baru (daftar tidak pernah mentok, hanya bergoyang di ujung).
    private val listSeen = LinkedHashSet<String>()
    private var listPulled = false
    private var listReopened = false
    private var pullFails = 0
    private var slowRows = 3.0f
    private var idleSlow = 0
    private var stalled = 0
    private var idleSince = 0L
    private var lastSig = ""
    private var expectOverride = -1
    private var firstPullSince = 0L
    private var listOpenedAt = 0L
    // Urutan baris yang pernah terlihat di daftar (atas ke bawah). Dipakai untuk tahu apakah layar sudah di baris terdalam.
    private val rowOrder = ArrayList<String>()

    private fun mergeRows(keys: List<String>) {
        for (i in keys.indices) {
            val k = keys[i]
            if (k == cur || rowOrder.contains(k)) continue
            var at = -1
            var j = i - 1
            while (j >= 0 && at < 0) {
                val idx = rowOrder.indexOf(keys[j])
                if (idx >= 0) at = idx + 1
                j--
            }
            j = i + 1
            while (j < keys.size && at < 0) {
                val idx = rowOrder.indexOf(keys[j])
                if (idx >= 0) at = idx
                j++
            }
            if (at < 0) rowOrder.add(k) else rowOrder.add(at, k)
        }
    }

    // Berapa baris daftar bergerak antara dua bacaan (dibandingkan dari satu baris yang sama)
    private fun movedText(before: Map<String, Line>, after: Map<String, Line>, rh: Float): String {
        val k = after.keys.firstOrNull { before.containsKey(it) } ?: return "melompat (tidak ada baris yang sama)"
        val d = (before[k]!!.cy - after[k]!!.cy) / rh
        if (Math.abs(d) < 0.15f) return "tidak bergerak"
        return "bergerak " + String.format("%.1f", Math.abs(d)) + " baris " + (if (d > 0) "ke atas" else "ke bawah")
    }

    // Baris terbawah di layar sama dengan baris terdalam yang pernah terlihat
    private fun atFrontier(rows: Map<String, Line>): Boolean {
        val bottom = rows.keys.lastOrNull() ?: return false
        return rowOrder.isNotEmpty() && rowOrder.last() == bottom
    }

    private fun expectRows(): Int =
        if (expectOverride >= 0) expectOverride else (Prefs.serverCount - 1).coerceAtLeast(0)

    // Panggil tiap kali Daftar Karakter baru dibuka (posisi paling atas)
    private fun beginList(s: Scr, resetReopen: Boolean = true) {
        listSeen.clear()
        listPulled = false
        pullFails = 0
        slowRows = 3.0f
        idleSlow = 0
        stalled = 0
        idleSince = 0L
        lastSig = ""
        rowOrder.clear()
        listOpenedAt = now()
        if (resetReopen) {
            listReopened = false
            firstPullSince = now()
        }
        for (k in serverNums(s).keys) if (k != cur) listSeen.add(k)
        mergeRows(serverNums(s).keys.toList())
    }

    // Satu geser cepat keras. Mengembalikan layar sesudahnya (null kalau daftar tidak terbaca).
    private fun pullOnce(s: Scr, tag: String): Scr? {
        val st = fastStyle()
        doSwipe(s.w * st.xf, s.h * st.y0f, s.w * st.xf, s.h * st.y1f, st.ms, "geser cepat (" + st.name + ")")
        sleepMs(700)
        scrollNo++
        var r: Scr = s
        var after = serverNums(cap(R_SERVER).also { r = it })
        if (after.isEmpty()) after = serverNums(cap(R_SERVER).also { r = it })
        if (after.isEmpty()) {
            log("Geseran " + scrollNo + " (" + tag + "): daftar tidak terbaca setelah geser cepat")
            return null
        }
        return r
    }

    // Pastikan layar berisi minimal 1 server lama (patokan). Kalau belum ada, geser balik sampai 1 server lama terlihat.
    // Jumlah server baru di layar tidak dibatasi.
    private fun settleWindow(start: Scr, prev: Map<String, Line>, tag: String): Step {
        var scr = start
        var rows: Map<String, Line> = serverNums(scr)
        val rh = rowH(scr)
        var steps = 0
        while (steps <= 5) {
            for (k in rows.keys) if (k != cur) listSeen.add(k)
            mergeRows(rows.keys.toList())
            val newCount = rows.keys.count { !prev.containsKey(it) && it != cur }
            val oldCount = rows.keys.count { prev.containsKey(it) }
            if (oldCount >= 1 || prev.isEmpty()) {
                log("Geseran " + scrollNo + " (" + tag + "): layar " + rangeText(rows) + ", " + newCount + " server baru, " + oldCount + " lama" +
                    (if (steps > 0) " (setelah geser balik " + steps + "x)" else ""))
                return Step(scr, true, false)
            }
            if (steps == 5) break
            val bx = scr.w * Prefs.swipeX / 100f
            val ys = scr.h * Prefs.swipeBackStart / 100f
            val ye = scr.h * Prefs.swipeBackEnd / 100f
            doSwipe(bx, ys, bx + scr.w * 0.01f, ye, Prefs.swipeBackMs.toLong(), "geser balik (" + Prefs.swipeBackStart + "% ke " + Prefs.swipeBackEnd + "%)")
            sleepMs(500)
            scrollNo++
            val r2 = serverNums(cap(R_SERVER).also { scr = it })
            if (r2.isNotEmpty()) rows = r2
            steps++
        }
        log("Geseran " + scrollNo + " (" + tag + "): batas geser balik tercapai, layar " + rangeText(rows) + " (mungkin ada baris terlewat)")
        return Step(scr, true, false)
    }

    private fun scrollNext(s: Scr, tag: String): Step {
        val expect = expectRows()
        if (expect > 0 && listSeen.size >= expect) {
            log("Geseran (" + tag + "): semua " + expect + " server di daftar sudah terlihat")
            return Step(s, false, false)
        }
        val rh = rowH(s)
        val prev = serverNums(s)
        for (k in prev.keys) if (k != cur) listSeen.add(k)
        mergeRows(prev.keys.toList())
        var scr = s

        if (!listPulled) {
            // Geser cepat hanya SEKALI per daftar yang dibuka, apa pun hasilnya. Sesudah itu hanya geser pelan.
            val seenBefore = listSeen.size
            val since = now() - listOpenedAt
            val r = pullOnce(s, tag)
            listPulled = true
            pullFails = 0
            if (r == null) {
                log("Geseran " + scrollNo + " (" + tag + "): daftar tidak terbaca setelah geser cepat, lanjut geser pelan")
                return Step(s, true, false)
            }
            scr = r
            val after = serverNums(r)
            val extra = after.keys.count { !listSeen.contains(it) && it != cur }
            for (k in after.keys) if (k != cur) listSeen.add(k)
            mergeRows(after.keys.toList())
            val mv = movedText(prev, after, rh)
            log("Geseran " + scrollNo + " (" + tag + "): geser cepat sekali, dimulai " + since + " ms sejak daftar terbaca, " + mv + ", terlihat " + rangeText(after) +
                (if (seenBefore + extra > 5) " (memuat server baru)" else " (belum ada server baru)"))
            return settleWindow(r, prev, tag)
        }

        // Sesudah geser cepat pertama: geser pelan dulu
        val x0 = s.w * Prefs.swipeX / 100f
        val y0 = s.h * Prefs.swipeSlowStart / 100f
        val y1 = s.h * Prefs.swipeSlowEnd / 100f
        doSwipe(x0, y0, x0 + s.w * 0.02f, y1, Prefs.swipeSlowMs.toLong(), "geser pelan (" + Prefs.swipeSlowStart + "% ke " + Prefs.swipeSlowEnd + "%)")
        sleepMs(450)
        scrollNo++
        var after = serverNums(cap(R_SERVER).also { scr = it })
        if (after.isEmpty()) after = serverNums(cap(R_SERVER).also { scr = it })
        if (after.isEmpty()) {
            log("Geseran " + scrollNo + " (" + tag + "): daftar tidak terbaca setelah geser pelan")
            return Step(scr, false, true)
        }
        val globalNew = after.keys.count { !listSeen.contains(it) && it != cur }
        if (globalNew > 0) {
            idleSlow = 0
            stalled = 0
            idleSince = 0L
            val newVsPrev = after.keys.count { !prev.containsKey(it) && it != cur }
            val res = settleWindow(scr, prev, tag)
            slowRows = if (newVsPrev > 2) maxOf(2f, slowRows * 2f / newVsPrev) else 3.0f
            return res
        }

        // Tidak ada server baru. Geser cepat TIDAK dipakai lagi (hanya sekali di awal daftar).
        // Ujung daftar dikenali dari Jumlah server yang diisi (semua server sudah terlihat), bukan dari layar yang diam.
        // Kalau belum semua terlihat, bot TIDAK berhenti: terus geser pelan (dengan sedikit jeda tambahan supaya daftar sempat memuat).
        // Satu-satunya pengaman: 10 menit tanpa server baru, berhenti dengan pesan supaya tidak menggeser selamanya.
        for (k in after.keys) if (k != cur) listSeen.add(k)
        mergeRows(after.keys.toList())
        idleSlow++
        if (idleSince == 0L) idleSince = now()
        val sig = after.keys.joinToString(",")
        if (sig == lastSig) stalled++ else stalled = 0
        lastSig = sig
        if (stalled >= 4 && listSeen.size <= 5 && now() - firstPullSince < 600_000L) {
            // Geser cepat sekali tidak memuat apa pun dan geser pelan pun diam: buka ulang daftar. Daftar baru = geser cepat sekali lagi.
            log("Geseran " + scrollNo + " (" + tag + "): daftar belum memuat server baru, membuka ulang Daftar Karakter")
            val fl = freshList()
            if (fl != null) {
                beginList(fl, false)
                return Step(fl, true, false)
            }
        }
        if (now() - idleSince > 600_000L) {
            val msg = "Daftar tidak menemukan server baru selama 10 menit, baru " + listSeen.size + " dari " + expect + " server terlihat. Periksa Jumlah server atau setelan geser pelan"
            log("Geseran " + scrollNo + " (" + tag + "): " + msg)
            if (expectOverride >= 0) return Step(scr, false, true)
            throw Stop(msg)
        }
        if (stalled >= 2) {
            log("Geseran " + scrollNo + " (" + tag + "): layar tidak berubah " + stalled + " kali, terlihat " + listSeen.size + " dari " + expect + " server. Lanjut geser pelan")
            sleepMs(800)
        } else {
            log("Geseran " + scrollNo + " (" + tag + "): melewati baris yang sudah terlihat, layar " + rangeText(after))
        }
        return Step(scr, true, false)
    }

    // Geser daftar ke paling atas (berhenti kalau daftar tidak bergerak lagi)
    private fun scrollTop(first: Scr): Scr {
        var s = first
        for (i in 0 until 25) {
            val st = scrollStep(s, false, "ke atas", 1)
            s = st.scr
            if (!st.moved) break
        }
        return s
    }

    private fun tapAvatar(s: Scr, useTemplate: Boolean) {
        if (useTemplate) {
            val av = Matcher.find(s, "avatar")
            if (av != null) {
                tapXY(av.x, av.y, "ikon profil (template avatar)")
                return
            }
        }
        val px = s.w * Prefs.avatarX
        val py = s.h * Prefs.avatarY
        tapXY(px, py, "ikon profil (posisi tetap " + px.toInt() + "," + py.toInt() + ")")
    }

    // Tunggu daftar karakter selesai dimuat (bisa beberapa detik kalau jaringan lambat)
    private fun waitServerList(sec: Double): Scr? {
        val t0 = now()
        var logged = false
        while (now() - t0 < (sec * 1000).toLong()) {
            val l = cap(R_SERVER)
            if (isServerList(l)) return l
            if (!logged) {
                log("Menunggu daftar karakter dimuat...")
                logged = true
            }
            sleepS(0.5)
        }
        return null
    }

    // Layar Pengaturan Akun (dibaca area kanan): ketuk Ganti Server, tunggu daftar karakter
    private fun accountToList(a: Scr): Scr? {
        readAccountId(a)
        val gs = a.exact("gantiserver") ?: a.find("gantiserver")
        if (gs == null) {
            log("Di layar Pengaturan Akun, tombol Ganti Server tidak terbaca (teks area kanan: " + a.all.take(120) + ")")
            sleepS(1.0)
            return null
        }
        tapLine(gs, "Ganti Server")
        val l = waitServerList(12.0)
        if (l != null) return l
        log("Daftar karakter belum terbaca 12 detik setelah Ganti Server")
        return null
    }

    // Layar Profil (dibaca area kiri): baca ID, ketuk Akun, tunggu Pengaturan Akun
    private fun profileToList(p: Scr): Scr? {
        readProfileInfo(p)
        val tab = akunTab(p)
        tapXY(tab.first, tab.second, "tab Pengaturan Akun", true)
        // Kalau screenshot gagal berulang di sini, cadangan: ketuk posisi tetap Ganti Server
        setBlind(0.807f, 0.676f, "Ganti Server (posisi tetap, layar Pengaturan Akun tidak bisa dibaca)")
        val a = try {
            var x = cap(R_AKUN)
            val tw = now()
            while (!isAccount(x) && now() - tw < 4000L) {
                alive()
                x = cap(R_AKUN)
            }
            x
        } finally {
            clearBlind()
        }
        if (isAccount(a)) return accountToList(a)
        log("Setelah ketuk Akun, Pengaturan Akun belum terbaca (teks: " + a.all.take(100) + ")")
        return null
    }

    // Jalur cepat dari lobby: ketuk ikon profil, ketuk Akun (posisi tetap) 3x, baca layar Pengaturan Akun
    // sekali, lalu Ganti Server. Layar Profil tidak dibaca. null = pakai jalur biasa.
    private fun fastToList(s: Scr): Scr? {
        tapAvatar(s, false)
        val t0 = now()
        var lastAv = now()
        var backTaps = 0
        var tabTaps = 0
        var lastTab = 0L
        while (now() - t0 < 7000L) {
            val a = cap()
            if (isAccount(a)) return accountToList(a)
            if (isServerList(a)) return a
            if (isProfile(a)) {
                if (featurePopup(a) && backTaps < 1) {
                    backTaps++
                    log("Popup fitur baru (tanpa tombol X) ditutup dengan Back")
                    // Back langsung (tanpa jeda antar langkah), tunggu sebentar, lalu ketuk tab dengan posisi yang sudah dibaca
                    ClaimService.inst?.back()
                    lastActive = now()
                    val tp = now()
                    while (now() - tp < 1500L) {
                        alive()
                        val c = cap()
                        if (!(isProfile(c) && featurePopup(c))) break
                    }
                    val tb = akunTab(a)
                    lastTab = now()
                    tabTaps++
                    tapXY(tb.first, tb.second, "tab Pengaturan Akun", true)
                    continue
                }
                if (now() - lastTab > 1200L) {
                    lastTab = now()
                    tabTaps++
                    if (tabTaps >= 3) log("Tab Pengaturan Akun diketuk " + tabTaps + "x tapi belum pindah. Teks layar: " + a.all.take(120))
                    val tab = akunTab(a)
                    tapXY(tab.first, tab.second, "tab Pengaturan Akun", true)
                }
            } else if (isLobby(a)) {
                if (darkPopupX(a)) continue
                if (now() - lastAv > 1500L) {
                    lastAv = now()
                    tapAvatar(a, false)
                }
            } else {
                popups(a)
            }
        }
        log("Jalur cepat: Pengaturan Akun belum terbaca dalam 7 detik")
        return null
    }

    internal fun openServerList(): Scr {
        var avatarFails = 0
        var fastFails = 0
        var unknown = 0
        var attempt = -1
        var darkSpins = 0
        while (++attempt < 10) {
            var s = cap()
            if (isServerList(s)) return s
            if (cardUp(s)) {
                closeProfileCard(s)
                attempt--
                if (++darkSpins > 40) throw Stop("Lobi tetap tertutup popup. Periksa layar, lalu mulai lagi")
                continue
            }
            log("Buka daftar server: layar " + (if (isAccount(s)) "Pengaturan Akun" else if (isProfile(s)) "Profil" else if (isLobby(s)) "lobby" else "lain") + " [" + s.all.take(50) + "]")
            if (s.has("daftarkarakter") && !isAccount(s)) {
                val w = waitServerList(12.0)
                if (w != null) return w
                continue
            }
            if (isAccount(s)) {
                val r = accountToList(s)
                if (r != null) return r
                continue
            }
            if (isProfile(s)) {
                val r = profileToList(s)
                if (r != null) return r
                continue
            }
            if (!isLobby(s) || eventOpen(s)) {
                if (!popups(s)) {
                    unknown++
                    if (unknown >= 3) {
                        unknown = 0
                        back()
                    } else {
                        log("Layar belum dikenali, menunggu. Teks terbaca: " + s.all.take(160))
                        sleepS(1.2)
                    }
                }
                continue
            }
            // Di lobby: ketuk ikon profil (posisi tetap dulu, template avatar hanya cadangan)
            if (darkPopupX(s)) {
                // Putaran yang hanya menangani popup tidak dihitung sebagai percobaan membuka daftar server
                attempt--
                if (++darkSpins > 40) throw Stop("Lobi tetap tertutup popup. Periksa layar, lalu mulai lagi")
                continue
            }
            if (fastFails == 0 && avatarFails == 0) {
                val fl = fastToList(s)
                if (fl != null) return fl
                fastFails++
                log("Jalur cepat gagal, memakai jalur biasa")
                continue
            }
            tapAvatar(s, avatarFails >= 1 && Matcher.has("avatar"))
            var pr = cap(R_PROFIL)
            val tpr = now()
            while (!isProfile(pr) && now() - tpr < 3000L) {
                alive()
                pr = cap(R_PROFIL)
            }
            if (isProfile(pr)) {
                val r = profileToList(pr)
                if (r != null) return r
                continue
            }
            s = cap()
            if (isServerList(s)) return s
            if (isAccount(s) || isProfile(s)) continue
            if (popups(s)) continue
            avatarFails++
            val px = s.w * Prefs.avatarX
            val py = s.h * Prefs.avatarY
            log("Setelah mengetuk ikon profil, layar BUKAN menu Profil/Akun. Titik ketuk: " +
                px.toInt() + "," + py.toInt() + " px dari layar " + s.w + "x" + s.h + ". Teks terbaca: " + s.all.take(160))
            if (avatarFails >= 2) {
                throw Stop("Ikon profil tidak membuka menu Profil/Akun. Jalankan Diagnosa di lobby dan kirim lognya.")
            }
        }
        throw Stop("Daftar server tidak terbuka (jalankan Diagnosa di menu profil)")
    }

    internal fun pickNext(): String? {
        hardNext = false
        var s = openServerList()
        val rc = readCurrent(s)
        if (rc != null) {
            val lc = lastClaimed
            if (lc != null && lc != rc) {
                log("Peringatan: server saat ini di daftar (" + rc + ") tidak sama dengan yang baru diklaim (" + lc + "). Pergantian server mungkin gagal, " + lc + " dicatat belum selesai.")
                done.remove(lc)
                Prefs.removeDone(lc, acct)
                refreshCount()
            }
            lastClaimed = null
            cur = rc
        }
        // Daftar yang baru dibuka selalu di posisi atas: ambil server paling atas yang belum selesai,
        // dan baru menggeser kalau semua server yang terlihat sudah selesai.
        beginList(s)
        // Daftar yang baru dibuka kadang belum menampilkan baris (masih memuat). Tanpa nomor server terbaca, geseran pertama
        // tidak punya patokan dan bisa melompati server di atasnya (mis. s57013 terlewat). Baca ulang sampai nomor server
        // terbaca (berdasarkan layar, maks 5 dtk); kalau tetap kosong, lanjut seperti biasa
        if (serverNums(s).isEmpty()) {
            val tE = now()
            while (serverNums(s).isEmpty() && now() - tE < 5000L) {
                alive()
                s = cap(R_SERVER)
            }
            log("Daftar server belum menampilkan nomor saat dibuka, dibaca ulang " + (now() - tE) + " ms: " + (if (serverNums(s).isEmpty()) "masih kosong" else rangeText(serverNums(s))))
            // Daftar yang baru terisi belum tentu sudah tenang: server baru dipilih kalau dua bacaan berturut-turut sama
            // (maks 2 dtk). Hanya di kasus daftar belum siap, jadi jalur normal tidak melambat
            if (serverNums(s).isNotEmpty()) {
                var prevKeys = serverNums(s).keys.toList()
                val tS = now()
                while (now() - tS < 2000L) {
                    alive()
                    val s2 = cap(R_SERVER)
                    val k2 = serverNums(s2).keys.toList()
                    s = s2
                    if (k2 == prevKeys) break
                    prevKeys = k2
                }
                log("Daftar server sesudah tenang (" + (now() - tS) + " ms): " + serverNums(s).keys.joinToString(", "))
            }
        }
        for (page in 0 until 3000) {
            alive()
            for ((n, ln) in serverNums(s)) {
                if (!isDone(n) && n != cur) {
                    if (mode == 1 && (BbcEngine.belowStart(n) || !BbcEngine.levelOk(n, s, ln))) {
                        skipped.add(n)
                        continue
                    }
                    if (!order.contains(n)) order.add(n)
                    return n
                }
            }
            val st = scrollNext(s, "cari server berikutnya")
            s = st.scr
            if (!st.moved) {
                log(if (st.lost) "Peringatan: geseran gagal, daftar mungkin belum habis" else "Ujung daftar: tidak ada server yang belum selesai")
                break
            }
        }
        return null
    }

    internal fun switchTo(name: String) {
        log("Ganti server -> " + name)
        status = "Ganti server " + name
        hardNext = false
        var s = cap(R_SERVER)
        if (!isServerList(s)) {
            s = openServerList()
            beginList(s)
        }
        // Server ini sudah terbaca di layar sebelumnya. Kalau di bacaan ini belum terlihat, baca ulang dulu (maks 3 kali)
        // sebelum menggeser: barisnya bisa saja belum terbaca sekali, atau daftar belum tenang. Digeser hanya kalau tetap
        // tidak terlihat. Kalau sudah terlihat, TIDAK ada geseran sama sekali
        if (serverNums(s)[name] == null) {
            log("Server " + name + " belum terlihat di bacaan ini, baris terbaca: " + serverNums(s).keys.joinToString(", ") + ". Baca ulang dulu sebelum menggeser")
            for (i in 0 until 3) {
                alive()
                s = cap(R_SERVER)
                if (serverNums(s)[name] != null) {
                    log("Server " + name + " terlihat di bacaan ulang ke-" + (i + 1) + ", tidak perlu menggeser")
                    break
                }
            }
        }
        var found: Line? = null
        for (pass in 0 until 2) {
            for (page in 0 until 60) {
                alive()
                val l = serverNums(s)[name]
                if (l != null) {
                    found = l
                    break
                }
                val st = if (pass == 0) scrollNext(s, "cari " + name) else scrollStep(s, false, "cari " + name)
                s = st.scr
                if (!st.moved) break
            }
            if (found != null) break
        }
        val l = found ?: throw Stop("Server " + name + " tidak ditemukan di daftar")
        tapLine(l, "Pilih server " + name)
        confirmSwitch()
        awaitLobby(200, true)
        settleLobby()
    }

    // Tombol OK: abu-abu = masih memuat (belum bisa ditekan), emas/coklat = siap. Diukur dari warna di kiri
    // dan kanan tulisan OK (merah jauh lebih tinggi dari biru pada tombol emas).
    private fun okDiff(s: Scr, b: Line): Int {
        var r = 0
        var bl = 0
        var n = 0
        val bmp = s.bmp
        for (dx in intArrayOf(-110, -90, 90, 110)) {
            for (dy in intArrayOf(-14, 0, 14)) {
                val x = (b.cx + dx).toInt()
                val y = (b.cy + dy).toInt()
                if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
                val c = bmp.getPixel(x, y)
                r += (c shr 16) and 255
                bl += c and 255
                n++
            }
        }
        return if (n == 0) 999 else (r - bl) / n
    }

    private fun confirmSwitch() {
        var gsTaps = 0
        var lastGs = 0L
        var okSeen = 0L
        var okGrayLogged = false
        val t0 = now()
        while (now() - t0 < 25_000L) {
            val s = cap(R_SERVER)
            if (s.has("memuatgame")) {
                log("Game memuat ulang")
                return
            }
            // Popup "Pemberitahuan Sistem: Server telah diganti..." -> tekan OK
            if (s.has("pemberitahuansistem", "melakukanrestart", "restartgame", "servertelahdiganti")) {
                val b = s.exact("ok") ?: s.exact("konfirmasi") ?: s.exact("ya")
                if (b != null) {
                    val diff = okDiff(s, b)
                    if (okSeen == 0L) okSeen = now()
                    if (diff <= 35 && now() - okSeen < 6000L) {
                        if (!okGrayLogged) {
                            okGrayLogged = true
                            log("Tombol OK masih abu-abu (memuat, selisih merah-biru " + diff + "), menunggu sampai emas")
                        }
                        continue
                    }
                    tapLine(b, "OK (server telah diganti, selisih merah-biru " + diff + ")")
                    // tunggu popup hilang atau game mulai restart; ulangi OK kalau popup masih terlihat
                    val t1 = now()
                    var retap = 0
                    while (now() - t1 < 4000L) {
                        val s2 = cap(R_SERVER)
                        if (!s2.has("pemberitahuansistem", "servertelahdiganti", "restartgame", "melakukanrestart")) break
                        val b2 = s2.exact("ok")
                        if (b2 != null && retap < 3 && now() - t1 > 900L * (retap + 1)) {
                            retap++
                            tapLine(b2, "OK diulang (popup masih terlihat)")
                        }
                    }
                    return
                }
            }
            // Daftar karakter: tombol emas "Ganti Server" di bawah daftar
            if (isServerList(s)) {
                val gs = s.exact("gantiserver")
                if (gs != null && gsTaps < 3 && now() - lastGs > 900L) {
                    tapLine(gs, "Ganti Server (tombol emas)")
                    gsTaps++
                    lastGs = now()
                }
            }
        }
    }

    // Tunggu halaman Hadiah terbuka (berhenti segera setelah terlihat)
    private fun waitEventOpen(sec: Double): Boolean {
        val t0 = now()
        while (now() - t0 < (sec * 1000).toLong()) {
            if (eventOpen(cap(R_EVT))) return true
        }
        return false
    }

    // Judul halaman: tulisan di pojok kiri atas
    // Judul halaman Event (mulai sesudah panah kembali, x > 14% lebar). Nama pemain di lobby ada di sebelah kiri dan tidak ikut
    private fun eventTitle(s: Scr): String =
        s.lines.filter { it.cy < s.h * 0.09f && it.r.left > s.w * 0.14f && it.cx < s.w * 0.5f && it.norm.length >= 4 && it.norm != "new" }
            .sortedBy { it.cx }.joinToString("") { it.norm }

    // Tunggu sampai isi layar berubah dari yang tadi (maksimal 1,5 detik)
    // Sesudah SATU ketukan panah atau Back: tunggu layar berubah (maks 1,3 dtk; kalau tidak berubah, aksi boleh diulang).
    // Kalau layar berubah, tunggu sampai dikenali sebagai lobi atau TENANG (dua bacaan berturut-turut sama, maks 3 dtk),
    // supaya aksi berikutnya tidak jatuh di tengah transisi (Back di lobi memunculkan dialog Keluar)
    private fun waitScreenSettled(prev: String) {
        val t0 = now()
        var deadline = t0 + 1300L
        var changed = false
        var last = prev
        while (now() < deadline) {
            alive()
            val c = cap()
            if (c.all != prev) {
                if (isLobby(c) && !eventOpen(c) && !isServerList(c)) return
                if (changed && c.all == last) return
                if (!changed) {
                    changed = true
                    deadline = t0 + 3000L
                }
            }
            last = c.all
        }
    }

    private fun waitScreenChange(prev: String) {
        val t0 = now()
        while (now() - t0 < 1500L) {
            alive()
            if (cap().all != prev) return
            sleepMs(40)
        }
    }

    private fun pageTitle(s: Scr): String =
        s.lines.filter { it.cy < s.h * 0.10f && it.cx < s.w * 0.5f }.sortedBy { it.cx }.joinToString("") { it.norm }

    // Setelah mengetuk sebuah tab: tunggu SABAR sampai halaman Hadiah terbuka (jaringan lambat bisa butuh
    // beberapa detik). Pindah ke tab lain hanya kalau halaman sudah jelas bukan Hadiah.
    private fun waitHadiah(before: String): Boolean {
        val t0 = now()
        var titled = false
        while (now() - t0 < 9000L) {
            val m = cap(R_EVT)
            if (eventOpen(m)) return true
            if (m.exact("hadiah") != null) {
                if (!titled) {
                    titled = true
                    log("Judul Hadiah terlihat, menunggu daftar menu dimuat...")
                }
            } else if (!titled && before.isNotEmpty() && now() - t0 > 2500L) {
                val t = pageTitle(m)
                if (t.isNotEmpty()) {
                    log("Halaman setelah ketuk tab: judul \"" + t + "\" (bukan Hadiah)")
                    return false
                }
            }
        }
        return titled
    }

    // Simpan potongan ikon petir dari layar Anda sendiri, supaya lain kali dicari lewat gambar
    private fun learnPetir(s: Scr, x: Float, y: Float) {
        try {
            val c = app ?: return
            if (Matcher.names(c).any { it.startsWith("petir") }) return
            val sz = (s.h * 0.10f).toInt()
            val x0 = (x - sz / 2f).toInt().coerceIn(0, s.w - sz)
            val y0 = (y - sz / 2f).toInt().coerceIn(0, s.h - sz)
            val b = Bitmap.createBitmap(s.bmp, x0, y0, sz, sz)
            val f = java.io.File(Matcher.dir(c), "petir_auto.png")
            java.io.FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            Matcher.reload(c)
            log("Template petir_auto disimpan dari layar Anda sendiri (" + sz + " px di " + x0 + "," + y0 + "). Bisa dihapus di tab Templat")
        } catch (e: Throwable) {
            log("Gagal menyimpan template petir otomatis: " + e.javaClass.simpleName)
        }
    }

    // Jumlah menu di kolom kiri halaman Hadiah (dikelompokkan per baris). Halaman yang belum selesai dimuat
    // (HP lag) hanya punya 3 menu atau kurang; halaman lengkap punya lebih dari 3.
    // Jumlah minimal item menu di daftar kiri halaman Hadiah (petir) supaya dianggap sudah selesai dimuat
    private val MIN_MENU = 5

    private fun menuCount(s: Scr): Int {
        val ys = s.lines.filter {
            it.cx > s.w * 0.07f && it.cx < s.w * 0.24f && it.cy > s.h * 0.12f && it.cy < s.h * 0.97f &&
                it.norm.length >= 3 && it.norm != "new"
        }.map { it.cy }.sorted()
        var n = 0
        var prev = -1f
        for (y in ys) {
            if (prev < 0f || y - prev > s.h * 0.06f) n++
            prev = y
        }
        return n
    }

    // Halaman Toko (salah ketuk): judul "TOKO" besar di pojok kiri atas. Tulisan "Toko" di lobi ada di kolom kiri tengah, bukan di atas
    internal fun isTokoPage(s: Scr): Boolean =
        s.lines.any { it.norm == "toko" && it.cy < s.h * 0.14f && it.cx < s.w * 0.45f }

    // Popup Stardust: muncul kalau ikon di atas petir terketuk (halaman Stardust Vault). Tanpa X dan Back diabaikan; harus
    // diikuti Berikutnya, Konfirmasi, lalu Klaim. Tiap tombol hanya diketuk kalau tulisan halamannya juga terlihat, dan
    // tombol "Kembali" di halaman kedua tidak pernah diketuk. Sesudah selesai, halaman Stardust Vault dengan kolom ikon kiri
    // terlihat, dan petir langsung diketuk dari situ (tanpa Back ke lobi)
    private var starLast = ""
    private var starWait = -1
    private var starSteps = 0

    private fun stardustStep(s: Scr): Boolean {
        val next = s.lines.firstOrNull { it.norm == "berikutnya" }
        val conf = s.lines.firstOrNull { it.norm == "konfirmasi" }
        val klaim = s.lines.firstOrNull { it.norm == "klaim" }
        var target: Line? = null
        var name = ""
        if (next != null && s.has("stardustblessing", "stardustcrystal")) {
            target = next
            name = "Berikutnya"
        } else if (conf != null && s.has("menukarkanskin")) {
            target = conf
            name = "Konfirmasi"
        } else if (klaim != null && s.has("hadiahselamatdatang")) {
            target = klaim
            name = "Klaim"
        }
        if (target == null) {
            if (starLast.isNotEmpty()) {
                log("Popup Stardust selesai")
                starLast = ""
                starWait = -1
                starSteps = 0
                return false
            }
            return false
        }
        // Halaman yang sama masih terlihat: baca lagi (maks 3 pembacaan) sebelum mengetuk ulang tombolnya
        if (starLast == name && starWait in 0..2) {
            starWait++
            return true
        }
        starSteps++
        if (starSteps > 12) {
            starSteps = 0
            throw Stop("Popup Stardust tidak selesai (tombol " + name + " berulang). Periksa layar, lalu mulai lagi")
        }
        starLast = name
        starWait = 0
        log("Popup Stardust (tanpa X, tidak bisa di-Back): ketuk " + name)
        tapLine(target, name + " (popup Stardust)")
        return true
    }

    // Halaman Stardust Vault (tab Event yang bukan Hadiah): kolom ikon kiri terlihat, jadi petir bisa langsung diketuk dari sini
    private fun stardustPage(s: Scr): Boolean = s.has("stardustvault") && s.has("sorotan", "riwayat")

    private fun openEvent() {
        var tokoBacks = 0
        var eventMiss = 0   // berapa pembacaan lobi berturut-turut tanpa tulisan atau gambar Event
        var tappedEvent = false   // Event sudah diketuk, halamannya belum terbuka
        var unchanged = 0         // pembacaan lobi berturut-turut yang tampak tidak berubah sesudah Event diketuk
        // Posisi tulisan Event (dan Toko) di pembacaan sebelumnya: ketukan baru boleh kalau posisinya sama di dua pembacaan
        // berturut-turut (lobi sudah berhenti bergeser). Diisi dari pembacaan lobi terakhir kalau masih baru
        var prevEvX = -1f
        var prevEvY = -1f
        if (lobbyEvX >= 0f && now() - lobbyEvT < 4000L) {
            prevEvX = lobbyEvX
            prevEvY = lobbyEvY
        }
        var prevTkX = -1f
        var prevTkY = -1f
        // Halaman tak dikenal yang isinya sama di pembacaan berturut-turut
        var unkSig = ""
        var unkSame = 0
        var lastTxt = ""
        var recoveries = 0
        var failTaps = 0
        // Halaman Hadiah terbuka tapi menunya belum lengkap (3 atau kurang): Back ke lobby, lalu Event dan petir lagi
        fun recoverShort(n: Int) {
            recoveries++
            if (recoveries > 3) throw Stop("Menu Hadiah hanya " + n + " item (minimal " + MIN_MENU + ") setelah 3 kali pemulihan")
            log("Menu Hadiah baru " + n + " item (belum selesai dimuat). Back ke lobby, lalu ketuk Event dan petir lagi")
            back()
            failTaps = 0
        }
        val tEnd = now() + 45_000L
        outer@ while (now() < tEnd) {
            val s = cap()
            // Salah masuk Toko: langsung Back (dikenali dari judul "Toko"), tanpa menunggu
            if (isTokoPage(s)) {
                tokoBacks++
                if (tokoBacks > 4) throw Stop("Halaman Toko terus terbuka sesudah mengetuk Event (4 kali). Periksa tata letak lobi")
                log("Halaman Toko terbuka (salah ketuk Event), langsung Back (" + tokoBacks + ")")
                back()
                tappedEvent = false
                unchanged = 0
                prevEvX = -1f
                waitScreenChange(s.all)
                continue
            }
            if (stardustStep(s)) {
                // Popup Stardust sedang diikuti: sesudahnya petir dicari lewat template di seluruh kolom kiri
                failTaps = maxOf(failTaps, 1)
                tappedEvent = false
                continue
            }
            if (eventOpen(s)) {
                val n = menuCount(s)
                if (n > MIN_MENU - 1) return
                recoverShort(n)
                continue
            }
            if (s.exact("hadiah") != null && waitHadiah("")) {
                val n = menuCount(cap())
                if (n > MIN_MENU - 1) return
                recoverShort(n)
                continue
            }
            if (popups(s)) continue
            lastTxt = s.all.take(120)
            // Halaman Event dikenali dari menu kirinya (dua tanda atau lebih), walau layar juga terbaca mirip lobi
            val onEventPage = eventMarks(s) >= 2 || stardustPage(s)
            if (!isLobby(s) || onEventPage) {
                // Bukan lobby dan bukan halaman Hadiah. Hanya mengetuk kolom ikon kiri kalau layar jelas halaman Event.
                val before = pageTitle(s)
                // Halaman yang salah (Berita, Chat Global): ikon petir di situ bukan tab Hadiah. Back ke lobby, lalu Event dan petir lagi
                val videoPg = before.contains("videosaya") || s.has("panduansorotan")
                if (before == "berita" || before == "semuateman" || s.has("chatglobal") || videoPg) {
                    recoveries++
                    if (recoveries > 3) throw Stop("Halaman salah terus terbuka (" + before + "), bukan Hadiah. Teks layar: " + lastTxt)
                    log("Halaman " + (if (videoPg) "Video Saya" else if (before == "berita") "Berita (Patch Note)" else "Chat Global") + " terbuka, bukan Hadiah. Back ke lobby, lalu ketuk Event dan petir lagi")
                    back()
                    failTaps = 0
                    continue
                }
                // Layar belum jelas: baca ulang tanpa mengetuk kolom kiri. Kalau isinya sama di 3 pembacaan berturut-turut dan cukup
                // banyak tulisan (bukan layar kosong saat memuat), itu halaman yang salah: Back ke lobi, lalu Event diketuk lagi
                if (eventTitle(s).isEmpty() && !onEventPage) {
                    val sig = s.all.take(160)
                    if (sig == unkSig) unkSame++ else {
                        unkSig = sig
                        unkSame = 1
                    }
                    if (sig.length >= 60 && unkSame >= 3) {
                        recoveries++
                        if (recoveries > 3) throw Stop("Halaman salah terus terbuka (bukan Event). Teks layar: " + lastTxt)
                        log("Halaman tidak dikenal terbuka (isinya sama di 3 pembacaan), bukan Event. Back ke lobby, lalu ketuk Event lagi. Teks: " + sig.take(60))
                        back()
                        failTaps = 0
                        tappedEvent = false
                        unchanged = 0
                        unkSig = ""
                        unkSame = 0
                        continue
                    }
                    continue
                }
                unkSig = ""
                unkSame = 0
                tappedEvent = false
                // Baca ulang sebelum mengetuk di titik berisiko
                val s2 = cap()
                if ((isLobby(s2) && eventMarks(s2) < 2) || eventOpen(s2)) continue
                val t2 = pageTitle(s2)
                var tx = s2.w * PETIR_X
                var ty = s2.h * PETIR_Y
                var how = "posisi tetap petir"
                if (failTaps >= 1) {
                    // Ketukan posisi tetap sudah gagal (atau popup Stardust baru selesai): cari ikon petir lewat template di
                    // SELURUH kolom kiri, bukan hanya di dekat posisi tetap, lalu ketuk di tempat ikonnya sebenarnya
                    val col = Rect(0, (s2.h * 0.10f).toInt(), (s2.w * 0.12f).toInt(), (s2.h * 0.95f).toInt())
                    val p = Matcher.findPrefix(s2, "petir", col)
                    if (p != null && p.score >= 0.85f) {
                        tx = p.x
                        ty = p.y
                        how = "template petir di kolom kiri, cocok " + (p.score * 100).toInt() + "%"
                    }
                }
                tapXY(tx, ty, "tab Hadiah (" + how + ") di " + tx.toInt() + "," + ty.toInt() + " (layar " + s2.w + "x" + s2.h + ")")
                if (waitHadiah(t2)) {
                    learnPetir(s2, tx, ty)
                    val n = menuCount(cap())
                    if (n > MIN_MENU - 1) return
                    recoverShort(n)
                    continue
                }
                failTaps++
                if (failTaps >= 2) {
                    recoveries++
                    if (recoveries > 3) throw Stop("Tab Hadiah tidak terbuka setelah beberapa kali. Teks layar: " + lastTxt)
                    log("Tab Hadiah belum terbuka setelah " + failTaps + " ketukan. Back ke lobby, lalu ketuk Event dan petir lagi")
                    back()
                    failTaps = 0
                }
                continue
            }
            if (darkPopupX(s)) continue
            val l = s.exact("event")
            if (l != null) {
                eventMiss = 0
                val same = prevEvX >= 0f && Math.abs(l.cx - prevEvX) < s.w * 0.01f && Math.abs(l.cy - prevEvY) < s.h * 0.01f
                prevEvX = l.cx
                prevEvY = l.cy
                // Lobi masih bergeser (ikon pindah saat memuat): baca lagi, jangan mengetuk
                if (!same) {
                    unchanged = 0
                    continue
                }
                // Sudah diketuk tapi halaman belum terbuka: ketuk ulang hanya kalau lobi tampak tidak berubah di 4 pembacaan berturut-turut
                if (tappedEvent) {
                    unchanged++
                    if (unchanged < 4) continue
                    log("Event belum terbuka sesudah " + unchanged + " pembacaan lobi tanpa perubahan, ketuk ulang")
                }
                unchanged = 0
                tappedEvent = true
                tapLine(l, "Event")
                continue
            }
            val h = Matcher.find(s, "event")
            if (h != null) {
                eventMiss = 0
                val same = prevEvX >= 0f && Math.abs(h.x - prevEvX) < s.w * 0.01f && Math.abs(h.y - prevEvY) < s.h * 0.01f
                prevEvX = h.x
                prevEvY = h.y
                if (!same) {
                    unchanged = 0
                    continue
                }
                if (tappedEvent) {
                    unchanged++
                    if (unchanged < 4) continue
                }
                unchanged = 0
                tappedEvent = true
                tapXY(h.x, h.y, "Event (gambar)")
                continue
            }
            // Tulisan dan gambar Event tidak terbaca. Tidak ada ketukan titik tetap (bisa jatuh di Toko): Event dihitung
            // satu baris di bawah Toko (jarak 10,8% tinggi layar) kalau Toko terbaca; kalau tidak, hanya membaca ulang
            eventMiss++
            if (eventMiss < 2) continue
            val tk = s.exact("toko")
            if (tk != null) {
                val sameTk = prevTkX >= 0f && Math.abs(tk.cx - prevTkX) < s.w * 0.01f && Math.abs(tk.cy - prevTkY) < s.h * 0.01f
                prevTkX = tk.cx
                prevTkY = tk.cy
                if (!sameTk) continue
                if (tappedEvent) {
                    unchanged++
                    if (unchanged < 4) continue
                }
                unchanged = 0
                tappedEvent = true
                log("Tulisan Event tidak terbaca, Event dihitung satu baris di bawah Toko")
                tapXY(tk.cx, tk.cy + s.h * 0.1083f, "Event (satu baris di bawah Toko)")
                continue
            }
            if (eventMiss == 2 || eventMiss % 10 == 0) log("Tulisan Event dan Toko tidak terbaca, membaca ulang tanpa mengetuk. Teks lobi: " + s.all.take(100))
        }
        throw Stop("Halaman Hadiah di Event tidak terbuka. Teks layar terakhir: " + lastTxt)
    }

    private fun openMenu(keys: List<String>, panelKeys: List<String>): Scr? {
        var seen = ""
        for (i in 0 until 7) {
            val s = cap(R_MENU)
            seen = s.all
            for (k in keys) {
                val l = s.find(k)
                if (l != null) {
                    tapLine(l, "menu " + k)
                    return waitPanel(panelKeys)
                }
            }
            val x = s.w * 0.15f
            if (i < 3) swipe(x, s.h * 0.75f, x, s.h * 0.30f) else swipe(x, s.h * 0.30f, x, s.h * 0.75f)
        }
        log("Menu " + keys[0] + " tidak ketemu setelah 7 kali baca. Teks menu terakhir: " + seen.take(140))
        return null
    }

    internal fun okBtn(s: Scr): Line? = s.exact("ok") ?: s.exact("konfirmasi") ?: s.exact("berikutnya")

    internal fun waitOk(maxMs: Long = 4000L): Boolean {
        val t0 = now()
        while (now() - t0 < maxMs) {
            val s = cap(R_OK)
            val b = okBtn(s)
            if (b != null) {
                tapLine(b, "OK")
                lastActive = now()
                // tunggu popup hilang (tanpa tidur tetap); ulangi OK kalau masih terlihat
                var tapT = now()
                val t1 = now()
                while (now() - t1 < 2500L) {
                    val s2 = cap(R_OK)
                    val b2 = okBtn(s2) ?: break
                    if (now() - tapT > 900L) {
                        tapLine(b2, "OK diulang")
                        tapT = now()
                    }
                }
                return true
            }
            val c = s.find("ketukuntuk")
            if (c != null) {
                tapLine(c, "lanjut")
                return true
            }
        }
        return false
    }

    private fun claimLoop(label: String, maxRounds: Int, first: Scr? = null): Int {
        var claimed = 0
        var idle = 0
        var noPopup = 0
        for (round in 0 until maxRounds) {
            if (now() - serverT0 > 15 * 60_000L) throw Stop("Server ini terlalu lama (>15 menit)")
            var s = if (round == 0 && first != null) first else cap(R_PANEL)
            var l = s.exact("klaimsemua") ?: s.find("klaimsemua") ?: s.exactAll("klaim").firstOrNull()
            if (round == 0 && l == null && !s.has("sudahdiklaim")) {
                // Tombol kadang belum tergambar (panel masih memuat): baca ulang sampai 3 kali berturut-turut sebelum dianggap tidak ada
                var reads = 0
                while (l == null && reads < 3 && !s.has("sudahdiklaim")) {
                    alive()
                    s = cap(R_PANEL)
                    l = s.exact("klaimsemua") ?: s.find("klaimsemua") ?: s.exactAll("klaim").firstOrNull()
                    reads++
                }
            }
            if (s.has("sudahdiklaim")) {
                log(label + ": sudah diklaim")
                break
            }
            if (l == null) break
            PakatKirim.marker("TAP:Klaim_$label")
            tapLine(l, "Klaim (" + label + ")")
            claimed++
            lastActive = now()
            var got = waitOk(1000L)
            if (!got) {
                // 1 detik tanpa popup hadiah: kalau tombolnya masih terlihat aktif (emas), ketukan tadi belum berpengaruh. Ketuk ulang SEKALI
                val c = cap(R_PANEL)
                val l2 = c.exact("klaimsemua") ?: c.find("klaimsemua") ?: c.exactAll("klaim").firstOrNull()
                if (l2 != null && !c.has("sudahdiklaim") && btnGold(c, l2)) {
                    log("Klaim (" + label + ") belum berpengaruh 1 detik sesudah ketukan, ketuk ulang")
                    tapLine(l2, "Klaim (" + label + ") (ulang)")
                }
                got = waitOk()
            }
            if (got) {
                noPopup = 0
            } else {
                // tidak ada popup hadiah: kemungkinan sudah terklaim semua, berhenti
                noPopup++
                if (noPopup >= 1) break
            }
        }
        return claimed
    }

    private val menuSupply = listOf("vanguardcoinsupply", "vanguardcoin", "coinsupply")
    private val menuUpdate = listOf("hadiahpembaruan", "hadiahpembaharuan", "pembaruan", "pembaharuan")
    private val menuFeedback = listOf("masukanadvanceserver", "masukanadvance", "masukan")
    // Menu "Keuntungan Vanguard" tertulis dua baris (Keuntungan / Vanguard), jadi "keuntungan" cadangan
    private val menuBenefit = listOf("keuntunganvanguard", "keuntungan")
    private val panelBenefit = listOf("vanguardsrollout", "rollout")

    // Tulisan khas panel kanan tiap menu, untuk memastikan halaman yang benar sudah terbuka
    private val panelSupply = listOf("vanguardcoin", "selesaikan", "klaimsemua", "logindalam")
    private val panelUpdate = listOf("hadiahpembaruan", "menggapaibintang", "patchbaru", "versigame", "sudahdiklaim")
    private val panelFeedback = listOf("berikanmasukan", "menemukanbug", "pengalamanburuk", "mengklaim")

    private fun waitPanel(keys: List<String>, sec: Double = 3.0, quiet: Boolean = false): Scr {
        val t0 = now()
        var s = cap(R_PANEL)
        while (!s.has(*keys.toTypedArray())) {
            if (now() - t0 > (sec * 1000).toLong()) {
                if (!quiet) {
                    log("Panel menu belum terverifikasi dalam " + sec + " detik, lanjut. Teks panel kanan: " + s.all.take(120))
                    val f = cap()
                    if (eventScreenLost(f)) noteEventLost("panel menu belum terbuka", f)
                }
                break
            }
            s = cap(R_PANEL)
        }
        return s
    }

    // Halaman Event hilang atau tertutup popup promo di tengah klaim (diisi waitPanel, claimAgePanel, tapMenuVerified)
    private var eventLost = false
    private var eventShotDone = false

    // Layar penuh: popup promo ("Hadiah Top Up Pertama", "Top Up Sekarang") atau dialog "Pilih Hero", atau sudah kembali ke lobi
    // v33: toko Top Up (keuntungantopup / diamondpass) BUKAN kondisi "Event hilang" — itu halaman yang sah saat alur VG Coin Supply
    private fun eventScreenLost(f: Scr): Boolean {
        if (f.has("keuntungantopup") || f.has("diamondpass")) return false
        return f.has("topuppertama", "topupsekar", "pilihhero", "bintangkeberuntungan", "penawarankhusus") || (isLobby(f) && !eventOpen(f))
    }

    private fun noteEventLost(why: String, f: Scr) {
        eventLost = true
        log("Halaman Event tertutup atau terhalang popup (" + why + "). Teks layar: " + f.all.take(120))
        if (!eventShotDone) {
            eventShotDone = true
            BbcEngine.saveEventShot(f, "event_popup.png")
        }
    }

    // Ketuk menu lalu tunggu panelnya. Kalau 1 detik panel belum berganti dan layar masih halaman Event, ketuk ulang SEKALI
    private fun tapMenuVerified(t: MenuTask, l: Line): Scr {
        tapLine(l, "menu " + t.name)
        var p = waitPanel(t.panel, 1.0, true)
        if (!p.has(*t.panel.toTypedArray())) {
            val f = cap()
            if (eventScreenLost(f)) {
                noteEventLost("sesudah ketuk menu " + t.name, f)
                return p
            }
            log("Panel " + t.name + " belum terbuka 1 detik sesudah ketukan, ketuk ulang")
            tapLine(l, "menu " + t.name + " (ulang)")
            p = waitPanel(t.panel)
        }
        return p
    }

    // Tutup popup yang menutupi (promo, Pilih Hero, Hero Guide) sampai layar bukan popup lagi
    private fun closeEventPopups() {
        for (i in 0 until 8) {
            alive()
            val c = cap()
            if (!c.has("topuppertama", "topupsekar", "pilihhero", "skindeluxe", "bintangkeberuntungan", "penawarankhusus")) {
                if (isLobby(c) && !eventOpen(c) && darkPopupX(c)) continue
                return
            }
            if (!popups(c)) back()
        }
    }


    private fun countPx(s: Scr, fx0: Float, fy0: Float, fx1: Float, fy1: Float, pred: (Int, Int, Int) -> Boolean): Int {
        val x0 = (s.w * fx0).toInt()
        val y0 = (s.h * fy0).toInt()
        val rw = (s.w * fx1).toInt() - x0
        val rh = (s.h * fy1).toInt() - y0
        if (rw <= 0 || rh <= 0) return 0
        val px = IntArray(rw * rh)
        s.bmp.getPixels(px, 0, rw, x0, y0, rw, rh)
        var n = 0
        for (c in px) {
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            if (pred(r, g, b)) n++
        }
        return n
    }

    // Piksel emas di bintang koin x20 (abu-abu = sudah diklaim)
    private fun coinGold(s: Scr): Int =
        countPx(s, 0.715f, 0.43f, 0.83f, 0.65f) { r, g, b -> r > 200 && g > 140 && b < 110 && r - b > 100 }

    // Titik merah kecil di pojok kanan atas koin (siap diklaim)
    private fun coinRed(s: Scr): Int =
        countPx(s, 0.80f, 0.42f, 0.84f, 0.47f) { r, g, b -> r > 215 && g < 75 && b > 40 && b < 130 }

    // Piksel abu-abu di koin (koin yang sudah diklaim berwarna abu-abu)
    private fun coinGray(s: Scr): Int =
        countPx(s, 0.715f, 0.43f, 0.83f, 0.65f) { r, g, b ->
            val mx = maxOf(r, maxOf(g, b))
            val mn = minOf(r, minOf(g, b))
            mx - mn < 35 && mx > 80 && mx < 210
        }

    // Halaman kanan "Masukan Advance Server" masih terbuka (dibaca dari area panel kanan)
    private fun panelUp(s: Scr): Boolean =
        s.has("berikanmasukan", "menemukanbug", "pengalamanburuk", "mengklaim") || s.exact("pergi") != null

    private fun claimCoin(first: Scr) {
        var s = first
        var gold = 0
        var red = 0
        var gray = 0
        var panel = false
        // Tunggu sampai halaman kanan dan koin tergambar. Emas = siap diklaim. Abu-abu bisa berarti sudah diklaim ATAU koin belum
        // selesai tergambar (data panel terlambat masuk, terutama di Realme): abu-abu baru dianggap sudah diklaim kalau
        // 3 pembacaan berturut-turut tetap abu-abu dan jumlahnya sudah berhenti berubah. Kalau emas muncul, langsung diklaim
        val tw = now()
        var grayReads = 0
        var prevGray = -1
        var grayStable = false
        while (true) {
            panel = s.has("berikanmasukan", "menemukanbug", "pengalamanburuk")
            gold = coinGold(s)
            red = coinRed(s)
            gray = coinGray(s)
            if (panel && gold >= GOLD_MIN) break
            if (panel && gray >= GRAY_MIN) {
                grayReads++
                val steady = prevGray > 0 && Math.abs(gray - prevGray) <= maxOf(gray, prevGray) / 20
                log("Koin x20 abu-abu " + grayReads + " (emas=" + gold + ", abu=" + gray + (if (steady) ", stabil" else ", masih berubah") + ")")
                if (grayReads >= 3 && steady) {
                    grayStable = true
                    break
                }
            } else {
                grayReads = 0
            }
            prevGray = gray
            if (now() - tw > 4000L) break
            s = cap(R_PANEL)
        }
        log("Koin x20: emas=" + gold + ", abu=" + gray + ", titik merah=" + red + (if (panel) "" else " (halaman kanan belum terbaca)"))
        var needPergi = true
        var viaPergi = false
        if (panel && red >= RED_MIN) {
            needPergi = false
            log("Koin x20 siap diklaim, Pergi dilewati")
        } else if (grayStable && panel && gold < GOLD_MIN && gray >= GRAY_MIN) {
            log("Koin x20 abu-abu: sudah diklaim, dilewati (stabil 3 pembacaan, tombol Pergi terlihat: " + (if (s.exact("pergi") != null) "ya" else "tidak") + ")")
            return
        } else if (!(panel && gold >= GOLD_MIN)) {
            log("Koin x20 belum terbaca jelas, memakai jalur Pergi")
        }
        if (needPergi) {
            val g = s.exact("pergi")
            if (g != null) {
                // v31: coba inject full klaim via TCP (fb98 → 869a → ce95 → 849a).
                // Konfirmasi via S→C 7000a39c (GenericSuccessAck) atau 7000859a (AdvServerKlaim).
                // 7000d495 bukan indikator advance server — itu physical server migration (abaikan).
                InjectionEngine.clearAdvServerKlaimFlag()
                val fullKlaimInjected = Prefs.viaTcp &&
                    VpnInjectorManager.hasAdvServerKlaimTemplates() &&
                    VpnInjectorManager.injectAdvServerKlaimFull()
                if (!fullKlaimInjected) {
                    // Template belum lengkap → UI tap untuk trigger + capture template
                    log("AdvServer klaim via UI tap (template belum ada atau VPN tidak aktif)")
                    InjectionEngine.clearAdvServerKlaimFlag()
                    tapLine(g, "Pergi")
                    // v32 FIX: tunggu advance server panel load, lalu ketuk tombol Klaim.
                    // Tanpa tap Klaim, 849a tidak pernah dikirim → a39c tidak datang → timeout.
                    // Poll setiap 500ms hingga 6 dtk — panel bisa muncul antara 1,5–3 detik.
                    // v33 FIX: tunggu minimal 2 detik sebelum mulai OCR — panel entry masih tampil sebelum navigasi
                    // selesai; teks "mengklaim" di deskripsi entry panel menyebabkan false match via .find("klaim").
                    // Pakai .exact() saja (match kata penuh) agar tidak cocok dengan "mengklaim".
                    sleepMs(2000)
                    var klaimAdv: Line? = null
                    val tAdvWait = now()
                    while (klaimAdv == null && now() - tAdvWait < 6000L) {
                        sleepMs(500)
                        var sAdv = cap(R_PANEL)
                        klaimAdv = sAdv.exact("klaim")
                        if (klaimAdv == null) {
                            sAdv = cap(R_EVT)
                            klaimAdv = sAdv.exact("klaim")
                        }
                    }
                    if (klaimAdv != null) {
                        log("AdvServer: ketuk Klaim di panel advance server ts=${now()-tAdvWait+2000}ms (mengirim 849a)")
                        tapLine(klaimAdv, "Klaim (advance server)")
                        sleepMs(300)
                    } else {
                        log("AdvServer: tombol Klaim tidak ditemukan di panel setelah 8 dtk (2 dtk wait + 6 dtk poll)")
                    }
                } else {
                    log("AdvServer klaim dikirim via TCP full flow (fb98→869a→ce95→849a)")
                }
                // Tunggu S→C 7000a39c atau 7000859a — konfirmasi klaim advance server.
                // Timeout 15s (injectAdvServerKlaimFull sudah tunggu internal, ini untuk UI path).
                var seen = false
                val t0 = now()
                while (now() - t0 < 15000L) {
                    if (InjectionEngine.isAdvServerKlaimConfirmed()) {
                        seen = true
                        break
                    }
                    Thread.sleep(50)
                }
                // v32: kalau TCP inject tapi timeout → fallback ke UI tap + tap Klaim
                if (!seen && fullKlaimInjected) {
                    log("AdvServer klaim TCP timeout, fallback ke UI tap")
                    InjectionEngine.clearAdvServerKlaimFlag()
                    tapLine(g, "Pergi (fallback UI)")
                    // v33: sama seperti primary path — 2 dtk wait + exact only
                    sleepMs(2000)
                    var klaimAdvFb: Line? = null
                    val tAdvFbWait = now()
                    while (klaimAdvFb == null && now() - tAdvFbWait < 6000L) {
                        sleepMs(500)
                        var sAdvFb = cap(R_PANEL)
                        klaimAdvFb = sAdvFb.exact("klaim")
                        if (klaimAdvFb == null) {
                            sAdvFb = cap(R_EVT)
                            klaimAdvFb = sAdvFb.exact("klaim")
                        }
                    }
                    if (klaimAdvFb != null) {
                        log("AdvServer fallback: ketuk Klaim di panel advance server ts=${now()-tAdvFbWait+2000}ms")
                        tapLine(klaimAdvFb, "Klaim (advance server fallback)")
                        sleepMs(300)
                    } else {
                        log("AdvServer fallback: tombol Klaim tidak ditemukan di panel setelah 8 dtk")
                    }
                    val t1 = now()
                    while (now() - t1 < 15000L) {
                        if (InjectionEngine.isAdvServerKlaimConfirmed()) { seen = true; break }
                        Thread.sleep(50)
                    }
                }
                log(if (seen) "Advance server klaim dikonfirmasi (7000a39c/7000859a) ts=${now()-t0}ms" else "Pergi timeout, lanjut kembali")
                // v27: pakai backFast() — step wait tidak diperlukan, kita poll OCR sendiri
                backFast()
                sleepMs(150) // animasi balik minimal
                if (!waitEventOpen(3.0)) {
                    log("Kembali dari Pergi, membuka Event lagi")
                    openEvent()
                    openMenu(menuFeedback, panelFeedback)
                }
                viaPergi = true
            } else {
                log("Tombol Pergi tidak terbaca")
            }
        }
        if (viaPergi) {
            // Sesudah kembali dari Pusat Bantuan koin pasti bisa diklaim: ketuk begitu panel kanan dan koin x20 terlihat
            // (emas atau titik merah), TANPA menunggu titik merah. Kalau panel belum tergambar, terus membaca layar
            // (maks 6 dtk) alih-alih menyerah di pembacaan pertama
            var visible = false
            val tr = now()
            while (true) {
                alive()
                s = cap(R_PANEL)
                if (panelUp(s) && (coinGold(s) >= GOLD_MIN || coinRed(s) >= RED_MIN)) {
                    visible = true
                    break
                }
                if (now() - tr > 6000L) break
            }
            if (!visible && !panelUp(s)) {
                log("Panel Masukan Advance Server belum terbaca 6 dtk setelah kembali dari Pusat Bantuan, membuka menu lagi")
                val re = openMenu(menuFeedback, panelFeedback)
                if (re != null) s = re
            }
            if (panelUp(s)) {
                PakatKirim.marker("TAP:koin_x20_viaPergi")
                tapXY(s.w * COIN_X, s.h * COIN_Y, if (visible) "koin x20" else "koin x20 (koin belum tampak emas)")
                if (!waitOk()) {
                    // Tidak ada popup OK: belum terklaim. Ketuk ulang SEKALI selagi koin masih terlihat siap
                    val s3 = cap(R_PANEL)
                    if (panelUp(s3) && (coinGold(s3) >= GOLD_MIN || coinRed(s3) >= RED_MIN)) {
                        PakatKirim.marker("TAP:koin_x20_ulang")
                        tapXY(s3.w * COIN_X, s3.h * COIN_Y, "koin x20 (ulang)")
                        waitOk()
                    }
                }
            } else {
                log("Koin x20 tidak diketuk: panel Masukan Advance Server tidak terbaca")
            }
            return
        }

        // Tanpa Pergi (titik merah sudah terlihat sejak awal): perilaku lama
        var ready = false
        val tr = now()
        while (true) {
            s = cap(R_PANEL)
            if (!panelUp(s)) break
            if (coinRed(s) >= RED_MIN) {
                ready = true
                break
            }
            if (now() - tr > 2000L) break
        }
        if (panelUp(s)) {
            PakatKirim.marker("TAP:koin_x20_langsung")
            tapXY(s.w * COIN_X, s.h * COIN_Y, if (ready) "koin x20" else "koin x20 (titik merah belum terlihat)")
            waitOk()
        }
    }

    // "Diklaim 1/5": angka yang sudah diklaim dan jumlah total (tanda / hilang di norm, jadi dua angka berurutan)
    private fun benefitCount(s: Scr): Pair<Int, Int>? {
        val m = Regex("klaim(\\d)(\\d)").find(s.all) ?: return null
        return Pair(m.groupValues[1].toInt(), m.groupValues[2].toInt())
    }

    // "Klaim lain kali 0h 0j 0m": siap diklaim kalau semua angka 0. Sedang menunggu (mis. 7h 0j 0m) = false. null = tidak terbaca
    private fun benefitReady(s: Scr): Boolean? {
        val l = s.find("klaimlainkali") ?: return null
        val row = s.lines.filter { Math.abs(it.cy - l.cy) < s.h * 0.035f && it.r.right >= l.r.left }.sortedBy { it.cx }
        var t = row.joinToString("") { it.norm }
        val i = t.indexOf("klaimlainkali")
        if (i >= 0) t = t.substring(i + 13)
        t = t.replace('o', '0')
        val nums = Regex("[0-9]+").findAll(t).mapNotNull { it.value.toIntOrNull() }.toList()
        if (nums.isEmpty()) return null
        return nums.all { it == 0 }
    }

    // Keuntungan Vanguard: ketuk lencana kuning "I", popup "Memperoleh Hadiah" (Vanguard Coin 100) ditutup dengan OK.
    // Sesudah diklaim hitungan mundur jalan (7 jam) dan jumlah klaim naik (maks 5 per hari)
    private fun claimBenefit() {
        var s = cap(R_BENEFIT)
        var ready: Boolean? = null
        var cnt: Pair<Int, Int>? = null
        val t0 = now()
        while (true) {
            alive()
            cnt = benefitCount(s)
            ready = benefitReady(s)
            if (ready != null) break
            if (now() - t0 > 3000L) break
            s = cap(R_BENEFIT)
        }
        log("Keuntungan Vanguard: diklaim " + (if (cnt != null) cnt.first.toString() + "/" + cnt.second else "?") +
            ", hitungan mundur " + (when (ready) { true -> "0 (siap)"; false -> "masih jalan"; null -> "tidak terbaca" }))
        if (cnt != null && cnt.first >= cnt.second) {
            log("Keuntungan Vanguard: sudah diklaim semua hari ini")
            return
        }
        if (ready == false) {
            log("Keuntungan Vanguard: belum waktunya klaim lagi, dilewati")
            return
        }
        for (attempt in 0 until 2) {
            PakatKirim.marker("TAP:lencana_Keuntungan_VG" + (if (attempt > 0) "_ulang" else ""))
            tapXY(s.w * BENEFIT_X, s.h * BENEFIT_Y, "lencana I (Keuntungan Vanguard)" + (if (attempt > 0) " (ulang)" else ""))
            lastActive = now()
            if (waitOk(2500L)) {
                log("Keuntungan Vanguard: hadiah diterima")
                return
            }
            // Tanpa popup hadiah: kalau hitungan mundur sudah jalan berarti klaim masuk, kalau panel hilang berhenti,
            // selain itu ketuk ulang SEKALI
            val c = cap(R_BENEFIT)
            if (benefitReady(c) == false) {
                log("Keuntungan Vanguard: hitungan mundur sudah jalan, dianggap terklaim")
                return
            }
            if (!c.has(*panelBenefit.toTypedArray())) {
                log("Keuntungan Vanguard: panel tidak terbaca lagi, berhenti")
                return
            }
            s = c
        }
        log("Keuntungan Vanguard: tidak ada popup hadiah sesudah 2 ketukan")
    }

    // FIX: OCR sering memotong teks tab kalau sebagian off-screen.
    // "Verifikasi Usia" → norm "verifikasiusia", tapi OCR di device return "ikasiusia"
    // (prefix "verifi" terpotong). Tambah fallback "ikasiusia" supaya s.find() bisa match.
    // AppLog konfirmasi: line 695 "Verifikasi Usia: menu tidak ada" karena cuma cek "verifikasiusia".
    private val menuAge = listOf("verifikasiusia", "ikasiusia")
    private val panelAge = listOf("verifikasiusia", "penghubunganakun", "orangtua", "satukali")

    // Tombol "Klaim Semua": emas = siap, abu-abu = sudah diklaim. Diukur dari warna di kiri dan kanan tulisan.
    private fun btnGold(s: Scr, b: Line): Boolean {
        var r = 0
        var bl = 0
        var n = 0
        val bmp = s.bmp
        for (x in intArrayOf(b.r.left - 16, b.r.right + 16)) {
            for (dy in intArrayOf(-12, 0, 12)) {
                val y = (b.cy + dy).toInt()
                if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
                val c = bmp.getPixel(x, y)
                r += (c shr 16) and 255
                bl += c and 255
                n++
            }
        }
        if (n == 0) return true
        return (r - bl) / n > 35
    }

    private fun cancelPeti() {
        val s = cap(R_OK)
        val b = s.exact("batal") ?: s.find("batal")
        if (b != null) tapLine(b, "Batal (Isi Peti)") else back()
    }

    // Klaim Verifikasi Usia (sekali per server): menu Verifikasi Usia, Klaim Semua, Gunakan sekarang,
    // geser peti ke kiri sampai kartu Vanguard Coin, tombol + lalu Konfirmasi, lalu OK. Bisa dimatikan di Pengaturan.
    private fun claimAgePanel(m0: Scr) {
        var m = m0
        var b = m.exact("klaimsemua") ?: m.find("klaimsemua")
        if (b == null && !m.has("sudahdiklaim", "telahdiklaim")) {
            // Tombol kadang belum tergambar walau panelnya sudah terbaca: baca ulang (maksimal 1,5 detik)
            val t0 = now()
            while (b == null && now() - t0 < 1500L) {
                alive()
                m = cap(R_PANEL)
                b = m.exact("klaimsemua") ?: m.find("klaimsemua")
            }
        }
        if (b == null) {
            log("Verifikasi Usia: tombol Klaim Semua tidak terbaca, lanjut")
            return
        }
        if (!btnGold(m, b)) {
            // Abu-abu bisa berarti belum selesai memuat: baru dianggap sudah diklaim kalau 3 pembacaan berturut-turut tetap abu-abu
            var grayN = 1
            var nowGold = false
            while (grayN < 3) {
                alive()
                m = cap(R_PANEL)
                val b2 = m.exact("klaimsemua") ?: m.find("klaimsemua")
                if (b2 != null && btnGold(m, b2)) {
                    b = b2
                    nowGold = true
                    break
                }
                grayN++
            }
            if (!nowGold) {
                log("Verifikasi Usia: sudah diklaim (tombol abu-abu di 3 pembacaan)")
                return
            }
            log("Verifikasi Usia: tombol berubah emas saat dibaca ulang, diklaim")
        }
        PakatKirim.marker("TAP:Klaim_Verifikasi_Usia")
        tapLine(b!!, "Klaim Semua (Verifikasi Usia)")
        lastActive = now()

        // Ketuk "Gunakan sekarang" di popup Memperoleh Hadiah
        var used = false
        var retriedClaim = false
        val t0 = now()
        // Popup hadiah kadang terlambat (game lag): tunggu sampai terbaca (maks 12 dtk), tanpa jeda tetap. Yang ditunggu
        // hanya tombol Gunakan sekarang; OK di sisi kiri popup TIDAK PERNAH diketuk di langkah ini
        while (now() - t0 < 12_000L) {
            alive()
            val s = cap(R_OK)
            val g = s.find("gunakansekarang")
            if (g != null) {
                tapLine(g, "Gunakan sekarang")
                used = true
                break
            }
            // 1 detik tanpa popup hadiah: kalau tombol Klaim Semua masih terlihat aktif (emas), ketukan tadi belum berpengaruh. Ketuk ulang SEKALI
            if (!retriedClaim && now() - t0 > 1000L) {
                retriedClaim = true
                val c = cap()
                if (!eventScreenLost(c)) {
                    val pc = subScr(c, R_PANEL)
                    val b2 = pc.exact("klaimsemua") ?: pc.find("klaimsemua")
                    if (b2 != null && btnGold(pc, b2)) {
                        log("Klaim Semua belum berpengaruh 1 detik sesudah ketukan, ketuk ulang")
                        tapLine(b2, "Klaim Semua (Verifikasi Usia) (ulang)")
                    }
                }
            }
        }
        if (!used) {
            val f = cap()
            log("Verifikasi Usia: tombol Gunakan sekarang tidak muncul. Teks layar saat itu: " + f.all.take(160))
            if (eventScreenLost(f)) {
                noteEventLost("sesudah Klaim Semua", f)
            } else if (f.has("memperolehhadiah")) {
                val why = "Popup Memperoleh Hadiah terbuka tapi tombol Gunakan sekarang tidak terbaca (OK tidak diketuk supaya peti tidak terlewat)"
                BbcEngine.captureProblem(why)
                throw Stop(why)
            } else {
                waitOk()
            }
            return
        }

        // Isi Peti: geser ke kiri sampai kartu Vanguard Coin (kotak terakhir) terlihat
        var found: Scr? = null
        var seenPeti = false
        var swipes = 0
        val t1 = now()
        while (now() - t1 < 25_000L) {
            alive()
            val s = cap()
            if (s.has("isipeti", "terpilih")) seenPeti = true
            if (seenPeti && s.has("vanguardcoin")) {
                found = s
                break
            }
            if (seenPeti && swipes < 14) {
                doSwipe(s.w * 0.85f, s.h * 0.50f, s.w * 0.15f, s.h * 0.50f, 300, "geser peti ke kiri")
                swipes++
                sleepMs(450)
            }
        }
        val f0 = found
        if (f0 == null) {
            log("Verifikasi Usia: kartu Vanguard Coin tidak ketemu setelah " + swipes + " geseran, membatalkan")
            cancelPeti()
            return
        }
        // Tunggu kartu berhenti bergerak: posisi tulisan Vanguard Coin sama di dua bacaan berturut-turut (menggantikan jeda tetap 450 ms)
        var sp: Scr = f0
        var lbl: Line? = f0.find("vanguardcoin")
        val tSt = now()
        while (now() - tSt < 2000L) {
            alive()
            val nn = cap()
            val l2 = nn.find("vanguardcoin") ?: continue
            val stable = lbl != null && Math.abs(l2.cx - lbl.cx) < nn.w * 0.004f && Math.abs(l2.cy - lbl.cy) < nn.h * 0.006f
            sp = nn
            lbl = l2
            if (stable) break
        }
        if (lbl == null) {
            log("Verifikasi Usia: tulisan Vanguard Coin hilang dari layar, membatalkan")
            cancelPeti()
            return
        }
        // Tombol + ada di kanan bawah kartu: sekitar 106 px ke kanan dan 123 px ke bawah dari tulisan (layar 2400x1080)
        val px = lbl.cx + sp.w * 0.0442f
        val py = lbl.cy + sp.h * 0.1139f
        var picked = false
        var kbPicked: Line? = null
        for (k in 0 until 3) {
            tapXY(px, py, "tambah (+) kotak Vanguard Coin", true)
            // Periksa terus-menerus tanpa jeda tetap (menggantikan 350 ms). Berhasil kalau tulisan "Terpilih 1/1" terbaca
            // ATAU tombol Konfirmasi sudah berwarna emas (abu-abu = belum terpilih); maksimal 0,9 detik sebelum mengetuk + lagi
            val tw = now()
            while (now() - tw < 900L) {
                alive()
                val s2 = cap()
                val kb2 = s2.exact("konfirmasi") ?: s2.find("konfirmasi")
                if (s2.has("terpilih11") || (kb2 != null && btnGold(s2, kb2))) {
                    picked = true
                    kbPicked = kb2
                    break
                }
            }
            if (picked) break
        }
        if (!picked) {
            log("Verifikasi Usia: Vanguard Coin belum terpilih (Terpilih 1/1 tidak terbaca), membatalkan")
            cancelPeti()
            return
        }
        // Konfirmasi memakai bacaan yang sudah ada (tanpa membaca layar lagi); baca ulang hanya kalau tombolnya belum terbaca
        var kb = kbPicked
        if (kb == null) {
            val sk = cap(R_OK)
            kb = sk.exact("konfirmasi") ?: sk.find("konfirmasi")
        }
        if (kb == null) {
            log("Verifikasi Usia: tombol Konfirmasi tidak terbaca, membatalkan")
            cancelPeti()
            return
        }
        tapLine(kb, "Konfirmasi")
        lastActive = now()
        if (waitOk()) log("Verifikasi Usia selesai (Vanguard Coin 300)") else log("Verifikasi Usia: popup hasil tidak terbaca")
    }

    // Satu proses klaim di halaman petir: nama, kata kunci menu kiri, kata kunci panel kanan, dan langkah klaimnya
    // strict = tulisan khas panel kanan milik menu itu (dipakai untuk memastikan menu paling atas memang sudah terbuka)
    private class MenuTask(val name: String, val menu: List<String>, val panel: List<String>, val strict: List<String> = emptyList(), val run: (Scr) -> Unit)

    // Proses yang menunya sudah terlihat di layar diklaim dulu (urut dari atas ke bawah, menu dibaca satu kali).
    // Menu baru digeser SEKALI kalau masih ada proses yang menunya belum terlihat, lalu dibaca satu kali lagi.
    // Nama proses Event yang menunya tidak ketemu di klaim terakhir (dipakai pemeriksaan ulang VG minimal)
    private val missingMenus = ArrayList<String>()

    // only = null: semua proses. Kalau diisi (pemeriksaan ulang), hanya proses bernama itu yang dikerjakan
    internal fun claimEvents(only: List<String>? = null) {
        eventRich = false
        eventLost = false
        eventShotDone = false
        missingMenus.clear()
        openEvent()
        // Klaim VG: kalau diamond di lobby tidak terbaca (slot menampilkan bintang), diamond dibaca di bar atas halaman Event.
        // 1000 atau lebih = klaim di server ini dihentikan
        if (mode == 0 && BbcEngine.seenDiamondsValue() < 0) {
            val d = BbcEngine.eventDiamonds()
            if (d >= 1000) {
                log("Diamond di halaman Event " + d + " (1000 atau lebih): klaim di server ini dilewati")
                eventRich = true
                backToLobby()
                return
            }
        }

        // Titik tangkap #2–#5: tiap jenis klaim VG dapat file capture sendiri-sendiri (reset dulu
        // supaya tidak nyambung ke file titik sebelumnya, lalu PakatKirim.reset() lagi sesudahnya
        // supaya traffic di antara titik tidak ikut kecatet di titik berikutnya).
        val pending = ArrayList<MenuTask>()
        if (Prefs.claimAge) pending.add(MenuTask("Verifikasi Usia", menuAge, panelAge, strict = listOf("satukali", "penghubunganakun", "orangtua")) { m ->
            PakatKirim.reset(); PakatKirim.aktifkanTangkap("Verifikasi Usia")
            try { claimAgePanel(m) } finally { PakatKirim.reset() }
        })
        pending.add(MenuTask("Vanguard Coin Supply", menuSupply, panelSupply, strict = listOf("loginkedalam", "selesaikan1", "menangkan2")) { m ->
            PakatKirim.reset(); PakatKirim.aktifkanTangkap("Vanguard Coin Supply")
            val n = try { claimLoop("Vanguard Coin Supply", 3, m) } finally { PakatKirim.reset() }
            log("Vanguard Coin Supply selesai (" + n + " ketukan klaim)")
        })
        pending.add(MenuTask("Hadiah Pembaruan", menuUpdate, panelUpdate, strict = listOf("menggapaibintang", "patchbaru", "versigame")) { m ->
            PakatKirim.reset(); PakatKirim.aktifkanTangkap("Hadiah Pembaruan")
            val n = try { claimLoop("Hadiah Pembaruan", 3, m) } finally { PakatKirim.reset() }
            log("Hadiah Pembaruan selesai (" + n + " ketukan klaim)")
        })
        pending.add(MenuTask("Masukan Advance Server", menuFeedback, panelFeedback, strict = listOf("berikanmasukan", "menemukanbug", "pengalamanburuk")) { m ->
            PakatKirim.reset(); PakatKirim.aktifkanTangkap("Masukan Advance Server")
            try { claimCoin(m) } finally { PakatKirim.reset() }
            log("Masukan Advance Server selesai")
        })
        pending.add(MenuTask("Keuntungan Vanguard", menuBenefit, panelBenefit, strict = panelBenefit) { _ ->
            claimBenefit()
            log("Keuntungan Vanguard selesai")
        })

        if (only != null) pending.removeAll { it.name !in only }
        var scrolled = false
        var topChecked = false
        var panelFrame: Scr? = null
        var reopens = 0
        var processed = 0   // berapa proses yang menunya ketemu dan dijalankan di server ini
        // Halaman Event hilang atau tertutup popup: tutup popup, kembali ke lobi, buka Event lagi, lanjutkan proses yang belum selesai
        fun reopenEvent(why: String = "tertutup popup") {
            eventLost = false
            reopens++
            if (reopens > 2) throw Stop("Halaman Event berulang bermasalah (3 kali, " + why + "). Lihat masalah.png dan event_popup.png di Pictures/VGKlaim")
            log("Menutup popup lalu membuka Event lagi (" + reopens + ", " + why + ") untuk menyelesaikan: " + pending.joinToString { it.name })
            closeEventPopups()
            backToLobby()
            openEvent()
            topChecked = false
            scrolled = false
            panelFrame = null
        }
        outer@ while (pending.isNotEmpty()) {
            // Pembacaan pertama (halaman Hadiah baru terbuka): SATU tangkapan penuh dipakai untuk daftar menu dan panel kanan
            val full: Scr? = if (!topChecked) cap() else null
            val s = if (full != null) subScr(full, R_MENU) else cap(R_MENU)
            if (full != null) panelFrame = subScr(full, R_PANEL)
            // Letak menu tiap proses yang menunya terlihat sekarang, diurut dari atas ke bawah. Dibaca SEKALI;
            // posisi menu tidak berpindah selama bot tidak keluar dari halaman petir, jadi tidak perlu dibaca ulang.
            val found = ArrayList<Pair<MenuTask, Line>>()
            for (t in pending) {
                var l: Line? = null
                for (k in t.menu) {
                    l = s.find(k)
                    if (l != null) break
                }
                if (l != null) found.add(Pair(t, l))
            }
            // Keuntungan Vanguard dikerjakan paling akhir: sesudah diklaim, urutan menu di daftar kiri bisa bergeser
            found.sortBy { it.second.cy + (if (it.first.name == "Keuntungan Vanguard") 100000f else 0f) }
            // Hanya sekali, tepat setelah halaman Hadiah dibuka (belum ada ketukan menu): menu paling atas sudah terpilih bawaan
            var skipTop: MenuTask? = null
            if (!topChecked) {
                topChecked = true
                skipTop = detectOpenTopMenu(s, pending, panelFrame ?: cap(R_PANEL))
            }
            for ((t, l) in found) {
                alive()
                val panel: Scr
                if (t === skipTop) {
                    log("Menu " + t.name + " sudah terbuka (paling atas), tidak diketuk")
                    panel = panelFrame ?: cap(R_PANEL)
                } else {
                    panel = tapMenuVerified(t, l)
                }
                if (eventLost) {
                    reopenEvent()
                    continue@outer
                }
                t.run(panel)
                if (eventLost) {
                    // proses ini belum tentu selesai: tetap di daftar, diulang sesudah Event dibuka lagi
                    reopenEvent()
                    continue@outer
                }
                pending.remove(t)
                processed++
            }
            if (pending.isEmpty()) break
            if (!scrolled) {
                val x = s.w * 0.15f
                swipe(x, s.h * 0.75f, x, s.h * 0.30f)
                scrolled = true
                continue
            }
            // Tidak satu pun menu terbaca: kemungkinan halaman yang salah. Jangan lanjut diam-diam ke server berikutnya:
            // buka Event lagi (maks 2x), lalu berhenti dengan masalah.png dan teks layar
            if (processed == 0 && only == null) {
                log("Tidak satu pun menu Event terbaca (halaman mungkin salah). Teks layar: " + s.all.take(120))
                reopenEvent("tidak ada menu terbaca")
                continue
            }
            for (t in pending) {
                log(t.name + ": menu tidak ada, lanjut. Teks menu terakhir: " + s.all.take(100))
                if (t.name != "Keuntungan Vanguard") missingMenus.add(t.name)
            }
            break
        }

        backToLobby()
    }

    // Menu paling atas di daftar kiri halaman Hadiah otomatis terpilih saat halaman baru dibuka. Kalau itu salah satu proses
    // yang akan diklaim, menunya tidak perlu diketuk. Syarat (semuanya): (1) labelnya salah satu menu yang akan diklaim,
    // (2) ada pita terang di belakang labelnya, (3) panel kanan memuat tulisan khas menu itu. Selain itu, kembali diketuk seperti biasa
    // Potongan satu tangkapan penuh menurut area (supaya satu screenshot cukup untuk menu dan panel sekaligus)
    private fun subScr(s: Scr, reg: Reg): Scr {
        val r = rect(s.bmp, reg)
        return Scr(s.bmp, s.lines.filter { it.cx >= r.left && it.cx <= r.right && it.cy >= r.top && it.cy <= r.bottom })
    }

    private fun detectOpenTopMenu(s: Scr, pending: List<MenuTask>, p: Scr): MenuTask? {
        val menuLines = s.lines.filter { it.cx < s.w * 0.27f && it.cy > s.h * 0.12f && it.norm.length >= 6 }
        val top = menuLines.minByOrNull { it.cy } ?: return null
        val row = s.lines
            .filter { it.cx < s.w * 0.27f && kotlin.math.abs(it.cx - top.cx) < s.w * 0.12f && it.cy >= top.cy - s.h * 0.03f && it.cy <= top.cy + s.h * 0.07f }
            .sortedBy { it.cy }
            .joinToString("") { it.norm }
        val task = pending.firstOrNull { t -> t.menu.any { row.contains(it) } }
        if (task == null) {
            log("Menu paling atas (" + row.take(40) + ") bukan salah satu yang diklaim, semua menu diketuk")
            return null
        }
        val lumTop = bandLum(s, top.cy - s.h * 0.025f, top.cy + s.h * 0.045f)
        val lumRef = bandLum(s, top.cy + s.h * 0.13f, top.cy + s.h * 0.22f)
        log("Menu paling atas: " + task.name + ", pita terang " + lumTop.toInt() + " vs baris bawah " + lumRef.toInt())
        if (lumTop < lumRef * 1.6f || lumTop - lumRef < 25f) {
            log("Pita terang tidak terlihat, menu tetap diketuk")
            return null
        }
        if (task.strict.isEmpty() || !p.has(*task.strict.toTypedArray())) {
            log("Panel kanan belum memuat tulisan khas " + task.name + ", menu tetap diketuk")
            return null
        }
        return task
    }

    // Rata-rata kecerahan strip tipis di tepi kiri daftar menu (x 10,8% sampai 11,4% lebar): di situ pita menu terpilih dimulai
    private fun bandLum(s: Scr, y0: Float, y1: Float): Float {
        val bm = s.bmp
        val x0 = (bm.width * 0.108f).toInt()
        val x1 = (bm.width * 0.114f).toInt().coerceAtLeast(x0 + 2)
        val ya = y0.toInt().coerceIn(0, bm.height - 1)
        val yb = y1.toInt().coerceIn(ya + 1, bm.height)
        var sum = 0.0
        var n = 0
        var y = ya
        while (y < yb) {
            var x = x0
            while (x < x1) {
                val c = bm.getPixel(x, y)
                val r = (c shr 16) and 255
                val g = (c shr 8) and 255
                val b = c and 255
                sum += 0.299 * r + 0.587 * g + 0.114 * b
                n++
                x += 2
            }
            y += 3
        }
        return if (n == 0) 0f else (sum / n).toFloat()
    }

    internal fun isDone(n: String): Boolean = done.contains(n) || skipped.contains(n)

    internal fun refreshCount() {
        val all = HashSet<String>()
        all.addAll(done)
        all.addAll(skipped)
        doneCount = all.size
    }

    // Saklar Topup (Beranda, Klaim VG): beli 500 Diamond dengan Vanguard Coin sebelum pindah server
    internal var eventRich = false

    // Satu server Klaim VG: klaim event, baca Vanguard Coin di lobby, lalu Topup (kalau menyala dan koin cukup),
    // lalu catat hasilnya di Catatan Cabang
    private fun claimAndNote(name: String?) {
        claimEvents()
        if (eventRich) {
            CatatanLink.report(name, null, "1000 dm")
            return
        }
        var vg = readVgOrStop()
        // VG minimal (Beranda, 0 = mati): kalau ada menu Event yang tidak ketemu DAN Vanguard Coin di lobi masih di bawah angka itu,
        // Event dibuka lagi dan hanya menu yang belum terklaim dicari ulang, maksimal 2 kali. Server yang akan Topup dikecualikan.
        // Tanpa menu yang hilang, VG rendah dianggap wajar (misalnya Verifikasi Usia sudah diklaim sebelumnya)
        val vgMin = Prefs.vgMin
        if (vgMin > 0) {
            var tries = 0
            while (tries < 2 && missingMenus.isNotEmpty() && vg < vgMin && !(Prefs.topUp && vg >= TOPUP_VG)) {
                tries++
                val miss = missingMenus.toList()
                log("VG " + vg + " di bawah minimal " + vgMin + " dan menu belum ketemu (" + miss.joinToString() + "), buka Event lagi (" + tries + "/2)")
                claimEvents(miss)
                vg = readVgOrStop()
            }
            if (tries > 0) {
                if (missingMenus.isNotEmpty() && vg < vgMin) {
                    log("VG " + vg + " masih di bawah minimal " + vgMin + " sesudah " + tries + " kali coba ulang, menu tidak ketemu: " + missingMenus.joinToString())
                } else {
                    log("Sesudah coba ulang, VG " + vg + (if (vg >= vgMin) " (sudah mencapai minimal " + vgMin + ")" else ""))
                }
            }
        }
        if (Prefs.topUp) {
            if (vg >= TOPUP_VG) {
                if (BbcEngine.topUpOnly()) {
                    CatatanLink.report(name, null, "1000 dm")
                    return
                }
            } else {
                log("Vanguard Coin " + vg + " kurang dari " + TOPUP_VG + ": Topup di server ini dilewati")
            }
        }
        CatatanLink.report(name, null, vg.toString() + " VG")
    }

    // Vanguard Coin minimal untuk membeli 500 Diamond di menu Top Up
    private const val TOPUP_VG = 500

    // Baca Vanguard Coin di lobby. Tidak terbaca: berhenti dengan masalah.png supaya penyebabnya kelihatan
    private fun readVgOrStop(): Int {
        val v = BbcEngine.lobbyVgNow()
        if (v >= 0) return v
        BbcEngine.vgProblemShot()
        throw Stop("Vanguard Coin tidak terbaca di slot kedua lobi (bintang tidak muncul). Lihat masalah.png: kotak kuning = area angka, biru muda = area ikon")
    }

    // Level dan diamond yang terbaca saat lobby muncul dilaporkan ke Catatan Cabang.
    // true = diamond di lobby sudah 1000 atau lebih: klaim di server ini dilewati
    private fun lobbyReport(name: String?): Boolean {
        val lv = BbcEngine.seenLevelValue()
        val d = BbcEngine.seenDiamondsValue()
        CatatanLink.report(name, lv, if (d >= 1000) "1000 dm" else null)
        if (d >= 1000) {
            log("Diamond di lobby " + d + " (1000 atau lebih): klaim di server ini dilewati")
            return true
        }
        return false
    }

    private fun claimServer(name: String) {
        serverT0 = now()
        resetStats()
        status = "Klaim " + name
        log("===== SERVER " + name + " =====")
        // Capture paket sekarang granular per titik aksi (lihat claimEvents/awaitLobby/
        // topUpOnly/sendYacht), bukan satu file borongan per server — jadi tidak di-reset/
        // diaktifkan di sini lagi.
        if (!lobbyReport(name)) claimAndNote(name)
        log("Waktu klaim " + name + ": " + ((now() - serverT0) / 1000) + " dtk, " + statLine())
        done.add(name)
        Prefs.addDone(name, acct)
        lastClaimed = name
        refreshCount()
        log("Server " + name + " selesai. Progres " + doneCount + "/" + total)
    }

    internal fun openOwnApp() {
        val c = app ?: return
        val i = Intent(c, MainActivity::class.java)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        val ctx: Context = ClaimService.inst ?: c
        ctx.startActivity(i)
    }

    // Pilihan "Setelah selesai": 1 = kembali ke VG Klaim, 2 = ke Home, 3 = tetap di game
    internal fun finishAction() {
        val mode = Prefs.afterDone
        val svc = ClaimService.inst
        if (mode == 3) {
            log("Setelah selesai: tetap di game")
            try {
                backToLobby()
            } catch (e: Stop) {
                log("Tidak bisa kembali ke lobby: " + e.message)
            }
            return
        }
        // Langsung pindah, tanpa menutup game dan tanpa membuka Recents
        if (mode == 1) {
            log("Setelah selesai: langsung kembali ke Klaim & Kirim")
            openOwnApp()
        } else {
            log("Setelah selesai: langsung ke Home")
            svc?.home()
        }
    }

    private fun doneText(stopped: Boolean): String {
        if (mode == 1) return BbcEngine.bannerText(stopped)
        val n = done.size
        val t = if (total > 0) total else n
        val sk = if (skipped.isNotEmpty()) " (" + skipped.size + " dilewati)" else ""
        if (stopped) return "Berhenti: " + n + " dari " + t + " server diklaim" + sk
        if (n >= t) return "Selesai, " + n + " server telah diklaim"
        return "Selesai: " + n + " dari " + t + " server diklaim" + sk
    }

    internal fun showBanner(stopped: Boolean) {
        try {
            ClaimService.inst?.banner(doneText(stopped))
        } catch (_: Throwable) {
        }
    }

    // ---------- Verifikasi usia lewat Youth Care (Profil): SEKALI per akun, di server pertama ----------

    private fun waitScr(ms: Long, pred: (Scr) -> Boolean): Scr? {
        val t0 = now()
        while (now() - t0 < ms) {
            alive()
            val s = cap()
            if (pred(s)) {
                log("    cocok di baca #" + readNo + ", " + (now() - t0) + " ms sejak mulai tunggu")
                return s
            }
            sleepMs(60)
        }
        return null
    }

    // Tombol "Lanjutkan" di halaman web (layar tegak): baris "Lanjutkan" yang paling bawah
    private fun webNext(s: Scr): Line? =
        s.lines.filter { it.norm == "lanjutkan" && it.cy > s.h * 0.55f }.maxByOrNull { it.cy }

    // Tombol biru aktif (bukan abu-abu): contoh warna piksel di bagian kiri tombol
    private fun isBlueBtn(s: Scr, l: Line): Boolean {
        return try {
            val sx = s.bmp.width.toFloat() / s.w
            val sy = s.bmp.height.toFloat() / s.h
            val x = (s.w * 0.15f * sx).toInt().coerceIn(0, s.bmp.width - 1)
            val y = (l.cy * sy).toInt().coerceIn(0, s.bmp.height - 1)
            val px = s.bmp.getPixel(x, y)
            val r = (px shr 16) and 255
            val b = px and 255
            b > 190 && r < 130
        } catch (e: Throwable) {
            false
        }
    }

    internal fun ageVerifyOnce() {
        if (!Prefs.claimAge) return
        if (acct != "-" && Prefs.ageVerified(acct)) {
            log("Verifikasi usia: akun ini sudah selesai sebelumnya, dilewati")
            return
        }
        status = "Verifikasi usia (Youth Care)"
        log("Verifikasi usia: membuka Profil")

        // 1) Profil
        var prof: Scr? = null
        var avatarFails = 0
        // Dibatasi waktu (bukan jumlah putaran), dan tanpa jeda tetap: pengulangan hanya mengikuti pembacaan layar
        val tProf = now()
        while (now() - tProf < 12000L) {
            alive()
            val s = cap()
            if (isProfile(s)) {
                prof = s
                break
            }
            // Tutup popup dulu kalau ada
            if (darkPopupX(s)) continue
            if (popups(s)) {
                sleepMs(600)
                continue
            }
            // Kalau event terbuka (bukan lobby biasa), skip
            if (eventOpen(s)) {
                back()
                sleepMs(400)
                continue
            }
            // Tap avatar — baik lobby maupun layar tidak dikenali (OCR bisa miss keyword lobby)
            tapAvatar(s, avatarFails >= 1 && Matcher.has("avatar"))
            sleepMs(500)
            var p = cap(R_PROFIL)
            val t0 = now()
            while (!isProfile(p) && now() - t0 < 3000L) {
                alive()
                p = cap(R_PROFIL)
            }
            if (isProfile(p)) {
                prof = cap()
                break
            }
            if (popups(cap())) continue
            avatarFails++
            if (avatarFails >= 4) break
        }
        val p0 = prof ?: throw Stop("Verifikasi usia: menu Profil tidak terbuka")
        readProfileInfo(p0)
        if (acct != "-" && Prefs.ageVerified(acct)) {
            log("Verifikasi usia: akun ini sudah selesai sebelumnya, dilewati")
            backToLobby()
            return
        }

        // 2) Menu Youth Care di sisi kiri. Tidak ada berarti akun sudah terverifikasi.
        // Begitu menu kiri termuat penuh (Album dan Sosial terbaca), tanpa popup besar, tapi Youth Care tidak ada
        // di dua pembacaan berturut-turut, langsung disimpulkan tidak ada (tidak menunggu sampai 2,5 detik)
        var yc: Line? = null
        var absent = 0
        var tYc = now()
        var backTapsYc = 0
        while (now() - tYc < 2500L) {
            alive()
            val sc = cap()
            // Popup besar "Fitur ... Telah Hadir!" (tanpa tombol X) ditutup dengan Back SEBELUM mengetuk Youth Care, sama
            // seperti saat ganti server, supaya ketukan tidak tertelan. Waktu tunggu menu dihitung ulang sesudahnya
            if (isProfile(sc) && featurePopup(sc) && backTapsYc < 2) {
                backTapsYc++
                log("Popup fitur baru (tanpa tombol X) ditutup dengan Back sebelum mengetuk Youth Care")
                ClaimService.inst?.back()
                lastActive = now()
                val tp = now()
                while (now() - tp < 1500L) {
                    alive()
                    val c = cap()
                    if (!(isProfile(c) && featurePopup(c))) break
                }
                tYc = now()
                continue
            }
            yc = sc.lines.firstOrNull { it.norm.contains("youthcare") && it.cx < sc.w * 0.25f }
            if (yc != null) break
            if (!isProfile(sc)) {
                popups(sc)
                absent = 0
            } else {
                val left = sc.lines.filter { it.cx < sc.w * 0.25f }
                val loaded = left.any { it.norm.contains("album") } && left.any { it.norm.contains("sosial") }
                if (loaded && !featurePopup(sc)) {
                    absent++
                    if (absent >= 2) break
                } else {
                    absent = 0
                }
            }
        }
        if (yc == null) {
            log("Verifikasi usia: menu Youth Care tidak ada (akun sudah terverifikasi), dilewati (" + (now() - tYc) + " ms)")
            if (acct != "-") Prefs.setAgeVerified(acct)
            backToLobby()
            return
        }

        // Langsung ketuk Youth Care, tanpa menunggu. Halaman Youth Care dikenali dari tulisan besar (PP Tunas, Platform Moonton
        // Youth Care), bukan dari tulisan emas di tombol yang sulit dibaca OCR. Kalau halamannya belum terbuka dan di layar ternyata
        // ada popup (menelan ketukan), popup ditutup dengan Back lalu Youth Care langsung diketuk lagi (maksimal 3 ketukan).
        // Semua berdasarkan pembacaan layar, tanpa jeda tetap
        val isYcPage: (Scr) -> Boolean = {
            it.has("lanjutkanverifikasi") || it.has("pptunas") || it.has("moontonyouthcare") || (it.has("verifikasiusia") && it.has("moonton"))
        }
        var ycLine: Line = yc
        var lvTmp: Scr? = null
        for (tapNo in 1..3) {
            tapLine(ycLine, if (tapNo == 1) "Youth Care" else "Youth Care (ulang " + tapNo + ")")
            val limit = now() + (if (tapNo < 3) 1500L else 5000L)
            var popupHit = false
            while (now() < limit) {
                alive()
                val c = cap()
                if (isYcPage(c)) {
                    lvTmp = c
                    break
                }
                if (isProfile(c) && featurePopup(c)) {
                    log("Popup fitur menelan ketukan Youth Care, ditutup dengan Back lalu diketuk lagi")
                    ClaimService.inst?.back()
                    lastActive = now()
                    val tg = now()
                    var gone = cap()
                    while (now() - tg < 1500L && isProfile(gone) && featurePopup(gone)) {
                        alive()
                        gone = cap()
                    }
                    popupHit = true
                    break
                }
            }
            if (lvTmp != null) break
            if (!popupHit) {
                val c = cap()
                if (isProfile(c)) {
                    val y2 = c.lines.firstOrNull { it.norm.contains("youthcare") && it.cx < c.w * 0.25f }
                    if (y2 != null) ycLine = y2
                }
            }
        }
        if (lvTmp == null) {
            log("Halaman Youth Care tidak terbuka sesudah 3 ketukan. Teks layar: " + cap().all.take(160))
            throw Stop("Verifikasi usia: halaman Youth Care tidak terbuka")
        }
        val lv: Scr = lvTmp
        val lvl = lv.find("lanjutkanverifikasi")
            ?: lv.lines.filter { it.norm.contains("lanjutkan") && it.cx > lv.w * 0.55f && it.cy > lv.h * 0.6f }.maxByOrNull { it.cy }
        if (lvl != null) tapLine(lvl, "Lanjutkan Verifikasi") else tapXY(lv.w * 0.733f, lv.h * 0.794f, "Lanjutkan Verifikasi (posisi tetap)")
        var ytTapAt = now()
        var ytRetry = 0
        var loadRetryAt = 0L
        var loadRetries = 0
        var aksesWait = -1   // pembacaan sejak ketukan Coba Lagi terakhir di dialog Akses Gagal (-1 = belum/sudah hilang)
        var aksesTotal = 0

        // 3) Halaman web (layar tegak): Memverifikasi... -> Lanjutkan -> Pilih Metode -> Lanjutkan -> tanggal lahir 2001 -> Lanjutkan -> hasil
        val tEnd = now() + 150_000L
        var yearTries = 0
        var finished = false
        while (!finished) {
            if (now() > tEnd) throw Stop("Verifikasi usia: melebihi 150 detik")
            alive()
            val s = cap()
            if (!s.has("aksesgagal", "terlalubanyakpermintaan")) aksesWait = -1
            if (s.has("hasilverifikasiusiamu") || s.has("kembalikegame")) {
                if (!s.has("dewasa")) throw Stop("Verifikasi usia: hasil bukan Dewasa. Teks: " + s.all.take(100))
                val kb = s.find("kembalikegame")
                if (kb != null) {
                    tapLine(kb, "Kembali ke Game")
                    finished = true
                } else {
                    sleepMs(250)
                }
            } else if (s.has("aksesgagal", "terlalubanyakpermintaan") && s.lines.any { it.norm == "cobalagi" }) {
                // Dialog "Akses Gagal: Terlalu banyak permintaan akses" (server membatasi): ketuk Coba Lagi yang ada DI DALAM dialog
                // (tepat di bawah judulnya), bukan tombol redup di halaman belakangnya. Ketukan berikutnya hanya kalau dialog masih
                // terlihat di 3 pembacaan berturut-turut sesudah ketukan terakhir (supaya server tidak dibanjiri permintaan)
                val title = s.find("aksesgagal") ?: s.find("terlalubanyakpermintaan")
                // Hanya baris yang tulisannya persis "Coba Lagi": kalimat "Silakan coba lagi nanti." di dialog juga mengandung
                // kata itu, tapi bukan tombol
                val cbs = s.lines.filter { it.norm == "cobalagi" }.sortedBy { it.cy }
                val cb = if (title != null) cbs.firstOrNull { it.cy > title.cy } else cbs.firstOrNull()
                if (cb != null && (aksesWait < 0 || aksesWait >= 3)) {
                    aksesWait = 0
                    aksesTotal++
                    log("Dialog Akses Gagal (terlalu banyak permintaan), ketuk Coba Lagi (" + aksesTotal + ")")
                    tapLine(cb, "Coba Lagi (dialog Akses Gagal)")
                } else {
                    aksesWait++
                }
            } else if (s.has("gagalmemuat") && s.has("cobalagi")) {
                // Halaman web gagal dimuat (biasanya karena jaringan): ketuk Coba Lagi, paling cepat sekali tiap 2 detik
                val cb = s.exact("cobalagi") ?: s.find("cobalagi")
                if (cb != null && now() - loadRetryAt > 2000L) {
                    loadRetryAt = now()
                    loadRetries++
                    log("Halaman web gagal memuat (kemungkinan jaringan), ketuk Coba Lagi (" + loadRetries + ")")
                    tapLine(cb, "Coba Lagi")
                }
            } else if (s.has("tanggallahir")) {
                val nx = webNext(s)
                if (s.all.contains("01012001")) {
                    if (nx != null && isBlueBtn(s, nx)) tapLine(nx, "Lanjutkan (tanggal lahir)") else sleepMs(300)
                } else {
                    yearTries++
                    if (yearTries > 5) throw Stop("Verifikasi usia: tahun 2001 tidak terpilih")
                    val y01 = s.lines.firstOrNull { it.norm == "2001" && it.cx > s.w * 0.6f }
                    val y00 = s.lines.firstOrNull { it.norm == "2000" && it.cx > s.w * 0.6f }
                    val x = y01?.cx ?: (s.w * 0.792f)
                    val fromY = y01?.cy ?: (s.h * 0.762f)
                    val toY = if (y00 != null && y00.cy < fromY) y00.cy else (s.h * 0.693f)
                    if (yearTries % 2 == 0) {
                        tapXY(x, fromY, "tahun 2001")
                    } else {
                        doSwipe(x, fromY, x, toY, 350L, "geser tahun ke 2001")
                    }
                    sleepMs(700)
                }
            } else if (s.has("pilihmetodeverifikasi")) {
                val nx = webNext(s)
                if (nx != null) tapLine(nx, "Lanjutkan (Pilih Metode)") else sleepMs(250)
            } else if (s.has("melindungipengguna")) {
                val nx = webNext(s)
                if (nx != null) tapLine(nx, "Lanjutkan (Verifikasi Usia)") else sleepMs(250)
            } else if (s.has("pptunas") || s.has("moontonyouthcare") || s.has("lanjutkanverifikasi")) {
                // Masih di halaman Youth Care di game: ketukan tombol belum berpengaruh. Ketuk ulang di posisi tetap, maksimal 2 kali
                if (ytRetry < 2 && now() - ytTapAt > 2500L) {
                    ytRetry++
                    ytTapAt = now()
                    tapXY(s.w * 0.733f, s.h * 0.794f, "Lanjutkan Verifikasi (ulang)")
                } else {
                    sleepMs(250)
                }
            } else {
                // Memverifikasi usiamu... atau layar peralihan
                sleepMs(250)
            }
        }

        // 4) Kembali ke Profil di game, lalu Back sekali ke lobby
        val tBack = now()
        var inProfile = false
        while (now() - tBack < 40_000L) {
            alive()
            val s = cap()
            if (isProfile(s)) {
                inProfile = true
                break
            }
            if (!popups(s)) sleepMs(250)
        }
        if (!inProfile) throw Stop("Verifikasi usia: tidak kembali ke Profil di game")
        if (acct != "-") Prefs.setAgeVerified(acct)
        log("Verifikasi usia selesai (Dewasa), kembali ke lobby")
        backToLobby()
    }

    private fun main() {
        val ctx = app ?: throw Stop("Aplikasi tidak siap")
        gamePkg = findGame(ctx) ?: throw Stop("Game MLBB tidak ditemukan. Pilih game di Beranda.")
        done.clear()
        skipped.clear()
        order.clear()
        cur = null
        acct = "-"
        lastClaimed = null
        firstPending = false
        Prefs.purgeOld()
        refreshCount()

        status = "Membuka game"
        log("Mulai klaim otomatis. Game: " + gamePkg)
        launch()
        sleepS(6.0)
        awaitLobby(240)
        settleLobby()
        ageVerifyOnce()

        // 1) Klaim server tempat game berada sekarang (ID akun belum diketahui)
        status = "Klaim server awal"
        serverT0 = now()
        resetStats()
        log("===== SERVER AWAL =====")
        if (!lobbyReport(null)) claimAndNote(null)
        log("Waktu klaim server awal: " + ((now() - serverT0) / 1000) + " dtk, " + statLine())
        firstPending = true

        // 2) Profil (baca ID + server saat ini) -> Akun -> Ganti Server -> daftar
        status = "Membaca akun dan daftar server"
        val ls = openServerList()
        if (acct == "-") log("Peringatan: ID akun tidak terbaca, progres disimpan tanpa ID akun")
        val rc = readCurrent(ls)
        if (rc != null) {
            if (cur != null && cur != rc) log("Peringatan: server dari Profil (" + cur + ") beda dengan daftar karakter (" + rc + "). Memakai daftar karakter")
            cur = rc
        }
        if (firstPending) {
            firstPending = false
            val c = cur
            if (c != null) {
                done.add(c)
                Prefs.addDone(c, acct)
                log("Server awal " + c + " dicatat selesai")
            } else {
                log("Peringatan: kode server awal tidak terbaca, tidak dicatat")
            }
            refreshCount()
        }
        CatatanLink.flush()

        val want = Prefs.serverCount
        val c0 = cur
        total = want
        if (want > 0 && order.isNotEmpty() && order.size != want) {
            log("Peringatan: pengaturan " + want + " server, terbaca " + order.size + ". Dilanjutkan.")
        }
        if (Prefs.skipAbove && order.isNotEmpty() && c0 != null) {
            val i = order.indexOf(c0)
            if (i > 0) {
                for (k in 0 until i) skipped.add(order[k])
                log("Server di atas posisi sekarang dilewati: " + i)
            }
        }
        refreshCount()
        log("Server sekarang: " + (cur ?: "tidak terbaca") + ", total " + total + ", sudah selesai " + doneCount)

        // 3) Pindah server satu per satu
        var guard = 0
        while (true) {
            alive()
            if (total > 0 && doneCount >= total) break
            val next = pickNext()
            if (next == null) {
                log("Tidak ada server berikutnya")
                break
            }
            switchTo(next)
            cur = next
            claimServer(next)
            guard++
            if (guard > 80) throw Stop("Terlalu banyak server")
        }
        if (total > 0 && Prefs.doneToday(acct).size >= total) {
            Prefs.markAccountDone(acct)
            log("Akun " + acct + " selesai semua. Akun yang selesai hari ini: " +
                Prefs.accountsDoneToday().joinToString(", "))
        }
        finishAction()
    }

    private var lastAvg = 0L

    private fun timeOcr(bmp: Bitmap, r: Rect?): String {
        val ts = ArrayList<Long>()
        var n = 0
        for (i in 0 until 3) {
            val t0 = now()
            val l = Ocr.read(bmp, r)
            ts.add(now() - t0)
            if (l == null) return "OCR gagal"
            n = l.size
        }
        lastAvg = ts.sum() / ts.size
        return ts.joinToString(", ") + " ms (rata-rata " + (ts.sum() / ts.size) + " ms, " + n + " baris)"
    }

    private fun one(bmp: Bitmap, r: Rect): String {
        val t0 = now()
        val l = Ocr.read(bmp, r)
        val dt = now() - t0
        if (l == null) return dt.toString() + " ms (gagal)"
        val smp = if (l.isEmpty()) "-" else l[0].norm.take(14)
        return dt.toString() + " ms/" + l.size + " baris/" + smp
    }

    // Uji tinggi potongan: pita lebar penuh dan potongan kolom kiri (menu), di beberapa posisi
    private fun diagStrips(bmp: Bitmap) {
        log("DIAGNOSA: uji tinggi pita (lebar penuh), 3 posisi atas/tengah/bawah")
        for (hp in listOf(8, 12, 16, 24, 34)) {
            val h = (bmp.height * hp / 100f).toInt()
            val sb = StringBuilder("  pita " + hp + "%:")
            for (pos in listOf(0.0f, 0.33f, 0.66f)) {
                val y0 = minOf((bmp.height * pos).toInt(), bmp.height - h)
                sb.append(" [y" + (pos * 100).toInt() + "%] " + one(bmp, Rect(0, y0, bmp.width, y0 + h)) + ";")
            }
            log(sb.toString())
        }
        log("DIAGNOSA: uji potongan kolom kiri (x 4-27%), 2 posisi")
        for (hp in listOf(12, 24, 34)) {
            val h = (bmp.height * hp / 100f).toInt()
            val sb = StringBuilder("  kolom " + hp + "%:")
            for (pos in listOf(0.08f, 0.50f)) {
                val y0 = minOf((bmp.height * pos).toInt(), bmp.height - h)
                sb.append(" [y" + (pos * 100).toInt() + "%] " + one(bmp, Rect((bmp.width * 0.04f).toInt(), y0, (bmp.width * 0.27f).toInt(), y0 + h)) + ";")
            }
            log(sb.toString())
        }
    }

    // Pengukuran Tahap 1: OCR layar penuh vs area kecil, uji screenshot, status baterai
    // Uji gaya titik melayang: bandingkan kecepatan OCR pada screenshot yang SAMA.
    // Gaya yang paling tidak terlihat tetapi masih jauh lebih cepat disimpan sebagai Prefs.dotStyle.
    private fun diagPriority(bmp: Bitmap) {
        log("DIAGNOSA: uji gaya titik melayang (layar penuh 3x + menu kiri 3x per gaya, skala " + Prefs.ocrScale + "%). Gaya putih terlihat hanya dicoba kalau gaya tanpa warna tidak membantu.")
        val svc = ClaimService.inst
        val res = LongArray(6)
        fun measure(m: Int) {
            alive()
            svc?.dot(m)
            if (m >= 1) sleepS(1.5)
            val a = timeOcr(bmp, null)
            res[m] = lastAvg
            val b = timeOcr(bmp, rect(bmp, R_MENU))
            log("DIAGNOSA gaya " + m + " (" + dotName(m) + "): layar penuh " + a + " | menu kiri " + b)
        }
        var best = 0
        try {
            measure(0)
            measure(5)
            measure(4)
            if (res[5] > 0 && res[5] < res[0] * 0.75) best = 5
            else if (res[4] > 0 && res[4] < res[0] * 0.75) best = 4
            else {
                measure(3)
                if (res[3] > 0 && res[3] < res[0] * 0.75) best = 3
                else {
                    measure(2)
                    measure(1)
                    if (res[2] > 0 && res[2] < res[0] * 0.75) best = 2
                    else if (res[1] > 0 && res[1] < res[0] * 0.75) best = 1
                }
            }
        } finally {
            svc?.dot(0)
        }
        Prefs.dotStyle = best
        if (best == 0) {
            log("DIAGNOSA: tidak ada gaya titik yang jauh lebih cepat dari tanpa titik (" + res.joinToString(", ") + " ms). Klaim memakai tanpa titik.")
        } else {
            log("DIAGNOSA: gaya " + best + " (" + dotName(best) + ") dipakai otomatis saat klaim: " + res[best] + " ms vs " + res[0] + " ms tanpa titik.")
        }
    }


    // Kembali ke Pengaturan Akun lalu buka Daftar Karakter lagi: daftar baru selalu berisi 5 baris awal
    private fun freshList(): Scr? {
        val s = cap(R_SERVER)
        if (isServerList(s)) tapArrow(s)
        val t0 = now()
        while (now() - t0 < 8000L) {
            val a = cap(R_AKUN)
            if (isAccount(a)) {
                val l = accountToList(a)
                if (l != null) return l
            }
        }
        return null
    }

    private fun diagExtra(ctx: Context, s: Scr) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            log("DIAGNOSA: pengecualian baterai: " + (if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) "SUDAH" else "BELUM"))
        } catch (_: Throwable) {
        }
        log("DIAGNOSA: uji screenshot 5x")
        for (i in 1..5) {
            val t0 = now()
            val b = ClaimService.inst?.shot()
            log("  #" + i + ": " + (if (b != null) "ok" else "GAGAL") + " " + (now() - t0) + " ms")
            sleepMs(450)
        }
        diagPriority(s.bmp)
        val rl = Ocr.read(s.bmp, rect(s.bmp, R_ROLE), 100)
        val rid = if (rl != null) parseRole(rl) else null
        log("DIAGNOSA: Role (ID akun) dari strip kanan atas: " + (rid ?: "tidak terbaca (normal kalau bukan layar Memuat Game)"))
    }

    // Uji sampai bawah: buka daftar baru lalu geser dengan cara yang sama persis seperti saat klaim, sampai ujung.
    // Mencatat server yang terlihat dan membandingkannya dengan jumlah server yang diisi di Pengaturan.
    private fun reachTest(s0: Scr) {
        val svc = ClaimService.inst
        svc?.dot(if (Prefs.dotStyle > 0) Prefs.dotStyle else 5)
        try {
            sleepS(1.0)
            reachRun(s0)
        } finally {
            svc?.dot(0)
        }
    }

    private fun reachRun(s0: Scr) {
        val n = Prefs.testCount.coerceIn(2, 300)
        val expect = n - 1
        log("UJI SAMPAI BAWAH: jumlah server " + n + " (daftar berisi " + expect + " baris, server yang sedang dipakai tidak ikut). Mode " +
            "Geser cepat " + Prefs.swipeStart + "% ke " + Prefs.swipeEnd + "%, " + Prefs.swipeHardMs + "ms; geser pelan " +
                Prefs.swipeSlowStart + "% ke " + Prefs.swipeSlowEnd + "%, " + Prefs.swipeSlowMs + "ms; geser balik " + Prefs.swipeBackStart + "% ke " + Prefs.swipeBackEnd + "%, " +
                Prefs.swipeBackMs + "ms; x " + Prefs.swipeX + "%")
        if (!isServerList(s0)) {
            log("UJI SAMPAI BAWAH: ini bukan Daftar Karakter (teks: " + s0.all.take(100) + "). Buka Daftar Karakter lalu ulangi.")
            ClaimService.inst?.banner("Buka Daftar Karakter dulu, lalu ulangi uji", 8000L, false)
            return
        }
        var s: Scr? = freshList()
        if (s == null) {
            log("UJI SAMPAI BAWAH: gagal membuka ulang Daftar Karakter")
            ClaimService.inst?.banner("Gagal membuka daftar baru, ulangi uji", 8000L, false)
            return
        }
        val current = readCurrent(s)
        cur = current
        expectOverride = expect
        val t0 = now()
        var steps = 0
        try {
            beginList(s)
            while (steps < 3000) {
                alive()
                val st = scrollNext(s!!, "uji sampai bawah")
                s = st.scr
                steps++
                if (!st.moved) break
            }
        } finally {
            expectOverride = -1
        }
        val secs = (now() - t0) / 1000L
        val bottom = if (s != null) serverNums(s).entries.maxByOrNull { it.value.cy }?.key else null
        val ok = listSeen.size >= expect
        log("UJI SAMPAI BAWAH: terlihat " + listSeen.size + " dari " + expect + " server dalam " + steps + " geseran, " + secs + " detik. Baris terbawah di layar: " + (bottom ?: "-"))
        log("UJI SAMPAI BAWAH: urutan baris: " + rowOrder.joinToString(","))
        log("UJI SAMPAI BAWAH: " + (if (ok) "SEMUA SERVER TERJANGKAU" else "TIDAK SEMUA TERJANGKAU"))
        ClaimService.inst?.banner(
            if (ok) "Semua " + expect + " server terjangkau (" + secs + " dtk)" else "Hanya " + listSeen.size + " dari " + expect + " server terjangkau",
            12000L, false
        )
    }

    fun diagnose(ctx: Context, reach: Boolean = false) {
        Prefs.init(ctx)
        if (running) {
            log("DIAGNOSA: hentikan klaim dulu")
            return
        }
        app = ctx.applicationContext
        if (ClaimService.inst == null) {
            log("DIAGNOSA: Aksesibilitas belum aktif")
            return
        }
        Matcher.reload(ctx.applicationContext)
        running = true
        lastActive = now()
        Thread {
            try {
                log("DIAGNOSA (" + (if (reach) "uji sampai bawah" else "umum/OCR") + "): mulai 15 detik lagi. Pindah ke game dan buka layar yang mau diukur, lalu jangan sentuh layar.")
                ClaimService.inst?.banner("Diagnosa mulai: pindah ke game, jangan sentuh layar (15 dtk)", 12000L, false)
                sleepS(15.0)
                val s = cap()
                if (reach) {
                    reachTest(s)
                } else {
                log("DIAGNOSA: layar " + s.w + "x" + s.h + ", " + s.lines.size + " baris teks")
                for (l in s.lines) {
                    val px = (l.cx * 100 / s.w).toInt()
                    val py = (l.cy * 100 / s.h).toInt()
                    log("  [" + px + "%," + py + "%] " + l.text + "  => " + l.norm)
                }
                log("DIAGNOSA: lobby=" + isLobby(s) + " event=" + eventOpen(s) + " daftarServer=" + isServerList(s) +
                    " profil=" + isProfile(s) + " akun=" + isAccount(s))
                log("DIAGNOSA: titik ketuk ikon profil = " + (s.w * Prefs.avatarX).toInt() + "," + (s.h * Prefs.avatarY).toInt() +
                    " px (" + ((Prefs.avatarX * 1000).toInt() / 10f) + "%," + ((Prefs.avatarY * 1000).toInt() / 10f) + "%) dari layar " + s.w + "x" + s.h)
                log("DIAGNOSA: server saat ini=" + readCurrent(s) + " ; server terbaca=" + serverNums(s).keys.joinToString(","))
                val pp = parseProfile(s)
                log("DIAGNOSA: profil ID=" + (pp?.first ?: "-") + " server=" + (pp?.second ?: "-"))
                log("DIAGNOSA: koin x20 emas=" + coinGold(s) + " titikMerah=" + coinRed(s) + " (hanya berarti di halaman Masukan Advance Server)")
                diagExtra(ctx, s)
                for (n in Matcher.names(ctx)) {
                    val h = Matcher.find(s, n)
                    log("  template " + n + ": " + (if (h == null) "tidak cocok" else "cocok " + (h.score * 100).toInt() + "% di titik " + h.x.toInt() + "," + h.y.toInt()))
                }
                }
                log("DIAGNOSA selesai. Salin log di tab Log dan kirim ke Claude.")
                ClaimService.inst?.banner("Diagnosa selesai. Buka Klaim & Kirim > Log", 15000L, false)
            } catch (e: Throwable) {
                log("DIAGNOSA error: " + e.message)
            } finally {
                running = false
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }
}
