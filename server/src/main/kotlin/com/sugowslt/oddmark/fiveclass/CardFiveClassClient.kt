package com.sugowslt.oddmark.fiveclass

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class CardFiveClassException(val category: Category) : RuntimeException("Five-class request failed: $category") {
    enum class Category { CLOSED, INVALID_REQUEST, REQUEST_TOO_LARGE, TIMEOUT, TRANSPORT, HTTP_STATUS, MEDIA_TYPE, RESPONSE_TOO_LARGE, INVALID_RESPONSE }
}

internal class CardFiveClassEvidence(val result: CardFiveClassResult, bytes: ByteArray) {
    private val responseBytes = bytes.copyOf()
    fun bytes(): ByteArray = responseBytes.copyOf()
}

internal fun encodeFiveClassRequest(request: CardFiveClassRequest, maxBytes: Int = 64 * 1024 * 1024): ByteArray {
    require(maxBytes > 0)
    var exceeded = false
    val output = object : ByteArrayOutputStream() {
        override fun write(value: Int) {
            if (count >= maxBytes) { exceeded = true; throw java.io.IOException("Request limit") }
            super.write(value)
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > maxBytes - count) { exceeded = true; throw java.io.IOException("Request limit") }
            super.write(bytes,offset,length)
        }
    }
    try {
        mapper.writeValue(output,mapOf("transaction" to request.transaction,"history" to request.history,"datasetMonths" to request.datasetMonths))
        return output.toByteArray()
    } catch (_: Exception) {
        throw CardFiveClassException(if (exceeded) CardFiveClassException.Category.REQUEST_TOO_LARGE else CardFiveClassException.Category.INVALID_REQUEST)
    } finally { output.close() }
}

class CardFiveClassClient(endpoint: URI, private val timeout: Duration = Duration.ofSeconds(10)) : AutoCloseable {
    private val codec = CardFiveClassCodec
    private val closed = AtomicBoolean(false)
    private val futures = ConcurrentHashMap.newKeySet<CompletableFuture<*>>()
    private val subscribers = ConcurrentHashMap.newKeySet<BoundedSubscriber>()
    private val executor = Executors.newFixedThreadPool(2) { runnable -> Thread(runnable, "fiveclass-http").apply { isDaemon = true } }
    private val client: HttpClient
    private val uri: URI
    init {
        require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1" && endpoint.port in 1..65535 && endpoint.rawUserInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null && (endpoint.rawPath.isNullOrEmpty() || endpoint.rawPath == "/"))
        require(!timeout.isZero && !timeout.isNegative && timeout.toMillis() > 0)
        uri = endpoint.resolve("/score/card/five-class-candidate")
        val noProxy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
        }
        client = HttpClient.newBuilder().executor(executor).proxy(noProxy).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(timeout).build()
    }
    fun score(request: CardFiveClassRequest): CardFiveClassResult {
        if (closed.get()) throw CardFiveClassException(CardFiveClassException.Category.CLOSED)
        return scorePrepared(encodeFiveClassRequest(request)).result
    }
    internal fun scorePrepared(prepared: ByteArray): CardFiveClassEvidence {
        if (closed.get()) throw CardFiveClassException(CardFiveClassException.Category.CLOSED)
        val body = prepared.copyOf()
        val httpRequest = HttpRequest.newBuilder(uri).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val currentSubscriber = AtomicReference<BoundedSubscriber?>()
        val finished = AtomicBoolean(false)
        val future = try {
            client.sendAsync(httpRequest) { _ -> BoundedSubscriber().also { currentSubscriber.set(it); subscribers.add(it); if (closed.get() || finished.get()) it.cancel() } }
        } catch (_: RuntimeException) {
            throw CardFiveClassException(if (closed.get()) CardFiveClassException.Category.CLOSED else CardFiveClassException.Category.TRANSPORT)
        }
        futures.add(future)
        if (closed.get()) future.cancel(true)
        try {
            val response = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
            if (response.statusCode() != 200) throw CardFiveClassException(CardFiveClassException.Category.HTTP_STATUS)
            val mediaHeaders = response.headers().allValues("Content-Type")
            val mediaParts = mediaHeaders.firstOrNull()?.split(';')?.map { it.trim() }.orEmpty()
            if (mediaHeaders.size != 1 || mediaParts.isEmpty() || !mediaParts[0].equals("application/json", ignoreCase = true) ||
                mediaParts.size > 2 || mediaParts.drop(1).any { !it.matches(Regex("charset\\s*=\\s*(?:utf-8|\"utf-8\")",RegexOption.IGNORE_CASE)) })
                throw CardFiveClassException(CardFiveClassException.Category.MEDIA_TYPE)
            return try { CardFiveClassEvidence(codec.decode(response.body()), response.body()) } catch (_: IllegalArgumentException) { throw CardFiveClassException(CardFiveClassException.Category.INVALID_RESPONSE) }
        } catch (e: InterruptedException) {
            future.cancel(true); Thread.currentThread().interrupt(); throw CardFiveClassException(CardFiveClassException.Category.TRANSPORT)
        } catch (_: TimeoutException) {
            future.cancel(true); throw CardFiveClassException(CardFiveClassException.Category.TIMEOUT)
        } catch (e: java.util.concurrent.ExecutionException) {
            if (e.cause is BodyLimitException) throw CardFiveClassException(CardFiveClassException.Category.RESPONSE_TOO_LARGE)
            throw CardFiveClassException(if (closed.get()) CardFiveClassException.Category.CLOSED else CardFiveClassException.Category.TRANSPORT)
        } catch (_: java.util.concurrent.CancellationException) {
            throw CardFiveClassException(if (closed.get()) CardFiveClassException.Category.CLOSED else CardFiveClassException.Category.TRANSPORT)
        } finally {
            finished.set(true); future.cancel(true); currentSubscriber.get()?.cancel(); futures.remove(future)
        }
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            subscribers.toList().forEach { it.cancel() }
            futures.toList().forEach { it.cancel(true) }
            executor.shutdownNow()
            try { executor.awaitTermination(5,TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }
    private class BodyLimitException : RuntimeException()
    private inner class BoundedSubscriber : HttpResponse.BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val subscription = AtomicReference<Flow.Subscription?>()
        private val bytes = ByteArrayOutputStream()
        override fun getBody(): java.util.concurrent.CompletionStage<ByteArray> = result
        override fun onSubscribe(s: Flow.Subscription) {
            if (!subscription.compareAndSet(null, s) || result.isDone || closed.get()) { s.cancel(); return }
            s.request(1)
        }
        override fun onNext(items: List<ByteBuffer>) {
            try {
                for (item in items) {
                    if (item.remaining() > 65536 - bytes.size()) { result.completeExceptionally(BodyLimitException()); subscription.get()?.cancel(); subscribers.remove(this); return }
                    val chunk = ByteArray(item.remaining()); item.get(chunk); bytes.write(chunk)
                }
                subscription.get()?.request(1)
            } catch (_: Exception) { cancel() }
        }
        override fun onError(t: Throwable) { result.completeExceptionally(t); subscribers.remove(this) }
        override fun onComplete() { result.complete(bytes.toByteArray()); subscribers.remove(this) }
        fun cancel() { subscription.get()?.cancel(); result.cancel(true); subscribers.remove(this) }
    }
}


