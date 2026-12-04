// migu-lnss —— 咪咕视频直播订阅解析服务（LNSS 契约 v1 · Go 单文件实现）
//
// 职责边界：本服务只负责「生成 m3u 订阅清单」，不做任何播放、转发、分片代理。
//
//	播放器 App ──HTTP GET /list──> 本服务 ──签名 + 302 跟链 + 拉 m3u8──> 咪咕 CDN
//
// 单文件、纯标准库、CGO_ENABLED=0 交叉编译即得无依赖静态二进制。
// 算法来源：migu_lnss.php（develop202 算法，时间戳双 md5 签名 + puData→ddCalcu）。
//
// 打包形态：本文件是**库包**（package migu），同时供两种调用方式使用——
//  1. 独立服务：cmd/migu-lnss/main.go 调 Serve()，编出单二进制；
//  2. Android 内嵌：gomobile bind 编成 migu.aar，Kotlin 直接调 BuildPlaylist()，
//     从此 app 不再依赖外部进程与 IP 地址。
package migu

import (
	"bytes"
	"crypto/md5"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math/rand"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	// 内嵌 IANA 时区库：即便运行环境（scratch/alpine）没有 tzdata，
	// Asia/Shanghai 也能正确解析，保证"东八区"硬约束不依赖宿主机文件。
	_ "time/tzdata"
)

// ── 1. 配置区 ──
//
// 全部可调参数集中于此：改端口、改并发、改缓存窗口只动这一块。
const (
	// appVersion 参与签名前缀（前 8 位）与 X-UP-CLIENT-CHANNEL-ID 拼接
	appVersion = "2600034600"
	// signSecret 是 develop202 固定盐，签名第二段 md5 的拼接常量，改动即失效
	signSecret = "2cac4f2c6c3346a5b34e085725ef7e33migu"
	// miguUA 跟 302 时必须伪装成咪咕客户端 UA，否则可能被拒
	miguUA = "MiguVideo/6.2.30"

	playurlAPI  = "https://play.miguvideo.com/playurl/v1/play/playurl"
	playurlHost = "play.miguvideo.com"

	// cacheTTL 是"验证间隔"，不是"信任有效期"：
	// 流地址带时间戳签名，到期后 CDN 直接 403；因此命中缓存后仍会真拉一次做验证，
	// 只有验证通过才复用，失败立即重解析（失效自愈）。900s 只是触发验证的最短间隔。
	cacheTTL = 900 // 秒

	// 信号量上限：同时最多 12 路解析，压制上游风控与本地连接数
	maxConcurrency = 12
	// 302 最多跟 6 跳，超过视为异常链路
	maxRedirectHops = 6
	// 后台预热刷新周期
	refreshInterval = time.Hour

	// 单次 HTTP 总超时
	requestTimeout = 15 * time.Second
	// 建连超时
	connectTimeout = 8 * time.Second
	// 单响应体上限，防被上游异常大响应打爆内存
	maxBodyBytes = 8 << 20

	defaultAddr = ":5560"
	// 占位值；真实 token 一律由 MIGU_TOKEN 注入，绝不硬编码
	placeholderToken = "migu-lnss-placeholder-token"
)

var (
	accessToken = envOr("MIGU_TOKEN", placeholderToken) // /list 门禁 token
	listenAddr  = envOr("MIGU_ADDR", defaultAddr)      // 监听地址，默认 :5560
	refreshOn   = envBool("MIGU_REFRESH", false) // on-demand：默认不预热，避免启动即打 84 次
	debugHTTP   = envBool("MIGU_DEBUG", false)         // MIGU_DEBUG=1：逐跳打印请求 URI 与响应码

	shanghai       *time.Location // 东八区，init 中加载
	transport      *http.Transport
	clientFollow   *http.Client // 自动跟 302：用于拉 m3u8
	clientNoFollow *http.Client // 不跟 302：用于手动跟链
)

// init 负责时区与 HTTP 客户端的初始化。
// 性能要点：Transport 全局复用，连接池常驻，ForceAttemptHTTP2 走 h2 多路复用，
// 冷启动无额外网络动作，进程起来即可服务（毫秒级）。
func init() {
	// 东八区：所有日期计算（ddCalcu 的 Ymd）必须显式使用该时区，不用本地时区。
	loc, err := time.LoadLocation("Asia/Shanghai")
	if err != nil {
		// 理论上不会走到（已内嵌 time/tzdata），兜底固定 +08:00
		log.Printf("[config] 加载 Asia/Shanghai 失败: %v，回退固定 +08:00", err)
		loc = time.FixedZone("CST", 8*3600)
	}
	shanghai = loc

	// 日志同时进 stderr（Android 为 logcat 的 GoLog）与环形缓冲（供 Web 后台回看）
	log.SetOutput(io.MultiWriter(os.Stderr, logRingBuf))

	transport = &http.Transport{
		Proxy:                 http.ProxyFromEnvironment,
		DialContext:           (&net.Dialer{Timeout: connectTimeout, KeepAlive: 30 * time.Second}).DialContext,
		ForceAttemptHTTP2:     true,
		MaxIdleConns:          100,
		MaxIdleConnsPerHost:   32,
		IdleConnTimeout:       90 * time.Second,
		TLSHandshakeTimeout:   connectTimeout,
		ExpectContinueTimeout: 1 * time.Second,
		// 排障开关：上游对复用连接偶发返回 400 时，可置 MIGU_NO_KEEPALIVE=1 关掉复用对比验证
		DisableKeepAlives: envBool("MIGU_NO_KEEPALIVE", false),
	}
	clientFollow = &http.Client{Timeout: requestTimeout, Transport: transport}
	clientNoFollow = &http.Client{
		Timeout:   requestTimeout,
		Transport: transport,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse // 不自动跳转，交给 miguResolve 手动跟链
		},
	}
}

// envOr 读环境变量，空则回退默认值。
func envOr(key, def string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return def
}

// envBool 读开关型环境变量：0/false/off/no 视为关，其余非空视为开。
func envBool(key string, def bool) bool {
	switch strings.ToLower(strings.TrimSpace(os.Getenv(key))) {
	case "":
		return def
	case "0", "false", "off", "no":
		return false
	default:
		return true
	}
}

// nowSH 返回东八区当前时间；所有日期字符串都经由此函数，避免本地时区污染。
func nowSH() time.Time { return time.Now().In(shanghai) }

