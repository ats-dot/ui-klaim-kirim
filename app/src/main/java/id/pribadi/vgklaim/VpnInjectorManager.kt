package id.pribadi.vgklaim

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log

/**
 * Public singleton API for the MLBB TCP interceptor.
 *
 * Usage from MainActivity / Engine / ClaimService:
 *
 *   // 1. Request VPN permission (once, store result in ActivityResultLauncher)
 *   val permIntent = VpnInjectorManager.prepareVpn(context)
 *   if (permIntent != null) launcher.launch(permIntent)   // ask user
 *   else VpnInjectorManager.startVpn(context)            // already granted
 *
 *   // 2. After VPN is running and MLBB has opened its game session:
 *   VpnInjectorManager.injectVgKlaim()
 *   VpnInjectorManager.injectBbcKirim("123456789")
 *   VpnInjectorManager.injectTopup500DM()
 *
 *   // 3. When done
 *   VpnInjectorManager.stopVpn(context)
 */
object VpnInjectorManager {

    private const val TAG = "VpnInjector"

    // ─── VPN lifecycle ────────────────────────────────────────────────────

    /**
     * Returns an Intent to pass to startActivityForResult if VPN permission
     * has not been granted yet, or null if it's already granted.
     * Call this before startVpn().
     */
    fun prepareVpn(context: Context): Intent? =
        VpnService.prepare(context)

    /**
     * Start the VPN foreground service.  VPN permission must be granted first.
     */
    fun startVpn(context: Context) {
        val intent = Intent(context, MlbbVpnService::class.java).apply {
            action = MlbbVpnService.ACTION_START
        }
        context.startForegroundService(intent)
        Log.i(TAG, "startVpn requested")
        AppLog.add("[VPN] Service dimulai — tunggu notif TUN aktif di log")
    }

    /**
     * Stop the VPN service and close all sessions.
     */
    fun stopVpn(context: Context) {
        val intent = Intent(context, MlbbVpnService::class.java).apply {
            action = MlbbVpnService.ACTION_STOP
        }
        context.startService(intent)
        Log.i(TAG, "stopVpn requested")
        AppLog.add("[VPN] Stop diminta")
    }

    fun isRunning(): Boolean = MlbbVpnService.instance?.isRunning() == true

    // ─── Injection API ────────────────────────────────────────────────────

    /**
     * Inject a VG Klaim request into the active MLBB game session.
     * [variant] 1 = default hadiah; adjust if server has multiple variants.
     * Returns false if VPN is not running or no session is established yet.
     */
    fun injectVgKlaim(variant: Int = 1): Boolean {
        val svc = guardService() ?: return false
        AppLog.add("[INJ] VG Klaim variant=$variant...")
        val pkt = MlbbPacketCrafter.craftVgKlaim(variant)
        return svc.inject(pkt).also { ok ->
            Log.i(TAG, "injectVgKlaim variant=$variant → $ok")
            AppLog.add("[INJ] VG Klaim → ${if (ok) "OK dikirim" else "GAGAL"}")
        }
    }

    /**
     * Inject a BBC Kirim packet targeting [targetId] (the recipient's numeric ID).
     */
    fun injectBbcKirim(targetId: String): Boolean {
        val svc = guardService() ?: return false
        AppLog.add("[INJ] BBC Kirim → id=$targetId...")
        val pkt = MlbbPacketCrafter.craftBbcKirim(targetId)
        return svc.inject(pkt).also { ok ->
            Log.i(TAG, "injectBbcKirim id=$targetId → $ok")
            AppLog.add("[INJ] BBC Kirim → ${if (ok) "OK dikirim" else "GAGAL"}")
        }
    }

    /**
     * Inject a TopUp 500 Diamond purchase packet.
     */
    fun injectTopup500DM(): Boolean {
        val svc = guardService() ?: return false
        AppLog.add("[INJ] TopUp 500DM...")
        val pkt = MlbbPacketCrafter.craftTopup500DM()
        return svc.inject(pkt).also { ok ->
            Log.i(TAG, "injectTopup500DM → $ok")
            AppLog.add("[INJ] TopUp 500DM → ${if (ok) "OK dikirim" else "GAGAL"}")
        }
    }

