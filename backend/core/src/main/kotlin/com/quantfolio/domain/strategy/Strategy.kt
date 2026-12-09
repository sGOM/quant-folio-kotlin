package com.quantfolio.domain.strategy

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.UpdateTimestamp
import org.hibernate.type.SqlTypes
import org.springframework.data.jpa.repository.JpaRepository
import java.time.Instant

/** 전략 상태. 이름이 곧 DB·API 문자열(원본 `StrategyStatus` 값)이라 소문자다. */
@Suppress("EnumEntryName")
enum class StrategyStatus { draft, backtested, live }

@Entity
@Table(name = "strategies")
class Strategy(
    @Column(nullable = false) var userId: Int,
    @Column(nullable = false) var name: String,
    var description: String? = null,
    @JdbcTypeCode(SqlTypes.JSON) @Column(nullable = false) var config: Map<String, Any?> = emptyMap(),
    @Enumerated(EnumType.STRING) @Column(nullable = false) var status: StrategyStatus = StrategyStatus.draft,
    @Column(nullable = false) var isFavorite: Boolean = false,
    @Column(nullable = false) var sortOrder: Int = 0,
    @Column(nullable = false, updatable = false) var createdAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) var id: Int? = null,
) {
    @UpdateTimestamp @Column(nullable = false) var updatedAt: Instant? = null
}

interface StrategyRepository : JpaRepository<Strategy, Int> {
    fun findByUserId(userId: Int): List<Strategy>

    /** status 만 바꾼다(원본 dirty tracking 의 UPDATE status, updated_at). 오래 전에 읽은 엔티티를 save 로 병합하면 그사이 수정이 덮인다. */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("update Strategy s set s.status = 'backtested', s.updatedAt = CURRENT_TIMESTAMP where s.id = :id and s.status = 'draft'")
    fun markBacktested(id: Int): Int

    /**
     * 엔진이 띄우지 못했거나(실전 게이트) 잃은(러너 종료) 전략을 live 에서 내린다 — web 정지와 같은 backtested. live 일 때만 바꿔
     * 그사이 사람이 바꾼 상태는 덮지 않는다. 엔진은 트랜잭션 밖에서 부르므로 메서드가 자기 트랜잭션을 연다.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("update Strategy s set s.status = 'backtested', s.updatedAt = CURRENT_TIMESTAMP where s.id = :id and s.status = 'live'")
    fun markNotRunning(id: Int): Int
}
