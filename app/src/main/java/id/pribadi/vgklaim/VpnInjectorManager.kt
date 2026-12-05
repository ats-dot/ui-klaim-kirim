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