    // ─── v27: Full TCP injection (advance server Pergi + top-up) ─────────

    /**
     * Inject Pergi advance server via TCP (tanpa UI tap).
     * Menggunakan template yang dicapture dari traffic MLBB sebelumnya,
     * dengan token lama di-patch dengan token sesi aktif (capturedFc98Token).
     * Return false kalau template belum ada → caller harus fallback ke UI tap.
     */
    fun injectAdvServerPergi(): Boolean {
        val svc = guardService() ?: return false
        val pkt = InjectionEngine.craftPergiReplay()
        if (pkt == null) {
            AppLog.add("[INJ] AdvServer Pergi TCP: template belum ada, butuh UI tap dulu")
            return false
        }
        return svc.inject(pkt).also { ok ->
            AppLog.add("[INJ] AdvServer Pergi TCP inject → ${if (ok) "OK" else "GAGAL"}")
        }
    }

    /** True kalau template Pergi sudah dicapture (siap untuk TCP injection). */
    fun hasAdvServerPergiTemplate(): Boolean = InjectionEngine.hasPergiTemplate

    /**
     * Inject top-up sequence via TCP (tanpa UI navigasi).
     * Sequence: 7000a19a → 7000cf63×3 → 7000a6f9.
     * Best effort — bergantung pada template dari sesi yang sama/sebelumnya.
     * Return false kalau template belum lengkap.
     * PERINGATAN: 7000a6f9 adalah "purchase request" — hanya panggil 1× per sesi.
     */
    /**
     * Full TCP path: inject Open + Charge×4 + Buy tanpa UI.
     * Butuh semua 3 template (open, charge, buy). Gunakan saat skip UI top-up sepenuhnya.
     * PCAP menunjukkan 4 Charge packets sebelum Buy.
     */
    fun injectTopupSequence(): Boolean {
        val svc = guardService() ?: return false
        val open   = InjectionEngine.capturedTopupOpen
        val charge = InjectionEngine.capturedTopupCharge
        val buy    = InjectionEngine.capturedTopupBuy
        if (open == null || charge == null || buy == null) {
            AppLog.add("[INJ] TopUp TCP: template belum lengkap (open=${open != null} charge=${charge != null} buy=${buy != null})")
            return false
        }
        // Buka inject log file untuk sesi ini
        Engine.app?.let { AppLog.startFileSession(it, "Topup_Diamond") }
        // v34 FIX: 7000cf63 ×2 bukan ×4 (sesuai pcap). ×4 membuat server state salah → ML freeze.
        // v34 FIX: gunakan craftChargeReplay() + injectRaw() bukan inject() lama.
        //   inject() hanya patch byte[10] — salah untuk topup-type varint bytes[9-10].
        AppLog.add("[INJ] TopUp TCP sequence: 7000a19a → 7000cf63×2 → 7000a6f9")
        // FIX v37: patch a19a seq di byte[10] sebelum inject.
        // a19a prefix adalah 01 01 (extra byte vs cf63/a6f9 yang prefix 01 saja) → seq di byte[10], bukan [9].
        val openSeq = InjectionEngine.nextTopupSeq()
        val openPatched = InjectionEngine.patchSeqInTemplate(open, 10, openSeq)
        AppLog.add("[INJ] TopUp Open (a19a) seq patched → $openSeq (0x${"%04x".format(openSeq)})")
        if (!svc.injectRaw(openPatched)) {
            AppLog.add("[INJ] TopUp 7000a19a GAGAL")
            AppLog.endFileSession()
            return false
        }
        Thread.sleep(120)
        for (i in 1..2) {
            val chargePkt = InjectionEngine.craftChargeReplay()
            if (chargePkt == null || !svc.injectRaw(chargePkt)) {
                AppLog.add("[INJ] TopUp 7000cf63 #$i GAGAL")
                AppLog.endFileSession()
                return false
            }
            Thread.sleep(80)
        }
        Thread.sleep(200)
        // v29: patch seq di Buy sebelum kirim — hindari seq stale yang ditolak server.
        // nextTopupSeq() return lastTopupSeq+1 (dari tracking real-time Buy/Charge/Open).
        val buySeq = InjectionEngine.nextTopupSeq()
        val buyPatched = InjectionEngine.patchSeqInTemplate(buy, 9, buySeq)
        AppLog.add("[INJ] TopUp Buy seq patched → $buySeq (0x${"%04x".format(buySeq)})")
        if (!svc.injectRaw(buyPatched)) {
            AppLog.add("[INJ] TopUp 7000a6f9 GAGAL")
            AppLog.endFileSession()
            return false
        }
        InjectionEngine.topupBuySentTime.set(System.currentTimeMillis())
        AppLog.add("[INJ] TopUp TCP sequence injected — menunggu 7000a39c...")
        AppLog.endFileSession()
        return true
    }