// ── 2. 频道表 ──
//
// 数据区独立：增删台、改名、换 pid 只改这里，不触碰任何逻辑代码。
// ID 与 PHP 版一致（1~84），便于与既有订阅/端侧配置对齐。
type Channel struct {
	Name  string // 频道名，同时用作 tvg-id
	PID   string // 咪咕 contId
	Group string // 分组：央视 / 卫视 / 地方 / 轮播
}

var channels = map[string]Channel{
	// ── 央视 ──
	"1":  {Name: "CCTV-1综合", PID: "608807420", Group: "央视"},
	"2":  {Name: "CCTV-2财经", PID: "631780532", Group: "央视"},
	"3":  {Name: "CCTV-3综艺", PID: "624878271", Group: "央视"},
	"4":  {Name: "CCTV-4中文国际", PID: "631780421", Group: "央视"},
	"5":  {Name: "CCTV-5体育", PID: "641886683", Group: "央视"},
	"6":  {Name: "CCTV-5+体育赛事", PID: "641886773", Group: "央视"},
	"7":  {Name: "CCTV-6电影", PID: "624878396", Group: "央视"},
	"8":  {Name: "CCTV-7国防军事", PID: "673168121", Group: "央视"},
	"9":  {Name: "CCTV-8电视剧", PID: "624878356", Group: "央视"},
	"10": {Name: "CCTV-9纪录", PID: "673168140", Group: "央视"},
	"11": {Name: "CCTV-10科教", PID: "624878405", Group: "央视"},
	"12": {Name: "CCTV-11戏曲", PID: "667987558", Group: "央视"},
	"13": {Name: "CCTV-12社会与法", PID: "673168185", Group: "央视"},
	"14": {Name: "CCTV-13新闻", PID: "608807423", Group: "央视"},
	"15": {Name: "CCTV-14少儿", PID: "624878440", Group: "央视"},
	"16": {Name: "CCTV-15音乐", PID: "673168223", Group: "央视"},
	"17": {Name: "CCTV-17农业农村", PID: "673168256", Group: "央视"},
	"18": {Name: "CCTV发现之旅", PID: "624878970", Group: "央视"},
	"19": {Name: "CCTV老故事", PID: "884121956", Group: "央视"},
	"20": {Name: "CCTV中学生", PID: "708869532", Group: "央视"},
	"21": {Name: "CGTN纪录", PID: "609006487", Group: "央视"},
	"22": {Name: "CCTV西班牙语", PID: "609006450", Group: "央视"},
	"23": {Name: "CCTV法语", PID: "609006476", Group: "央视"},
	"24": {Name: "CCTV阿拉伯语", PID: "609154345", Group: "央视"},
	"25": {Name: "CCTV俄语", PID: "609006446", Group: "央视"},
	"26": {Name: "CHC影迷电影", PID: "952383261", Group: "央视"},
	// ── 卫视 ──
	"27": {Name: "东方卫视", PID: "651632648", Group: "卫视"},
	"28": {Name: "江苏卫视", PID: "623899368", Group: "卫视"},
	"29": {Name: "广东卫视", PID: "608831231", Group: "卫视"},
	"30": {Name: "北京卫视", PID: "630287636", Group: "卫视"},
	"31": {Name: "辽宁卫视", PID: "630291707", Group: "卫视"},
	"32": {Name: "河北卫视", PID: "962042070", Group: "卫视"},
	"33": {Name: "江西卫视", PID: "783847495", Group: "卫视"},
	"34": {Name: "河南卫视", PID: "790187291", Group: "卫视"},
	"35": {Name: "陕西卫视", PID: "738910838", Group: "卫视"},
	"36": {Name: "大湾区卫视", PID: "608917627", Group: "卫视"},
	"37": {Name: "湖北卫视", PID: "947472496", Group: "卫视"},
	"38": {Name: "吉林卫视", PID: "947472500", Group: "卫视"},
	"39": {Name: "青海卫视", PID: "947472506", Group: "卫视"},
	"40": {Name: "东南卫视", PID: "849116810", Group: "卫视"},
	"41": {Name: "海南卫视", PID: "947472502", Group: "卫视"},
	"42": {Name: "海峡卫视", PID: "849119120", Group: "卫视"},
	"43": {Name: "中国农林卫视", PID: "956904896", Group: "卫视"},
	"44": {Name: "兵团卫视", PID: "956923145", Group: "卫视"},
	"45": {Name: "宁夏卫视", PID: "738910535", Group: "卫视"},
	"46": {Name: "三沙卫视", PID: "961023778", Group: "卫视"},
	"47": {Name: "黑龙江卫视", PID: "738906901", Group: "卫视"},
	// ── 地方 ──
	"48": {Name: "上海新闻综合", PID: "651632657", Group: "地方"},
	"49": {Name: "上海第一财经", PID: "608780988", Group: "地方"},
	"50": {Name: "南京新闻综合频道", PID: "838109047", Group: "地方"},
	"51": {Name: "南京教科频道", PID: "838153729", Group: "地方"},
	"52": {Name: "南京十八频道", PID: "838151753", Group: "地方"},
	"53": {Name: "江苏城市频道", PID: "626064714", Group: "地方"},
	"54": {Name: "江苏国际", PID: "626064674", Group: "地方"},
	"55": {Name: "江苏教育", PID: "628008321", Group: "地方"},
	"56": {Name: "江苏影视频道", PID: "626064697", Group: "地方"},
	"57": {Name: "江苏综艺频道", PID: "626065193", Group: "地方"},
	"58": {Name: "公共新闻频道", PID: "626064693", Group: "地方"},
	"59": {Name: "优漫卡通频道", PID: "626064703", Group: "地方"},
	"60": {Name: "盐城新闻综合", PID: "639731825", Group: "地方"},
	"61": {Name: "淮安新闻综合", PID: "639731826", Group: "地方"},
	"62": {Name: "泰州新闻综合", PID: "639731818", Group: "地方"},
	"63": {Name: "连云港新闻综合", PID: "639731715", Group: "地方"},
	"64": {Name: "宿迁新闻综合", PID: "639731832", Group: "地方"},
	"65": {Name: "徐州新闻综合", PID: "639731747", Group: "地方"},
	"66": {Name: "南通新闻综合", PID: "955227985", Group: "地方"},
	"67": {Name: "宜兴新闻综合", PID: "955227996", Group: "地方"},
	"68": {Name: "溧水新闻综合", PID: "639737327", Group: "地方"},
	"69": {Name: "镇江新闻综合", PID: "639731783", Group: "地方"},
	"70": {Name: "陕西银龄频道", PID: "956909362", Group: "地方"},
	"71": {Name: "陕西都市青春频道", PID: "956909358", Group: "地方"},
	"72": {Name: "陕西体育休闲频道", PID: "956909356", Group: "地方"},
	"73": {Name: "陕西秦腔频道", PID: "956909303", Group: "地方"},
	"74": {Name: "陕西新闻资讯频道", PID: "956909289", Group: "地方"},
	"75": {Name: "财富天下", PID: "956923159", Group: "地方"},
	"76": {Name: "广东珠江", PID: "639731952", Group: "地方"},
	"77": {Name: "广东影视", PID: "614961829", Group: "地方"},
	"78": {Name: "嘉佳卡通", PID: "614952364", Group: "地方"},
	// ── 轮播 ──
	"79": {Name: "红色轮播台", PID: "713600957", Group: "轮播"},
	"80": {Name: "新片放映厅", PID: "619495952", Group: "轮播"},
	"81": {Name: "经典香港电影", PID: "625703337", Group: "轮播"},
	"82": {Name: "军事迷必看大片", PID: "617432318", Group: "轮播"},
	"83": {Name: "咪咕24小时体育台", PID: "654102378", Group: "轮播"},
	"84": {Name: "新动力量创一流", PID: "713589837", Group: "轮播"},
}

