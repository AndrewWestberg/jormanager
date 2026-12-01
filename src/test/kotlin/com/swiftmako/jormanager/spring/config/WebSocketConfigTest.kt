package com.swiftmako.jormanager.spring.config

import com.google.common.truth.Truth.assertThat
import java.net.URI
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.mock.web.MockServletContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc

class WebSocketConfigTest {
    @EnableWebMvc
    class TestWebMvcConfig

    @Test
    fun `allows local loopback origins across Vite and Spring Boot ports while rejecting external origins`() {
        val context =
            AnnotationConfigWebApplicationContext().apply {
                servletContext = MockServletContext()
                register(TestWebMvcConfig::class.java, WebSocketConfig::class.java)
                refresh()
            }

        try {
            val mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
            val endpointUri = URI.create("http://127.0.0.1:8787/jormanager-websocket/info")

            // Same-origin request on 127.0.0.1:8787 succeeds
            val sameOriginBody =
                mockMvc
                    .perform(
                        get(endpointUri)
                            .header(HttpHeaders.HOST, "127.0.0.1:8787")
                            .header(HttpHeaders.ORIGIN, "http://127.0.0.1:8787"),
                    ).andExpect(status().isOk)
                    .andReturn()
                    .response
                    .contentAsString
            assertThat(sameOriginBody).contains("\"websocket\":true")

            // Cross-origin local loopback origins succeed with Access-Control-Allow-Origin echoed
            val crossOriginLoopbacks =
                listOf(
                    "http://localhost",
                    "http://localhost:8080",
                    "http://localhost:8787",
                    "http://localhost:5173",
                    "http://127.0.0.1",
                    "http://127.0.0.1:8080",
                    "http://[::1]:8080",
                    "https://127.0.0.1:8787",
                    "chrome-extension://ggnhohnkfcpcanfekomdkjffnfcjnjam",
                )

            for (origin in crossOriginLoopbacks) {
                val body =
                    mockMvc
                        .perform(
                            get(endpointUri)
                                .header(HttpHeaders.HOST, "127.0.0.1:8787")
                                .header(HttpHeaders.ORIGIN, origin),
                        ).andExpect(status().isOk)
                        .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin))
                        .andReturn()
                        .response
                        .contentAsString
                assertThat(body).contains("\"websocket\":true")
            }

            val rejectedOrigins =
                listOf(
                    "https://evil.example.com",
                    "http://localhost.evil.com:8080",
                    "http://192.168.1.50:8080",
                )

            for (origin in rejectedOrigins) {
                mockMvc
                    .perform(
                        get(endpointUri)
                            .header(HttpHeaders.HOST, "127.0.0.1:8787")
                            .header(HttpHeaders.ORIGIN, origin),
                    ).andExpect(status().isForbidden)
            }
        } finally {
            context.close()
        }
    }
}
