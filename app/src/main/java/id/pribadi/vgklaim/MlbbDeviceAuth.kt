package id.pribadi.vgklaim

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager
import android.util.Log
import java.io.BufferedReader
import java.io.FileReader

/**
 * Komputes semua device-fingerprint yang dipakai MLBB buat auth.
 *
 * Reverse-engineered dari:
 *   OverseaPlugin.getAuthKey()      → gps_adid=&android_id=&device_unique_id=
 *   OverseaPlugin.buildDeviceId()   → "and_" + deviceUniqueID + androidID + GAID
 *   DeviceUtil.getDeviceUniqueID()  → IMEI → AndroidID → wlan0 MAC
 *   DeviceUtil$2.run()              → GAID via com.moonton.sdk.DeviceInformation
 *   NativeLogin.getDeviceUniqueIdentifier() → uniqueID + androidID + GAID
 *
 * Semua nilai dibaca dari device yang sama, hasilnya identik dengan yang
 * dikirim MLBB ke game server.
 */
object MlbbDeviceAuth {

    private const val TAG = "MlbbDeviceAuth"

    // ─── Public API ──────────────────────────────────────────────────────────

    /**
     * Auth key yang dikirim MLBB di LOGIN packet:
     *   "gps_adid=<GAID>&android_id=<AID>&device_unique_id=<DUID>"
     *
     * GAID diisi async — panggil dari coroutine/background thread.
     */
    fun getAuthKey(ctx: Context): String {
        val gaid = getGaid(ctx)
        val aid  = getAndroidId(ctx)
        val duid = getDeviceUniqueId(ctx)
        val key  = "gps_adid=$gaid&android_id=$aid&device_unique_id=$duid"
        Log.d(TAG, "authKey=$key")
        return key
    }

    /**
     * Device ID yang dikirim sebagai "account_name" di LOGIN packet:
     *   "and_" + deviceUniqueID + androidID + GAID
     */
    fun getDeviceId(ctx: Context): String {
        val duid = getDeviceUniqueId(ctx)
        val aid  = getAndroidId(ctx)
        val gaid = getGaid(ctx)
        val id   = "and_$duid$aid$gaid"
        Log.d(TAG, "deviceId=$id")
        return id
    }

    /**
     * Device unique identifier (concatenation) yang dipakai sebagai basis
     * device ID:  deviceUniqueID + androidID + GAID
     */
    fun getDeviceUniqueIdentifier(ctx: Context): String {
        return getDeviceUniqueId(ctx) + getAndroidId(ctx) + getGaid(ctx)
    }

    // ─── Individual fields ───────────────────────────────────────────────────

    /** Settings.Secure.ANDROID_ID — selalu tersedia tanpa permission. */
    @SuppressLint("HardwareIds")
    fun getAndroidId(ctx: Context): String =
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""

    /**
     * IMEI (jika punya READ_PHONE_STATE) → Android ID → wlan0 MAC (strip ':').
     * Urutan ini sama persis dengan DeviceUtil.getDeviceUniqueID().
     */
    @SuppressLint("HardwareIds", "MissingPermission")
    fun getDeviceUniqueId(ctx: Context): String {
        // 1. IMEI via TelephonyManager (butuh READ_PHONE_STATE)
        try {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            @Suppress("DEPRECATION")
            val imei: String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10+ butuh PRIVILEGED permission — akan throw SecurityException
                null
            } else {
                tm.deviceId
            }
            if (!imei.isNullOrEmpty()) {
                Log.d(TAG, "deviceUniqueId=IMEI:${imei.take(6)}***")
                return imei
            }
        } catch (e: Exception) {
            Log.d(TAG, "getDeviceUniqueId: IMEI unavailable (${e.message})")
        }

        // 2. Fallback ke Android ID (sama dengan yang MLBB pakai di cond_91)
        val aid = getAndroidId(ctx)
        if (aid.isNotEmpty()) {
            Log.d(TAG, "deviceUniqueId=AndroidID:$aid")
            return aid
        }

        // 3. Fallback ke wlan0 MAC address (stripped colons)
        return try {
            val mac = BufferedReader(FileReader("/sys/class/net/wlan0/address"))
                .use { it.readLine() }
                ?.replace(":", "") ?: ""
            Log.d(TAG, "deviceUniqueId=wlan0MAC:$mac")
            mac
        } catch (e: Exception) {
            Log.w(TAG, "getDeviceUniqueId: all fallbacks failed", e)
            ""
        }
    }

    /**
     * Google Advertising ID (GAID).
     *
     * MLBB baca ini via com.moonton.sdk.DeviceInformation.GetParams("gps_adid").
     * Kita pakai AdvertisingIdClient langsung (dependency play-services-ads-identifier).
     *
     * WAJIB dipanggil dari background thread — AdvertisingIdClient bersifat blocking.
     * Return "none" jika Google Play Services tidak tersedia.
     */
    fun getGaid(ctx: Context): String {
        return try {
            // Gunakan AdvertisingIdClient via reflection biar tidak perlu dependency
            // play-services-ads-identifier di project (dependency sudah ada lewat
            // play-services-tasks).
            val clientClass = Class.forName(
                "com.google.android.gms.ads.identifier.AdvertisingIdClient"
            )
            val getInfoMethod = clientClass.getMethod(
                "getAdvertisingIdInfo", Context::class.java
            )
            val info = getInfoMethod.invoke(null, ctx)
            val getId = info?.javaClass?.getMethod("getId")
            val id = getId?.invoke(info) as? String
            Log.d(TAG, "GAID=${id?.take(8)}***")
            id ?: "none"
        } catch (e: Exception) {
            Log.w(TAG, "getGaid: failed (${e.message})")
            "none"
        }
    }

    /** Dump semua nilai untuk debug. */
    fun dump(ctx: Context): String {
        val aid  = getAndroidId(ctx)
        val duid = getDeviceUniqueId(ctx)
        val gaid = getGaid(ctx)
        return buildString {
            appendLine("=== MlbbDeviceAuth ===")
            appendLine("android_id      : $aid")
            appendLine("device_unique_id: $duid")
            appendLine("gps_adid        : $gaid")
            appendLine("auth_key        : gps_adid=$gaid&android_id=$aid&device_unique_id=$duid")
            appendLine("device_id       : and_${duid}${aid}${gaid}")
        }
    }
}
