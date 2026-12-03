package com.quantfolio.event.buyback

import com.quantfolio.domain.TestApp
import com.quantfolio.test.ContainersConfig
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(classes = [TestApp::class])
@Import(ContainersConfig::class)
class BuybackEventStoreTest(
    @Autowired private val store: BuybackEventStore,
    @Autowired private val jdbc: JdbcTemplate,
) {
    // 공유 DB 의 다른 테스트와 겹치지 않는 먼 미래 날짜.
    private val d = LocalDate.of(2335, 6, 10)

    @BeforeEach
    fun clean() {
        jdbc.update("DELETE FROM buyback_events WHERE rcept_no LIKE '2335%'")
    }

    private fun ev(no: String, floor: LocalDate = d, symbol: String = "999991") = BuybackEvent(
        rceptNo = no, corpCode = "00000001", symbol = symbol, corpName = "테스트", reportNm = "자기주식취득결정",
        rceptDt = floor.minusDays(1), kind = BuybackKind.direct, fetchedAt = Instant.parse("2335-06-10T00:00:00Z"),
        backfill = false, entryFloor = floor,
    )

    @Test
    fun `insert is idempotent by rceptNo`() {
        assertTrue(store.insertIfAbsent(ev("23350610000001")))
        assertFalse(store.insertIfAbsent(ev("23350610000001")))
        assertEquals(1, store.bySymbol("999991").count { it.rceptNo == "23350610000001" })
    }

    @Test
    fun `judge only updates pending`() {
        store.insertIfAbsent(ev("23350610000002"))
        store.judge("23350610000002", BuybackStatus.adopted, null, d)
        store.judge("23350610000002", BuybackStatus.duplicate, "x", null)
        val e = store.bySymbol("999991").single { it.rceptNo == "23350610000002" }
        assertEquals(BuybackStatus.adopted, e.status)
        assertEquals(d, e.asOf)
    }

    @Test
    fun `openFrom filters by entry floor and status`() {
        store.insertIfAbsent(ev("23350610000003", d))
        store.insertIfAbsent(ev("23350610000004", d.plusDays(1)))
        store.insertIfAbsent(ev("23350610000005", d))
        store.insertIfAbsent(ev("23350610000006", d))
        store.insertIfAbsent(ev("23350610000007", d.minusDays(401)))
        store.judge("23350610000005", BuybackStatus.duplicate, "dup", null)
        store.judge("23350610000006", BuybackStatus.ineligible, "inel", null)
        val nos = store.openFrom(d).map { it.rceptNo }.filter { it.startsWith("2335") }
        assertEquals(listOf("23350610000003"), nos)
    }
}
