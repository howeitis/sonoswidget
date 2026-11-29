package com.sycamorecreek.sonoswidget.sonos

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Executes an OkHttp [Call] cooperatively with coroutine cancellation.
 * Unlike blocking [Call.execute], cancelling the enclosing coroutine (e.g. via
 * `withTimeoutOrNull` or discovery race loss) immediately cancels the HTTP call
 * and releases the underlying socket.
 */
internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) {
                cont.resume(response)
            } else {
                response.close()
            }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) {
                cont.resumeWithException(e)
            }
        }
    })
}
