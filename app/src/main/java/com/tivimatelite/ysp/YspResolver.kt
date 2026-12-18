package com.tivimatelite.ysp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * 央视频私有直播接口解析器 —— 从 LNSS Player v1.5.0 逆向移植。
 *
 * 只做一件事：把频道 pid 通过 bkliveinfo.ysp.cctv.cn 的私有接口换成真实 m3u8 地址。
 * 不依赖 WebView / Compose / 任何第三方库（仅 JDK + coroutines），可在低端机顶盒运行。
 *
 * 加密部分（TEA-CBC + XOR + 设备签名）逐行对应原 App 的 YspResolver.a()/u()/w()/e()，
 * 密钥常量与原版一致。接口若失效，只需调整本文件的常量或 KEY/参数，频道订阅无需改动。
 */
object YspResolver {

    private const val TAG = "YspResolver"

    // ---- 私有接口常量（与原 App 一致） ----
    private const val APP_VER = "V8.22.1035.3031"
    private const val BKLIVEINFO_HOST = "bkliveinfo.ysp.cctv.cn"
    private const val CK_PLATFORM = 4330403L

    private val RANDOM = SecureRandom()

    // ---- 密钥（hex 解码，与原 App 静态块一致） ----
    private val CK_TEA = hex("59b2f7cf725ef43c34fdd7c123411ed3")
    private val CK_GTEA = hex("110DBEC10C23E7D2E56A1CAD6914EF1B")
    private val CK_XOR = hex("842eed08f066e6ea48b4caa991ed6ff3")
    private val CK_GXOR = hex("b3c953a06913ad4d")

    private val SP_VCODE: String by lazy {
        Base64.getEncoder().encodeToString("H(30:1080,60:1080|30:1080,60:1080)".toByteArray(Charsets.UTF_8))
    }

    private const val MASK = 0xFFFFFFFFL
    private const val DELTA = 2654435769L // 0x9E3779B9

    // ---- 工具函数 ----

