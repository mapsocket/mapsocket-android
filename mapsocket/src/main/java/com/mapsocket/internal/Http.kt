package com.mapsocket.internal

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL

internal data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String? = null,
)

internal data class HttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: String,
) {
    /** Header lookup ignoring case. */
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** Blocking HTTP. Throws [IOException] when no response arrives; any HTTP status is a normal return. */
internal fun interface HttpTransport {
    @Throws(IOException::class)
    fun execute(request: HttpRequest, timeoutMillis: Int): HttpResponse
}

/** [HttpTransport] on HttpURLConnection, so the SDK pulls in no HTTP library. */
internal class UrlConnectionTransport : HttpTransport {
    override fun execute(request: HttpRequest, timeoutMillis: Int): HttpResponse {
        val conn = URL(request.url).openConnection() as HttpURLConnection
        try {
            setMethod(conn, request.method)
            conn.connectTimeout = timeoutMillis
            conn.readTimeout = timeoutMillis
            conn.useCaches = false
            conn.instanceFollowRedirects = true
            request.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (request.body != null) {
                val bytes = request.body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            val stream: InputStream? = if (status >= 400) conn.errorStream else runCatching { conn.inputStream }.getOrNull()
            val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val headers = LinkedHashMap<String, String>()
            conn.headerFields.forEach { (k, v) -> if (k != null && !v.isNullOrEmpty()) headers[k] = v.first() }
            return HttpResponse(status, headers, body)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Android's HttpURLConnection accepts PATCH; the plain JDK one (unit tests) rejects it, so there the method field
     * is set directly.
     */
    private fun setMethod(conn: HttpURLConnection, method: String) {
        try {
            conn.requestMethod = method
        } catch (e: ProtocolException) {
            forceMethod(conn, method, e)
            // The JDK's HTTPS connection is a wrapper that sends with an inner HTTP connection, which needs it too.
            var c: Class<*>? = conn.javaClass
            while (c != null && c != Any::class.java) {
                val k: Class<*> = c
                val delegate = runCatching { k.getDeclaredField("delegate") }.getOrNull()
                if (delegate != null) {
                    delegate.isAccessible = true
                    (delegate.get(conn) as? HttpURLConnection)?.let { forceMethod(it, method, e) }
                    break
                }
                c = c.superclass
            }
        }
    }

    private fun forceMethod(conn: HttpURLConnection, method: String, e: ProtocolException) {
        var cls: Class<*>? = conn.javaClass
        while (cls != null && cls != HttpURLConnection::class.java) cls = cls.superclass
        val field = (cls ?: throw e).getDeclaredField("method")
        field.isAccessible = true
        field.set(conn, method)
    }
}