    /**
     * Hybrid path: inject Charge×4 + Buy saja — UI sudah kirim Open (7000a19a) alami.
     * Jangan inject Open lagi — server akan menerima 2x Open kalau inject ulang.
     * Butuh hanya template charge dan buy.
     */
    fun injectTopupConfirm(): Boolean {
        val svc    = guardService() ?: return false
        val charge = InjectionEngine.capturedTopupCharge
        val buy    = InjectionEngine.capturedTopupBuy
        if (charge == null || buy == null) {
            AppLog.add("[INJ] TopUp Confirm TCP: template belum ada (charge=${charge != null} buy=${buy != null})")
            return false
        }
        // Buka inject log file untuk sesi ini
        Engine.app?.let { AppLog.startFileSession(it, "Topup_Confirm") }
        // v34 FIX: 7000cf63 ×2 bukan ×4 (sesuai pcap). ×4 membuat server state salah → ML freeze.
        // v34 FIX: gunakan craftChargeReplay() + injectRaw() bukan inject() lama.
        AppLog.add("[INJ] TopUp Confirm TCP: 7000cf63×2 → 7000a6f9")
        for (i in 1..2) {
            val chargePkt = InjectionEngine.craftChargeReplay()
            if (chargePkt == null || !svc.injectRaw(chargePkt)) {
                AppLog.add("[INJ] TopUp 7000cf63 #$i GAGAL")
                AppLog.endFileSession()
                return false
            }
            Thread.sleep(80)
        }
        Thread.sleep(200)
        // v29: patch seq di Buy sebelum kirim
        val buySeq = InjectionEngine.nextTopupSeq()
        val buyPatched = InjectionEngine.patchSeqInTemplate(buy, 9, buySeq)
        AppLog.add("[INJ] TopUp Confirm Buy seq patched → $buySeq (0x${"%04x".format(buySeq)})")
        if (!svc.injectRaw(buyPatched)) {
            AppLog.add("[INJ] TopUp 7000a6f9 GAGAL")
            AppLog.endFileSession()
            return false
        }
        InjectionEngine.topupBuySentTime.set(System.currentTimeMillis())
        AppLog.add("[INJ] TopUp Confirm TCP injected — menunggu 7000a39c...")
        AppLog.endFileSession()
        return true
    }

    /** True kalau semua template top-up sudah dicapture (untuk full TCP path tanpa UI). */
    fun hasTopupTemplates(): Boolean = InjectionEngine.hasTopupTemplates

    /** True kalau template charge+buy sudah dicapture (untuk hybrid path: UI buka layar, TCP konfirmasi). */
    fun hasTopupConfirmTemplates(): Boolean =
        InjectionEngine.capturedTopupCharge != null &&
        InjectionEngine.capturedTopupBuy    != null