// channelOrder 是频道 ID 的有序视图：map 遍历无序，输出 m3u 必须稳定有序，
// 否则播放器每次刷新频道排序都在跳变，用户体验极差。
var channelOrder = sortedChannelIDs(channels)

// sortedChannelIDs 按数值序排列 ID（"10" 排在 "9" 之后，而非字典序）。
func sortedChannelIDs(m map[string]Channel) []string {
	ids := make([]string, 0, len(m))
	for id := range m {
		ids = append(ids, id)
	}
	sort.Slice(ids, func(i, j int) bool {
		a, errA := strconv.Atoi(ids[i])
		b, errB := strconv.Atoi(ids[j])
		if errA != nil || errB != nil {
			return ids[i] < ids[j]
		}
		return a < b
	})
	return ids
}

// ── 3. 签名 miguApiUrl ──
//
// develop202 算法：两段 md5 串联
//
//	inner = md5(t + pid + appVersion[:8])
//	sign  = md5(inner + signSecret + salt[:4])
//
// 其中 t 为毫秒时间戳，salt 为 6 位随机数补零 + "25"（共 8 位）。
// 换算法只需改本分区，其余分区不感知签名细节。
func miguApiUrl(pid string) (string, []string) {
	t := strconv.FormatInt(time.Now().UnixMilli(), 10) // 毫秒时间戳：签名与 URL 必须同值
	v := appVersion
	cid := md5Hex(t) // ClientId，仅作请求头画像，不参与签名

	headers := []string{
		"AppVersion: " + v,
		"TerminalId: android",
		"X-UP-CLIENT-CHANNEL-ID: " + v + "-99000-201600010010028",
		"ClientId: " + cid,
	}
	// CCTV5 / CCTV5+ 走独立的体育计费通道，带 appCode 反而拿不到地址
	if pid != "641886683" && pid != "641886773" {
		headers = append(headers, "appCode: miguvideo_default_android")
	}

	salt := fmt.Sprintf("%06d", rand.Intn(1000000)) + "25"
	sign := md5Hex(md5Hex(t+pid+v[:8]) + signSecret + salt[:4])

	u := playurlAPI + "?sign=" + sign +
		"&rateType=3&contId=" + pid +
		"&timestamp=" + t +
		"&salt=" + salt +
		"&flvEnable=true&super4k=true&h265N=true&4kvivid=true&2Kvivid=true&vivid=2"
	return u, headers
}

// md5Hex 返回小写十六进制 md5，栈上缓冲避免额外分配（高频调用路径）。
func md5Hex(s string) string {
	sum := md5.Sum([]byte(s))
	var out [32]byte
	hex.Encode(out[:], sum[:])
	return string(out[:])
}

// ── 4. ddCalcu ──
//
// develop202 的二次校验串：把 puData 首尾对折交叉拼接，并在固定步长插入干扰字符，
// 内容随"东八区日期"与"频道 pid 第 7 位"变化，上游据此校验请求方是否为合法客户端。
//
// 严格按字节（[]byte / 下标）处理，绝不按 rune：
// puData 是 ASCII 十六进制串，按 rune 处理会因 UTF-8 解码在多字节字符处错位。
func ddCalcu(puData, pid string) string {
	const keys = "cdabyzwxkl"

	n := len(puData) // 字节长度
	if n < 2 {
		return ""
	}
	// pid 第 7 个字符用于取 keys 索引；长度不足 7 位无法构造，直接放弃（上游不会出现该情况）
	if len(pid) < 7 {
		return ""
	}

	// 东八区日期（如 20261203），取 "Ymd" 的第 3 个字符作 keys 索引
	ymd := nowSH().Format("20060102")
	dayIdx := int(ymd[2] - '0')
	// pid 第 7 个字符作 keys 索引
	pidIdx := int(pid[6] - '0')

	var b strings.Builder
	b.Grow(n + 3) // 每对字节 2 个输出 + 最多 3 个插字

	// 循环条件写成 i*2 < n，与 PHP 的 $i < $n/2（浮点比较）完全等价：
	// n 为奇数时会多算一轮，此时 i 与 n-1-i 指向同一字节，必须复刻。
	for i := 0; i*2 < n; i++ {
		b.WriteByte(puData[n-1-i]) // 尾部字节
		b.WriteByte(puData[i])     // 首部字节
		switch i {
		case 1:
			b.WriteByte('v')
		case 2:
			if dayIdx >= 0 && dayIdx < len(keys) {
				b.WriteByte(keys[dayIdx])
			}
		case 3:
			if pidIdx >= 0 && pidIdx < len(keys) {
				b.WriteByte(keys[pidIdx])
			}
		case 4:
			b.WriteByte('a')
		}
	}
	return b.String()
}

// ── 5. 解析 miguResolve（手动跟 302）──

var puDataRe = regexp.MustCompile(`&puData=([^&]+)`)

// apiResponse 对应 playurl 返回的 JSON 结构：body.urlInfo.url
type apiResponse struct {
	Body struct {
		URLInfo struct {
			URL string `json:"url"`
		} `json:"urlInfo"`
	} `json:"body"`
}

