package id.pribadi.vgklaim

import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * Craft raw MLBB binary packets buat dikirim langsung ke game server.
 *
 * Header format (14 bytes), berdasarkan hasil RE game server traffic:
 *   [0-3]  total packet length (4 bytes, Big-Endian)
 *   [4-7]  opcode (4 bytes, Big-Endian)
 *   [8]    = 0x01
 *   [9]    = 0x01
 *   [10]   appSeq counter (1 byte, increment per packet)
 *   [11]   sub-counter (1 byte, biasanya 0x00)
 *   [12]   = 0x45  (magic byte, constant)
 *   [13]   body length (1 byte, max 255 — extended ke body jika lebih)
 *   [14+]  body
 *
 * CATATAN PENTING: Body format untuk LOGIN (0x7000914e) belum dikonfirmasi.
 * Logic di libnativelogin.so, tidak ada di smali. craftLogin() menggunakan
 * format ESTIMASI untuk probing — kita log response server buat iteration.
 *
 * Opcodes confirmed dari libgame.so RE / community RE:
 *   0x7000914e = LOGIN
 *   0x7000a6f9 = BELI_PRODUK (TopUp)
 *   0x7000bbea = KLAIM_BBC (BBC Gift Claim)
 *   0x700093a0 = KLAIM_VG  (VG weekly claim)
 */
object MlbbPacketCrafter {

    // ─── Opcodes ──────────────────────────────────────────────────────────────
    private val OP_LOGIN     = 0x7000914e.toInt()
    private val OP_TOPUP     = 0x7000a6f9.toInt()
    private val OP_KLAIM_BBC = 0x7000bbea.toInt()
    private val OP_KLAIM_VG  = 0x700093a0.toInt()

    // Session counter — increment per packet (wraps at 255)
    @Volatile private var appSeq: Byte = 0x00
    @Synchronized private fun nextSeq(): Byte = appSeq++

    // ─── Public craft methods ─────────────────────────────────────────────────

    /**
     * LOGIN packet — dikirim pertama sebelum operasi apapun.
     *
     * Body format adalah ESTIMASI. Field yang harus ada berdasarkan smali:
     *   - auth_key   : "gps_adid=...&android_id=...&device_unique_id=..."
     *   - device_id  : "and_..." (account name)
     *   - country    : "ID"
     *
     * Format A (coba dulu): length-prefixed string pairs
     *   [2 LE] field_count
     *   untuk setiap field:
     *     [2 LE] key_len
     *     [key_len] key bytes UTF-8
     *     [2 LE] val_len
     *     [val_len] val bytes UTF-8
     */
    fun craftLogin(
        authKey: String,
        deviceId: String,
        country: String = "ID",
        version: String = "2.2.26.1235.4"  // MLBB version string (dari realversion.xml)
    ): ByteArray {
        val body = buildLoginBodyFormatA(authKey, deviceId, country, version)
        return build(OP_LOGIN, body, nextSeq())
    }

    /**
     * Login body Format B — raw protobuf-lite style (tag + varint + bytes).
     * Fallback jika Format A ditolak server.
     * Field tags berdasarkan common protobuf login message patterns.
     */
    fun craftLoginFormatB(
        authKey: String,
        deviceId: String,
        country: String = "ID"
    ): ByteArray {
        val body = buildLoginBodyFormatB(authKey, deviceId, country)
        return build(OP_LOGIN, body, nextSeq())
    }

    /**
     * Login body Format C — minimal probe, hanya auth_key sebagai raw string.
     * Buat lihat apa yang server respond sebelum kita kirim full credentials.
     */
    fun craftLoginProbe(): ByteArray {
        // Kirim packet kosong dulu — lihat magic number di response
        return build(OP_LOGIN, byteArrayOf(), nextSeq())
    }

    /**
     * Login variant dengan bodyLen override — buat debug apakah server pakai bodyLen atau totalLen.
     * @param bodyLenOverride -1 = default (body.size and 0xFF), 0..255 = pakai nilai ini
     */
    fun craftLoginVariant(
        authKey: String,
        deviceId: String,
        bodyLenOverride: Int = -1,
        country: String = "ID",
        version: String = "2.2.26.1235.4"
    ): ByteArray {
        val body = buildLoginBodyFormatA(authKey, deviceId, country, version)
        val bLen: Byte = when {
            bodyLenOverride < 0 -> (body.size and 0xFF).toByte()
            else                -> (bodyLenOverride and 0xFF).toByte()
        }
        return build(OP_LOGIN, body, nextSeq(), bodyLenOverride = bLen)
    }

