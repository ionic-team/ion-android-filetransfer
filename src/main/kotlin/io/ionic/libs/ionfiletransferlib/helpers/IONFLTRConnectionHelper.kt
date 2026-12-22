package io.ionic.libs.ionfiletransferlib.helpers

import android.webkit.CookieManager
import io.ionic.libs.ionfiletransferlib.model.IONFLTRException
import io.ionic.libs.ionfiletransferlib.model.IONFLTRTransferHttpOptions
import java.net.CookieHandler
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Extension function to use HttpURLConnection with the Kotlin use pattern
 * because HttpURLConnection doesn't implement Closeable.
 *
 * @param block The function to execute on the connection before closing it
 * @return The result of the block function
 */
inline fun <R> HttpURLConnection.use(block: (HttpURLConnection) -> R): R {
    try {
        return block(this)
    } finally {
        this.disconnect()
    }
}


/**
 * Extension function to assert that an HTTP response was successful (2xx status code).
 * If the response was not successful, throws an IONFLTRException.HttpError with details
 * from the error stream.
 *
 * @throws IONFLTRException.HttpError if the response code is not in the 200-299 range
 */

fun HttpURLConnection.assertSuccessHttpResponse() {
    if (responseCode in 200..299) {
        return // successful response
    }
    errorStream?.bufferedReader()?.readText()?.also {
        throw IONFLTRException.HttpError(
            responseCode.toString(),
            it,
            headerFields
        )
    }
}

/**
 * Reads and writes the WebView's cookies.
 */
internal interface IONFLTRWebViewCookies {
    fun get(url: String): String?
    fun set(url: String, setCookieHeader: String)
}

private object IONFLTRAndroidWebViewCookies : IONFLTRWebViewCookies {
    // CookieManager.getInstance() throws when no WebView is available; the transfer then goes without cookies.
    override fun get(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotEmpty() }

    override fun set(url: String, setCookieHeader: String) {
        runCatching { CookieManager.getInstance().setCookie(url, setCookieHeader) }
    }
}

/**
 * Helper class for setting up HTTP connections with proper configuration.
 *
 * @param webViewCookies the WebView's cookies, or null when a [CookieHandler] already handles cookies
 * for [HttpURLConnection] (Capacitor's CapacitorCookies installs one, unless it's disabled).
 */
