package com.studyfriend.app.data.sync

import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class WebDavClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun testConnection_sendsUtf8BasicAuthAndAccepts207() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(207))
        val client = OkHttpWebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "user@example.com",
            password = "密码abc",
            remoteDir = "读书同步",
        )
        client.testConnection()

        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("0", req.getHeader("Depth"))
        assertEquals(
            Credentials.basic("user@example.com", "密码abc", Charsets.UTF_8),
            req.getHeader("Authorization"),
        )
        assertTrue("路径应 URL 安全编码中文", req.path!!.startsWith("/dav/%E8%AF%BB%E4%B9%A6%E5%90%8C%E6%AD%A5"))
    }

    @Test
    fun testConnection_fallsBackToRootOn404AndThrowsFriendlyErrorOn401Or429() = runBlocking {
        // 先试子目录 404 -> 回退根探测 207
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(207))
        val client = OkHttpWebDavClient(server.url("/dav/").toString(), "u", "p", "StudyFriend")
        client.testConnection()
        assertEquals(2, server.requestCount)

        // 401 提示使用应用密码
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            client.testConnection()
            fail("401 应抛出 WebDavException")
        } catch (e: WebDavException) {
            assertEquals(401, e.httpCode)
            assertTrue(e.message!!.contains("应用密码"))
        }

        // 429 限流提示
        server.enqueue(MockResponse().setResponseCode(429))
        try {
            client.testConnection()
            fail("429 应抛出 WebDavException")
        } catch (e: WebDavException) {
            assertEquals(429, e.httpCode)
            assertTrue(e.message!!.contains("429"))
        }
    }

    @Test
    fun ensureDir_createsSegmentsIdempotentlyOn405And201() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(405)) // StudyFriend 已存在
        server.enqueue(MockResponse().setResponseCode(201)) // books 新建
        server.enqueue(MockResponse().setResponseCode(201)) // abc123 新建
        val client = OkHttpWebDavClient(server.url("/dav/").toString(), "u", "p", "StudyFriend")
        client.ensureDir("books/abc123")

        val r1 = server.takeRequest()
        val r2 = server.takeRequest()
        val r3 = server.takeRequest()
        assertEquals("MKCOL", r1.method)
        assertEquals("/dav/StudyFriend/", r1.path)
        assertEquals("/dav/StudyFriend/books/", r2.path)
        assertEquals("/dav/StudyFriend/books/abc123/", r3.path)
    }

    @Test
    fun getPutExistsDelete_workAsExpected() = runBlocking {
        val client = OkHttpWebDavClient(server.url("/dav/").toString(), "u", "p", "StudyFriend")

        // GET 404 -> null
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.getBytes("manifest.json"))
        assertEquals("GET", server.takeRequest().method)

        // PUT + GET 200
        server.enqueue(MockResponse().setResponseCode(201))
        val payload = "{\"ok\":true}".encodeToByteArray()
        client.putBytes("manifest.json", payload)
        val putReq = server.takeRequest()
        val putBody = putReq.body.readByteArray()
        assertEquals("PUT", putReq.method)
        assertArrayEquals(payload, putBody)

        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
        assertArrayEquals(payload, client.getBytes("manifest.json"))
        assertEquals("GET", server.takeRequest().method)

        // HEAD exists true/false
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(client.exists("figures/ab.png"))
        assertEquals("HEAD", server.takeRequest().method)
        server.enqueue(MockResponse().setResponseCode(404))
        assertFalse(client.exists("figures/missing.png"))
        assertEquals("HEAD", server.takeRequest().method)

        // DELETE
        server.enqueue(MockResponse().setResponseCode(204))
        client.delete("books/old/state.json")
        assertEquals("DELETE", server.takeRequest().method)
    }
}
