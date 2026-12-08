package com.quantfolio.event.buyback

import com.quantfolio.common.QuantfolioProperties
import com.quantfolio.domain.TestApp
import com.quantfolio.market.dart.OpenDartClient
import com.quantfolio.market.source.Cooldowns
import com.quantfolio.market.source.SourceQuotaError
import com.quantfolio.test.ContainersConfig
import com.quantfolio.test.FakeExternalHttp
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull

@SpringBootTest(classes = [TestApp::class])
@Import(ContainersConfig::class)
class BuybackCollectorTest(
    @Autowired private val store: BuybackEventStore,
    @Autowired private val jdbc: JdbcTemplate,
) {
    private val clock = Clock.fixed(Instant.parse("2330-03-04T10:00:00Z"), ZoneOffset.UTC) // 19:00 KST
    private val http = FakeExternalHttp()

    @BeforeEach
    fun clean() {
        jdbc.update("DELETE FROM buyback_events WHERE rcept_no LIKE '2330%'")
    }

    private fun collector(apiKey: String = "K") = BuybackCollector(
        OpenDartClient(http, QuantfolioProperties(opendart = QuantfolioProperties.OpenDart(apiKey = apiKey)), Cooldowns(clock), clock),
        store, clock, Duration.ZERO,
    )

    private fun row(no: String, nm: String, stock: String) =
        """{"rcept_no":"$no","corp_code":"00000001","stock_code":"$stock","corp_name":"테스트","report_nm":"$nm","rcept_dt":"23300304"}"""

    private fun listPage(page: Int, total: Int, vararg rows: String) =
        """{"status":"000","page_no":$page,"total_page":$total,"list":[${rows.joinToString(",")}]}"""

    @Test
    fun classifyFollowsH7() {
        val c = BuybackDisclosures::classify
        assertEquals(BuybackKind.direct, c("주요사항보고서(자기주식취득결정)"))
        assertEquals(BuybackKind.trust, c("주요사항보고서(자기주식 취득 신탁계약 체결 결정)"))
        assertNull(c("[기재정정]주요사항보고서(자기주식취득결정)"))
        assertNull(c("주요사항보고서(자회사의 주요경영사항)(자기주식취득결정)"))
        assertNull(c("주요사항보고서(자기주식처분결정)"))
        assertNull(c("주요사항보고서(자기주식취득신탁계약해지결정)"))
        assertNull(c("자기주식취득결과보고서"))
    }

    @Test
    fun entryFloorRules() {
        val rcept = LocalDate.of(2330, 3, 4)
        fun floor(kst: String, backfill: Boolean = false) =
            BuybackDisclosures.entryFloor(rcept, Instant.parse("${kst}+09:00".let { java.time.OffsetDateTime.parse(it).toInstant().toString() }), backfill)
        assertEquals(LocalDate.of(2330, 3, 5), floor("2330-03-04T19:00:00"))
        assertEquals(LocalDate.of(2330, 3, 6), floor("2330-03-06T09:29:00"))
        assertEquals(LocalDate.of(2330, 3, 7), floor("2330-03-06T09:30:00"))
        assertEquals(LocalDate.of(2330, 3, 5), floor("2330-03-06T09:30:00", backfill = true))
    }

    @Test
    fun collectPagesAndSkipsBlankStockCode() {
        http.onText({ it.query["page_no"] == "1" }, body = listPage(1, 2,
            row("23300304000001", "주요사항보고서(자기주식취득결정)", "999991"),
            row("23300304000002", "주요사항보고서(자기주식취득결정)", ""),
            row("23300304000003", "주요사항보고서(자기주식처분결정)", "999992")))
        http.onText({ it.query["page_no"] == "2" }, body = listPage(2, 2,
            row("23300304000004", "주요사항보고서(자기주식 취득 신탁계약 체결 결정)", "999993")))
        val r = collector().collect(LocalDate.of(2330, 3, 1), LocalDate.of(2330, 3, 4), backfill = false)
        assertEquals(CollectResult(calls = 2, seen = 4, inserted = 2), r)
        assertEquals(listOf("23300304000001", "23300304000004"),
            jdbc.queryForList("SELECT rcept_no FROM buyback_events WHERE rcept_no LIKE '2330%' ORDER BY 1", String::class.java))
        val q = http.calls.first().query
        assertEquals("B001", q["pblntf_detail_ty"]); assertEquals("N", q["last_reprt_at"])
        assertEquals("23300301", q["bgn_de"]); assertEquals("23300304", q["end_de"]); assertEquals("100", q["page_count"])
    }

    @Test
    fun collectSplitsIntoThreeMonthWindows() {
        http.onText({ true }, body = """{"status":"013","message":"m"}""")
        val r = collector().collect(LocalDate.of(2330, 1, 1), LocalDate.of(2330, 7, 15), backfill = true)
        assertEquals(CollectResult(3, 0, 0), r)
        assertEquals(listOf("23300101" to "23300331", "23300401" to "23300629", "23300630" to "23300715"),
            http.calls.map { it.query["bgn_de"]!! to it.query["end_de"]!! })
    }

    @Test
    fun collectNoDataIsZeroNotFailure() {
        http.onText({ true }, body = """{"status":"013","message":"m"}""")
        assertEquals(CollectResult(1, 0, 0), collector().collect(LocalDate.of(2330, 3, 1), LocalDate.of(2330, 3, 4), false))
    }

    @Test
    fun collectQuotaThrows() {
        http.onText({ true }, body = """{"status":"020","message":"m"}""")
        assertThrows<SourceQuotaError> { collector().collect(LocalDate.of(2330, 3, 1), LocalDate.of(2330, 3, 4), false) }
    }

    @Test
    fun collectWithoutKeyThrows() {
        assertThrows<IllegalStateException> { collector("").collect(LocalDate.of(2330, 3, 1), LocalDate.of(2330, 3, 4), false) }
    }

    @Test
    fun blankKeyFieldsThrowSchemaError() {
        val nm = "주요사항보고서(자기주식취득결정)"
        for (bad in listOf(row("", nm, "999991"), row("23300304000009", nm, "999991").replace("\"00000001\"", "\"\""), row("23300304000009", nm, "999991").replace("23300304\"}", "\"}"))) {
            http.onText({ true }, body = listPage(1, 1, bad))
            assertThrows<com.quantfolio.market.source.SourceSchemaError> { collector().collect(LocalDate.of(2330, 3, 1), LocalDate.of(2330, 3, 4), false) }
        }
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM buyback_events WHERE rcept_no LIKE '2330%'", Int::class.java))
    }
}