// miguResolve 把 pid 解析为可直接播放的 m3u8 地址：
//
//	签名请求 playurl → 取 urlInfo.url → 补 ddCalcu → 手动跟 302（最多 6 跳）→ 终链
//
// 之所以手动跟 302 而不用 http.Client 自动跳转：需要看到每一跳的 Location 才能判断
// "以 http://bofang 开头" 这类中间态，自动跳转会把这些信息全部吞掉。
func miguResolve(pid string) (string, error) {
	final, _, err := miguResolveChain(pid)
	return final, err
}

// miguResolveChain 是 miguResolve 的内部实现，额外把终点清单正文带出来。
//
// 为什么要带正文：上游 CDN 对「同一地址的立即重复请求」不稳定（实测复用连接上第二次必 400），
// 而跟链到终点那一步已经拿到了正文，再打一次纯属自找麻烦。调用方直接拿正文做校验即可，
// 单台频道因此从 4 次请求降到 3 次。
func miguResolveChain(pid string) (string, string, error) {
	// playurl 在突发并发下会限流：返回 200 但 body.urlInfo.url 为空。
	// 这不是地址失效，等 300~600ms 重新签名再试一次基本就能拿到。
	var (
		raw string
		err error
	)
	for attempt := 0; attempt < 2; attempt++ {
		raw, err = requestPlayURL(pid)
		if err == nil {
			break
		}
		if !errors.Is(err, errPlayURLThrottled) || attempt == 1 {
			return "", "", err
		}
		log.Printf("[resolve] pid=%s playurl 空响应（限流），退避重试", pid)
		time.Sleep(300*time.Millisecond + time.Duration(rand.Intn(300))*time.Millisecond)
	}

	m := puDataRe.FindStringSubmatch(raw)
	if len(m) < 2 {
		return "", "", errors.New("播放地址缺少 puData 参数")
	}
	// ddCalcu 追加在 uuid 之后，顺序不可调换（服务端按固定位置截取校验）
	cur := raw + "&ddCalcu=" + ddCalcu(m[1], pid) + "&sv=10004&ct=android"

	ua := []string{"User-Agent: " + miguUA}
	for hop := 0; hop < maxRedirectHops; hop++ {
		r, err := doGet(clientNoFollow, cur, ua)
		if err != nil {
			return "", "", fmt.Errorf("第 %d 跳请求失败: %w", hop+1, err)
		}
		switch {
		case r.status >= 300 && r.status < 400:
			loc := r.location
			// Location 为空或以 http://bofang 开头：已是可播的中间地址，就此停下。
			// 这一跳拿到的是 302 页面而非清单，正文不能当清单用，交给调用方重新探。
			if loc == "" || strings.HasPrefix(loc, "http://bofang") {
				return cur, "", nil
			}
			cur = resolveURL(cur, loc)
		case r.status >= 200 && r.status < 300:
			// 该地址本身即清单，正文一并带出供校验
			return cur, r.body, nil
		default:
			return "", "", fmt.Errorf("第 %d 跳返回 %d", hop+1, r.status)
		}
	}
	return cur, "", nil
}

// errPlayURLThrottled 表示上游限流（200 但没有 urlInfo.url），可退避重试；
// 其余错误属于参数/网络问题，重试无意义。
var errPlayURLThrottled = errors.New("playurl 未返回 urlInfo.url（pid 失效或被风控）")

// requestPlayURL 做一次签名请求并取出 urlInfo.url。
func requestPlayURL(pid string) (string, error) {
	apiURL, headers := miguApiUrl(pid)

	res, err := doGet(clientFollow, apiURL, headers)
	if err != nil {
		return "", fmt.Errorf("playurl 请求失败: %w", err)
	}
	if res.status != http.StatusOK {
		return "", fmt.Errorf("playurl 返回 %d", res.status)
	}

	var payload apiResponse
	if err := json.Unmarshal([]byte(res.body), &payload); err != nil {
		return "", fmt.Errorf("playurl 响应非 JSON: %w", err)
	}
	raw := payload.Body.URLInfo.URL
	if raw == "" {
		return "", errPlayURLThrottled
	}
	return raw, nil
}

// httpResult 是一次 GET 的最小信息集，避免把 *http.Response 带出函数（关闭责任混乱）。
type httpResult struct {
	body     string
	status   int
	location string
}

// doGet 统一出口：带超时、限长、逐行请求头。
// 所有上游请求都必须走这里，保证超时与连接池策略不被绕过。
// MIGU_DEBUG=1 时打印每跳的实际请求 URI 与响应码，用于比对上游差异。
func doGet(c *http.Client, rawURL string, headerLines []string) (*httpResult, error) {
	req, err := http.NewRequest(http.MethodGet, rawURL, nil)
	if err != nil {
		return nil, err
	}
	// 实测结论：咪咕 CDN（hlsz/gslb 系列）对「复用 keep-alive 连接上的后续请求」会回 400，
	// 而同一 URL 走全新连接必定 200（curl/裸 socket 均验证过）。
	// 因此除 playurl 接口外一律 Connection: close —— 用一次 TCP 建连换正确性，
	// 这也顺带消掉了 Transport 日志里的 "Unsolicited response on idle HTTP channel"。
	if !strings.HasPrefix(req.URL.Host, playurlHost) {
		req.Close = true
	}
	for _, h := range headerLines {
		if k, v, ok := strings.Cut(h, ":"); ok {
			req.Header.Set(strings.TrimSpace(k), strings.TrimSpace(v))
		}
	}
	if debugHTTP {
		log.Printf("[http] -> GET %s", req.URL.String())
	}
	resp, err := c.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, maxBodyBytes))
	if err != nil {
		return nil, err
	}
	if debugHTTP {
		log.Printf("[http] <- %d %s (len=%d)", resp.StatusCode, req.URL.String(), len(body))
	}
	return &httpResult{
		body:     string(body),
		status:   resp.StatusCode,
		location: resp.Header.Get("Location"),
	}, nil
}

// ── 6. m3u8 工具（m3u8Body / resolveURL / rewriteAbsolute）──

var uriAttrRe = regexp.MustCompile(`URI="([^"]+)"`)

// m3u8Body 校验响应体确实是 m3u8：去 BOM 与前导空白后必须以 #EXTM3U 开头。
// 上游被风控时常返回 HTML 错误页，此函数是第一道闸门。
func m3u8Body(body string) (string, bool) {
	t := strings.TrimPrefix(body, "\xEF\xBB\xBF") // 去 UTF-8 BOM
	t = strings.TrimLeft(t, " \t\r\n")
	if len(t) < 7 || !strings.EqualFold(t[:7], "#EXTM3U") {
		return "", false
	}
	return t, true
}

