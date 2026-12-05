package id.pribadi.vgklaim

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.util.Xml
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Dua sumber IP:port game server MLBB:
 *
 * 1. STATIC — Baca loginip + loginport dari assets/version/android/version.xml
 *    yang di-bundle di dalam APK. Ini adalah endpoint LOGIN awal.
 *    MLBB membacanya via AssetManager.open() + XmlPullParser, kita pakai
 *    PackageManager.getApplicationInfo().publicSourceDir → ZipFile.
 *
 * 2. LIVE — Parse /proc/net/tcp6 untuk nemuin koneksi aktif MLBB ke port 10003.
 *    Ini valid kalau MLBB lagi running dan udah past login screen.
 *    Lebih reliable untuk operational packets (klaim/topup/bbc).
 */
object MlbbServerDiscovery {

    private const val TAG = "MlbbServerDiscovery"
    private const val MLBB_PKG = "com.mobile.legends"
    private const val VERSION_XML_PATH = "assets/version/android/version.xml"
    private const val IPLIST_XML_PATH  = "assets/version/android/iplist.xml"

    data class ServerEndpoint(val ip: String, val port: Int, val source: String)

    // ─── Public API ──────────────────────────────────────────────────────────

    /**
     * Coba beberapa sumber, return yang paling reliable.
     * Prioritas: live tcp6 → iplist.xml (newlogin) → version.xml → hardcoded fallback.
     */
    fun discover(ctx: Context): ServerEndpoint? {
        // 1. Live connection dari MLBB yang sedang running
        val live = findLiveConnection()
        if (live != null) {
            Log.i(TAG, "Using live connection: ${live.ip}:${live.port}")
            return live
        }

        // 2. iplist.xml → loginip1 = newlogin.ml.youngjoygame.com (server aktif)
        val iplist = readIplistFromApk(ctx)
        if (iplist != null) {
            Log.i(TAG, "Using iplist.xml endpoint: ${iplist.ip}:${iplist.port}")
            return iplist
        }

        // 3. version.xml → loginip = login.ml.youngjoygame.com (server lama)
        val apk = readFromApk(ctx)
        if (apk != null) {
            Log.i(TAG, "Using version.xml endpoint: ${apk.ip}:${apk.port}")
            return apk
        }

        // 4. Hardcoded fallback — newlogin per iplist.xml (IP: 161.202.213.194)
        Log.w(TAG, "No endpoint from APK, using hardcoded newlogin fallback")
        return ServerEndpoint("newlogin.ml.youngjoygame.com", 30021, "hardcoded-fallback")
    }

    /**
     * Baca loginip1 dari assets/version/android/iplist.xml di dalam APK MLBB.
     * iplist.xml berisi server aktif: loginip1=newlogin.ml.youngjoygame.com
     */
    fun readIplistFromApk(ctx: Context): ServerEndpoint? {
        return try {
            val ai = ctx.packageManager.getApplicationInfo(MLBB_PKG, 0)
            val apkPath = ai.publicSourceDir
            ZipFile(apkPath).use { zip ->
                val entry = zip.getEntry(IPLIST_XML_PATH)
                    ?: return tryIplistFromSplitApks(ctx)
                zip.getInputStream(entry).use { stream ->
                    parseIplistXml(stream.readBytes())
                }
            }
        } catch (e: PackageManager.NameNotFoundException) {
            Log.e(TAG, "MLBB not installed")
            null
        } catch (e: Exception) {
            Log.e(TAG, "readIplistFromApk failed", e)
            null
        }
    }

    private fun tryIplistFromSplitApks(ctx: Context): ServerEndpoint? {
        return try {
            val ai = ctx.packageManager.getApplicationInfo(MLBB_PKG, 0)
            val splitSources = ai.splitPublicSourceDirs ?: return null
            for (splitPath in splitSources) {
                try {
                    ZipFile(splitPath).use { zip ->
                        val entry = zip.getEntry(IPLIST_XML_PATH) ?: return@use
                        return zip.getInputStream(entry).use {
                            parseIplistXml(it.readBytes())
                        }
                    }
                } catch (_: Exception) {}
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "tryIplistFromSplitApks failed", e)
            null
        }
    }

