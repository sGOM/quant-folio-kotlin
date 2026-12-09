package com.quantfolio.web.auth

import com.quantfolio.common.RedisKeys
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * 로그인 브루트포스 방어. 같은 IP 의 실패가 누적되면 윈도우 동안 그 IP 만 차단한다(Redis 고정 윈도우).
 * 계정 키(소유자 고정 키)로는 막지 않는다 — 계정이 하나라 남이 틀린 비밀번호 10번으로 소유자를 잠글 수 있었다.
 * Redis 장애가 로그인 자체를 막으면 안 되므로 모든 연산은 실패 시 통과(fail-open)한다.
 */
@Component
class LoginThrottle(private val redis: StringRedisTemplate) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun blocked(ip: String): Boolean = runCatching {
        (redis.opsForValue().get(RedisKeys.loginFailByIp(ip))?.toInt() ?: 0) >= LIMIT_IP
    }.getOrElse { log.warn("로그인 스로틀 조회 실패 — 차단하지 않음: {}", it.message); false }

    fun recordFailure(ip: String) {
        runCatching {
            val key = RedisKeys.loginFailByIp(ip)
            if (redis.opsForValue().increment(key) == 1L) redis.expire(key, WINDOW)
        }.onFailure { log.warn("로그인 실패 기록 실패: {}", it.message) }
    }

    /** 성공하면 그 IP 의 카운터를 지운다(비밀번호를 아는 쪽이라 더 셀 이유가 없다). */
    fun reset(ip: String) {
        runCatching { redis.delete(RedisKeys.loginFailByIp(ip)) }
            .onFailure { log.warn("로그인 실패 카운터 리셋 실패: {}", it.message) }
    }

    private companion object {
        val WINDOW: Duration = Duration.ofMinutes(15)
        const val LIMIT_IP = 10
    }
}
