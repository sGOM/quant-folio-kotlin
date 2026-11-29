package com.quantfolio.worker

import com.quantfolio.alert.AlertPublisher
import com.quantfolio.common.MarketClock
import com.quantfolio.common.RedisKeys
import com.quantfolio.domain.alert.AlertSeverity
import com.quantfolio.domain.market.SectorMapSnapshotRepository
import com.quantfolio.market.official.DividendIngest
import com.quantfolio.market.official.LocalTradingDays
import com.quantfolio.market.store.FetchLedger
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.YearMonth

/**
 * 월간 데이터 점검 — "워커는 도는데 자료가 비는 것"을 사람에게 넘긴다(업종 스냅샷이 3주 넘게 비어 있었지만 알림이 없었다).
 * 이상이 있을 때만 알림 한 건. 워커 정지 자체는 엔진의 `BackupFreshness` 가 본다. 조회만 하고 아무것도 고치지 않는다.
 * 가설 성과는 보지 않는다 — 확인 구간을 소모한다(설계 2026-11-29).
 */
@Component
class MonthlyReview(
    private val days: LocalTradingDays,
    private val sectors: SectorMapSnapshotRepository,
    private val ledger: FetchLedger,
    private val redis: StringRedisTemplate,
    private val alerts: AlertPublisher,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private class Item(val abnormal: Boolean, val text: String)

    /** 지난달(KST)을 점검한다. 결과: `month`(yyyy-MM)·`abnormal`(이상 항목 수). */
    fun run(): Map<String, Any?> {
        val month = YearMonth.from(MarketClock.todayKst(clock)).minusMonths(1)
        val items = listOf(
            item("주식 일봉") { dailyBars(month) },
            item("업종 스냅샷") { sectorSnapshots(month) },
            item("배당 적재") { age(ledger.get(DividendIngest.SOURCE, DividendIngest.LEDGER_KEY)?.fetchedAt, 14) },
            item("DART 백필") { age(redis.opsForValue().get(RedisKeys.workerLastRun("backfill_dart"))?.let(Instant::parse), 7) },
            item("DB 백업") { age(redis.opsForValue().get(RedisKeys.BACKUP_LAST_SUCCESS)?.let { OffsetDateTime.parse(it).toInstant() }, 7) },
        ).sortedByDescending { it.abnormal }
        val abnormal = items.count { it.abnormal }
        val message = "월간 데이터 점검 $month: 이상 ${abnormal}건\n" + items.joinToString("\n") { (if (it.abnormal) "[이상] " else "") + it.text }
        if (abnormal > 0) alerts.publish(null, 0, AlertSeverity.warning, message, "monthly_data_review") else log.info(message)
        return linkedMapOf("month" to month.toString(), "abnormal" to abnormal)
    }

    /** 조회 실패는 '자료 없음'과 다른 사건이다 — 따로 적고 나머지 항목은 계속한다. */
    private fun item(name: String, check: () -> Item): Item = try {
        check().let { Item(it.abnormal, "$name: ${it.text}") }
    } catch (e: Exception) {
        log.warn("월간 점검 항목 실패: {}", name, e)
        Item(true, "$name: 확인 실패(${e.message})")
    }

    private fun dailyBars(month: YearMonth): Item {
        val expected = days.expected(month.atDay(1), month.atEndOfMonth())
        val missing = expected.filter { days.isTradingDay(it) != true }
        val tail = if (missing.isEmpty()) "" else " — 빠진 날 " + missing.take(5).joinToString() + if (missing.size > 5) " 외 ${missing.size - 5}일" else ""
        return Item(missing.isNotEmpty(), "거래일 ${expected.size - missing.size}/${expected.size}$tail")
    }

    /** 주말에도 스냅샷이 생기므로 거래일에 있는 것만 센다. */
    private fun sectorSnapshots(month: YearMonth): Item {
        val expected = days.expected(month.atDay(1), month.atEndOfMonth())
        val have = expected.count { sectors.countBySnapshotDate(it) > 0 }
        return Item(have * 2 < expected.size, "거래일 $have/${expected.size}")
    }

    private fun age(last: Instant?, limitDays: Long): Item {
        if (last == null) return Item(true, "기록 없음")
        return Item(Duration.between(last, clock.instant()) > Duration.ofDays(limitDays), "마지막 ${last.atZone(MarketClock.KST).toLocalDate()}")
    }
}
