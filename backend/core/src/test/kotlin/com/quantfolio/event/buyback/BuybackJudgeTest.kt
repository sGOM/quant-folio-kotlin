package com.quantfolio.event.buyback

import com.quantfolio.domain.TestApp
import com.quantfolio.market.official.LocalTradingDays
import com.quantfolio.market.store.StockDaily
import com.quantfolio.market.store.StockDailyStore
import com.quantfolio.test.ContainersConfig
import com.quantfolio.test.InMemoryFetchLedger
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals

@SpringBootTest(classes = [TestApp::class])
@Import(ContainersConfig::class)
class BuybackJudgeTest(
    @Autowired private val store: BuybackEventStore,
    @Autowired private val daily: StockDailyStore,
    @Autowired private val jdbc: JdbcTemplate,
) {
    // 공유 DB 의 다른 테스트와 겹치지 않는 먼 미래의 평일 700일. 인덱스로 날을 가리킨다.
    private val days = generateSequence(LocalDate.of(2331, 1, 1)) { it.plusDays(1) }.filter { it.dayOfWeek.value <= 5 }.take(700).toList()
    private val sym = "999981"
    private val e0 = 320 // 첫 공시일 인덱스 — 앞에 252거래일 창과 원장 400일 창이 다 들어간다

    private lateinit var judge: BuybackJudge

    @BeforeEach
    fun clean() {
        jdbc.update("DELETE FROM buyback_events") // 남은 pending 이 건수 검증을 흐리지 않게
        days.forEach { daily.delete(it) }
        judge = judgeWith(days)
    }

    private fun judgeWith(known: List<LocalDate>) = BuybackJudge(store, LocalTradingDays(InMemoryFetchLedger().also { it.trading(known) }), daily)

    /** 기본 행(KOSDAQ 보통주, 거래대금 10억, 거래량 10)을 인덱스 0..599 에 적재. [mod] 가 null 을 주면 그날 행을 뺀다. */
    private fun fill(mod: (Int, StockDaily) -> StockDaily? = { _, r -> r }) {
        for (i in 0 until 600) {
            daily.write(days[i], listOf(StockDaily("999982", market = "KOSDAQ", close = 1.0))) // 그날 KOSDAQ 적재가 끝났다는 표시(대상 종목 행이 없는 날 검증용)
            val base = StockDaily(sym, market = "KOSDAQ", close = 100.0, marketCap = 100_000_000_000L, volume = 10, tradingValue = 1_000_000_000L, stockKind = "보통주")
            mod(i, base)?.let { daily.write(days[i], listOf(it)) }
        }
    }

    private fun file(no: String, idx: Int, kind: BuybackKind = BuybackKind.direct) = store.insertIfAbsent(
        BuybackEvent(
            rceptNo = no, corpCode = "00000001", symbol = sym, corpName = "테스트", reportNm = "자기주식취득결정",
            rceptDt = days[idx], kind = kind, fetchedAt = Instant.parse("2331-01-01T00:00:00Z"), backfill = false, entryFloor = days[idx].plusDays(1),
        ),
    )

    private fun event(no: String) = store.bySymbol(sym).single { it.rceptNo == no }

    private fun assertJudged(no: String, status: BuybackStatus, reason: String?) {
        val e = event(no)
        assertEquals(status to reason, e.status to e.reason, no)
    }

    @Test
    fun `eligible event adopted with asOf previous trading day`() {
        fill()
        file("J1", e0)
        assertEquals(JudgeResult(1, 0, 0, 0), judge.judgePending())
        assertJudged("J1", BuybackStatus.adopted, null)
        assertEquals(days[e0 - 1], event("J1").asOf)
    }

    @Test
    fun `value just below threshold ineligible`() {
        fill { i, r -> if (i == e0 - 10) r.copy(tradingValue = 0) else r } // 20일 중 하루 0 → 평균 9.5억
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.ineligible, "low_value")
    }

    @Test
    fun `missing row counts as zero value`() {
        fill { i, r -> if (i == e0 - 10) null else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.ineligible, "low_value")
    }

    @Test
    fun `valid days 119 ineligible`() {
        fill { i, r -> if (i in (e0 - 252) until (e0 - 252 + 133)) r.copy(volume = 0) else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.ineligible, "few_valid_days")
    }

    @Test
    fun `valid days 120 adopted`() {
        fill { i, r -> if (i in (e0 - 252) until (e0 - 252 + 132)) r.copy(volume = 0) else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.adopted, null)
    }

    @Test
    fun `kind filled from last value within 30 days`() {
        val asOf = days[e0 - 1]
        fill { i, r -> if (i < e0 && days[i] > asOf.minusDays(25)) r.copy(stockKind = null) else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.adopted, null)
    }

    @Test
    fun `empty string kind on asOf is filled like null`() {
        val asOf = days[e0 - 1]
        fill { i, r -> if (i < e0 && days[i] > asOf.minusDays(25)) r.copy(stockKind = "") else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.adopted, null)
    }

    @Test
    fun `kind exactly 30 days before asOf still counts`() {
        val asOf = days[e0 - 1]
        val edge = asOf.minusDays(30)
        assertEquals(true, edge in days) // 평일이어야 경계를 정확히 잰다
        fill { i, r -> if (i < e0 && days[i] > edge) r.copy(stockKind = null) else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.adopted, null)
    }

    @Test
    fun `kind older than 30 days is not common`() {
        val asOf = days[e0 - 1]
        fill { i, r -> if (i < e0 && days[i] > asOf.minusDays(31)) r.copy(stockKind = null) else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.ineligible, "not_common")
    }

    @Test
    fun `kospi on asOf ineligible`() {
        fill { i, r -> if (i == e0 - 1) r.copy(market = "KOSPI") else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.ineligible, "not_kosdaq")
    }

    @Test
    fun `no price on asOf ineligible`() {
        fill { i, r -> if (i == e0 - 1) null else r }
        file("J1", e0)
        judge.judgePending()
        assertJudged("J1", BuybackStatus.ineligible, "no_price")
    }

    @Test
    fun `second filing at 126 trading days is duplicate and at 127 proceeds`() {
        fill()
        file("J1", e0)
        file("J2", e0 + 126)
        file("J3", e0 + 126 + 127) // J2 는 중복이라 기준이 아니다 → J1 에서 253일, 판정 진행
        assertEquals(JudgeResult(2, 1, 0, 0), judge.judgePending())
        assertJudged("J2", BuybackStatus.duplicate, "duplicate")
        assertJudged("J3", BuybackStatus.adopted, null)

        // 127일째
        jdbc.update("DELETE FROM buyback_events")
        file("K1", e0)
        file("K2", e0 + 127)
        judge.judgePending()
        assertJudged("K2", BuybackStatus.adopted, null)
    }

    @Test
    fun `ineligible filing still blocks later one`() {
        fill { _, r -> r.copy(tradingValue = 0) }
        file("J1", e0)
        file("J2", e0 + 50)
        assertEquals(JudgeResult(0, 1, 1, 0), judge.judgePending())
        assertJudged("J1", BuybackStatus.ineligible, "low_value")
        assertJudged("J2", BuybackStatus.duplicate, "duplicate")
    }

    @Test
    fun `same day two filings adopt one`() {
        fill()
        file("J2", e0, BuybackKind.trust)
        file("J1", e0)
        assertEquals(JudgeResult(1, 1, 0, 0), judge.judgePending())
        assertJudged("J1", BuybackStatus.adopted, null)
        assertJudged("J2", BuybackStatus.duplicate, "duplicate")
    }

    @Test
    fun `earlier filing arriving late is late_overlap`() {
        fill()
        file("J1", e0 + 3)
        judge.judgePending()
        file("J0", e0)
        assertEquals(JudgeResult(0, 1, 0, 0), judge.judgePending())
        assertJudged("J0", BuybackStatus.duplicate, "late_overlap")
        assertJudged("J1", BuybackStatus.adopted, null)
    }

    @Test
    fun `asOf with kospi rows but no kosdaq rows stays pending`() {
        fill()
        daily.delete(days[e0 - 1])
        daily.write(days[e0 - 1], listOf(StockDaily("999983", market = "KOSPI", close = 1.0))) // KOSPI 만 적재된 날
        file("J1", e0)
        assertEquals(JudgeResult(0, 0, 0, 1), judge.judgePending())
        assertJudged("J1", BuybackStatus.pending, null)
    }

    @Test
    fun `kosdaq rows missing inside 20 day window stays pending`() {
        fill()
        daily.delete(days[e0 - 10]) // 창 안 하루가 통째로 비었다(KOSDAQ 미적재)
        file("J1", e0)
        assertEquals(JudgeResult(0, 0, 0, 1), judge.judgePending())
    }

    @Test
    fun `old unknown weekday does not block a filing more than 400 calendar days later`() {
        fill()
        file("J1", 290) // 채택 여부는 무관 — 중복이 아닌 확정 건이면 된다
        judge.judgePending()
        val l = event("J1").rceptDt
        file("J2", 585) // J1 에서 달력 400일 초과
        assertEquals(true, java.time.temporal.ChronoUnit.DAYS.between(l, days[585]) > 400)
        // J1 접수일 근처의 평일 하나를 원장에서 지운다 — 짧은 거리라면 J2 가 보류됐을 것
        val unknown = days[295]
        val r = judgeWith(days - unknown).judgePending()
        assertEquals(0, r.stillPending)
        assertEquals(true, event("J2").status != BuybackStatus.pending)
        assertEquals(true, event("J2").reason != "duplicate")
    }

    @Test
    fun `unknown ledger day keeps pending`() {
        fill()
        file("J1", e0)
        val unknown = days[e0 - 100]
        val r = judgeWith(days - unknown).judgePending()
        assertEquals(JudgeResult(0, 0, 0, 1), r)
        assertJudged("J1", BuybackStatus.pending, null)
    }

    @Test
    fun `later filing waits while earlier one is pending`() {
        fill()
        file("J1", e0)
        file("J2", e0 + 200)
        val unknown = days[e0 - 100]
        assertEquals(JudgeResult(0, 0, 0, 2), judgeWith(days - unknown).judgePending())
        assertJudged("J2", BuybackStatus.pending, null)
    }
}