// resolveURL 把相对地址转绝对（支持绝对 URL、根路径、同级/子级路径、带端口）。
// 用 net/url 的 ResolveReference 而非手写字符串拼接，可正确处理 ../ 与查询串。
func resolveURL(base, relative string) string {
	relative = strings.TrimSpace(relative)
	if relative == "" {
		return ""
	}
	bu, err := url.Parse(base)
	if err != nil {
		return relative
	}
	ru, err := url.Parse(relative)
	if err != nil {
		return relative
	}
	return bu.ResolveReference(ru).String()
}

// rewriteAbsolute 把清单内所有资源地址换成绝对地址：
// 注释行只替换 URI="..." 内部（KEY / MAP / MEDIA 等标签），非注释行整行转换。
// 保留原换行结构，末尾补一个换行（与 PHP 版行为一致）。
func rewriteAbsolute(body, baseURL string) string {
	lines := strings.Split(body, "\n")
	var b strings.Builder
	b.Grow(len(body) + len(lines)*16)
	for _, raw := range lines {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") {
			if m := uriAttrRe.FindStringSubmatch(line); m != nil {
				line = strings.Replace(line, m[1], resolveURL(baseURL, m[1]), 1)
			}
			b.WriteString(line)
		} else {
			b.WriteString(resolveURL(baseURL, line))
		}
		b.WriteByte('\n')
	}
	return b.String()
}

var bandwidthRe = regexp.MustCompile(`BANDWIDTH=(\d+)`)

// pickBestVariant 从 master 清单里挑最高码率变体（与 PHP 版同款策略，平手取后者）。
// 部分播放器不认 master 清单，直接给媒体清单更稳。
func pickBestVariant(master, baseURL string) string {
	bestURL, bestBW, curBW := "", 0, 0
	for _, raw := range strings.Split(master, "\n") {
		line := strings.TrimSpace(raw)
		if m := bandwidthRe.FindStringSubmatch(line); m != nil {
			if bw, err := strconv.Atoi(m[1]); err == nil {
				curBW = bw
			}
			continue
		}
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		if curBW >= bestBW {
			bestBW = curBW
			bestURL = resolveURL(baseURL, line)
		}
		curBW = 0
	}
	return bestURL
}

// countSegments 统计媒体清单里的分片行数，用于判定"清单是否真能播"。
func countSegments(playlist string) int {
	n := 0
	for _, raw := range strings.Split(playlist, "\n") {
		line := strings.TrimSpace(raw)
		if line != "" && !strings.HasPrefix(line, "#") {
			n++
		}
	}
	return n
}

// ── 7. 缓存（sync.Map + TTL + 手写 singleflight）──

type cacheEntry struct {
	url string
	ts  int64 // 写入/验证时间（Unix 秒）
}

var urlCache sync.Map // pid -> cacheEntry

// cacheGet 只在 TTL 窗口内返回命中；超期视为"待验证"，交由上层真拉校验。
func cacheGet(pid string) (string, bool) {
	v, ok := urlCache.Load(pid)
	if !ok {
		return "", false
	}
	e, ok := v.(cacheEntry)
	if !ok || e.url == "" {
		return "", false
	}
	if time.Now().Unix()-e.ts >= cacheTTL {
		return "", false
	}
	return e.url, true
}

// cachePut 写入并刷新时间戳：每次验证通过都会重置验证间隔。
func cachePut(pid, u string) {
	urlCache.Store(pid, cacheEntry{url: u, ts: time.Now().Unix()})
}

// 手写 singleflight：同 pid 并发只触发一次重解析，其余等待复用结果。
// 不引入 golang.org/x/sync，保持零第三方依赖。
type flightCall struct {
	done chan struct{}
	url  string
	err  error
}

var (
	flightMu sync.Mutex
	flights  = make(map[string]*flightCall)
)

// doFlight 是手写单飞：同 pid 并发只触发一次重解析，其余等待复用结果。
func doFlight(pid string, fn func() (string, error)) (url string, err error) {
	flightMu.Lock()
	if c, ok := flights[pid]; ok {
		flightMu.Unlock()
		<-c.done // 等首个调用者完成，直接复用其结果
		return c.url, c.err
	}
	c := &flightCall{done: make(chan struct{})}
	flights[pid] = c
	flightMu.Unlock()

	// 无论成功、失败还是 panic，都必须清理飞行记录并唤醒等待者，否则后续同 pid 会永久阻塞。
	// 结果命名为具名返回值，panic 时才能在 defer 里把错误回填给调用方。
	defer func() {
		if r := recover(); r != nil {
			url, err = "", fmt.Errorf("panic: %v", r)
			c.url, c.err = url, err
			log.Printf("[flight] %s panic: %v", pid, r)
		}
		flightMu.Lock()
		delete(flights, pid)
		flightMu.Unlock()
		close(c.done)
	}()

	url, err = fn()
	c.url, c.err = url, err
	return url, err
}

// ── 8. 并发解析 buildPlaylist ──

// probePlaylist 是"用前验证"的核心：拿一个候选地址真拉一次，再交给
// validatePlaylistBody 判定是否可播。缓存命中走这里。
func probePlaylist(playlistURL string) (string, bool, string) {
	res, err := doGet(clientFollow, playlistURL, []string{"User-Agent: " + miguUA})
	if err != nil {
		return "", false, "请求失败: " + err.Error()
	}
	return validatePlaylistBody(res.body, res.status, playlistURL)
}

// validatePlaylistBody 校验"已经拿到手"的清单正文，不再发请求：
//   - master 清单：挑最高码率变体，并实拉变体验证，返回变体地址
//   - 媒体清单：要求至少有一个分片，否则视为空清单（过期/被降级）
//
// 第三个返回值是失败原因（HTTP 码 + 响应体开头），排查上游翻脸时靠它定位，
// 不要退回成只有 bool 的写法。
func validatePlaylistBody(body string, status int, playlistURL string) (string, bool, string) {
	text, ok := m3u8Body(body)
	if !ok {
		head := truncate(strings.TrimSpace(strings.ReplaceAll(body, "\n", " ")), 120)
		return "", false, fmt.Sprintf("非 m3u8 (http=%d, body=%q)", status, head)
	}

	if strings.Contains(strings.ToUpper(text), "#EXT-X-STREAM-INF") {
		best := pickBestVariant(text, playlistURL)
		if best == "" {
			return "", false, "master 清单里挑不出变体"
		}
		sub, err := doGet(clientFollow, best, []string{"User-Agent: " + miguUA})
		if err != nil {
			return "", false, "变体请求失败: " + err.Error()
		}
		if _, ok := m3u8Body(sub.body); !ok {
			head := truncate(strings.TrimSpace(strings.ReplaceAll(sub.body, "\n", " ")), 120)
			return "", false, fmt.Sprintf("变体非 m3u8 (http=%d, body=%q)", sub.status, head)
		}
		return best, true, ""
	}

	// rewriteAbsolute 在此兼作结构校验：绝对化后若一个分片行都没有，说明清单是空的
	if n := countSegments(rewriteAbsolute(text, playlistURL)); n == 0 {
		return "", false, "空清单（0 个分片）"
	}
	return playlistURL, true, ""
}

