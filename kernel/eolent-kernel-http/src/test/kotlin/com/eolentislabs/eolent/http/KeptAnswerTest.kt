package com.eolentislabs.eolent.http

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatusCode
import org.springframework.http.client.ClientHttpResponse
import java.io.ByteArrayInputStream
import java.io.InputStream

class KeptAnswerTest {
    private class Answer(
        private val bytes: ByteArray,
        declaredLength: Long?,
    ) : ClientHttpResponse {
        private val headers =
            HttpHeaders().apply {
                if (declaredLength == null) set(HttpHeaders.TRANSFER_ENCODING, "chunked") else contentLength = declaredLength
            }

        override fun getStatusCode(): HttpStatusCode = HttpStatusCode.valueOf(503)

        override fun getStatusText(): String = "Service Unavailable"

        override fun getHeaders(): HttpHeaders = headers

        override fun getBody(): InputStream = ByteArrayInputStream(bytes)

        override fun close() = Unit
    }

    private val max = EolentHttpClients.Buffered.MAX_KEPT_BODY

    @Test
    fun `a body within the limit is kept whole and its length is the length kept`() {
        val kept = EolentHttpClients.Buffered.of(Answer("""{"error":"BUSY"}""".toByteArray(), null))

        assertThat(kept.body.readAllBytes().decodeToString()).isEqualTo("""{"error":"BUSY"}""")
        assertThat(kept.headers.contentLength).isEqualTo(16)
        assertThat(kept.headers[HttpHeaders.TRANSFER_ENCODING]).isNull()
    }

    @Test
    fun `a body of exactly the limit is not cut`() {
        val kept = EolentHttpClients.Buffered.of(Answer(ByteArray(max), max.toLong()))

        assertThat(kept.body.readAllBytes()).hasSize(max)
        assertThat(kept.headers.contentLength).isEqualTo(max.toLong())
    }

    @Test
    fun `a cut body keeps the answer's own length, so a reader sees it is incomplete`() {
        val kept = EolentHttpClients.Buffered.of(Answer(ByteArray(max + 10), max + 10L))

        assertThat(kept.body.readAllBytes()).hasSize(max)
        assertThat(kept.headers.contentLength).isEqualTo(max + 10L)
    }

    @Test
    fun `a cut body that had no length has none`() {
        val kept = EolentHttpClients.Buffered.of(Answer(ByteArray(max + 10), null))

        assertThat(kept.body.readAllBytes()).hasSize(max)
        assertThat(kept.headers.contentLength).isEqualTo(-1)
    }
}
