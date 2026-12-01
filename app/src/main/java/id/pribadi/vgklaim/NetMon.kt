package id.pribadi.vgklaim

/**
 * NetMon — pengganti arsitektur lama Clone Claim + run-as.
 *
 * Fungsi monitoring jaringan sekarang dilakukan oleh MlbbVpnService (TUN VPN).
 * File ini dipertahankan agar referensi lama di kode lain tidak error compile,
 * tapi tidak lagi menjalankan apapun yang berkaitan dengan Clone Claim.
 *
 * Untuk memulai tangkapan paket MLBB:
 *   1. VpnManager.startVpn(ctx)       — buka TUN VPN
 *   2. PakatKirim.aktifkanTangkap()   — set siapTangkap = true
 *   3. MlbbTcpSession akan memanggil PakatKirim.logCapture() otomatis
 */
object NetMon {
    // Port game MLBB
    const val GAME_PORT = 10003

    // Legacy compat — tidak dipakai lagi
    @Deprecated("Gunakan VpnManager + MlbbVpnService")
    var aktif: Boolean = false

    @Deprecated("Gunakan AppLog")
    var statusTeks: String = "Gunakan VPN TUN"

    // BarisLog dipertahankan sebagai stub agar tidak ada compile error
    data class BarisLog(
        val op: String    = "",
        val fd: Int       = -1,
        val hex: String   = "",
        val keGameServer: Boolean = false
    )

    fun mulai(ctx: android.content.Context) {
        AppLog.add("[NetMon] Gunakan VpnManager.startVpn() untuk memulai tangkapan")
    }

    fun berhenti() {
        AppLog.add("[NetMon] Gunakan VpnManager.stopVpn() untuk menghentikan tangkapan")
    }
}