    private fun parseIplistXml(bytes: ByteArray): ServerEndpoint? {
        // Coba text XML dulu
        return try {
            val text = String(bytes, Charsets.UTF_8)
            if (text.startsWith("<") || text.startsWith("<?")) {
                val parser = Xml.newPullParser()
                parser.setInput(bytes.inputStream(), "UTF-8")
                var loginIp1: String? = null
                var evt = parser.eventType
                while (evt != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (evt == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        for (i in 0 until parser.attributeCount) {
                            if (parser.getAttributeName(i) == "loginip1") {
                                loginIp1 = parser.getAttributeValue(i)
                            }
                        }
                    }
                    if (loginIp1 != null) break
                    evt = parser.next()
                }
                if (loginIp1 != null) {
                    Log.d(TAG, "iplist text XML: loginip1=$loginIp1")
                    ServerEndpoint(loginIp1, 30021, "iplist-text-xml")
                } else null
            } else {
                // Binary XML — scan for "loginip1" string
                val str = bytes.toString(Charsets.UTF_16LE)
                val idx = str.indexOf("loginip1")
                if (idx >= 0) {
                    val snippet = str.substring(idx, minOf(idx + 300, str.length))
                    // Look for hostname pattern
                    val hostRegex = Regex("""([a-zA-Z0-9.-]+\.youngjoygame\.com|[a-zA-Z0-9.-]+\.mlbangbang\.com)""")
                    val host = hostRegex.find(snippet)?.groupValues?.get(1)
                    if (host != null) {
                        Log.d(TAG, "iplist binary XML: loginip1=$host")
                        ServerEndpoint(host, 30021, "iplist-binary-xml")
                    } else null
                } else null
            }
        } catch (e: Exception) {
            Log.e(TAG, "parseIplistXml failed", e)
            null
        }
    }

    // ─── Source 1: APK asset ─────────────────────────────────────────────────

    /**
     * Baca loginip dan loginport dari assets/version/android/version.xml
     * yang ada di dalam APK MLBB.
     *
     * Karena kita tidak bisa pakai AssetManager MLBB, kita buka APK-nya
     * sebagai ZipFile dan parse XML-nya langsung.
     */
    fun readFromApk(ctx: Context): ServerEndpoint? {
        return try {
            val ai = ctx.packageManager.getApplicationInfo(MLBB_PKG, 0)
            val apkPath = ai.publicSourceDir
            Log.d(TAG, "MLBB APK: $apkPath")

            ZipFile(apkPath).use { zip ->
                val entry = zip.getEntry(VERSION_XML_PATH)
                    ?: run {
                        Log.w(TAG, "$VERSION_XML_PATH not found in APK")
                        // Coba split APK / asset pack
                        return tryFromSplitApks(ctx)
                    }

                zip.getInputStream(entry).use { stream ->
                    parseVersionXml(stream)
                }
            }
        } catch (e: PackageManager.NameNotFoundException) {
            Log.e(TAG, "MLBB not installed")
            null
        } catch (e: Exception) {
            Log.e(TAG, "readFromApk failed", e)
            null
        }
    }

    private fun tryFromSplitApks(ctx: Context): ServerEndpoint? {
        return try {
            val ai = ctx.packageManager.getApplicationInfo(MLBB_PKG, 0)
            val splitSources = ai.splitPublicSourceDirs ?: return null
            for (splitPath in splitSources) {
                try {
                    ZipFile(splitPath).use { zip ->
                        val entry = zip.getEntry(VERSION_XML_PATH) ?: return@use
                        return zip.getInputStream(entry).use { parseVersionXml(it) }
                    }
                } catch (_: Exception) {}
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "tryFromSplitApks failed", e)
            null
        }
    }

    private fun parseVersionXml(stream: java.io.InputStream): ServerEndpoint? {
        // version.xml biasanya binary XML (AXML format dari aapt).
        // Kalau kita baca dari ZipFile, kita dapat raw bytes.
        // Android Binary XML tidak bisa diparse dengan XmlPullParser biasa
        // tanpa AssetManager context. Kita coba dua cara:

        // Cara 1: Coba baca sebagai text XML dulu (beberapa version.xml ada yang plaintext)
        val bytes = stream.readBytes()
        val textResult = tryParseAsText(bytes)
        if (textResult != null) return textResult

        // Cara 2: Binary XML — scan for string table
        return tryParseBinaryXml(bytes)
    }