internal class IONFLTRConnectionHelper(
    private val webViewCookies: () -> IONFLTRWebViewCookies? = {
        if (CookieHandler.getDefault() == null) IONFLTRAndroidWebViewCookies else null
    }
) {
    companion object {
        // Same limit as HttpURLConnection
        private const val MAX_FOLLOW_UPS = 20
        private val BODY_HEADERS = setOf("content-type", "content-length", "transfer-encoding")
        // Not sent to another server; it gets the WebView's cookies for its own URL instead
        private val SAME_SERVER_HEADERS = setOf("authorization", "cookie")
    }

    /**
     * Sets up the HTTP connection with the provided options.
     */
    fun setupConnection(
        urlString: String,
        httpOptions: IONFLTRTransferHttpOptions,
        method: String = httpOptions.method,
        headers: Map<String, String> = httpOptions.headers
    ): HttpURLConnection {
        val url = URL(urlString)
        val connection = url.openConnection() as HttpURLConnection

        // Set method
        connection.requestMethod = method

        // Set timeouts
        connection.connectTimeout = httpOptions.connectTimeout
        connection.readTimeout = httpOptions.readTimeout

        // Set headers
        headers.forEach { (key, value) ->
            connection.setRequestProperty(key, value)
        }

        // Send the WebView's cookies for this URL, unless the caller set its own Cookie header
        val cookies = webViewCookies()
        if (cookies != null && headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            cookies.get(urlString)?.let { connection.setRequestProperty("Cookie", it) }
        }

        // Set redirect handling. When we send the WebView's cookies, followRedirects follows them instead,
        // because HttpURLConnection would send this request's Cookie header to every redirect target.
        connection.instanceFollowRedirects = !httpOptions.disableRedirects && cookies == null

        // Set SSL factory if provided
        if (httpOptions.sslSocketFactory != null && connection is javax.net.ssl.HttpsURLConnection) {
            connection.sslSocketFactory = httpOptions.sslSocketFactory
        }

        return connection
    }

    /**
     * append params to url, if applicable
     */
    fun appendParamsToUrl(
        urlString: String,
        connection: HttpURLConnection,
        httpOptions: IONFLTRTransferHttpOptions,
        useChunkedMode: Boolean
    ): HttpURLConnection {
        if (httpOptions.params.isNotEmpty()) {
            val paramString = buildString {
                httpOptions.params.forEach { (key, values) ->
                    values.forEach { value ->
                        if (isNotEmpty()) append("&")
                        val encodedKey = if (httpOptions.shouldEncodeUrlParams) {
                            java.net.URLEncoder.encode(key, StandardCharsets.UTF_8.name())
                        } else key
                        val encodedValue = if (httpOptions.shouldEncodeUrlParams) {
                            java.net.URLEncoder.encode(value, StandardCharsets.UTF_8.name())
                        } else value
                        append("$encodedKey=$encodedValue")
                    }
                }
            }

            // for HTTP requests that aren't for multipart/form-data, params will be written in the request body.
            if (!useMultipartFormData(httpOptions) || useChunkedMode) {
                val separator = if (urlString.contains("?")) "&" else "?"
                return setupConnection("$urlString$separator$paramString", httpOptions)
            }
        }
        return connection
    }

    /**
     * When we send the WebView's cookies (see [setupConnection]), keeps the cookies each response sets
     * in the WebView and follows redirects, so each request carries the cookies of its own URL.
     * Follows the same rules as HttpURLConnection.
     *
     * @return the connection to read the response from; the ones before it are disconnected
     */
    fun followRedirects(connection: HttpURLConnection, httpOptions: IONFLTRTransferHttpOptions): HttpURLConnection {
        val cookies = webViewCookies() ?: return connection
        var current = connection
        try {
            repeat(MAX_FOLLOW_UPS + 1) {
                current.headerFields
                    .filterKeys { it.equals("Set-Cookie", ignoreCase = true) }
                    .values.flatten()
                    .forEach { cookies.set(current.url.toString(), it) }

                if (httpOptions.disableRedirects) return current
                val next = followUp(current, httpOptions) ?: return current
                current.disconnect()
                current = next
            }
            throw ProtocolException("Too many follow-up requests: ${MAX_FOLLOW_UPS + 1}")
        } catch (e: Exception) {
            current.disconnect()
            throw e
        }
    }

    /**
     * @return the connection for the redirect in [response], or null if there is none to follow
     */
    private fun followUp(response: HttpURLConnection, httpOptions: IONFLTRTransferHttpOptions): HttpURLConnection? {
        val method = response.requestMethod
        val bodyless = method == "GET" || method == "HEAD"
        when (response.responseCode) {
            307, 308 -> if (!bodyless) return null
            300, 301, 302, 303 -> Unit
            else -> return null
        }
        val location = response.getHeaderField("Location") ?: return null
        val url = runCatching { URL(response.url, location) }.getOrNull() ?: return null
        // No switching between http and https, nor to other protocols
        if (url.protocol != response.url.protocol) return null

        val sameServer = url.host.equals(response.url.host, ignoreCase = true) &&
                (url.port.takeIf { it != -1 } ?: url.defaultPort) ==
                (response.url.port.takeIf { it != -1 } ?: response.url.defaultPort)
        val headers = httpOptions.headers.filterKeys { key ->
            (bodyless || key.lowercase() !in BODY_HEADERS) &&
                    (sameServer || key.lowercase() !in SAME_SERVER_HEADERS)
        }
        // Redirects don't resend the request body
        return setupConnection(url.toString(), httpOptions, if (bodyless) method else "GET", headers)
    }

    /**
     * @return true for any HTTP request that isn't a multipart/form-data
     */
    internal fun useMultipartFormData(options: IONFLTRTransferHttpOptions): Boolean =
        !options.headers.containsKey("Content-Type") &&
                (options.method.equals("POST", ignoreCase = true) || options.method.equals("PUT", ignoreCase = true))

}
