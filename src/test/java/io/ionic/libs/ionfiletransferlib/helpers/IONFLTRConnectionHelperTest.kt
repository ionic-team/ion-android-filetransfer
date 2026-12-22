package io.ionic.libs.ionfiletransferlib.helpers

import io.ionic.libs.ionfiletransferlib.model.IONFLTRTransferHttpOptions
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class IONFLTRConnectionHelperTest {

    private class FakeWebViewCookies(private val cookies: Map<String, String>) : IONFLTRWebViewCookies {
        val stored = mutableListOf<Pair<String, String>>()
        override fun get(url: String) = cookies.entries.firstOrNull { url.startsWith(it.key) }?.value
        override fun set(url: String, setCookieHeader: String) {
            stored += url to setCookieHeader
        }
    }

    private lateinit var server: MockWebServer
    private lateinit var other: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        other = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        other.shutdown()
    }

    private fun url(s: MockWebServer, path: String) = s.url(path).toString()

    @Test
    fun `sends the WebView cookies for the URL`() {
        val helper = IONFLTRConnectionHelper { FakeWebViewCookies(mapOf(url(server, "/") to "session=abc")) }
        server.enqueue(MockResponse())

        helper.followRedirects(helper.setupConnection(url(server, "/file"), get()), get()).use { it.responseCode }

        assertEquals("session=abc", server.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `keeps the caller's Cookie header`() {
        val helper = IONFLTRConnectionHelper { FakeWebViewCookies(mapOf(url(server, "/") to "session=abc")) }
        val options = get(headers = mapOf("cookie" to "mine=1"))
        server.enqueue(MockResponse())

        helper.followRedirects(helper.setupConnection(url(server, "/file"), options), options).use { it.responseCode }

        assertEquals("mine=1", server.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `sends no cookies when a CookieHandler handles them`() {
        val helper = IONFLTRConnectionHelper { null }
        server.enqueue(MockResponse())

        helper.followRedirects(helper.setupConnection(url(server, "/file"), get()), get()).use { it.responseCode }

        assertNull(server.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `sends each redirect target its own cookies and keeps the cookies each response sets`() {
        val cookies = FakeWebViewCookies(mapOf(url(server, "/") to "a=1", url(other, "/") to "b=2"))
        val helper = IONFLTRConnectionHelper { cookies }
        val options = get(headers = mapOf("Authorization" to "Bearer x"))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", url(other, "/file")).addHeader("Set-Cookie", "a=2"))
        other.enqueue(MockResponse().setBody("done").addHeader("Set-Cookie", "b=3"))

        val response = helper.followRedirects(helper.setupConnection(url(server, "/file"), options), options)

        response.use { assertEquals("done", it.inputStream.bufferedReader().readText()) }
        assertEquals("a=1", server.takeRequest().getHeader("Cookie"))
        val redirected = other.takeRequest()
        assertEquals("b=2", redirected.getHeader("Cookie"))
        assertNull(redirected.getHeader("Authorization"))
        assertEquals(
            listOf(url(server, "/file") to "a=2", url(other, "/file") to "b=3"),
            cookies.stored
        )
    }

    @Test
    fun `doesn't send the caller's Cookie header to another server on redirect`() {
        val helper = IONFLTRConnectionHelper { FakeWebViewCookies(mapOf(url(other, "/") to "b=2")) }
        val options = get(headers = mapOf("Cookie" to "mine=1"))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", url(other, "/file")))
        other.enqueue(MockResponse())

        helper.followRedirects(helper.setupConnection(url(server, "/file"), options), options).use { it.responseCode }

        assertEquals("mine=1", server.takeRequest().getHeader("Cookie"))
        assertEquals("b=2", other.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `follows a 302 after a POST with a GET`() {
        val helper = IONFLTRConnectionHelper { FakeWebViewCookies(emptyMap()) }
        val options = IONFLTRTransferHttpOptions("POST", headers = mapOf("Content-Type" to "text/plain"))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/result"))
        server.enqueue(MockResponse().setBody("ok"))

        val connection = helper.setupConnection(url(server, "/upload"), options).apply { doOutput = true }
        connection.outputStream.use { it.write("data".toByteArray()) }
        helper.followRedirects(connection, options).use { assertEquals(200, it.responseCode) }

        assertEquals("POST", server.takeRequest().method)
        val redirected = server.takeRequest()
        assertEquals("GET", redirected.method)
        assertEquals("/result", redirected.path)
        assertNull(redirected.getHeader("Content-Type"))
    }

    @Test
    fun `doesn't follow a 307 after a POST`() {
        val helper = IONFLTRConnectionHelper { FakeWebViewCookies(emptyMap()) }
        val options = IONFLTRTransferHttpOptions("POST")
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/result"))

        val connection = helper.setupConnection(url(server, "/upload"), options).apply { doOutput = true }
        connection.outputStream.use { it.write("data".toByteArray()) }

        helper.followRedirects(connection, options).use { assertEquals(307, it.responseCode) }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `doesn't follow redirects when they're disabled, but keeps the cookies`() {
        val cookies = FakeWebViewCookies(emptyMap())
        val helper = IONFLTRConnectionHelper { cookies }
        val options = get(disableRedirects = true)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/other").addHeader("Set-Cookie", "a=1"))

        helper.followRedirects(helper.setupConnection(url(server, "/file"), options), options).use {
            assertEquals(302, it.responseCode)
        }
        assertEquals(1, server.requestCount)
        assertEquals(listOf(url(server, "/file") to "a=1"), cookies.stored)
    }

    @Test
    fun `keeps the method, headers and cookies when params go in the URL`() {
        val helper = IONFLTRConnectionHelper { FakeWebViewCookies(mapOf(url(server, "/") to "session=abc")) }
        val options = get(headers = mapOf("X-Test" to "1"), params = mapOf("q" to arrayOf("a b")))
        server.enqueue(MockResponse())

        val connection = helper.appendParamsToUrl(
            url(server, "/file"), helper.setupConnection(url(server, "/file"), options), options, useChunkedMode = false
        )
        helper.followRedirects(connection, options).use { it.responseCode }

        val request = server.takeRequest()
        assertEquals("/file?q=a+b", request.path)
        assertEquals("1", request.getHeader("X-Test"))
        assertEquals("session=abc", request.getHeader("Cookie"))
    }

    private fun get(
        headers: Map<String, String> = emptyMap(),
        params: Map<String, Array<String>> = emptyMap(),
        disableRedirects: Boolean = false
    ) = IONFLTRTransferHttpOptions("GET", headers = headers, params = params, disableRedirects = disableRedirects)
}
