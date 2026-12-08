// ---------------------------------------------------------------------------
// FSPlayer 内核 AAR 的就位逻辑
//
// 内核源码以 git submodule 形式放在 `app/fsplayer-kernel`（yufanpin/fsplayer），
// 云端 CI 直接从这份源码编译出 AAR——内核源码与 App 源码同仓，更新内核只需
// 推进 submodule 指针，云端编译产出的 APK 即为那份源码的内核，不受上游
// Release 发布节奏限制。
//
// 本脚本负责「确保 app/libs/fsplayer.aar 存在」：
//   1. AAR 已就位（CI 从 build-kernel job 下载、或本地手工编译拷贝而来）
//      → 直接使用，不联网。
//   2. AAR 缺失 → 回退到 GitHub Releases 下载上游最新正式版，
//      保证任何人 clone 下来都能直接构建，不被 submodule 编译环境卡住。
//
// 版本控制：
//   - 默认：优先用本地已编译的内核；缺失时自动取 GitHub Releases 最新正式版。
//   - 锁定：gradle.properties 里设 fsplayer.version=<tag> 固定下载版本。
//   - 仓库源：默认 debugly/fsplayer（上游），可用 fsplayer.repo 覆盖为
//     自己的 fork（如 yufanpin/fsplayer）。
// ---------------------------------------------------------------------------

import java.net.HttpURLConnection
import java.net.URI

/** GitHub API 宿主（可用环境变量覆盖，便于内网镜像或测试）。 */
val githubApiHost: String = (findProperty("fsplayer.githubApiHost") as String?) ?: "https://api.github.com"

/** 内核仓库，默认上游 debugly/fsplayer。 */
val fsplayerRepo: String = (findProperty("fsplayer.repo") as String?) ?: "debugly/fsplayer"

/** 锁定版本；为空则自动跟随最新正式版。 */
val fsplayerPinnedVersion: String = (findProperty("fsplayer.version") as String?)?.trim().orEmpty()

/** 允许预发布版（默认否，只要正式版）。 */
val fsplayerAllowPrerelease: Boolean =
    (findProperty("fsplayer.allowPrerelease") as String?)?.toBoolean() ?: false

/** AAR 落地目录。 */
val fsplayerLibsDir: File = layout.projectDirectory.dir("libs").asFile

/** 记录实际使用的版本，便于排查"这次编译到底用了哪个内核"。 */
val fsplayerVersionMarker: File = File(fsplayerLibsDir, "fsplayer-version.txt")

/** 内核 AAR 本体。 */
val fsplayerAar: File = File(fsplayerLibsDir, "fsplayer.aar")

/**
 * 解析最终要用的内核版本（仅在需要下载时使用）。
 *
 * 顺序：
 *   1. gradle.properties 里锁定的版本（最高优先级，便于复现与排查）。
 *   2. GitHub Releases 的最新正式版。
 *   3. 网络不可用且本地已有 AAR 时，回退到本地记录版本（离线兜底）。
 */
fun resolveFsplayerVersion(): String {
    if (fsplayerPinnedVersion.isNotEmpty()) return fsplayerPinnedVersion

    val localFallback = if (fsplayerVersionMarker.isFile) {
        fsplayerVersionMarker.readText().trim()
    } else {
        ""
    }

    return try {
        resolveLatestTag()
    } catch (t: Throwable) {
        if (localFallback.isNotEmpty() && fsplayerAar.isFile) {
            logger.lifecycle(
                "[fsplayer] 解析最新版本失败（${t.message}），回退到本地已有内核 $localFallback"
            )
            localFallback
        } else {
            throw GradleException(
                "[fsplayer] 无法解析 FSPlayer 最新版本：${t.message}\n" +
                    "可临时锁定版本绕过：-Pfsplayer.version=<tag>（例如 1.1.4）",
                t
            )
        }
    }
}

/**
 * 解析上游最新正式版 tag。
 *
 * 主路径用 `releases/latest` 的 302 重定向：`/releases/latest` 会重定向到
 * `/releases/tag/<最新正式版>`，从 Location 头取 tag 即可。
 * **这条路径不消耗 GitHub API 配额**——匿名 API 只有 60 次/小时，CI 共享出口 IP
 * 极易被限流（实测本地已触发 403 rate limit）。
 *
 * 备路径走 API 列表（带 GITHUB_TOKEN 时额度 5000/小时），用于需要 prerelease
 * 或 latest 重定向不可用时。
 */
