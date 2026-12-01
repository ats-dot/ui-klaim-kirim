package id.pribadi.vgklaim

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * LogJaringanActivity – tampilkan log paket MLBB yang tertangkap VPN TUN.
 *
 * Menampilkan baris dari AppLog dengan prefix [VPN] dan [PakatKirim].
 * Paket hanya tertangkap saat VPN aktif (MlbbVpnService berjalan).
 */
class LogJaringanActivity : Activity() {
    private lateinit var tv: TextView
    private lateinit var tvStatus: TextView
    private var teks: String = ""
    private var filterNet = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.parseColor("#0D1117"))

        // Status bar
        tvStatus = TextView(this)
        tvStatus.setTextColor(Color.parseColor("#58A6FF"))
        tvStatus.textSize = 11f
        tvStatus.typeface = Typeface.MONOSPACE
        tvStatus.setPadding((10 * d).toInt(), (28 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
        root.addView(tvStatus)

        // Baris tombol 1
        val bar1 = LinearLayout(this)
        bar1.orientation = LinearLayout.HORIZONTAL
        bar1.gravity = Gravity.CENTER_VERTICAL
        bar1.setPadding((6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (2 * d).toInt())

        fun tombol(parent: LinearLayout, t: String, warna: Int = Color.WHITE, aksi: () -> Unit): Button {
            val b = Button(this)
            b.text = t
            b.isAllCaps = false
            b.setTextColor(warna)
            b.textSize = 11f
            b.setBackgroundColor(Color.parseColor("#161B22"))
            b.minHeight = 0
            b.minimumHeight = 0
            b.setPadding((8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
            b.setOnClickListener { aksi() }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins((2 * d).toInt(), 0, (2 * d).toInt(), 0)
            parent.addView(b, lp)
            return b
        }

        // Tombol VPN
        tombol(bar1, if (VpnManager.isRunning()) "⏹ VPN Off" else "▶ VPN On",
            if (VpnManager.isRunning()) Color.parseColor("#F85149") else Color.parseColor("#3FB950")
        ) {
            if (VpnManager.isRunning()) {
                VpnManager.stopVpn(this)
                Toast.makeText(this, "VPN dimatikan", Toast.LENGTH_SHORT).show()
            } else {
                val vi = VpnManager.prepareVpn(this)
                if (vi != null) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(vi, 7701)
                } else {
                    VpnManager.startVpn(this)
                    Toast.makeText(this, "VPN MLBB aktif", Toast.LENGTH_SHORT).show()
                }
            }
            muatLog()
        }

        // Tombol Tangkap
        tombol(bar1, "⚡ Tangkap") {
            if (!VpnManager.isRunning()) {
                Toast.makeText(this, "Aktifkan VPN dulu", Toast.LENGTH_SHORT).show()
                return@tombol
            }
            PakatKirim.aktifkanTangkap("KlaimVG")
            Toast.makeText(this, "Mode tangkap aktif – lakukan klaim VG di game", Toast.LENGTH_LONG).show()
        }

        // Placeholder "Kirim VG" — akan diimplementasikan via VPN inject nantinya
        tombol(bar1, "🚀 Kirim VG", Color.parseColor("#3FB950")) {
            Toast.makeText(this, "Paket tertangkap: ${if (PakatKirim.payloadTertangkap != null) "Ada ✅" else "Belum –"}", Toast.LENGTH_SHORT).show()
            muatLog()
        }
        root.addView(bar1)

        // Baris tombol 2
        val bar2 = LinearLayout(this)
        bar2.orientation = LinearLayout.HORIZONTAL
        bar2.gravity = Gravity.CENTER_VERTICAL
        bar2.setPadding((6 * d).toInt(), 0, (6 * d).toInt(), (4 * d).toInt())

        tombol(bar2, "🔄 Segarkan") { muatLog() }
        tombol(bar2, "📋 Salin") { salin() }
        tombol(bar2, "📤 Bagikan") { bagikan() }
        tombol(bar2, if (filterNet) "Hanya VPN" else "Semua") {
            filterNet = !filterNet
            muatLog()
        }
        tombol(bar2, "🗑 Reset") {
            PakatKirim.reset()
            AppLog.clear()
            muatLog()
        }
        root.addView(bar2)

        // Area teks log
        tv = TextView(this)
        tv.setTextColor(Color.parseColor("#C9CFDB"))
        tv.typeface = Typeface.MONOSPACE
        tv.textSize = 9.5f
        tv.setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (20 * d).toInt())
        tv.setTextIsSelectable(true)
        val sv = ScrollView(this)
        sv.addView(tv)
        root.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        muatLog()

        // Auto-refresh setiap 2 detik kalau VPN aktif
        tv.postDelayed(object : Runnable {
            override fun run() {
                if (!isFinishing) {
                    if (VpnManager.isRunning()) muatLog()
                    tv.postDelayed(this, 2000)
                }
            }
        }, 2000)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7701 && resultCode == RESULT_OK) {
            VpnManager.startVpn(this)
            Toast.makeText(this, "VPN MLBB aktif", Toast.LENGTH_SHORT).show()
            muatLog()
        }
    }

    private fun muatLog() {
        Thread {
            val semua = AppLog.text()
            val baris = semua.lines()
            val dipilih = if (filterNet) {
                baris.filter {
                    it.contains("[VPN]") || it.contains("[PakatKirim]") || it.contains("[NetMon]")
                }
            } else baris
            val ambil = if (dipilih.size > 500) dipilih.subList(dipilih.size - 500, dipilih.size) else dipilih
            val out = ambil.joinToString("\n")
            teks = out

            val status = buildString {
                append("VPN: ${if (VpnManager.isRunning()) "✅ Aktif (MLBB)" else "⏹ Mati"}")
                append("  |  Tangkap: ${if (PakatKirim.siapTangkap) "⏳" else "–"}")
                append("  |  File: ${PakatKirim.captureFilePath().substringAfterLast("/")}")
                append("  |  Paket: ${if (PakatKirim.payloadTertangkap != null) "✅" else "–"}")
            }

            runOnUiThread {
                tvStatus.text = status
                tv.text = out
            }
        }.start()
    }

    private fun salin() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("log-jaringan", teks))
        Toast.makeText(this, "Log disalin", Toast.LENGTH_SHORT).show()
    }

    private fun bagikan() {
        try {
            val i = Intent(Intent.ACTION_SEND)
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_TEXT, if (teks.length > 90_000) teks.substring(teks.length - 90_000) else teks)
            startActivity(Intent.createChooser(i, "Bagikan log jaringan VPN MLBB"))
        } catch (e: Throwable) {
            Toast.makeText(this, "Gagal: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
