package id.pribadi.vgklaim

import android.content.pm.PackageManager

// Stub — Shizuku library tidak disertakan di build ini.
// ShizukuHelper tidak dipanggil dari tempat manapun saat runtime.
object ShizukuHelper {

    fun isRunning(): Boolean = false
    fun hasPermission(): Boolean = false
    fun requestPermission() {}

    fun start(cmd: Array<String>): Process {
        throw UnsupportedOperationException("Shizuku tidak tersedia")
    }

    fun run(cmd: Array<String>): Triple<Int, String, String> =
        Triple(-1, "", "Shizuku tidak tersedia")
}
