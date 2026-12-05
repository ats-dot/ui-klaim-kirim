package id.pribadi.vgklaim

/*
 * Minimal IPv4 / TCP packet parser + forger for the TUN loop.
 *
 * Layout in TUN buffer:
 *   [IP hdr 20B][TCP hdr ≥20B][payload]
 *
 * All multi-byte fields are big-endian.
 */
object IpTcpPacket {

    // ─── Reader ───────────────────────────────────────────────────────────

    fun version(buf: ByteArray) = (buf[0].toUByte().toInt() ushr 4) and 0xF
    fun isTcp(buf: ByteArray) = version(buf) == 4 && buf[9].toUByte().toInt() == 6

    fun ipHdrLen(buf: ByteArray)  = (buf[0].toUByte().toInt() and 0xF) * 4
    fun totalLen(buf: ByteArray)  = u16(buf, 2)

    fun srcIp(buf: ByteArray)   = u32(buf, 12)
    fun dstIp(buf: ByteArray)   = u32(buf, 16)
    fun srcPort(buf: ByteArray) = u16(buf, ipHdrLen(buf))
    fun dstPort(buf: ByteArray) = u16(buf, ipHdrLen(buf) + 2)

    fun tcpSeq(buf: ByteArray)  = u32(buf, ipHdrLen(buf) + 4).toLong() and 0xFFFFFFFFL
    fun tcpAck(buf: ByteArray)  = u32(buf, ipHdrLen(buf) + 8).toLong() and 0xFFFFFFFFL
    fun tcpHdrLen(buf: ByteArray) =
        ((buf[ipHdrLen(buf) + 12].toUByte().toInt() ushr 4) and 0xF) * 4

    private fun flags(buf: ByteArray) = buf[ipHdrLen(buf) + 13].toUByte().toInt()
    fun isSyn(buf: ByteArray) = flags(buf) and 0x02 != 0
    fun isAck(buf: ByteArray) = flags(buf) and 0x10 != 0
    fun isFin(buf: ByteArray) = flags(buf) and 0x01 != 0
    fun isRst(buf: ByteArray) = flags(buf) and 0x04 != 0
    fun isPsh(buf: ByteArray) = flags(buf) and 0x08 != 0

    fun payloadOff(buf: ByteArray) = ipHdrLen(buf) + tcpHdrLen(buf)
    fun payloadLen(buf: ByteArray, pkLen: Int) = pkLen - payloadOff(buf)

    fun payload(buf: ByteArray, pkLen: Int): ByteArray {
        val off  = payloadOff(buf)
        val pLen = pkLen - off
        return if (pLen > 0) buf.copyOfRange(off, off + pLen) else ByteArray(0)
    }

    // ─── Forger ───────────────────────────────────────────────────────────

    /**
     * Craft a minimal TCP/IP packet (IP 20B + TCP 20B [+ MSS 4B] + payload).
     *
     * Common flag values:
     *   0x02 SYN   0x10 ACK   0x12 SYN+ACK
     *   0x18 PSH+ACK   0x11 FIN+ACK   0x04 RST
     */
    fun craft(
        srcIp: Int, srcPort: Int,
        dstIp: Int, dstPort: Int,
        seq: Long, ack: Long,
        flags: Int,
        payload: ByteArray = EMPTY,
        mssOpt: Boolean = false
    ): ByteArray {
        val tcpOptLen  = if (mssOpt) 4 else 0
        val tcpHdrSize = 20 + tcpOptLen
        val totalSize  = 20 + tcpHdrSize + payload.size
        val buf = ByteArray(totalSize)

        // ── IP header ──────────────────────────────────────────────────────
        buf[0] = 0x45.toByte()           // version=4, ihl=5
        buf[1] = 0x00
        w16(buf, 2, totalSize)
        w16(buf, 4, 0)                   // ID
        w16(buf, 6, 0x4000)             // DF flag
        buf[8] = 64                      // TTL
        buf[9] = 6                       // protocol = TCP
        w16(buf, 10, 0)                  // checksum placeholder
        w32(buf, 12, srcIp)
        w32(buf, 16, dstIp)
        w16(buf, 10, onesSum(buf, 0, 20))

        // ── TCP header ─────────────────────────────────────────────────────
        val t = 20
        w16(buf, t,     srcPort)
        w16(buf, t + 2, dstPort)
        w32(buf, t + 4, seq.toInt())
        w32(buf, t + 8, ack.toInt())
        buf[t + 12] = ((tcpHdrSize / 4) shl 4).toByte()   // data offset
        buf[t + 13] = flags.toByte()
        w16(buf, t + 14, 65535)          // window
        w16(buf, t + 16, 0)              // checksum placeholder
        w16(buf, t + 18, 0)              // urgent pointer

        // ── TCP options: MSS=1460 ──────────────────────────────────────────
        if (mssOpt) {
            buf[t + 20] = 0x02           // kind = MSS
            buf[t + 21] = 0x04           // length = 4
            w16(buf, t + 22, 1460)
        }

        // ── payload ────────────────────────────────────────────────────────
        payload.copyInto(buf, 20 + tcpHdrSize)

        // ── TCP checksum ───────────────────────────────────────────────────
        w16(buf, t + 16, tcpChecksum(buf, srcIp, dstIp, 20, totalSize))
        return buf
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    fun intToIp(i: Int): String =
        "${(i ushr 24) and 0xFF}.${(i ushr 16) and 0xFF}.${(i ushr 8) and 0xFF}.${i and 0xFF}"

    fun ipToInt(ip: String): Int {
        val p = ip.split(".")
        return (p[0].toInt() shl 24) or (p[1].toInt() shl 16) or
               (p[2].toInt() shl 8) or p[3].toInt()
    }

    // ─── Internal ─────────────────────────────────────────────────────────

    private fun tcpChecksum(buf: ByteArray, srcIp: Int, dstIp: Int,
                             tcpStart: Int, totalLen: Int): Int {
        val tcpLen = totalLen - tcpStart
        var sum = 0L
        sum += (srcIp ushr 16) and 0xFFFF
        sum += srcIp and 0xFFFF
        sum += (dstIp ushr 16) and 0xFFFF
        sum += dstIp and 0xFFFF
        sum += 6L       // TCP protocol number
        sum += tcpLen
        var i = tcpStart
        while (i + 1 < totalLen) { sum += u16L(buf, i); i += 2 }
        if (i < totalLen) sum += (buf[i].toUByte().toLong()) shl 8
        while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.toInt().inv() and 0xFFFF
    }

    private fun onesSum(buf: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        while (i + 1 < off + len) { sum += u16L(buf, i); i += 2 }
        if (i < off + len) sum += (buf[i].toUByte().toLong()) shl 8
        while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.toInt().inv() and 0xFFFF
    }

    private fun u16(b: ByteArray, off: Int) =
        (b[off].toUByte().toInt() shl 8) or b[off + 1].toUByte().toInt()

    private fun u16L(b: ByteArray, off: Int) = u16(b, off).toLong() and 0xFFFF

    private fun u32(b: ByteArray, off: Int) =
        (b[off].toUByte().toInt() shl 24) or (b[off + 1].toUByte().toInt() shl 16) or
        (b[off + 2].toUByte().toInt() shl 8) or b[off + 3].toUByte().toInt()

    private fun w16(b: ByteArray, off: Int, v: Int) {
        b[off]     = (v ushr 8).toByte()
        b[off + 1] = v.toByte()
    }

    private fun w32(b: ByteArray, off: Int, v: Int) {
        b[off]     = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }

    private val EMPTY = ByteArray(0)
}