    /** True kalau template ce95 + 849a sudah dicapture (cukup untuk full headless advance server klaim). */
    fun hasAdvServerKlaimTemplates(): Boolean = InjectionEngine.hasAdvServerKlaimTemplates

    /**
     * Full headless advance server claim via TCP injection.
     * Flow: [fb98] → [869a Pergi] → sleep 2.5s → [ce95 server selection] → sleep 200ms → [849a KLAIM]
     * Nunggu konfirmasi dari 7000a39c atau 7000859a (maks 15 detik).
     * Memanggil [onResult] dengan string status di akhir flow.
     * Return false kalau template belum siap.
     */
    fun injectAdvServerKlaimFull(onResult: ((String) -> Unit)? = null): Boolean {
        val svc = guardService() ?: return false
        val ce95Template   = InjectionEngine.capturedCe95Template
        val klaim849aTemplate = InjectionEngine.capturedKlaim849a
        if (ce95Template == null) {
            AppLog.add("[INJ] AdvServer Klaim: template ce95 belum ada — perlu tap advance server via UI dulu")
            onResult?.invoke("Template ce95 belum ada")
            return false
        }
        if (klaim849aTemplate == null) {
            AppLog.add("[INJ] AdvServer Klaim: template 849a belum ada — perlu tap advance server via UI dulu")
            onResult?.invoke("Template 849a belum ada")
            return false
        }
        InjectionEngine.clearAdvServerKlaimFlag()
        InjectionEngine.advKlaimSentTime.set(0L)
        // Buka inject log file untuk sesi ini
        Engine.app?.let { AppLog.startFileSession(it, "AdvServer_Klaim") }
        Thread {
            AppLog.add("[INJ] AdvServer Klaim full TCP mulai...")
            val fb98 = InjectionEngine.capturedFb98Template
            if (fb98 != null) {
                svc.injectRaw(fb98)
                AppLog.add("[INJ] 7000fb98 auth token request injected")
                Thread.sleep(100)
            }
            val pergiPkt = InjectionEngine.craftPergiReplay()
            if (pergiPkt != null) {
                svc.injectRaw(pergiPkt)
                AppLog.add("[INJ] 7000869a Pergi injected")
            } else {
                AppLog.add("[INJ] WARNING: Pergi template null — advance server mungkin gagal tapi lanjut...")
            }
            Thread.sleep(2500)
            // v34 FIX: gunakan craftCe95Replay() bukan ce95Template mentah.
            // Template stale punya seq lama → server reject → ML freeze.
            InjectionEngine.clearCf95Flag()
            val ce95Pkt = InjectionEngine.craftCe95Replay()
            if (ce95Pkt != null) {
                svc.injectRaw(ce95Pkt)
                AppLog.add("[INJ] 7000ce95 server selection injected dengan seq terbaru")
            } else {
                AppLog.add("[INJ] WARNING: ce95 template null — advance server mungkin gagal")
            }
            // v34 FIX: tunggu cf95 ack (maks 5 detik) sebelum kirim 849a klaim.
            // BUG LAMA: langsung sleep 200ms lalu kirim 849a — server belum siap → ML freeze.
            var cf95Waited = 0
            while (cf95Waited < 5000 && !InjectionEngine.isCf95Received()) {
                Thread.sleep(100)
                cf95Waited += 100
            }
            if (InjectionEngine.isCf95Received()) {
                AppLog.add("[INJ] cf95 ack diterima (${cf95Waited}ms) — kirim 849a klaim")
            } else {
                AppLog.add("[INJ] WARNING: cf95 tidak datang dalam 5s — kirim 849a tetap (best effort)")
            }
            val klaimPkt = InjectionEngine.craftKlaim849aReplay()
            if (klaimPkt != null) {
                InjectionEngine.advKlaimSentTime.set(System.currentTimeMillis())
                svc.injectRaw(klaimPkt)
                AppLog.add("[INJ] 7000849a KLAIM injected — menunggu 7000a39c atau 7000859a...")
            } else {
                AppLog.add("[INJ] GAGAL: template 849a null saat mau inject")
                onResult?.invoke("GAGAL: template 849a null")
                AppLog.endFileSession()
                return@Thread
            }
            var waited = 0
            while (waited < 15_000) {
                Thread.sleep(500)
                waited += 500
                if (InjectionEngine.isAdvServerKlaimConfirmed()) {
                    AppLog.add("[INJ] AdvServer Klaim SUKSES ✅ (${waited}ms)")
                    onResult?.invoke("✅ Advance Server Klaim berhasil!")
                    AppLog.endFileSession()
                    return@Thread
                }
            }
            AppLog.add("[INJ] AdvServer Klaim TIMEOUT 15s — lihat AppLog")
            onResult?.invoke("⏳ Timeout — tidak ada respons dari server")
            AppLog.endFileSession()
        }.also { it.isDaemon = true }.start()
        return true
    }