// channelPlayableURL 是带状态记录的取址入口：外层计时并写入存活状态表，供后台展示。
func channelPlayableURL(id string, ch Channel) (string, error) {
	start := time.Now()
	u, err := resolveChannelPlayable(ch)
	recordState(id, ch, u, err, time.Since(start).Milliseconds())
	return u, err
}

// resolveChannelPlayable 是单台取址主流程：缓存 → 验证 → 单飞重解析。
func resolveChannelPlayable(ch Channel) (string, error) {
	start := time.Now()

	// ① 缓存命中：先真拉一次验证（TTL 只是验证间隔，不是信任有效期）
	if cached, ok := cacheGet(ch.PID); ok {
		playable, valid, reason := probePlaylist(cached)
		if valid {
			cachePut(ch.PID, playable) // 验证通过 → 重置验证间隔
			log.Printf("[cache] 命中验证通过 %s 耗时=%v", ch.Name, time.Since(start).Round(time.Millisecond))
			return playable, nil
		}
		log.Printf("[cache] 验证失败，失效自愈重解析 %s（%s）", ch.Name, reason)
	}

	// ② 未命中或已失效：singleflight 保证同 pid 只打一次上游
	return doFlight(ch.PID, func() (string, error) {
		final, body, err := miguResolveChain(ch.PID)
		if err != nil {
			return "", err
		}
		// 跟链终点已经拿到的正文直接复用，避免对同一地址二次请求（上游会回 400）
		var playable string
		var ok bool
		var reason string
		if body != "" {
			playable, ok, reason = validatePlaylistBody(body, http.StatusOK, final)
		} else {
			playable, ok, reason = probePlaylist(final)
		}
		if !ok {
			return "", fmt.Errorf("最终清单不可用（%s）: %s", reason, final)
		}
		cachePut(ch.PID, playable)
		log.Printf("[resolve] 解析成功 %s pid=%s 耗时=%v", ch.Name, ch.PID, time.Since(start).Round(time.Millisecond))
		return playable, nil
	})
}

// buildPlaylist 并发解析全部频道并拼装 m3u：
// 信号量限并发 12、WaitGroup 汇合、单频道失败不影响整体（记录后跳过）。
func buildPlaylist() (string, error) {
	start := time.Now()
	total := len(channelOrder)

	urls := make([]string, total)
	errs := make([]error, total)
	sem := make(chan struct{}, maxConcurrency)
	var wg sync.WaitGroup

	for i, id := range channelOrder {
		ch := channels[id]
		wg.Add(1)
		go func(idx int, id string, ch Channel) {
			defer wg.Done()
			// 单频道 panic 必须被吸收，否则整个 /list 直接 500
			defer func() {
				if r := recover(); r != nil {
					errs[idx] = fmt.Errorf("panic: %v", r)
					log.Printf("[resolve] %s panic: %v", ch.Name, r)
				}
			}()

			sem <- struct{}{}        // 获取令牌，超出 12 路则排队
			defer func() { <-sem }() // 归还令牌

			u, err := channelPlayableURL(id, ch)
			if err != nil {
				errs[idx] = err
				log.Printf("[resolve] 失败 %s pid=%s: %v", ch.Name, ch.PID, err)
				return
			}
			urls[idx] = u
		}(i, id, ch)
	}
	wg.Wait()

	var b strings.Builder
	b.Grow(total*96 + 16)
	b.WriteString("#EXTM3U\n")

	okCount := 0
	for i, id := range channelOrder {
		if errs[i] != nil || urls[i] == "" {
			continue
		}
		ch := channels[id]
		b.WriteString(`#EXTINF:-1 tvg-id="` + ch.Name + `" group-title="` + ch.Group + `",` + ch.Name + "\n")
		b.WriteString(urls[i])
		b.WriteByte('\n')
		okCount++
	}

	if okCount == 0 {
		return "", fmt.Errorf("全部 %d 个频道解析失败", total)
	}
	log.Printf("[playlist] 构建完成 成功=%d 失败=%d 总耗时=%v",
		okCount, total-okCount, time.Since(start).Round(time.Millisecond))
	return b.String(), nil
}

// truncate 用于日志展示长 URL，避免刷屏。
func truncate(s string, max int) string {
	if len(s) <= max {
		return s
	}
	return s[:max] + "..."
}

// ── 9. HTTP handler + main ──

// tokenOK 校验门禁：?token= / X-Migu-Token / Authorization: Bearer 三种入口，
// 使用常量时间比较，避免时序侧信道。
func tokenOK(r *http.Request) bool {
	if accessToken == "" {
		return false
	}
	cands := []string{r.URL.Query().Get("token"), r.Header.Get("X-Migu-Token")}
	if auth := r.Header.Get("Authorization"); len(auth) > 7 && strings.EqualFold(auth[:7], "bearer ") {
		cands = append(cands, strings.TrimSpace(auth[7:]))
	}
	for _, c := range cands {
		if c == "" {
			continue
		}
		if subtle.ConstantTimeCompare([]byte(c), []byte(accessToken)) == 1 {
			return true
		}
	}
	return false
}

// writeText 统一纯文本错误输出（错误响应一律带简要原因，便于端侧排障）。
func writeText(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	io.WriteString(w, msg)
}

// writePlaylist 输出 m3u：MIME + 禁缓存 + 允许跨域（端侧播放器多为跨域拉取）。
func writePlaylist(w http.ResponseWriter, r *http.Request, body string) {
	w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Access-Control-Allow-Origin", "*")
	w.Header().Set("Content-Length", strconv.Itoa(len(body)))
	if r.Method == http.MethodHead {
		return
	}
	io.WriteString(w, body)
}

