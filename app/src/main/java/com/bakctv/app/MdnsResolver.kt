package com.bakctv.app

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 브라우저(크롬·삼성 인터넷)는 개인정보 보호를 위해 와이파이 내부 주소를 "xxxx.local" 이름으로 가린다.
 * 같은 와이파이 안에서는 이 이름을 mDNS 로 물어보면 실제 주소를 알 수 있다.
 * (WebRTC 안드로이드 기본 기능에는 이 해석 기능이 없어, 같은 집 와이파이에서 브라우저 시청자와 직접 연결이 막혔음)
 */
class MdnsResolver(context: Context) {

    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val pool = Executors.newFixedThreadPool(2)
    private val cache = ConcurrentHashMap<String, String>()

    /** name(예: "1f2e...-....local") → IPv4 문자열. 실패하면 null. 결과는 다른 스레드에서 콜백 */
    fun resolve(name: String, onResult: (String?) -> Unit) {
        cache[name]?.let { onResult(it); return }
        pool.execute {
            val ip = try { query(name) } catch (_: Exception) { null }
            if (ip != null) cache[name] = ip
            onResult(ip)
        }
    }

    fun shutdown() { pool.shutdownNow() }

    private fun query(name: String): String? {
        val lock = wifi.createMulticastLock("BakCTV-mdns").apply { setReferenceCounted(false); acquire() }
        try {
            val packet = buildQuery(name)
            val group = InetAddress.getByName("224.0.0.251")
            // 1) 보통 포트에서 '직접 답해 주세요(QU)' 로 질의 → 대부분 이 소켓으로 답이 옴
            DatagramSocket().use { uni ->
                uni.soTimeout = 400
                // 2) 혹시 모두에게(멀티캐스트) 답하는 경우를 위해 5353 포트도 함께 듣기
                val multi = try {
                    MulticastSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(5353))
                        joinGroup(group)
                        soTimeout = 100
                    }
                } catch (_: Exception) { null }
                try {
                    repeat(3) {   // 최대 3번 질의 (약 1.5초)
                        uni.send(DatagramPacket(packet, packet.size, group, 5353))
                        val until = System.currentTimeMillis() + 500
                        val buf = ByteArray(1500)
                        while (System.currentTimeMillis() < until) {
                            for (s in listOfNotNull(uni, multi)) {
                                val p = DatagramPacket(buf, buf.size)
                                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                                parseAnswer(buf, p.length, name)?.let { return it }
                            }
                        }
                    }
                } finally {
                    try { multi?.leaveGroup(group) } catch (_: Exception) { }
                    multi?.close()
                }
            }
            return null
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    companion object {
        /** mDNS 질의 패킷: 이름의 A(IPv4) 기록, 직접 응답(QU) 요청 */
        fun buildQuery(name: String): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))   // id=0, flags=0, 질문 1개
            for (label in name.trimEnd('.').split('.')) {
                val b = label.toByteArray(Charsets.UTF_8)
                out.write(b.size); out.write(b)
            }
            out.write(0)
            out.write(byteArrayOf(0, 1, 0x80.toByte(), 1))   // type A, class IN + QU 비트
            return out.toByteArray()
        }

        /** 응답에서 name 의 A 기록을 찾아 IPv4 문자열로. 없으면 null */
        fun parseAnswer(buf: ByteArray, len: Int, name: String): String? {
            if (len < 12) return null
            fun u16(i: Int) = ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            val flags = u16(2)
            if ((flags and 0x8000) == 0) return null          // 응답이 아님
            val qd = u16(4)
            val rrCount = u16(6) + u16(8) + u16(10)
            var pos = 12
            // 이름 읽기 (압축 포인터 지원)
            fun readName(start: Int): Pair<String, Int> {
                val labels = mutableListOf<String>()
                var p = start
                var next = -1
                var jumps = 0
                while (p < len) {
                    val l = buf[p].toInt() and 0xFF
                    when {
                        l == 0 -> { p++; break }
                        (l and 0xC0) == 0xC0 -> {
                            if (p + 1 >= len || ++jumps > 10) return labels.joinToString(".") to len
                            if (next < 0) next = p + 2
                            p = ((l and 0x3F) shl 8) or (buf[p + 1].toInt() and 0xFF)
                        }
                        else -> {
                            if (p + 1 + l > len) return labels.joinToString(".") to len
                            labels += String(buf, p + 1, l, Charsets.UTF_8)
                            p += 1 + l
                        }
                    }
                }
                return labels.joinToString(".") to (if (next >= 0) next else p)
            }
            repeat(qd) {
                val (_, np) = readName(pos); pos = np + 4
            }
            repeat(rrCount) {
                if (pos >= len) return null
                val (rn, np) = readName(pos); pos = np
                if (pos + 10 > len) return null
                val type = u16(pos); val rdLen = u16(pos + 8)
                pos += 10
                if (pos + rdLen > len) return null
                if (type == 1 && rdLen == 4 && rn.equals(name.trimEnd('.'), ignoreCase = true)) {
                    return (0 until 4).joinToString(".") { (buf[pos + it].toInt() and 0xFF).toString() }
                }
                pos += rdLen
            }
            return null
        }
    }
}