    /** Naked probe: 14-byte header saja, body kosong, buat cek apakah server BISA respond. */
    fun craftLoginNaked(): ByteArray = build(OP_LOGIN, byteArrayOf(), nextSeq())

    /**
     * VG Weekly Claim (klaim reward Weekly Diamond Pass).
     * variant: 1 = standard VG weekly, 2 = VG monthly (jika ada)
     */
    fun craftVgKlaim(variant: Int = 1): ByteArray {
        val body = ByteBuffer.allocate(4)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(variant)
            .array()
        return build(OP_KLAIM_VG, body, nextSeq())
    }

    /**
     * BBC Gift Claim (Kartu Hadiah BBC).
     * targetId: ID teman yang akan menerima hadiah, atau "" untuk self.
     */
    fun craftBbcKirim(targetId: String = ""): ByteArray {
        val body = if (targetId.isEmpty()) {
            byteArrayOf(0x00)
        } else {
            val tb = targetId.toByteArray(Charsets.UTF_8)
            byteArrayOf(tb.size.toByte()) + tb
        }
        return build(OP_KLAIM_BBC, body, nextSeq())
    }

    /**
     * TopUp 500 Diamond via BELI_PRODUK opcode.
     * productId 500 = 500 Diamond bundle standard MLBB.
     */
    fun craftTopup500DM(productId: Int = 500): ByteArray {
        val body = ByteBuffer.allocate(8)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(productId)
            .putInt(1)   // quantity = 1
            .array()
        return build(OP_TOPUP, body, nextSeq())
    }

    // ─── Packet builder ───────────────────────────────────────────────────────

    private fun build(
        opcode: Int,
        body: ByteArray,
        seq: Byte,
        bodyLenOverride: Byte? = null
    ): ByteArray {
        val total = 14 + body.size
        val p = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        p.putInt(total)         // [0-3] total length
        p.putInt(opcode)        // [4-7] opcode
        p.put(0x01)             // [8]
        p.put(0x01)             // [9]
        p.put(seq)              // [10] appSeq
        p.put(0x00)             // [11] sub-counter
        p.put(0x45)             // [12] magic
        // [13] body len — server mungkin pakai totalLen bukan ini, tapi kita test variasi
        p.put(bodyLenOverride ?: (body.size and 0xFF).toByte())
        p.put(body)             // [14+] body
        return p.array()
    }

    // ─── Login body builders ─────────────────────────────────────────────────

    private fun buildLoginBodyFormatA(
        authKey: String,
        deviceId: String,
        country: String,
        version: String
    ): ByteArray {
        // Format: 2-byte field count (LE), then per field: 2-byte key len (LE), key, 2-byte val len (LE), val
        val fields = listOf(
            "auth_key"   to authKey,
            "account"    to deviceId,
            "country"    to country,
            "ver"        to version,
            "platform"   to "android",
            "sdk_ver"    to "30",      // minSdk
            "channel"    to "and_taptap"  // dari version.xml MLBB
        )

        val buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(fields.size.toShort())
        for ((k, v) in fields) {
            val kb = k.toByteArray(Charsets.UTF_8)
            val vb = v.toByteArray(Charsets.UTF_8)
            buf.putShort(kb.size.toShort())
            buf.put(kb)
            buf.putShort(vb.size.toShort())
            buf.put(vb)
        }

        val len = buf.position()
        return buf.array().copyOf(len)
    }

    private fun buildLoginBodyFormatB(
        authKey: String,
        deviceId: String,
        country: String
    ): ByteArray {
        // Protobuf-lite manual encoding
        // Field 1 (auth_key): tag=0x0A (field=1, type=2=LEN), varint len, bytes
        // Field 2 (account): tag=0x12 (field=2, type=2=LEN), varint len, bytes
        // Field 3 (country): tag=0x1A (field=3, type=2=LEN), varint len, bytes
        fun encodeField(fieldNum: Int, value: String): ByteArray {
            val tag = (fieldNum shl 3) or 2  // wire type 2 = LEN
            val bytes = value.toByteArray(Charsets.UTF_8)
            val tagBuf = encodeVarint(tag.toLong())
            val lenBuf = encodeVarint(bytes.size.toLong())
            return tagBuf + lenBuf + bytes
        }
        return encodeField(1, authKey) + encodeField(2, deviceId) + encodeField(3, country)
    }

    private fun encodeVarint(value: Long): ByteArray {
        var v = value
        val buf = mutableListOf<Byte>()
        do {
            var b = (v and 0x7F).toByte()
            v = v ushr 7
            if (v != 0L) b = (b.toInt() or 0x80).toByte()
            buf.add(b)
        } while (v != 0L)
        return buf.toByteArray()
    }