// handleList 是唯一业务入口：
//
//	GET /list?token=xxx            → 84 台完整清单
//	GET /list?token=xxx&id=5       → 单台清单（便于逐个排障）
func handleList(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		writeText(w, http.StatusMethodNotAllowed, "405 Method Not Allowed")
		return
	}
	if !tokenOK(r) {
		writeText(w, http.StatusForbidden, "403 Forbidden - token 不匹配")
		return
	}

	// 单频道模式：id 不在表内返回 404
	if id := strings.TrimSpace(r.URL.Query().Get("id")); id != "" {
		ch, ok := channels[id]
		if !ok {
			writeText(w, http.StatusNotFound, "404 - 频道不存在，可用 ID: 1-"+strconv.Itoa(len(channels)))
			return
		}
		u, err := channelPlayableURL(id, ch)
		if err != nil {
			log.Printf("[http] 单台解析失败 id=%s %s: %v", id, ch.Name, err)
			writeText(w, http.StatusBadGateway, "502 Bad Gateway - upstream "+err.Error())
			return
		}
		body := "#EXTM3U\n" +
			`#EXTINF:-1 tvg-id="` + ch.Name + `" group-title="` + ch.Group + `",` + ch.Name + "\n" +
			u + "\n"
		writePlaylist(w, r, body)
		return
	}

	body, err := buildPlaylist()
	if err != nil {
		log.Printf("[http] /list 失败: %v", err)
		writeText(w, http.StatusBadGateway, "502 Bad Gateway - upstream "+err.Error())
		return
	}
	writePlaylist(w, r, body)
}

// handleHealthz 供探活/容器编排使用，不触发任何上游请求。
func handleHealthz(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusOK)
	io.WriteString(w, "ok")
}

// refreshLoop 后台预热：每小时把所有频道走一遍「验证 + 按需重解析」，
// 让端侧请求永远命中热缓存，避免播放器 6s 级轮询时踩到冷启动。
func refreshLoop() {
	ticker := time.NewTicker(refreshInterval)
	defer ticker.Stop()
	for range ticker.C {
		start := time.Now()
		if _, err := buildPlaylist(); err != nil {
			log.Printf("[refresh] 后台刷新失败: %v", err)
			continue
		}
		log.Printf("[refresh] 后台刷新完成 耗时=%v", time.Since(start).Round(time.Millisecond))
	}
}

// Serve 启动独立 HTTP 服务（CLI 入口调用；Android 内嵌时不使用）。
func Serve() {
	mux := http.NewServeMux()
	// on-demand 分支：/list 出按需清单（零上游请求），/play 才是真正解析入口
	mux.HandleFunc("/list", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			w.Header().Set("Allow", "GET, HEAD")
			writeText(w, http.StatusMethodNotAllowed, "405 Method Not Allowed")
			return
		}
		if !tokenOK(r) {
			writeText(w, http.StatusForbidden, "403 Forbidden - token 不匹配")
			return
		}
		writePlaylist(w, r, BuildOnDemandListWithHost(r))
	})
	mux.HandleFunc("/play", handleOnDemandPlay)
	mux.HandleFunc("/healthz", handleHealthz)

	if accessToken == placeholderToken {
		log.Printf("[warn] 未设置 MIGU_TOKEN，使用占位 token，请以 ?token=%s 访问", placeholderToken)
	}
	log.Printf("[boot] migu-lnss 启动 addr=%s 频道=%d 并发=%d 验证间隔=%ds 后台刷新=%v",
		listenAddr, len(channels), maxConcurrency, cacheTTL, refreshOn)

	if refreshOn {
		go refreshLoop()
	}

	srv := &http.Server{
		Addr:              listenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       20 * time.Second,
		// 首次 /list 需并发解析 84 台，最坏 7 批 × 15s，写超时留足余量
		WriteTimeout: 180 * time.Second,
		IdleTimeout:  90 * time.Second,
	}
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatalf("[fatal] 监听 %s 失败: %v", listenAddr, err)
	}
}

// ── 10. Android 绑定（gomobile）──
//
// 这三个函数是 gomobile bind 的绑定面：Android 侧导入 AAR 后由
// `com.tivimatelite.migu.Migu` 静态方法调用，解析全程在 app 进程内完成，
// 不再需要外部服务、不再有 IP 地址要配，换机/换网天然零配置。
//
// 注意：绑定面只暴露 string/int/error，避免 gomobile 生成不必要的中介类。

// BuildPlaylist 解析全部频道并返回 m3u 文本。
// 内部带 900s 缓存与单飞，热态约 1~2s、冷态数秒；调用方应在后台线程执行。
func BuildPlaylist() (string, error) { return buildPlaylist() }

// ResolveOne 解析单个频道 ID（"1"~"84"），返回可直连播放的地址，供端侧单台排障。
func ResolveOne(id string) (string, error) {
	ch, ok := channels[id]
	if !ok {
		return "", fmt.Errorf("频道不存在: %s", id)
	}
	return channelPlayableURL(id, ch)
}

// ChannelCount 返回频道表规模（当前 84），供端侧自检与日志。
func ChannelCount() int { return len(channels) }

// SetToken 覆盖门禁 token；内嵌模式不走 HTTP 门禁，仅为与独立服务保持一致。
func SetToken(t string) {
	if v := strings.TrimSpace(t); v != "" {
		accessToken = v
	}
}

// ── 11. 存活状态与日志快照（供 Android 后台展示）──
//
// 这一分区只为"看得见"服务：Web 后台要能回答两个问题——
//   1. 每台频道当前是死是活、什么时候检查的、失败原因是什么；
//   2. 内嵌内核最近打了什么日志。
// 两者都只占内存、不上报，进程退出即清空。

// channelState 是单台频道的最近一次解析结果。
type channelState struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Group     string `json:"group"`
	PID       string `json:"pid"`
	OK        bool   `json:"ok"`
	Reason    string `json:"reason"`
	Ms        int64  `json:"ms"`
	CheckedAt int64  `json:"checkedAt"` // Unix 秒
}

var (
	stateMu       sync.Mutex
	channelStates = make(map[string]channelState, 96)
)

// recordState 记录单台解析结果，供状态接口读取。
func recordState(id string, ch Channel, url string, err error, ms int64) {
	st := channelState{
		ID:        id,
		Name:      ch.Name,
		Group:     ch.Group,
		PID:       ch.PID,
		OK:        err == nil && url != "",
		Ms:        ms,
		CheckedAt: time.Now().Unix(),
	}
	if err != nil {
		st.Reason = truncate(err.Error(), 160)
	}
	stateMu.Lock()
	channelStates[id] = st
	stateMu.Unlock()
}

