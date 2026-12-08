package com.quantfolio.event.buyback

import com.quantfolio.common.MarketClock
import com.quantfolio.market.dart.OpenDartClient
import com.quantfolio.market.source.SourceSchemaError
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** 공시 제목 해석과 진입 기준일 계산(H7 `parse_list` 와 같은 분류). */
object BuybackDisclosures {
    private val CUTOFF = LocalTime.of(9, 30)

    /** 공백을 지운 제목으로 판정. 정정(`[`)·자회사·처분·해지·결과보고서는 null. */
    fun classify(reportNm: String): BuybackKind? {
        val nm = reportNm.replace(" ", "")
        if (nm.startsWith("[") || "자회사" in nm) return null
        return when {
            "자기주식취득결정" in nm -> BuybackKind.direct
            "자기주식취득신탁계약체결결정" in nm -> BuybackKind.trust
            else -> null
        }
    }

    /** max(접수일+1, 수집일(09:30 전 수집) 또는 수집일+1(이후)). 과거 적재분은 접수일+1. */
    fun entryFloor(rceptDt: LocalDate, fetchedAt: Instant, backfill: Boolean): LocalDate {
        val next = rceptDt.plusDays(1)
        if (backfill) return next
        val kst = fetchedAt.atZone(MarketClock.KST)
        val fetchFloor = if (kst.toLocalTime() < CUTOFF) kst.toLocalDate() else kst.toLocalDate().plusDays(1)
        return maxOf(next, fetchFloor)
    }
}

data class CollectResult(val calls: Int, val seen: Int, val inserted: Int)

/** OpenDART 공시목록(B001 주요사항보고) 에서 자사주 취득 결정을 모아 저장한다. */
@Component
class BuybackCollector(
    private val dart: OpenDartClient,
    private val store: BuybackEventStore,
    private val clock: Clock,
    private val pause: Duration = Duration.ofSeconds(1),
) {
    private val ymd = DateTimeFormatter.BASIC_ISO_DATE

    /** 실패는 DataSourceError 그대로. 키 미설정은 "0건"이 아니라 IllegalStateException. */
    fun collect(from: LocalDate, to: LocalDate, backfill: Boolean): CollectResult {
        if (!dart.enabled()) throw IllegalStateException("OpenDART 미설정")
        var calls = 0
        var seen = 0
        var inserted = 0
        var a = from
        while (a <= to) {
            val e = minOf(a.plusDays(WINDOW_DAYS), to)
            var page = 1
            var total = 1
            while (page <= total) {
                if (calls > 0 && !pause.isZero) Thread.sleep(pause)
                val data = dart.get("list.json", linkedMapOf(
                    "bgn_de" to a.format(ymd), "end_de" to e.format(ymd), "pblntf_detail_ty" to "B001",
                    "last_reprt_at" to "N", "page_no" to page.toString(), "page_count" to "100",
                ))
                calls++
                if (data == null) break // 013 무자료 — 이 구간은 0건
                total = data.path("total_page").asInt(1)
                val list = data.path("list")
                for (i in 0 until list.size()) {
                    val r = list.get(i)
                    seen++
                    val symbol = r.path("stock_code").asString("").trim()
                    val nm = r.path("report_nm").asString("")
                    val kind = BuybackDisclosures.classify(nm)
                    if (symbol.isEmpty() || kind == null) continue
                    val rceptNo = r.path("rcept_no").asString("")
                    val corpCode = r.path("corp_code").asString("")
                    val rceptDtText = r.path("rcept_dt").asString("")
                    if (rceptNo.isBlank() || corpCode.isBlank() || rceptDtText.isBlank()) {
                        throw SourceSchemaError("opendart", "자사주 공시 행에 rcept_no/corp_code/rcept_dt 가 비었다: $nm")
                    }
                    val rceptDt = LocalDate.parse(rceptDtText, ymd)
                    val fetchedAt = clock.instant()
                    if (store.insertIfAbsent(BuybackEvent(
                            rceptNo = rceptNo, corpCode = corpCode,
                            symbol = symbol, corpName = r.path("corp_name").asString(""), reportNm = nm, rceptDt = rceptDt,
                            kind = kind, fetchedAt = fetchedAt, backfill = backfill,
                            entryFloor = BuybackDisclosures.entryFloor(rceptDt, fetchedAt, backfill),
                        ))) inserted++
                }
                page++
            }
            a = e.plusDays(1)
        }
        return CollectResult(calls, seen, inserted)
    }

    private companion object {
        const val WINDOW_DAYS = 89L // h7_dart.windows 와 같은 간격
    }
}