    // ─── VG Klaim (PCAP-confirmed) ───────────────────────────────────────────

    /**
     * CE82 VG Query — 27 bytes, confirmed dari PCAP.
     * Format: [totalLen:4BE][opcode:4BE][body:19]
     * Body: 02 01 83 03 45 0c 70 00 [token:5] 52 01 00 01 80 80
     * Berbeda dari format 14-byte header standar — ini raw protobuf body tanpa seq.
     */
    fun craftVgQuery(sessionToken: ByteArray): ByteArray {
        // Token = 70-byte ASCII dari paket 924E. Format CE82 body masih estimasi RE —
        // opcode/body perlu dikonfirmasi dari PCAP nyata setelah capture v5 berhasil.
        val body = byteArrayOf(0x02, 0x01, 0x83.toByte(), 0x03, 0x45, 0x0c, 0x70, 0x00) +
                   sessionToken +
                   byteArrayOf(0x52, 0x01, 0x00, 0x01, 0x80.toByte(), 0x80.toByte())
        return be32(8 + body.size) + be32(0x7000CE82.toInt()) + body
    }

    /**
     * 8E85 VG Claim Request — 33 bytes, confirmed dari PCAP.
     * Format: [totalLen:4BE][opcode:4BE][body:25]
     * Body: 02 01 9d 03 45 12 70 00 [actId:a5a901] 01 [itemId:e5971f] 02 01 64 01 00 0b 00 01 80 80
     * Activity ID 21669 (varint: a5 a9 01), Item ID 510949 (varint: e5 97 1f).
     */
    fun craftVgClaim(): ByteArray {
        val actId  = byteArrayOf(0xa5.toByte(), 0xa9.toByte(), 0x01)  // 21669
        val itemId = byteArrayOf(0xe5.toByte(), 0x97.toByte(), 0x1f) // 510949
        val body = byteArrayOf(0x02, 0x01, 0x9d.toByte(), 0x03, 0x45, 0x12, 0x70, 0x00) +
                   actId +
                   byteArrayOf(0x01) +
                   itemId +
                   byteArrayOf(0x02, 0x01, 0x64, 0x01, 0x00, 0x0b, 0x00, 0x01, 0x80.toByte(), 0x80.toByte())
        return be32(8 + body.size) + be32(0x70008E85.toInt()) + body
    }

    // ─── Klaim reward TCP injection (PCAP-confirmed Dec 2026) ────────────────

    /**
     * Klaim Hadiah Pembaruan — opcode 7000a09b, body 17 bytes.
     * Activity ID = db c9 c2 dd 09 (varint → confirmed dari capture).
     * [seq] = 2-byte BE session counter dari InjectionEngine.nextSeq2().
     */
    fun craftKlaimHadiahPembaruan(seq: Int): ByteArray {
        val seqHi = (seq shr 8).toByte()
        val seqLo = seq.toByte()
        val body = byteArrayOf(
            0x02, 0x01, seqHi, seqLo,
            0x45, 0x0a, 0x70, 0x00,
            0xdb.toByte(), 0xc9.toByte(), 0xc2.toByte(), 0xdd.toByte(), 0x09,
            0x01, 0x01,
            0x80.toByte(), 0x80.toByte()
        )
        return be32(8 + body.size) + be32(0x7000a09b.toInt()) + body
    }

    /**
     * Klaim Vanguard Coin Supply — opcode 7000ce82, body 19 bytes.
     * Activity ID = ef d5 a1 d8 09 (varint → confirmed dari capture).
     * [seq] = 2-byte BE session counter.
     */
    fun craftKlaimVgCoin(seq: Int): ByteArray {
        val seqHi = (seq shr 8).toByte()
        val seqLo = seq.toByte()
        val body = byteArrayOf(
            0x02, 0x01, seqHi, seqLo,
            0x45, 0x0c, 0x70, 0x00,
            0xef.toByte(), 0xd5.toByte(), 0xa1.toByte(), 0xd8.toByte(), 0x09,
            0x52, 0x01, 0x00, 0x01,
            0x80.toByte(), 0x80.toByte()
        )
        return be32(8 + body.size) + be32(0x7000ce82.toInt()) + body
    }

    /**
     * Klaim Verifikasi Usia — opcode 7000fa94, body 21 bytes.
     * Activity ID = ae de 8a dc 09 (varint → confirmed dari capture).
     * [seq] = 2-byte BE session counter.
     */
    fun craftKlaimVerifikasiUsia(seq: Int): ByteArray {
        val seqHi = (seq shr 8).toByte()
        val seqLo = seq.toByte()
        val body = byteArrayOf(
            0x02, 0x01, seqHi, seqLo,
            0x45, 0x0e, 0x70, 0x00,
            0xae.toByte(), 0xde.toByte(), 0x8a.toByte(), 0xdc.toByte(), 0x09,
            0x52, 0x01, 0x00, 0x01, 0x03, 0x01,
            0x80.toByte(), 0x80.toByte()
        )
        return be32(8 + body.size) + be32(0x7000fa94.toInt()) + body
    }

