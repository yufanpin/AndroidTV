package com.tivimatelite.data

import android.util.Log
import com.tivimatelite.BuildConfig
import com.tivimatelite.model.Channel
import com.tivimatelite.parser.M3U8Parser
import com.tivimatelite.util.HttpFetcher
import com.tivimatelite.web.AppLogStore
import com.tivimatelite.web.LocalAdminServerManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

object RemotePlaylistRepository {
    private const val TAG = "RemotePlaylistRepo"

    @Volatile
    private var lastProbeInfo = PlaylistProbeInfo(localIp = null)

    suspend fun loadChannels(): RemotePlaylistResult? = withContext(Dispatchers.IO) {
        val urls = buildCandidateUrls()
        if (urls.isEmpty()) {
            updateProbeInfo()
            return@withContext null
        }

        for (url in urls) {
            val loaded = loadFromUrl(url)
            if (loaded != null && loaded.channels.isNotEmpty()) {
                updateProbeInfo()
                val active = loaded.activeSourceLabel ?: url
                AppLogStore.i(TAG, "Remote playlist loaded from $active")
                return@withContext RemotePlaylistResult(
                    activeSourceLabel = active,
                    channels = loaded.channels
                )
            }
        }

        updateProbeInfo()
        null
    }

    fun getLastProbeInfo(): PlaylistProbeInfo = lastProbeInfo

    private fun buildCandidateUrls(): List<String> {
        val result = LinkedHashSet<String>(4)
        val configured = BuildConfig.PLAYLIST_URL.trim()

        if (configured.isNotEmpty()) {
            result.add(configured)
        }

        result.addAll(LocalAdminServerManager.getPlaylistUrlCandidates())
        return result.toList()
    }

    /** 诊断浮层只用到本机 IP；候选源与选中源的历史没有消费方，故不再保存。 */
    private fun updateProbeInfo() {
        lastProbeInfo = PlaylistProbeInfo(localIp = resolveLocalIpv4Address())
    }

    private suspend fun loadFromUrl(url: String): LoadedRemotePlaylist? = withContext(Dispatchers.IO) {
        runCatching {
            val connection = HttpFetcher.openConnection(url)
            val activeSourceLabel = connection.getHeaderField("X-Playlist-Active")

            connection.inputStream.use { input ->
                val channels = ArrayList<Channel>(512)
                M3U8Parser.parse(input).collect { channel ->
                    channels.add(channel)
                }
                LoadedRemotePlaylist(channels, activeSourceLabel)
            }
        }.onFailure {
            Log.w(TAG, "Remote playlist load failed for $url", it)
            AppLogStore.w(TAG, "Remote playlist load failed for $url", it)
        }.getOrNull()
    }

    private fun resolveLocalIpv4Address(): String? {
        return runCatching {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            interfaces
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { Collections.list(it.inetAddresses).asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrElse {
            if (it !is SocketException) Log.w(TAG, "resolveLocalIpv4Address failed", it)
            null
        }
    }

    data class RemotePlaylistResult(
        val activeSourceLabel: String,
        val channels: List<Channel>
    )

    private data class LoadedRemotePlaylist(
        val channels: List<Channel>,
        val activeSourceLabel: String?
    )

    data class PlaylistProbeInfo(val localIp: String?)
}
