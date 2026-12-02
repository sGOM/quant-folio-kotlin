package com.quantfolio.worker

import com.quantfolio.alert.AlertPublisher
import com.quantfolio.common.RedisKeys
import com.quantfolio.domain.alert.AlertRepository
import com.quantfolio.domain.market.SectorMapSnapshot
import com.quantfolio.domain.market.SectorMapSnapshotRepository
import com.quantfolio.market.official.LocalTradingDays
import com.quantfolio.market.store.FetchLedger
import com.quantfolio.test.ContainersConfig
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 지난달 = 2031-02(평일 20일, 휴장 없음). 다른 테스트 자료와 겹치지 않게 먼 미래 달을 쓴다. */
@SpringBootTest(properties = ["quantfolio.scheduling.enabled=false"])
@Import(ContainersConfig::class)
class MonthlyReviewTest(
    @Autowired private val sectors: SectorMapSnapshotRepository,
    @Autowired private val ledger: FetchLedger,
    @Autowired private val redis: StringRedisTemplate,
    @Autowired private val alerts: AlertRepository,
    @Autowired private val publisher: AlertPublisher,
    @Autowired private val jdbc: JdbcTemplate,
) {
    private val weekdays = generateSequence(LocalDate.of(2031, 2, 1)) { it.plusDays(1) }.takeWhile { it.monthValue == 2 }
        .filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }.toList()
    private val dart = RedisKeys.workerLastRun("backfill_dart")

    private fun review(now: String = "2031-03-01T00:00:00Z") = // = 03-01 09:00 KST
        MonthlyReview(LocalTradingDays(ledger), sectors, ledger, redis, publisher, Clock.fixed(Instant.parse(now), ZoneId.of("UTC"))).run()

    private fun messages() = alerts.findAll().filter { it.code == "monthly_data_review" }.map { it.message }

    private fun fetch(source: String, key: String, rows: Int, at: String) {
        jdbc.update("delete from external_fetches where source = ? and cache_key = ?", source, key)
        jdbc.update("insert into external_fetches(source, cache_key, row_count, final, fetched_at) values (?, ?, ?, true, ?)", source, key, rows, Timestamp.from(Instant.parse(at)))
    }

    private fun tradingDay(d: LocalDate) = fetch("krx_open", "stk_bydd_trd|${d.toString().replace("-", "")}|KOSPI", 900, "2031-02-28T12:00:00Z")
    private fun untrade(d: LocalDate) = jdbc.update("delete from external_fetches where source = 'krx_open' and cache_key = ?", "stk_bydd_trd|${d.toString().replace("-", "")}|KOSPI")
    private fun sector(d: LocalDate) = sectors.save(SectorMapSnapshot("005930", "KOSPI:13", d))

    /** 모든 항목이 정상인 상태. */
    @BeforeEach
    fun healthy() {
        jdbc.update("delete from alerts where code = 'monthly_data_review'")
        jdbc.update("delete from sector_map_snapshots")
        jdbc.update("delete from external_fetches where source = 'krx_open'")
        weekdays.forEach { tradingDay(it); sector(it) }
        fetch("datagokr", "dividends_full", 100, "2031-02-23T00:00:00Z")
        redis.opsForValue().set(dart, "2031-02-27T20:00:00Z")
        redis.opsForValue().set(RedisKeys.BACKUP_LAST_SUCCESS, "2031-02-28T03:01:00+09:00")
    }

    @Test
    fun `a healthy month is quiet`() {
        assertEquals(mapOf("month" to "2031-02", "abnormal" to 0), review())
        assertEquals(emptyList(), messages())
    }

    @Test
    fun `a trading day without loaded bars is reported once with abnormal items first`() {
        untrade(LocalDate.of(2031, 2, 12))
        jdbc.update("delete from external_fetches where cache_key = 'dividends_full'")
        assertEquals(2, review()["abnormal"])
        val m = messages().single()
        assertTrue("2031-02-12" in m && "19/20" in m, m)
        val lines = m.lines().drop(1)
        assertEquals(listOf(true, true, false, false, false), lines.map { it.startsWith("[이상]") }, m)
    }

    @Test
    fun `a confirmed holiday is not a missing day`() {
        fetch("krx_open", "stk_bydd_trd|20310212|KOSPI", 0, "2031-02-28T12:00:00Z") // 0행·확정 = 휴장
        assertEquals(0, review()["abnormal"])
    }

    @Test
    fun `sector snapshots on fewer than half of the trading days are abnormal`() {
        jdbc.update("delete from sector_map_snapshots")
        weekdays.take(10).forEach { sector(it) }
        assertEquals(0, review()["abnormal"]) // 정확히 절반은 정상
        jdbc.update("delete from sector_map_snapshots where snapshot_date = ?", java.sql.Date.valueOf(weekdays[9]))
        assertEquals(1, review()["abnormal"])
    }

    @Test
    fun `weekend sector snapshots do not hide missing trading days`() {
        jdbc.update("delete from sector_map_snapshots")
        weekdays.take(5).forEach { sector(it) }
        (1..28).map { LocalDate.of(2031, 2, it) }.filter { it !in weekdays }.forEach { sector(it) }
        assertEquals(1, review()["abnormal"])
    }

    @Test
    fun `stale dividends dart and backup are abnormal only past their limits`() {
        fetch("datagokr", "dividends_full", 100, "2031-02-15T00:01:00Z") // 13일 23시간 59분 전
        redis.opsForValue().set(dart, "2031-02-22T00:01:00Z") // 6일 23시간 59분 전
        redis.opsForValue().set(RedisKeys.BACKUP_LAST_SUCCESS, "2031-02-22T09:01:00+09:00")
        assertEquals(0, review()["abnormal"])
        fetch("datagokr", "dividends_full", 100, "2031-02-14T23:59:00Z")
        redis.opsForValue().set(dart, "2031-02-21T23:59:00Z")
        redis.opsForValue().set(RedisKeys.BACKUP_LAST_SUCCESS, "2031-02-22T08:59:00+09:00")
        assertEquals(3, review()["abnormal"])
    }

    @Test
    fun `items with no record at all are abnormal`() {
        jdbc.update("delete from external_fetches where cache_key = 'dividends_full'")
        redis.delete(listOf(dart, RedisKeys.BACKUP_LAST_SUCCESS))
        assertEquals(3, review()["abnormal"])
        assertEquals(3, messages().single().lines().count { "기록 없음" in it })
    }

    @Test
    fun `an unreadable value is a failed check and the other items are still checked`() {
        redis.opsForValue().set(dart, "깨진 값")
        redis.delete(RedisKeys.BACKUP_LAST_SUCCESS)
        assertEquals(2, review()["abnormal"])
        val m = messages().single()
        assertEquals(1, m.lines().count { "확인 실패" in it }, m)
        assertEquals(1, m.lines().count { "기록 없음" in it }, m)
    }

    @Test
    fun `the month is taken from kst and january looks back to december`() {
        assertEquals("2031-02", review("2031-02-28T15:30:00Z")["month"]) // KST 03-01 00:30
        assertEquals("2031-01", review("2031-02-28T14:30:00Z")["month"]) // KST 02-28 23:30
        assertEquals("2030-12", review("2031-01-01T00:00:00Z")["month"])
    }
}