    // ─── TopUp PURCHASE REQUEST (PCAP-confirmed Dec 2026) ───────────────────────

    /**
     * PURCHASE REQUEST (7000a6f9) — raw craft dari pcap-confirmed body structure.
     * Dikonfirmasi dari PKT 176, topup.pcap (C→S, 47B total, t=4885ms).
     *
     * Body structure:
     *   [01 01][seqno:varint][45][innerLen:1B][70 00][token:4B][sku:ASCII][02 02][80 80]
     *   innerLen = 9 + sku.length  (self-inclusive: 1-byte self + 2 bytes "70 00" + 4 token + sku.size + 2 "02 02")
     *   totalLen = 8 + body.size   (totalLen mencakup dirinya sendiri — format standar MLBB)
     *
     * Charge token: CLIENT-GENERATED random nonce (confirmed pcap — pertama muncul di C→S PKT 176,
     * di-echo server 40.9ms kemudian di S→C PKT 181 sebagai opc=7000a7f9).
     * Server kemungkinan accept token APAPUN — pending test dengan token 00 00 00 00.
     *
     * Contoh dari pcap (sku="com.moonton.diamond_500", seqno=539):
     *   seqVarint = 9b 04, innerLen = 32 = 0x20 (9+23), token = fd 42 41 17
     *   raw: 00 00 00 2f 70 00 a6 f9 01 01 9b 04 45 20 70 00 fd 42 41 17 [23-byte sku] 02 02 80 80
     *
     * @param seqno  Varint sequence number dari InjectionEngine.nextTopupSeq()
     * @param sku    SKU string, e.g. "com.moonton.diamond_500"
     * @param token  4-byte charge nonce (default: random, atau pakai captured value)
     */
    fun craftTopupBuyRaw(
        seqno: Int,
        sku: String = "com.moonton.diamond_500",
        token: ByteArray = ByteArray(4).also { java.util.Random().nextBytes(it) }
    ): ByteArray {
        require(token.size == 4) { "token must be exactly 4 bytes" }
        val skuBytes  = sku.toByteArray(Charsets.US_ASCII)
        val innerLen  = (9 + skuBytes.size).toByte()       // 9 = 1(self) + 2(70 00) + 4(token) + 2(02 02)
        val seqVarint = encodeVarint(seqno.toLong())
        val body = byteArrayOf(0x01, 0x01) +
                   seqVarint +
                   byteArrayOf(0x45, innerLen, 0x70, 0x00) +
                   token +
                   skuBytes +
                   byteArrayOf(0x02, 0x02, 0x80.toByte(), 0x80.toByte())
        return be32(8 + body.size) + be32(0x7000a6f9.toInt()) + body
    }

    private fun be32(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()
    )

    // ─── Hex utils ────────────────────────────────────────────────────────────

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it) }

    /** Parse hex dump response dari server buat analysis. */
    fun parseResponseHeader(bytes: ByteArray): String {
        if (bytes.size < 14) return "Response too short (${bytes.size} bytes)"
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val len    = bb.int
        val opcode = bb.int
        val b8     = bb.get()
        val b9     = bb.get()
        val seq    = bb.get()
        val sub    = bb.get()
        val magic  = bb.get()
        val blen   = bb.get()
        return buildString {
            appendLine("=== Response Header ===")
            appendLine("total_len : $len (0x${"%08X".format(len)})")
            appendLine("opcode    : 0x${"%08X".format(opcode)}")
            appendLine("b[8]      : 0x${"%02X".format(b8)}")
            appendLine("b[9]      : 0x${"%02X".format(b9)}")
            appendLine("appSeq    : 0x${"%02X".format(seq)}")
            appendLine("sub       : 0x${"%02X".format(sub)}")
            appendLine("magic     : 0x${"%02X".format(magic)}")
            appendLine("body_len  : $blen")
            if (bytes.size > 14) {
                val body = bytes.drop(14).toByteArray()
                appendLine("body hex  : ${toHex(body)}")
                // Coba baca sebagai UTF-8 string
                try {
                    val str = body.toString(Charsets.UTF_8)
                    if (str.all { it.code in 32..126 }) appendLine("body str  : $str")
                } catch (_: Exception) {}
            }
        }
    }
}