    private fun hex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val total = arrays.sumOf { it.size }
        val out = ByteArray(total)
        var off = 0
        for (a in arrays) {
            System.arraycopy(a, 0, out, off, a.size)
            off += a.size
        }
        return out
    }

    /** 长度前缀（2 字节大端）+ 负载，对应原 k()。 */
    private fun lp(payload: ByteArray): ByteArray {
        require(payload.size <= 65535) { "lp payload too long" }
        val out = ByteArray(payload.size + 2)
        out[0] = (payload.size ushr 8).toByte()
        out[1] = payload.size.toByte()
        System.arraycopy(payload, 0, out, 2, payload.size)
        return out
    }

    private fun lp(s: String): ByteArray = lp(s.toByteArray(Charsets.UTF_8))

    /** 4 字节大端，对应原 v()。 */
    private fun be32(value: Long): ByteArray {
        val v = value and MASK
        return byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    }

    /** 4 字节大端写入，对应原 n()。 */
    private fun writeBe32(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }

    /** 4 字节大端读取，对应原 w()。 */
    private fun readBe32(src: ByteArray, offset: Int): Long =
        (src[offset + 3].toLong() and 0xFF) or
            ((src[offset].toLong() and 0xFF) shl 24) or
            ((src[offset + 1].toLong() and 0xFF) shl 16) or
            ((src[offset + 2].toLong() and 0xFF) shl 8)

    /** 累加哈希，对应原 e()。 */
    private fun hash(bytes: ByteArray): Long {
        var h = 0L
        for (b in bytes) h = ((h * 131) + (b.toLong() and 0xFF)) and MASK
        return h
    }

    private fun last5(s: String): String = if (s.length < 5) "" else s.takeLast(5)

    /** 标准 TEA 加密（16 轮），原 u() 里的核心分组加密。 */
    private fun teaBlock(block: ByteArray, key: ByteArray): ByteArray {
        var v0 = readBe32(block, 0)
        var v1 = readBe32(block, 4)
        val k0 = readBe32(key, 0)
        val k1 = readBe32(key, 4)
        val k2 = readBe32(key, 8)
        val k3 = readBe32(key, 12)
        var sum = 0L
        for (i in 0 until 16) {
            sum = (sum + DELTA) and MASK
            v0 = (v0 + ((((v1 shl 4) + k0) and MASK) xor ((v1 + sum) and MASK) xor (((v1 ushr 5) + k1) and MASK))) and MASK
            v1 = (v1 + ((((v0 shl 4) + k2) and MASK) xor ((v0 + sum) and MASK) xor (((v0 ushr 5) + k3) and MASK))) and MASK
        }
        val out = ByteArray(8)
        writeBe32(out, 0, v0)
        writeBe32(out, 4, v1)
        return out
    }

    /**
     * TEA-CBC 加密，对应原 u()。
     * 分组链：cipher[n] = TEA(plain[n] xor prevCipher) xor prevPlain
     * 首块 prevCipher/prevPlain 均为 0；填充含随机字节 + PKCS#7 长度字节。
     */
    private fun teaCbc(data: ByteArray, key: ByteArray): ByteArray {
        val paddingLen = (8 - ((data.size + 10) % 8)) % 8
        val prefixLen = paddingLen + 3
        val total = data.size + prefixLen + 7
        val buf = ByteArray(total)

        buf[0] = ((RANDOM.nextInt(256) and 0xF8) or paddingLen).toByte()
        for (i in 1 until paddingLen + 1) buf[i] = RANDOM.nextInt(256).toByte()
        buf[paddingLen + 1] = RANDOM.nextInt(256).toByte()
        buf[paddingLen + 2] = RANDOM.nextInt(256).toByte()
        System.arraycopy(data, 0, buf, prefixLen, data.size)

        val out = ByteArray(total)
        var prevPlain = ByteArray(8)
        var prevCipher = ByteArray(8)
        var off = 0
        while (off + 8 <= total) {
            val plain = ByteArray(8)
            for (i in 0 until 8) plain[i] = (buf[off + i].toInt() xor prevCipher[i].toInt()).toByte()
            val tea = teaBlock(plain, key)
            val cipher = ByteArray(8)
            for (i in 0 until 8) cipher[i] = (tea[i].toInt() xor prevPlain[i].toInt()).toByte()
            System.arraycopy(cipher, 0, out, off, 8)
            prevPlain = plain
            prevCipher = cipher
            off += 8
        }
        return out
    }

    /** 从 URL 里提取 pid，对应原 x()。支持 ysp:// / yspweb:// / yspdev:// / cctv:// / webview://。 */
    fun extractPid(rawUrl: String): String? {
        val lower = rawUrl.lowercase(Locale.ROOT)
        val pidMarker = "pid="
        val idx = lower.indexOf(pidMarker)
        if (idx >= 0) {
            val rest = rawUrl.substring(idx + pidMarker.length)
            val pid = rest.split('&', '#', '?').firstOrNull().orEmpty().trim()
            return pid.ifEmpty { null }
        }
        // ysp://600001859 或 ysp://cctv1 形式
        for (scheme in listOf("ysp://", "yspweb://", "yspdev://", "cctv://")) {
            if (lower.startsWith(scheme)) {
                val tail = rawUrl.substring(scheme.length).split('?', '#').firstOrNull().orEmpty().trim()
                if (tail.isEmpty()) return null
                // 纯数字视为 pid，否则视为 slug
                return if (tail.all { it.isDigit() }) tail else YspChannels.findBySlug(tail)?.livePid
            }
        }
        return null
    }

    /** 是否为需要本解析器处理的地址。 */
    fun isYspUrl(rawUrl: String): Boolean {
        if (rawUrl.isEmpty()) return false
        val lower = rawUrl.lowercase(Locale.ROOT)
        if (listOf("ysp://", "yspweb://", "yspdev://", "cctv://").any { lower.startsWith(it) }) return true
        // webview:// 且指向央视频且带 pid
        return lower.startsWith("webview://") && lower.contains("yangshipin.cn") && extractPid(rawUrl) != null
    }

    /**
     * 解析频道地址为真实 m3u8。
     * @param rawUrl 订阅里的地址（ysp://<pid> 或 webview://...pid=<pid>）
     * @return 真实 m3u8 地址；失败返回 null（由调用方触发故障转移）
     */
    suspend fun resolve(rawUrl: String): String? = withContext(Dispatchers.IO) {
        val pid = extractPid(rawUrl) ?: return@withContext null
        val channel = YspChannels.findByPid(pid) ?: return@withContext null
        resolveChannel(channel)
    }

    private fun resolveChannel(channel: YspChannels.YspChannel): String? {
        // 最多重试 3 次：原 App 发现 liveali CDN 组会 403，换线重取
        var lastCandidate: String? = null
        repeat(3) { attempt ->
            val url = buildRequestUrl(channel)
            val body = httpGet(url) ?: return@repeat
            val candidate = parsePlayUrl(body)
            if (candidate != null && !candidate.contains("liveali")) return candidate
            lastCandidate = candidate
            if (attempt < 2) {
                // 换线：原 App 的做法是重取，这里在 URL 上加时间戳扰动确保拿到新线路
                Thread.sleep(200)
            }
        }
        return lastCandidate
    }

    /** 构造私有接口完整 URL（含加密签名参数），对应原 a()。 */
    private fun buildRequestUrl(channel: YspChannels.YspChannel): String {
        val ts = System.currentTimeMillis() / 1000

        // 16 字节随机 → 小写 hex，作为 I3
        val rand16 = ByteArray(16).also { RANDOM.nextBytes(it) }
        val i3 = bytesToHex(rand16)

        // 4 字节随机 → 小写 hex
        val rand4 = ByteArray(4).also { RANDOM.nextBytes(it) }
        val rand4Hex = bytesToHex(rand4)

        // ---- 第一段：u3（固定头 + 平台/时间 + 频道信息 + 标记） ----
        val u3 = concat(
            hex("0000004200000004000004d2"),
            concat(be32(CK_PLATFORM), be32(0L), be32(ts)),
            concat(
                concat(lp("dcgh"), lp("_zj1A5Gh6QYcxWjIUGos2w==")),
                concat(lp(APP_VER), lp(channel.channelId), lp(i3))
            ),
            concat(be32(1L), be32(1L)),
            concat(
                concat(lp(rand4Hex), lp("nil")),
                concat(lp("57eab0c4-2c58-44c6-8ae9-dd2757525dc5"), lp("nil"))
            ),
            concat(lp("v0.1.000"), lp("com.cctv.yangshipin.app.iphone"), lp("4330403"))
        )

        // ---- 第二段：u4 ----
        val u4 = concat(lp("ex_json_bus"), lp("ex_json_vs"))

        // ---- 第三段：k4 → GTEA 加密 → GXOR 混淆（cKey 的载荷） ----
        val k4 = lp(
            concat(
                be32(ts),
                concat(lp(last5(i3)), concat(lp(last5("null")), concat(lp(last5("null")), lp("-1"))))
            )
        )
        // 注意：加密结果后必须拼接 4 字节 hash 尾巴（对应原 v(e(k4))），否则接口返回权限验证失败
        val gtea = concat(teaCbc(k4, CK_GTEA), be32(hash(k4)))
        val obf = ByteArray(gtea.size) { (gtea[it].toInt() xor CK_GXOR[it and 7].toInt()).toByte() }
        val ckeyPayload = bytesToHex(obf)

        // ---- 组装 → 长度头 → TEA 加密 → XOR 混淆 → Base64URL ----
        val u6 = concat(u3, concat(u4, lp(ckeyPayload)))
        val framed = ByteArray(u6.size + 2)
        framed[0] = (u6.size ushr 8).toByte()
        framed[1] = u6.size.toByte()
        System.arraycopy(u6, 0, framed, 2, u6.size)
        writeBe32(framed, 18, hash(framed))

        // 同样拼接 4 字节 hash 尾巴（对应原 v(e(bArr4))）
        val tea = concat(teaCbc(framed, CK_TEA), be32(hash(framed)))
        val xored = ByteArray(tea.size) { (tea[it].toInt() xor CK_XOR[it and 15].toInt()).toByte() }
        val b64 = Base64.getEncoder().encodeToString(xored)
        val g02 = b64.replace('+', '_').replace('/', '-').replace("=", "")

        val flowId = UUID.randomUUID().toString().replace("-", "").uppercase(Locale.ROOT)
        val cKey = "--01$g02"
        val guid = "${flowId}_4330403"

        // ---- 查询参数（与原 App 一致） ----
        val params = linkedMapOf(
            "atime" to "120",
            "livepid" to channel.livePid,
            "cnlid" to channel.channelId,
            "appVer" to APP_VER,
            "app_version" to "300090",
            "caplv" to "1",
            "cmd" to "2",
            "defn" to "fhd",
            "device" to "iPhone",
            "encryptVer" to "4.2",
            "getpreviewinfo" to "0",
            "hevclv" to "0",
            "lang" to "zh-Hans_CN",
            "livequeue" to "0",
            "logintype" to "1",
            "nettype" to "1",
            "newnettype" to "1",
            "newplatform" to "4330403",
            "platform" to "4330403",
            "sdtfrom" to "v3021",
            "spacode" to "23",
            "spaudio" to "1",
            "spdemuxer" to "6",
            "spdrm" to "2",
            "spdynamicrange" to "1",
            "spflv" to "1",
            "spflvaudio" to "1",
            "sphdrfps" to "60",
            "sphttps" to "1",
            "spvcode" to SP_VCODE,
            "spvideo" to "4",
            "stream" to "1",
            "system" to "1",
            "sysver" to "ios18.2.1",
            "uhd_flag" to "0",
            "cKey" to cKey,
            "guid" to guid,
            "fntick" to ts.toString(),
            "flowid" to flowId,
            "playbacktime" to "0"
        )
        val query = params.entries.joinToString("&") { (k, v) -> "$k=$v" }
        return "https://$BKLIVEINFO_HOST/?$query"
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "qqlive")
            conn.setRequestProperty("Accept", "application/json")
            conn.useCaches = false
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            return conn.inputStream.use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            }
        } catch (t: Throwable) {
            return null
        } finally {
            conn?.disconnect()
        }
    }

    /** 解析响应 JSON，取 playurl / backurl_list，对应原 m()。 */
    private fun parsePlayUrl(body: String): String? {
        return try {
            val obj = org.json.JSONObject(body)
            if (obj.optInt("iretcode", -1) != 0) return null

            val candidates = mutableListOf<String>()
            obj.optString("playurl")?.takeIf { it.isNotEmpty() }?.let { candidates.add(it) }

            val back = obj.opt("backurl_list") ?: obj.opt("backurlList") ?: obj.opt("backurl")
            when (back) {
                is org.json.JSONArray -> {
                    for (i in 0 until back.length()) {
                        val item = back.opt(i)
                        val u = when (item) {
                            is String -> item
                            is org.json.JSONObject -> item.optString("url").ifEmpty { item.optString("playurl") }
                            else -> ""
                        }
                        if (u.isNotEmpty()) candidates.add(u)
                    }
                }
                is String -> back.split(';', ',').forEach { candidates.add(it.trim()) }
            }

            // 过滤掉非 http 的条目，优先返回第一个可用 m3u8
            candidates.firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
        } catch (t: Throwable) {
            null
        }
    }

    /** 供单元测试调用：仅构造 URL，不发起请求（验证签名参数非空/结构正确）。 */
    internal fun buildRequestUrlForTest(channel: YspChannels.YspChannel): String = buildRequestUrl(channel)
}