fun resolveLatestTag(): String {
    if (fsplayerAllowPrerelease) {
        // 预发布版无法用 latest 重定向定位，只能查 API 列表。
        val releases = fetchReleases()
        return releases.firstOrNull { it.isPrerelease }?.tag
            ?: releases.firstOrNull()?.tag
            ?: throw GradleException("在 $fsplayerRepo 未找到任何 Release")
    }

    try {
        return fetchLatestTagByRedirect()
    } catch (t: Throwable) {
        logger.lifecycle("[fsplayer] latest 重定向解析失败（${t.message}），改用 API 查询")
        val releases = fetchReleases()
        return releases.firstOrNull { !it.isPrerelease }?.tag
            ?: throw GradleException("在 $fsplayerRepo 未找到正式版 Release")
    }
}

/** 通过 `releases/latest` 的 302 重定向取最新正式版 tag（不消耗 API 配额）。 */
fun fetchLatestTagByRedirect(): String {
    val url = URI("https://github.com/$fsplayerRepo/releases/latest").toURL()
    val conn = url.openConnection() as HttpURLConnection
    // 不自动跟随重定向：手动读 Location 头，避免被中间页干扰。
    conn.instanceFollowRedirects = false
    conn.setRequestProperty("User-Agent", "TiviMateLite-fsplayer-resolver")
    conn.connectTimeout = 15_000
    conn.readTimeout = 15_000
    try {
        val status = conn.responseCode
        if (status !in 300..399) {
            throw GradleException("期望 3xx 重定向，实际 HTTP $status")
        }
        val location = conn.getHeaderField("Location")
            ?: throw GradleException("重定向响应缺少 Location 头")
        val tag = location.substringAfterLast('/').substringBefore('?')
        if (tag.isEmpty()) throw GradleException("无法从 Location 解析 tag：$location")
        return tag
    } finally {
        conn.disconnect()
    }
}

data class ReleaseInfo(val tag: String, val isPrerelease: Boolean, val assets: List<String>)

/** 调 GitHub API 拉取 Releases 列表。 */
fun fetchReleases(): List<ReleaseInfo> {
    val url = URI("$githubApiHost/repos/$fsplayerRepo/releases?per_page=30").toURL()
    val conn = url.openConnection() as HttpURLConnection
    conn.setRequestProperty("Accept", "application/vnd.github+json")
    conn.setRequestProperty("User-Agent", "TiviMateLite-fsplayer-resolver")
    // CI 上可用 GITHUB_TOKEN 提升速率限制；本地无 token 也能匿名访问（60 次/小时）。
    System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }?.let {
        conn.setRequestProperty("Authorization", "Bearer $it")
    }
    conn.connectTimeout = 15_000
    conn.readTimeout = 15_000

    try {
        if (conn.responseCode !in 200..299) {
            throw GradleException("GitHub API 返回 HTTP ${conn.responseCode}")
        }
        val body = conn.inputStream.bufferedReader().readText()
        return parseReleases(body)
    } finally {
        conn.disconnect()
    }
}

/**
 * 极简 JSON 解析：只取 releases 数组里的 tag_name / prerelease / assets[].name。
 *
 * 不引入 JSON 库依赖：解析目标固定、字段简单，正则足够且避免为一个脚本
 * 往构建里塞额外依赖（构建速度与供应链面都要顾）。
 */
fun parseReleases(json: String): List<ReleaseInfo> {
    val result = mutableListOf<ReleaseInfo>()
    // 切出每个 release 对象（顶层对象里的 "assets" 子对象也要排除干扰）。
    val objectChunks = splitTopLevelObjects(json)
    for (chunk in objectChunks) {
        val tag = extractString(chunk, "tag_name") ?: continue
        val prerelease = Regex("\"prerelease\"\\s*:\\s*true").containsMatchIn(chunk)
        val assets = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").findAll(chunk)
            .map { it.groupValues[1] }
            .filter { it.endsWith(".aar") }
            .toList()
        result += ReleaseInfo(tag, prerelease, assets)
    }
    return result
}

/** 把 JSON 顶层数组拆成各个对象片段（考虑字符串内的花括号与转义引号）。 */
fun splitTopLevelObjects(json: String): List<String> {
    val start = json.indexOf('[')
    if (start < 0) return emptyList()
    val chunks = mutableListOf<String>()
    var depth = 0
    var inString = false
    var escaped = false
    var chunkStart = -1
    for (i in start until json.length) {
        val c = json[i]
        when {
            escaped -> escaped = false
            c == '\\' && inString -> escaped = true
            c == '"' -> inString = !inString
            inString -> Unit
            c == '{' -> {
                if (depth == 0) chunkStart = i
                depth++
            }
            c == '}' -> {
                depth--
                if (depth == 0 && chunkStart >= 0) {
                    chunks += json.substring(chunkStart, i + 1)
                    chunkStart = -1
                }
            }
        }
    }
    return chunks
}

/** 取出 "key": "value" 形式里的 value。 */
fun extractString(json: String, key: String): String? {
    val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"([^\"]*)\"").find(json) ?: return null
    return m.groupValues[1]
}

