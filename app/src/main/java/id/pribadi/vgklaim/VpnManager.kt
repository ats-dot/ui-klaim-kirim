// VpnManager.kt — Singleton pengatur status VPN MLBB
// Memanggil MlbbVpnService untuk start/stop, menyimpan state isRunning

package id.pribadi.vgklaim

import android.content.Context
import android.content.Intent
import android.net.VpnService
import java.util.concurrent.atomic.AtomicBoolean

object VpnManager {

    private val _running = AtomicBoolean(false)

    /** true jika MlbbVpnService sedang aktif menangkap paket MLBB */
    fun isRunning(): Boolean = _running.get()

    /** Dipanggil oleh MlbbVpnService saat start/stop */
    fun setRunning(v: Boolean) { _running.set(v) }

    /**
     * Minta izin VPN ke sistem.
     * @return Intent untuk startActivityForResult, atau null bila izin sudah ada.
     */
    fun prepareVpn(ctx: Context): Intent? = VpnService.prepare(ctx)

    /** Kirim perintah START ke MlbbVpnService */
    fun startVpn(ctx: Context) {
        ctx.startService(Intent(ctx, MlbbVpnService::class.java).also {
            it.action = MlbbVpnService.ACTION_START
        })
    }

    /** Kirim perintah STOP ke MlbbVpnService */
    fun stopVpn(ctx: Context) {
        ctx.startService(Intent(ctx, MlbbVpnService::class.java).also {
            it.action = MlbbVpnService.ACTION_STOP
        })
    }
}
