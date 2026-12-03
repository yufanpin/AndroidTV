package com.tivimatelite.util

import java.net.HttpURLConnection
import java.net.URL

object HttpFetcher {
    private const val CONNECT_TIMEOUT_MS = 3500

    /** 外部源默认读超时；本地后台源会显式传入更长的值（解析在服务端现场跑）。 */
    const val READ_TIMEOUT_MS = 7000

    fun openConnection(url: String, readTimeoutMs: Int = READ_TIMEOUT_MS): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            useCaches = false
        }
    }
}
