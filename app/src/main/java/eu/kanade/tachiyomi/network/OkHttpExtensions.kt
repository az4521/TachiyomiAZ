package eu.kanade.tachiyomi.network

import exh.util.withRootCause
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import rx.Producer
import rx.Subscription
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlin.reflect.KType
import kotlin.reflect.typeOf

fun Call.asObservableWithAsyncStacktrace(): Observable<Pair<Exception, Response>> {
    // Record stacktrace at creation time for easier debugging
    //   asObservable is involved in a lot of crashes so this is worth the performance hit
    val asyncStackTrace = Exception("Async stacktrace")

    return Observable.unsafeCreate { subscriber ->
        // Since Call is a one-shot type, clone it for each new subscriber.
        val call = clone()

        // Wrap the call in a helper which handles both unsubscription and backpressure.
        val requestArbiter =
            object : AtomicBoolean(), Producer, Subscription {
                val executed = AtomicBoolean(false)

                override fun request(n: Long) {
                    if (n == 0L || !compareAndSet(false, true)) return

                    try {
                        val response = call.execute()
                        executed.set(true)
                        if (!subscriber.isUnsubscribed) {
                            subscriber.onNext(asyncStackTrace to response)
                            subscriber.onCompleted()
                        }
                    } catch (error: Throwable) {
                        if (!subscriber.isUnsubscribed) {
                            subscriber.onError(error.withRootCause(asyncStackTrace))
                        }
                    }
                }

                override fun unsubscribe() {
                    if (!executed.get()) {
                        call.cancel()
                    }
                }

                override fun isUnsubscribed(): Boolean {
                    return call.isCanceled()
                }
            }

        subscriber.add(requestArbiter)
        subscriber.setProducer(requestArbiter)
    }
}

fun Call.asObservable() = asObservableWithAsyncStacktrace().map { it.second }

// Based on https://github.com/gildor/kotlin-coroutines-okhttp
private suspend fun Call.await(callStack: Array<StackTraceElement>): Response {
    return suspendCancellableCoroutine { continuation ->
        val callback =
            object : Callback {
                override fun onResponse(
                    call: Call,
                    response: Response
                ) {
                    continuation.resume(response) { response.body.close() }
                }

                override fun onFailure(
                    call: Call,
                    e: IOException
                ) {
                    // Don't bother with resuming the continuation if it is already cancelled.
                    if (continuation.isCancelled) return
                    val exception = IOException(e).apply { stackTrace = callStack }
                    continuation.resumeWithException(e)
                }
            }

        enqueue(callback)

        continuation.invokeOnCancellation {
            try {
                cancel()
            } catch (ex: Throwable) {
                // Ignore cancel exception
            }
        }
    }
}

suspend fun Call.await(): Response {
    val callStack = Exception().stackTrace.run { copyOfRange(1, size) }
    return await(callStack)
}

suspend fun Call.awaitSuccess(): Response {
    val callStack = Exception().stackTrace.run { copyOfRange(1, size) }
    val response = await(callStack)
    if (!response.isSuccessful) {
        response.close()
        throw HttpException(response.code).apply { stackTrace = callStack }
    }
    return response
}

fun Call.asObservableSuccess(): Observable<Response> {
    return asObservableWithAsyncStacktrace().map { (asyncStacktrace, response) ->
        if (!response.isSuccessful) {
            response.close()
            throw Exception("HTTP error ${response.code}", asyncStacktrace)
        } else {
            response
        }
    }
}

/**
 * @param existingSize bytes already downloaded (e.g. a partial file). When > 0 a `Range` header
 * for the remaining bytes is added, and progress counts the existing bytes as already read.
 * The server must answer with 206 for the resume to be correct.
 */
fun OkHttpClient.newCachelessCallWithProgress(
    request: Request,
    listener: ProgressListener,
    existingSize: Long = 0L
): Call {
    val progressListener =
        if (existingSize > 0L) {
            object : ProgressListener {
                override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
                    listener.update(
                        existingSize + bytesRead,
                        if (contentLength > 0L) existingSize + contentLength else -1L,
                        done
                    )
                }
            }
        } else {
            listener
        }
    val actualRequest =
        if (existingSize > 0L) {
            request.newBuilder().header("Range", "bytes=$existingSize-").build()
        } else {
            request
        }

    val progressClient =
        newBuilder()
            .cache(null)
            .addNetworkInterceptor { chain ->
                val originalResponse = chain.proceed(chain.request())
                originalResponse.newBuilder()
                    .body(ProgressResponseBody(originalResponse.body, progressListener))
                    .build()
            }
            .build()

    return progressClient.newCall(actualRequest)
}

inline fun <reified T> Response.parseAs(): T {
    return internalParseAs(typeOf<T>(), this)
}

@Suppress("UNCHECKED_CAST")
fun <T> internalParseAs(
    type: KType,
    response: Response
): T {
    val deserializer = serializer(type) as KSerializer<T>
    return response.body.source().use {
        Injekt.get<Json>().decodeFromBufferedSource(deserializer, it)
    }
}

class HttpException(val code: Int) : IllegalStateException("HTTP error $code")