    private fun tryParseAsText(bytes: ByteArray): ServerEndpoint? {
        return try {
            val text = String(bytes, Charsets.UTF_8)
            if (!text.startsWith("<") && !text.startsWith("<?")) return null

            val parser = Xml.newPullParser()
            parser.setInput(bytes.inputStream(), "UTF-8")

            var loginIp: String? = null
            var loginPort: Int? = null
            var evt = parser.eventType
            while (evt != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (evt == org.xmlpull.v1.XmlPullParser.START_TAG) {
                    val tag = parser.name ?: ""
                    for (i in 0 until parser.attributeCount) {
                        when (parser.getAttributeName(i)) {
                            "loginip"   -> loginIp   = parser.getAttributeValue(i)
                            "loginport" -> loginPort  = parser.getAttributeValue(i).toIntOrNull()
                        }
                    }
                    if (tag.equals("loginip", ignoreCase = true)) {
                        loginIp = parser.nextText()
                    } else if (tag.equals("loginport", ignoreCase = true)) {
                        loginPort = parser.nextText().toIntOrNull()
                    }
                }
                if (loginIp != null && loginPort != null) break
                evt = parser.next()
            }

            if (loginIp != null && loginPort != null) {
                Log.d(TAG, "Parsed text XML: $loginIp:$loginPort")
                ServerEndpoint(loginIp, loginPort, "apk-text-xml")
            } else {
                Log.d(TAG, "Text XML parsed but loginip/loginport not found")
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun tryParseBinaryXml(bytes: ByteArray): ServerEndpoint? {
        // Android Binary XML (AXML) format:
        // Offset 0: magic 0x00080003 (LE)
        // String pool follows. String references in attribute values.
        // We do a simple scan: find "loginip" and "loginport" strings,
        // then look for adjacent value strings.
        return try {
            val str = bytes.toString(Charsets.UTF_16LE)  // strings in AXML are UTF-16LE

            var loginIp: String? = null
            var loginPort: Int? = null

            val ipIdx = str.indexOf("loginip")
            if (ipIdx >= 0) {
                // Value usually follows within next ~200 chars
                val snippet = str.substring(ipIdx, minOf(ipIdx + 200, str.length))
                // Extract IPv4 pattern
                val ipRegex = Regex("""(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})""")
                loginIp = ipRegex.find(snippet)?.groupValues?.get(1)
            }

            val portIdx = str.indexOf("loginport")
            if (portIdx >= 0) {
                val snippet = str.substring(portIdx, minOf(portIdx + 100, str.length))
                val portRegex = Regex("""(\d{4,5})""")
                loginPort = portRegex.find(snippet)?.groupValues?.get(1)?.toIntOrNull()
            }

            // Fallback: scan raw bytes for 4-byte int at AXML attribute positions
            if (loginPort == null) {
                // Look for 30021 as 32-bit LE int: 0x7545 = [0x45, 0x75, 0x00, 0x00]
                for (i in 0 until bytes.size - 4) {
                    if (bytes[i] == 0x45.toByte() &&
                        bytes[i + 1] == 0x75.toByte() &&
                        bytes[i + 2] == 0x00.toByte() &&
                        bytes[i + 3] == 0x00.toByte()) {
                        loginPort = 30021
                        Log.d(TAG, "Found port 30021 as raw int at offset $i")
                        break
                    }
                }
            }

            if (loginIp != null || loginPort != null) {
                Log.d(TAG, "Binary XML scan: ip=$loginIp port=$loginPort")
                ServerEndpoint(loginIp ?: "login.ml.youngjoygame.com", loginPort ?: 30021, "apk-binary-xml")
            } else {
                Log.w(TAG, "Binary XML: no loginip/loginport found, using default")
                // Default MLBB login server — newlogin per iplist.xml
                ServerEndpoint("newlogin.ml.youngjoygame.com", 30021, "apk-default")
            }
        } catch (e: Exception) {
            Log.e(TAG, "tryParseBinaryXml failed", e)
            ServerEndpoint("newlogin.ml.youngjoygame.com", 30021, "apk-fallback")
        }
    }

    // ─── Source 2: /proc/net/tcp6 live connection ────────────────────────────

    /**
     * Parse /proc/net/tcp6 untuk nemuin koneksi aktif MLBB ke port 10003.
     * Readable oleh semua proses di Android tanpa permission apapun.
     *
     * Format kolom /proc/net/tcp6:
     *   sl  local_address  rem_address  st  tx_queue rx_queue  ...  inode
     *
     * Address format: 32-hex-chars:4-hex-port (IPv6, LE byte order per group)
     * Untuk IPv4-mapped IPv6 (::ffff:a.b.c.d), hex = "00000000000000000000FFFF" + ipv4-hex
     */
    fun findLiveConnection(): ServerEndpoint? {
        return try {
            val lines = File("/proc/net/tcp6").readLines()
            val port30021Hex = "%04X".format(30021)  // "7545"

            for (line in lines.drop(1)) {  // skip header
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 4) continue

                val remAddress = parts[2]  // remote address
                val state = parts[3]       // connection state
                // State 01 = ESTABLISHED
                if (state != "01") continue

                val remParts = remAddress.split(":")
                if (remParts.size != 2) continue
                if (remParts[1].uppercase() != port30021Hex) continue

                // Remote is on port 30021 (login server) and connection is established
                val ip = decodeIpv6Address(remParts[0])
                if (ip != null) {
                    Log.i(TAG, "Live connection to $ip:30021 found in tcp6")
                    return ServerEndpoint(ip, 30021, "proc-tcp6")
                }
            }

            Log.d(TAG, "No live port-30021 connection in /proc/net/tcp6")
            null
        } catch (e: Exception) {
            Log.w(TAG, "findLiveConnection failed", e)
            null
        }
    }

    private fun decodeIpv6Address(hex: String): String? {
        if (hex.length != 32) return null
        return try {
            val bytes = ByteArray(16)
            // /proc/net/tcp6 stores each 4-byte group in LE
            for (i in 0 until 4) {
                val chunk = hex.substring(i * 8, i * 8 + 8)
                val be = chunk.toLong(16).toInt()
                val le = Integer.reverseBytes(be)
                val bb = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(le)
                bb.rewind()
                bb.get(bytes, i * 4, 4)
            }
            // Check for IPv4-mapped IPv6: bytes 10-11 == 0xFF 0xFF
            if (bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()) {
                // Extract IPv4 from last 4 bytes
                "${bytes[12].toInt() and 0xFF}.${bytes[13].toInt() and 0xFF}" +
                ".${bytes[14].toInt() and 0xFF}.${bytes[15].toInt() and 0xFF}"
            } else {
                InetAddress.getByAddress(bytes).hostAddress
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Dump semua koneksi tcp6 yang berhubungan dengan port 30021 untuk debug. */
    fun dumpTcp6(ctx: Context): String {
        return buildString {
            appendLine("=== /proc/net/tcp6 (port 30021 login) ===")
            try {
                val lines = File("/proc/net/tcp6").readLines()
                val port30021Hex = "%04X".format(30021)  // "7545"
                appendLine(lines[0])  // header
                for (line in lines.drop(1)) {
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size < 4) continue
                    val remParts = parts[2].split(":")
                    if (remParts.size == 2 && remParts[1].uppercase() == port30021Hex) {
                        appendLine(line)
                        val ip = decodeIpv6Address(remParts[0])
                        appendLine("  → decoded remote: $ip:30021 state=${parts[3]}")
                    }
                }
            } catch (e: Exception) {
                appendLine("Error: ${e.message}")
            }
            appendLine()
            appendLine("=== APK endpoint ===")
            val apk = readFromApk(ctx)
            appendLine("loginip: ${apk?.ip ?: "not found"}")
            appendLine("loginport: ${apk?.port ?: "not found"}")
            appendLine("source: ${apk?.source ?: "-"}")
        }
    }
}