    // ─── Token capture accessors ──────────────────────────────────────────

    fun capturedToken(): ByteArray? = MlbbVpnService.capturedSessionToken
    fun capturedServerIp(): String? = MlbbVpnService.capturedServerIp

    fun clearCapturedToken() {
        MlbbVpnService.capturedSessionToken = null
        MlbbVpnService.capturedServerIp = null
        AppLog.add("[VPN] 🗑 Session token dihapus")
    }

    // ─── VG Klaim via VPN (auto flow: CE82 → B4EA → 8E85 → A39C) ────────

    /**
     * Inject CE82 VG Query, intercept B4EA response via onServerData,
     * then inject 8E85 Claim. Reports result string to [onResult] callback.
     */
    fun performVgKlaimViaVpn(onResult: (String) -> Unit) {
        val svc = guardService() ?: run { onResult("VPN tidak aktif"); return }
        val session = svc.getActiveGameSession() ?: run {
            onResult("Belum ada sesi game aktif — buka MLBB terlebih dahulu")
            return
        }
        val token = MlbbVpnService.capturedSessionToken ?: run {
            onResult("Session token belum tercapture — tunggu MLBB login selesai lalu coba lagi")
            return
        }
        AppLog.add("[VPN_KL] Memulai Auto Klaim VG...")
        var state = "QUERYING"

        session.onServerData = dataCallback@{ data ->
            if (data.size < 8) return@dataCallback
            val opc = ((data[4].toUByte().toInt() shl 24) or
                       (data[5].toUByte().toInt() shl 16) or
                       (data[6].toUByte().toInt() shl  8) or
                        data[7].toUByte().toInt())
            when {
                opc == 0x7000B4EA.toInt() && state == "QUERYING" -> {
                    state = "CLAIMING"
                    AppLog.add("[VPN_KL] B4EA VG status diterima — mengirim 8E85 claim...")
                    session.inject(MlbbPacketCrafter.craftVgClaim())
                }
                opc == 0x7000A39C.toInt() && state == "CLAIMING" -> {
                    state = "DONE"
                    session.onServerData = null
                    AppLog.add("[VPN_KL] A39C: Claim sukses!")
                    onResult("🎉 VG Klaim berhasil!")
                }
            }
        }

        // Kirim CE82 VG Query
        val queryPkt = try {
            MlbbPacketCrafter.craftVgQuery(token)
        } catch (e: Exception) {
            session.onServerData = null
            AppLog.add("[VPN_KL] ❌ Gagal craft CE82: ${e.message}")
            onResult("Gagal craft paket CE82: ${e.message}")
            return
        }
        svc.inject(queryPkt)
        AppLog.add("[VPN_KL] CE82 dikirim (${queryPkt.size}B, token=${token.size}B) — menunggu B4EA...")

        // Timeout watcher
        Thread {
            Thread.sleep(30_000L)
            if (state != "DONE") {
                session.onServerData = null
                AppLog.add("[VPN_KL] ⏳ Timeout 30 detik — lihat AppLog")
                onResult("⏳ Timeout — tidak ada respons dari server. Cek AppLog.")
            }
        }.also { it.isDaemon = true }.start()
    }

