package com.quantfolio.web.auth

import com.quantfolio.test.ContainersConfig
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest
@Import(ContainersConfig::class)
class LoginThrottleTest(
    @Autowired private val throttle: LoginThrottle,
    @Autowired private val redis: StringRedisTemplate,
) {
    private fun unique() = UUID.randomUUID().toString()

    @Test
    fun blockedAtIpLimitNotBefore() {
        val ip = unique()
        repeat(9) { throttle.recordFailure(ip) }
        assertFalse(throttle.blocked(ip))
        throttle.recordFailure(ip)
        assertTrue(throttle.blocked(ip))
        assertFalse(throttle.blocked(unique()))
    }

    @Test
    fun failureCounterHasWindowTtl() {
        val ip = unique()
        throttle.recordFailure(ip)
        assertTrue(redis.getExpire("login:fail:ip:$ip") in 890..900)
    }

    @Test
    fun resetClearsIp() {
        val ip = unique()
        throttle.recordFailure(ip)
        throttle.reset(ip)
        assertNull(redis.opsForValue().get("login:fail:ip:$ip"))
    }

    @Test
    fun failOpenWhenRedisDown() {
        val dead = LettuceConnectionFactory(RedisStandaloneConfiguration("127.0.0.1", 1)).apply { afterPropertiesSet() }
        val broken = LoginThrottle(StringRedisTemplate(dead))
        assertFalse(broken.blocked("1.1.1.1"))
        broken.recordFailure("1.1.1.1")
        broken.reset("1.1.1.1")
        dead.destroy()
    }
}