// StatusJSON 返回全部频道最近一次解析结果的 JSON 数组（按 ID 数值序，未解析过的置空状态）。
func StatusJSON() string {
	stateMu.Lock()
	list := make([]channelState, 0, len(channelOrder))
	for _, id := range channelOrder {
		if st, ok := channelStates[id]; ok {
			list = append(list, st)
			continue
		}
		ch := channels[id]
		list = append(list, channelState{ID: id, Name: ch.Name, Group: ch.Group, PID: ch.PID})
	}
	stateMu.Unlock()

	out, err := json.Marshal(list)
	if err != nil {
		return "[]"
	}
	return string(out)
}

// logRing 是日志环形缓冲：只保留最近 max 行，供 Web 后台回看。
type logRing struct {
	mu    sync.Mutex
	lines []string
	rest  []byte
	max   int
}

func newLogRing(max int) *logRing {
	return &logRing{max: max, lines: make([]string, 0, max)}
}

func (r *logRing) Write(p []byte) (int, error) {
	r.mu.Lock()
	defer r.mu.Unlock()

	r.rest = append(r.rest, p...)
	for {
		i := bytes.IndexByte(r.rest, '\n')
		if i < 0 {
			break
		}
		line := strings.TrimRight(string(r.rest[:i]), "\r")
		r.lines = append(r.lines, line)
		r.rest = r.rest[i+1:]
	}
	if len(r.lines) > r.max {
		r.lines = r.lines[len(r.lines)-r.max:]
	}
	return len(p), nil
}

// tail 返回最近 n 行；n <= 0 表示全部。
func (r *logRing) tail(n int) string {
	r.mu.Lock()
	defer r.mu.Unlock()
	if n <= 0 || n > len(r.lines) {
		n = len(r.lines)
	}
	if n == 0 {
		return ""
	}
	return strings.Join(r.lines[len(r.lines)-n:], "\n")
}

var logRingBuf = newLogRing(600)

// LogText 返回内嵌内核最近 maxLines 行日志（<=0 取全部），供 Web 后台展示。
func LogText(maxLines int) string { return logRingBuf.tail(maxLines) }

// ── 12. 纯按需清单（on-demand 分支）──
//
// 与 migu 分支的根本区别：
//   旧：GET /list 时并发解析 84 台（4.3s），清单里直接给最终 CDN 地址；
//   新：GET /list 只拼清单（毫秒级），每行 channel URL 指向本机 /play?id=N；
//       播放器真正请求该行时才解析，命中 15 分钟缓存直接 302 到 CDN。
//
// 这样把上游请求从"每台设备启动 84 次"降到"用户实际点了几台就几次"，
// 大幅降低风控触发概率；代价是首次点台多一次解析（实测 0.3~1s）。

// BuildPlaylistOnDemand 生成按需清单。baseURL 由调用方给（内嵌模式为本机后台地址），
// 空值回退到 127.0.0.1:5221。
func BuildPlaylistOnDemand(baseURL string) (string, error) {
	base := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if base == "" {
		base = "http://127.0.0.1:5221"
	}
	var b strings.Builder
	b.WriteString("#EXTM3U\n")
	b.WriteString("#EXTINF:-1 tvg-id=\"MiguTV\" group-title=\"按需\",MiguTV 按需\n")
	b.WriteString(base + "/play\n")
	for _, id := range channelOrder {
		ch := channels[id]
		b.WriteString(`#EXTINF:-1 tvg-id="` + ch.Name + `" group-title="` + ch.Group + `",` + ch.Name + "\n")
		b.WriteString(base + "/play?id=" + id + "\n")
	}
	return b.String(), nil
}

// ResolveOnDemand 按需解析单台：TTL 内直接复用缓存，超期才真打上游。
// 结果写进存活状态表，后台红/绿点即用户实际点过的台。
func ResolveOnDemand(id string) (string, error) {
	ch, ok := channels[id]
	if !ok {
		return "", fmt.Errorf("频道不存在: %s", id)
	}
	start := time.Now()
	u, err := resolveOnDemand(ch)
	recordState(id, ch, u, err, time.Since(start).Milliseconds())
	return u, err
}

func resolveOnDemand(ch Channel) (string, error) {
	// ① 纯 TTL 信任：15 分钟内不再验证，直接给缓存地址
	if cached, ok := cacheGet(ch.PID); ok {
		return cached, nil
	}
	// ② 未命中：singleflight 收敛，解析 + 验证后写缓存
	return doFlight(ch.PID, func() (string, error) {
		final, body, err := miguResolveChain(ch.PID)
		if err != nil {
			return "", err
		}
		var (
			playable string
			ok       bool
			reason   string
		)
		if body != "" {
			playable, ok, reason = validatePlaylistBody(body, http.StatusOK, final)
		} else {
			playable, ok, reason = probePlaylist(final)
		}
		if !ok {
			return "", fmt.Errorf("最终清单不可用（%s）: %s", reason, final)
		}
		cachePut(ch.PID, playable)
		return playable, nil
	})
}

// handleOnDemandPlay 是独立服务形态下的 /play 端点：解析后 302 到真实 CDN。
// 内嵌形态下由 Kotlin 的 LocalAdminServer 提供同名路由，逻辑一致。
func handleOnDemandPlay(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		writeText(w, http.StatusMethodNotAllowed, "405 Method Not Allowed")
		return
	}
	if !tokenOK(r) {
		writeText(w, http.StatusForbidden, "403 Forbidden - token 不匹配")
		return
	}
	id := strings.TrimSpace(r.URL.Query().Get("id"))
	if id == "" {
		writeText(w, http.StatusBadRequest, "400 - 缺少 id 参数（1~84）")
		return
	}
	start := time.Now()
	u, err := ResolveOnDemand(id)
	if err != nil {
		log.Printf("[http] /play?id=%s 失败: %v", id, err)
		writeText(w, http.StatusBadGateway, "502 Bad Gateway - "+err.Error())
		return
	}
	w.Header().Set("Location", u)
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Migu-Resolve-Ms", strconv.FormatInt(time.Since(start).Milliseconds(), 10))
	w.WriteHeader(http.StatusFound)
}

// BuildOnDemandListWithHost 供独立服务 /list 使用：用请求的 Host 拼 /play 地址。
func BuildOnDemandListWithHost(r *http.Request) string {
	scheme := "http"
	if r.TLS != nil {
		scheme = "https"
	}
	body, _ := BuildPlaylistOnDemand(scheme + "://" + r.Host)
	return body
}
