package app.onritsu.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.coroutines.resume

private const val SERVICE = "_onritsu._tcp"
private const val SEARCH_MS = 5_000L
private val PRIVATE = Regex("""(10|127|192\.168|172\.(1[6-9]|2\d|3[01])|169\.254|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7]))\.[\d.]+""")

data class FoundServer(val id: String, val name: String, val url: String)

/**
 * The host the app connects to for [url]. Null when there is none, or when a name comes before it:
 * "http://192.168.1.5:6674@example.com" looks like the own network and leads to example.com.
 */
fun hostOf(url: String): String? =
    url.trim().toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.host

/** Whether [url] leads to a machine of the own network or VPN. */
fun isPrivateAddress(url: String): Boolean = hostOf(url)?.let { PRIVATE.matches(it) } == true

/** The servers that announce themselves in the network, looked for as long as this is collected. */
fun nearbyServers(context: Context): Flow<List<FoundServer>> = callbackFlow {
    val nsd = context.getSystemService(NsdManager::class.java)
    val found = LinkedHashMap<String, FoundServer>()
    // Older versions of Android look up one at a time.
    val open = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) {
            open.trySend(info)
        }

        override fun onServiceLost(info: NsdServiceInfo) {
            launch {
                if (found.remove(info.serviceName) != null) send(found.values.toList())
            }
        }

        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, code: Int) {
            close()
        }

        override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
    }
    launch {
        for (info in open) {
            val server = nsd.lookUp(info) ?: continue
            found[info.serviceName] = server
            send(found.values.toList())
        }
    }
    nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
    awaitClose { nsd.stopServiceDiscovery(listener) }
}

@Suppress("DEPRECATION") // The new way needs Android 14.
private suspend fun NsdManager.lookUp(info: NsdServiceInfo): FoundServer? = withTimeoutOrNull(SEARCH_MS) {
    suspendCancellableCoroutine { waiting ->
        resolveService(info, object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) {
                if (waiting.isActive) waiting.resume(foundServer(info.serviceName, info.attributes))
            }

            override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                if (waiting.isActive) waiting.resume(null)
            }
        })
    }
}

internal fun foundServer(name: String, texts: Map<String, ByteArray?>): FoundServer? {
    val id = texts["id"]?.decodeToString()
    val url = texts["url"]?.decodeToString()?.trimEnd('/')
    if (id.isNullOrEmpty() || url == null || !Regex("""https?://[^/\\?#@\s]+""").matches(url) || hostOf(url) == null) return null
    return FoundServer(id, name, url)
}

/** The new address of a server in the own network, which changes when the router gives out another one. */
suspend fun findServer(context: Context, id: String): String? {
    val networks = context.getSystemService(ConnectivityManager::class.java)
    val network = networks.getNetworkCapabilities(networks.activeNetwork) ?: return null
    if (!network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return null
    return withTimeoutOrNull(SEARCH_MS) {
        nearbyServers(context).mapNotNull { servers -> servers.find { it.id == id }?.url }.firstOrNull()
    }
}