    // ─── Klaim reward TCP injection ───────────────────────────────────────

    /**
     * Inject 3 klaim reward paket setelah lobby terdeteksi.
     * Dipanggil dari BbcEngine.onLobbyDetected() — synchronous, Engine worker thread.
     *
     * Paket yang dikirim (urutan):
     *   1. Hadiah Pembaruan  (op=7000a09b)
     *   2. Vanguard Coin Supply (op=7000ce82)
     *   3. Verifikasi Usia   (op=7000fa94)
     *
     * Server validasi eligibility — kalau event tidak ada atau sudah diklaim,
     * server return error response (dicatat di AppLog via InjectionEngine.processServerPacket).
     * UI automation tetap berjalan paralel sebagai backup.
     *
     * Return: jumlah paket berhasil dikirim (0–3).
     */
    fun injectKlaimAll(): Int {
        val svc = guardService() ?: return 0

        // v20: tunggu sesi game ESTABLISHED sebelum inject (maks 8 detik)
        // Tanpa ini, KlaimTCP bisa fire saat sesi masih handshake / belum ada
        if (!svc.waitForEstablishedGameSession(8_000L)) {
            AppLog.add("[VGK] KlaimTCP BATAL: sesi game tidak ESTABLISHED dalam 8 detik")
            return 0
        }

        // Ambil seq 2-byte berikutnya dari tracking C→S terakhir
        val seq0 = InjectionEngine.nextSeq2()
        var sent = 0

        // 1. Hadiah Pembaruan
        val pkt1 = MlbbPacketCrafter.craftKlaimHadiahPembaruan(seq0)
        if (svc.injectRaw(pkt1)) {
            AppLog.add("[VGK] KlaimTCP HadiahPembaruan dikirim seq=${"%04x".format(seq0)}")
            sent++
        } else {
            AppLog.add("[VGK] KlaimTCP HadiahPembaruan GAGAL (sesi tidak ready)")
        }
        Thread.sleep(80)

        // 2. Vanguard Coin Supply
        val pkt2 = MlbbPacketCrafter.craftKlaimVgCoin((seq0 + 1) and 0xFFFF)
        if (svc.injectRaw(pkt2)) {
            AppLog.add("[VGK] KlaimTCP VgCoinSupply dikirim seq=${"%04x".format((seq0 + 1) and 0xFFFF)}")
            sent++
        } else {
            AppLog.add("[VGK] KlaimTCP VgCoinSupply GAGAL (sesi tidak ready)")
        }
        Thread.sleep(80)

        // 3. Verifikasi Usia
        val pkt3 = MlbbPacketCrafter.craftKlaimVerifikasiUsia((seq0 + 2) and 0xFFFF)
        if (svc.injectRaw(pkt3)) {
            AppLog.add("[VGK] KlaimTCP VerifikasiUsia dikirim seq=${"%04x".format((seq0 + 2) and 0xFFFF)}")
            sent++
        } else {
            AppLog.add("[VGK] KlaimTCP VerifikasiUsia GAGAL (sesi tidak ready)")
        }

        AppLog.add("[VGK] KlaimTCP selesai: $sent/3 paket terkirim (seq0=${"%04x".format(seq0)})")
        Log.i(TAG, "injectKlaimAll: $sent/3 sent seq0=0x${"%04x".format(seq0)}")
        return sent
    }

    // ─── BBC Entity Gift via TCP ──────────────────────────────────────────