/**
 * 下载指定 tag 的 AAR 到本地，返回落地文件。
 *
 * 下载走 `releases/download/<tag>/<asset>` 直链而非 API 资产端点：
 * 后者需要 `Accept: application/octet-stream` 且在 CI 共享 IP 下容易被限流返回 403，
 * 直链稳定且不消耗 API 配额（实测直链 302 → CDN 正常下载）。
 *
 * 资产名优先按上游约定推导（`fsplayer-<tag>.aar`，上游历来如此命名），
 * 推导出的 URL 若 404，再查 API 列表拿真实资产名重试——这样在 API 被限流时
 * 依然能完成下载。
 */
fun downloadFsplayerAar(version: String): File {
    val candidates = buildList {
        // 首选：上游约定命名
        add("fsplayer-$version.aar")
        // 兜底：查 API 拿真实资产名（需要 API 配额，可能失败）
        runCatching {
            fetchReleases().firstOrNull { it.tag == version }
                ?.assets?.firstOrNull { it.endsWith(".aar") }
        }.getOrNull()?.let { add(it) }
    }.distinct()

    var lastError: Throwable? = null
    for (assetName in candidates) {
        try {
            return downloadAarFrom(version, assetName)
        } catch (t: Throwable) {
            lastError = t
            logger.lifecycle("[fsplayer] 资产名 $assetName 下载失败（${t.message}），尝试下一个候选")
        }
    }
    throw GradleException(
        "[fsplayer] 下载 $version 的 AAR 失败（尝试过：${candidates.joinToString()}）：${lastError?.message}",
        lastError
    )
}

/** 按给定资产名下载 AAR 到 app/libs/fsplayer.aar。 */
fun downloadAarFrom(version: String, assetName: String): File {
    val downloadUrl = URI(
        "https://github.com/$fsplayerRepo/releases/download/$version/$assetName"
    ).toURL()

    fsplayerLibsDir.mkdirs()
    val target = File(fsplayerLibsDir, "fsplayer.aar")
    val tmp = File(fsplayerLibsDir, "fsplayer.aar.tmp")

    logger.lifecycle("[fsplayer] 下载内核 $version ($assetName) ...")
    val conn = downloadUrl.openConnection() as HttpURLConnection
    conn.setRequestProperty("User-Agent", "TiviMateLite-fsplayer-resolver")
    conn.instanceFollowRedirects = true
    conn.connectTimeout = 30_000
    conn.readTimeout = 120_000

    try {
        if (conn.responseCode !in 200..299) {
            throw GradleException("下载 AAR 失败：HTTP ${conn.responseCode}")
        }
        conn.inputStream.use { input ->
            tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        }
        if (tmp.length() < 1_000_000L) {
            throw GradleException("下载的 AAR 体积异常（${tmp.length()} 字节），疑似下载失败")
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    } finally {
        conn.disconnect()
        if (tmp.exists()) tmp.delete()
    }

    fsplayerVersionMarker.writeText("$version\n")
    logger.lifecycle("[fsplayer] 内核就绪：$version -> ${target.name} (${target.length() / 1024 / 1024} MB)")
    return target
}

// ---------------------------------------------------------------------------
// 确保 app/libs/fsplayer.aar 就位
//
// 主路径：AAR 已由 CI 的 build-kernel job（从 submodule 源码编译）或本地
// 手工编译拷贝而来 → 直接使用，不联网、不校验上游版本。
// 兜底：AAR 缺失（如只 clone 未编译内核） → 下载 GitHub Releases 最新正式版。
// ---------------------------------------------------------------------------
if (fsplayerAar.isFile) {
    val marker = if (fsplayerVersionMarker.isFile) {
        fsplayerVersionMarker.readText().trim()
    } else {
        "unknown"
    }
    logger.lifecycle(
        "[fsplayer] 使用已就位的内核 AAR（$marker, ${fsplayerAar.length() / 1024 / 1024} MB）"
    )
} else {
    val resolvedFsplayerVersion: String = resolveFsplayerVersion()
    logger.lifecycle("[fsplayer] 未找到已编译内核，改为下载上游正式版 $resolvedFsplayerVersion")
    downloadFsplayerAar(resolvedFsplayerVersion)
}

// ---------------------------------------------------------------------------
// Gradle 任务：显式刷新到上游最新内核（下载路径专用）
// ---------------------------------------------------------------------------
tasks.register("updateFsplayer") {
    group = "build"
    description = "下载 FSPlayer 上游最新 Release 的 AAR（覆盖本地已编译内核）"
    doLast {
        val latest = try {
            resolveLatestTag()
        } catch (t: Throwable) {
            throw GradleException("[fsplayer] 获取最新版本失败：${t.message}", t)
        }
        downloadFsplayerAar(latest)
        logger.lifecycle("[fsplayer] 已更新到最新内核：$latest")
    }
}
