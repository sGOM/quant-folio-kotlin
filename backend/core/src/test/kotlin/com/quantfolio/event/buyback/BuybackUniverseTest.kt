package com.quantfolio.event.buyback

import com.quantfolio.common.RedisKeys
import com.quantfolio.domain.TestApp
import com.quantfolio.market.official.LocalTradingDays
import com.quantfolio.market.official.MarketDataNotLoaded
import com.quantfolio.test.ContainersConfig
import com.quantfolio.test.InMemoryFetchLedger
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@SpringBootTest(classes = [TestApp::class])
@Import(ContainersConfig::class)
class BuybackUniverseTest(
    @Autowired private val store: BuybackEventStore,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val redis: StringRedisTemplate,
) {
    // 공유 DB 의 다른 테스트와 겹치지 않는 먼 미래의 평일 300일(인덱스로 날을 가린다).
    private val days = generateSequence(LocalDate.of(2341, 1, 1)) { it.plusDays(1) }.filter { it.dayOfWeek.value <= 5 }.take(300).toList()
    private val key = RedisKeys.workerLastRun("collect_buyback")

    @BeforeEach
    fun clean() {
        jdbc.update("DELETE FROM buyback_events")
        markAt(Instant.parse("2999-01-01T00:00:00Z")) // 기본은 수집 표시 최신
    }

    private fun markAt(t: Instant) = redis.opsForValue().set(key, t.toString())

    private fun universe(known: List<LocalDate> = days, holidays: List<LocalDate> = emptyList()) =
        BuybackUniverse(store, LocalTradingDays(InMemoryFetchLedger().also { it.trading(known - holidays.toSet()); it.holiday(holidays) }), redis)

    private fun add(no: String, floor: LocalDate, sym: String = "999971", status: BuybackStatus = BuybackStatus.adopted) {
        store.insertIfAbsent(
            BuybackEvent(
                rceptNo = no, corpCode = "00000001", symbol = sym, corpName = "테스트", reportNm = "자기주식취득결정",
                rceptDt = floor.minusDays(1), kind = BuybackKind.direct, fetchedAt = Instant.parse("2341-01-01T00:00:00Z"),
                backfill = false, entryFloor = floor,
            ),
        )
        if (status != BuybackStatus.pending) store.judge(no, status, null, floor)
    }

    @Test
    fun activeForExactly126TradingDays() {
        val u = universe()
        add("23410001", days[10])
        assertEquals(listOf("999971"), u.members(days[10])) // 진입일 당일(n=0)
        assertEquals(listOf("999971"), u.members(days[10 + 125])) // n=125
        assertEquals(emptyList(), u.members(days[10 + 126])) // n=126 — 그날 09:30 매도
    }

    @Test
    fun entryFloorOnHolidayStartsNextTradingDay() {
        val u = universe(holidays = listOf(days[10]))
        add("23410002", days[10])
        assertEquals(listOf("999971"), u.members(days[10])) // 휴장일 결정일(entry_floor ≤ d)도 포함 — 보유 일수는 0
        assertEquals(listOf("999971"), u.members(days[11 + 125])) // 다음 거래일부터 셈: n=125
        assertEquals(emptyList(), u.members(days[11 + 126])) // n=126
    }

    @Test
    fun pendingEventBlocks() {
        add("23410003", days[10], status = BuybackStatus.pending)
        val e = assertFailsWith<MarketDataNotLoaded> { universe().members(days[20]) }
        assertEquals("buyback_judge", e.kind)
    }

    @Test
    fun staleMarkerBlocks() {
        val u = universe()
        val tueIdx = days.indexOfFirst { it.dayOfWeek.value == 2 && days.indexOf(it) > 0 } // 화요일
        val tue = days[tueIdx]
        val mon = days[tueIdx - 1]
        markAt(mon.atTime(17, 59).atZone(java.time.ZoneId.of("Asia/Seoul")).toInstant())
        assertEquals("buyback_collect", assertFailsWith<MarketDataNotLoaded> { u.members(tue) }.kind)
        markAt(mon.atTime(19, 0).atZone(java.time.ZoneId.of("Asia/Seoul")).toInstant())
        assertEquals(emptyList(), u.members(tue))
        // 결정일 월요일 — 직전 거래일은 금요일
        val monDecision = days[tueIdx - 1]
        val fri = days[tueIdx - 2]
        markAt(fri.atTime(19, 0).atZone(java.time.ZoneId.of("Asia/Seoul")).toInstant())
        assertEquals(emptyList(), u.members(monDecision))
    }

    @Test
    fun missingOrBrokenMarkerBlocks() {
        redis.delete(key)
        assertEquals("buyback_collect", assertFailsWith<MarketDataNotLoaded> { universe().members(days[20]) }.kind)
        redis.opsForValue().set(key, "not-a-time")
        assertEquals("buyback_collect", assertFailsWith<MarketDataNotLoaded> { universe().members(days[20]) }.kind)
    }

    @Test
    fun unknownLedgerDayBlocksWithTradingDaysRanges() {
        add("23410004", days[10])
        val u = universe(known = days - days[50].let { setOf(it, days[51]) })
        val e = assertFailsWith<MarketDataNotLoaded> { u.members(days[60]) }
        assertEquals("trading_days", e.kind)
        assertEquals("KOSPI", e.key)
        assertEquals(listOf(days[50] to days[51]), e.missing)
    }

    @Test
    fun unknownPreviousDayIsTradingDaysGap() {
        val e = assertFailsWith<MarketDataNotLoaded> { universe(known = days - setOf(days[59])).members(days[60]) }
        assertEquals("trading_days", e.kind)
        assertEquals(listOf(days[59] to days[59]), e.missing)
    }

    @Test
    fun membersAreSortedAndDistinct() {
        val u = universe()
        add("23410005", days[10], "999973")
        add("23410006", days[11], "999972")
        assertEquals(listOf("999972", "999973"), u.members(days[20]))
    }
}