    /**
     * Inject BBC entity gift ke penerima [receiverIdStr] secara langsung via TCP.
     *
     * Pre-condition:
     *  1. VPN aktif dan MLBB connect ke server BBC (158.140.170.0/24) → buka menu BBC dulu.
     *  2. Kirim 1× BBC entity gift manual via MLBB UI → capturedBbcSenderUid ter-capture dari traffic.
     *
     * Flow:
     *  - Kirim 7000bbea (setup) ke BBC session
     *  - Tunggu 7000bcea ACK dari server (extract gift_ref)
     *  - Kirim 7000b3ea (confirm) dengan gift_ref
     *  - Tunggu 7000b4ea result
     */
    fun injectBbcEntityGift(receiverIdStr: String, itemType: Int, qty: Int): Boolean {
        val svc = guardService() ?: return false

        val bbcSession = svc.findSessionByServerSubnet(0x9E8CAA00.toInt(), 24) // 158.140.170.0/24
        if (bbcSession == null) {
            AppLog.add("[BBC] Session BBC tidak ditemukan — pastikan buka menu BBC dulu agar MLBB connect ke server BBC")
            return false
        }

        val senderUid = InjectionEngine.capturedBbcSenderUid.get()
        if (senderUid < 0) {
            AppLog.add("[BBC] Sender UID belum ter-capture — kirim BBC entity gift manual 1× dulu via UI MLBB")
            return false
        }

        val receiverUid = receiverIdStr.toLongOrNull()
        if (receiverUid == null || receiverUid <= 0) {
            AppLog.add("[BBC] Invalid receiver ID: '$receiverIdStr'")
            return false
        }

        Engine.app?.let { AppLog.startFileSession(it, "BBC_Gift") }
        AppLog.add("[BBC] Inject entity gift → receiver=$receiverIdStr type=$itemType qty=$qty sender=$senderUid")

        Thread {
            InjectionEngine.clearBbcGiftState()

            // Step 1: kirim setup 7000bbea
            val setupPkt = InjectionEngine.craftBbcSetup(receiverUid, itemType, qty)
            if (!bbcSession.injectRaw(setupPkt)) {
                AppLog.add("[BBC] GAGAL: inject 7000bbea")
                AppLog.endFileSession()
                return@Thread
            }
            AppLog.add("[BBC] 7000bbea dikirim — menunggu 7000bcea ACK...")

            // Step 2: tunggu bcea ACK (gift_ref)
            var waited = 0
            while (waited < 5000 && !InjectionEngine.bbcGiftRefReceived.get()) {
                Thread.sleep(100); waited += 100
            }
            if (!InjectionEngine.bbcGiftRefReceived.get()) {
                AppLog.add("[BBC] TIMEOUT: 7000bcea tidak diterima dalam 5s")
                AppLog.endFileSession()
                return@Thread
            }

            val giftRef = InjectionEngine.bbcGiftRef.get()
            AppLog.add("[BBC] 7000bcea ✅ gift_ref=$giftRef — kirim 7000b3ea confirm...")

            // Step 3: kirim confirm 7000b3ea
            val confirmPkt = InjectionEngine.craftBbcConfirm(senderUid, receiverUid, giftRef, itemType, qty)
            if (!bbcSession.injectRaw(confirmPkt)) {
                AppLog.add("[BBC] GAGAL: inject 7000b3ea")
                AppLog.endFileSession()
                return@Thread
            }
            AppLog.add("[BBC] 7000b3ea dikirim — menunggu 7000b4ea result...")

            // Step 4: tunggu b4ea result
            waited = 0
            while (waited < 10000 && !InjectionEngine.bbcGiftResultReceived.get()) {
                Thread.sleep(200); waited += 200
            }
            if (InjectionEngine.bbcGiftResultReceived.get()) {
                AppLog.add("[BBC] ✅ BBC entity gift SUCCESS!")
            } else {
                AppLog.add("[BBC] ⏳ TIMEOUT: 7000b4ea tidak diterima dalam 10s")
            }
            AppLog.endFileSession()
        }.also { it.isDaemon = true }.start()

        return true
    }

    // ─── Internal ─────────────────────────────────────────────────────────

    private fun guardService(): MlbbVpnService? {
        val svc = MlbbVpnService.instance
        if (svc == null || !svc.isRunning()) {
            Log.w(TAG, "inject called but VPN not running")
            AppLog.add("[INJ] GAGAL: VPN belum aktif — tekan Mulai dulu")
            return null
        }
        return svc
    }
}
