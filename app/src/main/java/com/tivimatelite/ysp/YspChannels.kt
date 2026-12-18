package com.tivimatelite.ysp

/**
 * 央视频（yangshipin.cn）频道映射表 —— 从 LNSS Player v1.5.0 逆向还原。
 *
 * 每条记录把「直播源里出现的 pid」映射到央视频私有 API 所需的 channelId(cnlid)。
 * 订阅里只需写 ysp://<pid> 或 webview://...pid=<pid>，本表负责补全 channelId。
 *
 * 维护方式：新增频道时在 CHANNELS 里加一行 YspChannel(slug, name, channelId, pid) 即可，
 * 无需改动解析/加密逻辑。若官方调整了某频道的 channelId，也只需改这里对应的一行。
 */
object YspChannels {

    data class YspChannel(
        val slug: String,
        val name: String,
        val channelId: String,   // cnlid，私有 API 参数
        val livePid: String      // pid，订阅地址里出现的 ID，也是查表 key
    )

    /** 内置频道表：覆盖央视频全部 CCTV + 卫视 + 部分 CGTN。 */
    private val CHANNELS: List<YspChannel> = listOf(
        YspChannel("cctv1", "CCTV-1", "2024078201", "600001859"),
        YspChannel("cctv2", "CCTV-2", "2024075401", "600001800"),
        YspChannel("cctv3", "CCTV-3", "2024068501", "600001801"),
        YspChannel("cctv4", "CCTV-4", "2029797101", "600001814"),
        YspChannel("cctv5", "CCTV-5", "2024078401", "600001818"),
        YspChannel("cctv5p", "CCTV-5+", "2024078001", "600001817"),
        YspChannel("cctv6", "CCTV-6", "2013693901", "600108442"),
        YspChannel("cctv7", "CCTV-7", "2024072001", "600004092"),
        YspChannel("cctv8", "CCTV-8", "2029793001", "600001803"),
        YspChannel("cctv9", "CCTV-9", "2024078601", "600004078"),
        YspChannel("cctv10", "CCTV-10", "2024078701", "600001805"),
        YspChannel("cctv11", "CCTV-11", "2027248701", "600001806"),
        YspChannel("cctv12", "CCTV-12", "2027248801", "600001807"),
        YspChannel("cctv13", "CCTV-13", "2029797201", "600001811"),
        YspChannel("cctv14", "CCTV-14", "2027248901", "600001809"),
        YspChannel("cctv15", "CCTV-15", "2027249001", "600001815"),
        YspChannel("cctv16", "CCTV-16", "2027249101", "600098637"),
        YspChannel("cctv164k", "CCTV-16 4K", "2027249301", "600099502"),
        YspChannel("cctv17", "CCTV-17", "2027249401", "600001810"),
        YspChannel("cctv4k", "CCTV-4K", "2029810301", "600002264"),
        YspChannel("cctv8k", "CCTV-8K", "2026774101", "600156816"),
        YspChannel("bjws", "北京卫视", "2024052703", "600002309"),
        YspChannel("jsws", "江苏卫视", "2024171103", "600002521"),
        YspChannel("dfws", "东方卫视", "2024054503", "600002483"),
        YspChannel("zjws", "浙江卫视", "2024054703", "600002520"),
        YspChannel("hnws", "湖南卫视", "2024054803", "600002475"),
        YspChannel("hbws", "湖北卫视", "2024171203", "600002508"),
        YspChannel("gdws", "广东卫视", "2024060903", "600002485"),
        YspChannel("gxws", "广西卫视", "2024060703", "600002509"),
        YspChannel("hljws", "黑龙江卫视", "2029797003", "600002498"),
        YspChannel("hainanws", "海南卫视", "2024055603", "600002506"),
        YspChannel("cqws", "重庆卫视", "2024061103", "600002531"),
        YspChannel("szws", "深圳卫视", "2024061303", "600002481"),
        YspChannel("scws", "四川卫视", "2024061403", "600002516"),
        YspChannel("henanws", "河南卫视", "2029797303", "600002525"),
        YspChannel("dnws", "东南卫视", "2024061503", "600002484"),
        YspChannel("gzws", "贵州卫视", "2024061603", "600002490"),
        YspChannel("jxws", "江西卫视", "2024061703", "600002503"),
        YspChannel("lnws", "辽宁卫视", "2024171303", "600002505"),
        YspChannel("ahws", "安徽卫视", "2024171403", "600002532"),
        YspChannel("hebws", "河北卫视", "2024171503", "600002493"),
        YspChannel("sdws", "山东卫视", "2029787903", "600002513"),
        YspChannel("tjws", "天津卫视", "2019927003", "600152137"),
        YspChannel("jlws", "吉林卫视", "2025561503", "600190405"),
        YspChannel("saxws", "陕西卫视", "2029795103", "600190400"),
        YspChannel("nxws", "宁夏卫视", "2025608503", "600190737"),
        YspChannel("nmgws", "内蒙古卫视", "2025561203", "600190401"),
        YspChannel("ynws", "云南卫视", "2025561303", "600190402"),
        YspChannel("shanxiws", "山西卫视", "2025560803", "600190407"),
        YspChannel("qhws", "青海卫视", "2025559103", "600190406"),
        YspChannel("xizangws", "西藏卫视", "2025558003", "600190403"),
        YspChannel("xjws", "新疆卫视", "2050898603", "600152138"),
        YspChannel("cetv1", "CETV-1", "2022823801", "600171827"),
        // WEB 页内频道（原 App 里归为 WebView 兜底，本移植统一走私有 API）
        YspChannel("web:juchang3", "CCTV 风云剧场", "2025637103", "600099658"),
        YspChannel("web:juchang1", "CCTV 第一剧场", "2026874203", "600099655"),
        YspChannel("web:juchang2", "CCTV 怀旧剧场", "2026874303", "600099620"),
        YspChannel("web:cgtn", "CGTN", "2024181701", "600014550"),
        YspChannel("web:cgtnfr", "CGTN 法语频道", "2024181801", "600084704"),
        YspChannel("web:cgtnru", "CGTN 俄语频道", "2024181901", "600084758"),
        YspChannel("web:cgtnar", "CGTN 阿拉伯语频道", "2024182001", "600084782"),
        YspChannel("web:cgtnes", "CGTN 西班牙语频道", "2024182101", "600084744"),
        YspChannel("web:cgtndoc", "CGTN 外语纪录频道", "2024182301", "600084781"),
        YspChannel("web:gsws", "甘肃卫视", "2025561703", "600190408"),
        YspChannel("web:guoxue", "国学频道", "2029360403", "600213139"),
        YspChannel("cgtn", "CGTN", "2024181701", "600014550")
    )

    private val byPid: Map<String, YspChannel> = CHANNELS.associateBy { it.livePid }
    private val bySlug: Map<String, YspChannel> = CHANNELS.associateBy { it.slug }

    /** 按 pid（订阅地址里的 ID）查频道。 */
    fun findByPid(pid: String): YspChannel? = byPid[pid]

    /** 按 slug 查频道（供 ysp://cctv1 这类简写）。 */
    fun findBySlug(slug: String): YspChannel? = bySlug[slug]

    /** 全部频道，供诊断/测试列举。 */
    fun all(): List<YspChannel> = CHANNELS
}
