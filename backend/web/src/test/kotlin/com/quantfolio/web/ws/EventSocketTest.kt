package com.quantfolio.web.ws

import com.quantfolio.common.QuantfolioProperties
import com.quantfolio.common.RedisKeys
import com.quantfolio.domain.user.User
import com.quantfolio.domain.user.UserRepository
import com.quantfolio.security.Passwords
import com.quantfolio.test.ContainersConfig
import com.quantfolio.web.auth.SESSION_COOKIE
import com.quantfolio.web.auth.SessionStore
import org.junit.jupiter.api.Test
import org.mockito.BDDMockito.willReturn
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketHttpHeaders
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.client.standard.StandardWebSocketClient
import org.springframework.web.socket.handler.TextWebSocketHandler
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ContainersConfig::class)
class EventSocketTest(
    @Autowired private val users: UserRepository,
    @Autowired private val sessions: SessionStore,
    @Autowired private val redis: StringRedisTemplate,
) {
    @LocalServerPort var port: Int = 0

    @MockitoSpyBean lateinit var props: QuantfolioProperties

    private fun user() = users.save(User(email = "${UUID.randomUUID()}@t.dev", passwordHash = Passwords.hash("password-1")))

    private class Recorder : TextWebSocketHandler() {
        val messages = LinkedBlockingQueue<String>()
        val closed = CompletableFuture<CloseStatus>()
        override fun handleTextMessage(session: WebSocketSession, message: TextMessage) { messages.add(message.payload) }
        override fun afterConnectionClosed(session: WebSocketSession, status: CloseStatus) { closed.complete(status) }
    }

    private fun connect(cookie: String?, extra: Map<String, String> = emptyMap()): Pair<WebSocketSession, Recorder> {
        val r = Recorder()
        val headers = WebSocketHttpHeaders().apply {
            cookie?.let { add("Cookie", "$SESSION_COOKIE=$it") }
            extra.forEach { (k, v) -> add(k, v) }
        }
        val s = StandardWebSocketClient().execute(r, headers, URI("ws://localhost:$port/ws")).get(5, TimeUnit.SECONDS)
        return s to r
    }

    /** 교차 출처 핸드셰이크는 거부, 프록시 뒤 같은 출처(Caddy 가 붙이는 forwarded 헤더)와 프론트 오리진은 허용. */
    @Test
    fun crossOriginHandshakeIsRejected() {
        val u = user()
        willReturn(u.id).given(props).tradingOwnerUserId
        val sid = sessions.create(u.id!!)
        assertFailsWith<java.util.concurrent.ExecutionException> { connect(sid, mapOf("Origin" to "http://localhost:9999")) }
        val proxied = mapOf("Origin" to "https://10.8.0.1", "X-Forwarded-Proto" to "https", "X-Forwarded-Host" to "10.8.0.1")
        for (h in listOf(proxied, mapOf("Origin" to props.frontendOrigin))) {
            val (s, rec) = connect(sid, h)
            try {
                assertEquals("""{"type":"connected","user_id":${u.id}}""", rec.messages.poll(5, TimeUnit.SECONDS), h.toString())
            } finally {
                s.close()
            }
        }
    }

    @Test
    fun unauthenticatedIsClosedWith4401() {
        assertEquals(4401, connect(null).second.closed.get(5, TimeUnit.SECONDS).code)
        assertEquals(4401, connect("bogus").second.closed.get(5, TimeUnit.SECONDS).code)
    }

    @Test
    fun nonOwnerSessionIsClosedWith4401() {
        val owner = user()
        val other = user()
        assertEquals(4401, connect(sessions.create(owner.id!!)).second.closed.get(5, TimeUnit.SECONDS).code) // 소유자 미설정
        willReturn(owner.id).given(props).tradingOwnerUserId
        assertEquals(4401, connect(sessions.create(other.id!!)).second.closed.get(5, TimeUnit.SECONDS).code)
    }

    @Test
    fun relaysOnlyOwnUserEventsAndSkipsInvalidJson() {
        val u = user()
        willReturn(u.id).given(props).tradingOwnerUserId
        val (session, rec) = connect(sessions.create(u.id!!))
        try {
            assertEquals("""{"type":"connected","user_id":${u.id}}""", rec.messages.poll(5, TimeUnit.SECONDS))
            redis.convertAndSend(RedisKeys.engineEvents(u.id!! + 100_000), """{"type":"order","x":1}""")
            redis.convertAndSend(RedisKeys.engineEvents(u.id!!), "not json")
            redis.convertAndSend(RedisKeys.engineEvents(u.id!!), """{"type": "execution", "symbol": "005930"}""")
            assertEquals("""{"type": "execution", "symbol": "005930"}""", rec.messages.poll(5, TimeUnit.SECONDS))
            assertEquals(null, rec.messages.poll(300, TimeUnit.MILLISECONDS))
        } finally {
            session.close()
        }
    }

    @Test
    fun loggedOutSessionStopsRelayingAndClosesWith4401() {
        val u = user()
        willReturn(u.id).given(props).tradingOwnerUserId
        val sid = sessions.create(u.id!!)
        val (_, rec) = connect(sid)
        assertEquals("""{"type":"connected","user_id":${u.id}}""", rec.messages.poll(5, TimeUnit.SECONDS))
        sessions.destroy(sid) // 로그아웃
        redis.convertAndSend(RedisKeys.engineEvents(u.id!!), """{"type": "order", "symbol": "005930"}""")
        assertEquals(4401, rec.closed.get(5, TimeUnit.SECONDS).code)
        assertEquals(null, rec.messages.poll(100, TimeUnit.MILLISECONDS))
    }
}
