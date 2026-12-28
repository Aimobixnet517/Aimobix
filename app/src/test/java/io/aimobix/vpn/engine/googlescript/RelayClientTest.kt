package io.aimobix.vpn.engine.googlescript

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class RelayClientTest {
    private fun runRelay(reply: (Request) -> Response): RelayResult {
        val client = OkHttpClient.Builder().followRedirects(false)
            .addInterceptor { reply(it.request()) }.build()
        return RelayClient.relay(GoogleScriptRelay("1", "AKfyTest", "test"), "GET",
            RelayClient.PROBE_TARGET, emptyMap(), null, "", "", client)
    }

    private fun Request.respond(code: Int, text: String, location: String = "") =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).message("test")
            .code(code).header("Location", location).body(text.toResponseBody()).build()

    @Test fun readsContentServiceOnceWithoutRepostingKey() {
        val redirect = "https://script.googleusercontent.com/macros/echo?key=a%2Fb"
        var calls = 0
        val result = runRelay {
            if (++calls == 1) {
                assertEquals("https://script.google.com/macros/s/AKfyTest/exec", it.url.toString())
                assertEquals("POST", it.method)
                it.respond(302, "", redirect)
            } else {
                assertEquals(redirect, it.url.toString())
                assertEquals("GET", it.method)
                assertNull(it.body)
                it.respond(200, """{"s":204,"h":{},"b":""}""")
            }
        }
        assertEquals(2, calls)
        assertEquals(204, (result as RelayResult.Success).status)
    }

    @Test fun rejectsLoginAndLookalikeRedirects() {
        for (url in listOf("https://accounts.google.com/", "http://script.googleusercontent.com/",
            "https://script.googleusercontent.com.example.org/", "https://script.googleusercontent.com:444/")) {
            var calls = 0
            val result = runRelay { calls++; it.respond(302, "", url) }
            assertEquals(1, calls)
            assertTrue(result is RelayResult.Failure)
        }
    }

    @Test fun distinguishesAccessFromKeyAndHidesResponseData() {
        val denied = runRelay { it.respond(403, "private") }
        assertTrue(denied is RelayResult.Failure)
        assertTrue(denied.detail.contains("403"))
        assertFalse(denied.detail.contains("private"))
        assertTrue(runRelay { it.respond(200, """{"e":"unauthorized"}""") } is RelayResult.AuthFailure)
        assertFalse(runRelay { it.respond(200, """{"e":"fetch failed: private"}""") }.detail.contains("private"))
        assertTrue(runRelay { throw java.net.UnknownHostException() }.detail.contains("DNS"))
    }
}
