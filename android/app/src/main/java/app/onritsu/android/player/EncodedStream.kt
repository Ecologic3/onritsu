package app.onritsu.android.player

import android.net.Uri
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Streams the server encodes on the fly. While one is still being written it cannot seek. */
internal object EncodedStream {
    fun matches(uri: Uri?): Boolean =
        uri != null && (uri.scheme == "http" || uri.scheme == "https") &&
            uri.getQueryParameter("quality") != null && uri.fragment == null

    /**
     * The address to load once the server has the whole file. The player makes a new source only
     * for a new address. The fragment is never sent, and tells that waiting again is of no use.
     */
    fun whole(uri: Uri): Uri = uri.buildUpon().fragment("whole").build()

    /**
     * Asks for the first byte. The server can only answer such a range once the whole file is
     * there, so this waits for the encoder. False when that failed.
     */
    suspend fun awaitWholeFile(client: OkHttpClient, uri: Uri): Boolean {
        val request = Request.Builder().url(uri.toString()).header("Range", "bytes=0-0").build()
        val call = client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build().newCall(request)
        return suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) = waiting.resume(false)

                    override fun onResponse(call: Call, response: Response) =
                        waiting.resume(response.use { it.code == 206 })
                },
            )
        }
    }
}
