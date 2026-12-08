package com.quantfolio.test

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/** 테스트 전체가 공유하는 싱글턴 컨테이너. 운영과 같은 이미지를 쓴다. */
object Containers {
    val postgres: PostgreSQLContainer by lazy {
        PostgreSQLContainer(
            DockerImageName.parse("timescale/timescaledb:2.28.0-pg16").asCompatibleSubstituteFor("postgres"),
        )
            // 이미지의 timescaledb-tune 이 max_connections 를 75 로 잡는다(2026-12-08 실측). 캐시된 Spring 컨텍스트마다
            // Hikari 풀 10 을 쥐어 web 테스트(컨텍스트 ~14)가 순서에 따라 "too many clients" 로 깨졌다.
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300") // fsync=off 는 PostgreSQLContainer 기본 명령을 유지
            .apply { start() }
    }

    val redis: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse("redis:7.4.9-alpine")).withExposedPorts(6379).apply { start() }
    }
}

@TestConfiguration(proxyBeanMethods = false)
class ContainersConfig {
    @Bean
    @ServiceConnection
    fun postgres(): PostgreSQLContainer = Containers.postgres

    @Bean
    @ServiceConnection(name = "redis")
    fun redis(): GenericContainer<*> = Containers.redis
}
