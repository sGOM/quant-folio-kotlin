package com.quantfolio.event.buyback

import com.quantfolio.market.official.LocalTradingDays
import com.quantfolio.market.store.StockDailyStore
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.temporal.ChronoUnit

data class JudgeResult(val adopted: Int, val duplicate: Int, val ineligible: Int, val stillPending: Int)

/**
 * pending 공시의 중복·자격 판정 — H7(`research/h7_rules.py` 의 `first_events`·`eligibility`) 그대로.
 * 원장이 모르는 날이 걸리면 추측하지 않고 pending 으로 남긴다.
 */
@Component
class BuybackJudge(
    private val store: BuybackEventStore,
    private val days: LocalTradingDays,
    private val daily: StockDailyStore,
) {
    private sealed interface Verdict {
        data object Pending : Verdict
        data class Done(val status: BuybackStatus, val reason: String?, val asOf: LocalDate? = null) : Verdict
    }

    fun judgePending(): JudgeResult {
        var adopted = 0
        var duplicate = 0
        var ineligible = 0
        var stillPending = 0
        for (e in store.pending()) { // rcept_dt, rcept_no 순 — 앞 건의 판정이 뒤 건의 입력이 된다
            when (val v = judge(e)) {
                Verdict.Pending -> stillPending++
                is Verdict.Done -> {
                    store.judge(e.rceptNo, v.status, v.reason, v.asOf)
                    when (v.status) {
                        BuybackStatus.adopted -> adopted++
                        BuybackStatus.duplicate -> duplicate++
                        else -> ineligible++
                    }
                }
            }
        }
        return JudgeResult(adopted, duplicate, ineligible, stillPending)
    }

    private fun judge(e: BuybackEvent): Verdict {
        val siblings = store.bySymbol(e.symbol) // rcept_dt, rcept_no 순
        val at = siblings.indexOfFirst { it.rceptNo == e.rceptNo }
        val earlier = siblings.subList(0, at)
        if (earlier.any { it.status == BuybackStatus.pending }) return Verdict.Pending

        // first_events: 마지막으로 남은(duplicate 아닌) 건과 126거래일 안이면 중복. 거리 = [L.rcept, rcept) 의 거래일 수.
        val last = earlier.lastOrNull { it.status != BuybackStatus.duplicate }
        if (last != null) {
            val gap = tradingDaysBetween(last.rceptDt, e.rceptDt) ?: return Verdict.Pending
            if (gap <= GAP_DAYS) return Verdict.Done(BuybackStatus.duplicate, "duplicate")
        }
        // 늦게 들어온 더 이른 공시: 이미 채택된 뒷 건과 126거래일 안이면 버린다(보유 기간이 겹치지 않게).
        val next = siblings.subList(at + 1, siblings.size).firstOrNull { it.status == BuybackStatus.adopted }
        if (next != null) {
            val gap = tradingDaysBetween(e.rceptDt, next.rceptDt) ?: return Verdict.Pending
            if (gap <= GAP_DAYS) return Verdict.Done(BuybackStatus.duplicate, "late_overlap")
        }
        return eligibility(e)
    }

    /** [from, to) 의 거래일 수. from ≥ to 이면 0(같은 날 공시). 원장이 모르면 null. */
    private fun tradingDaysBetween(from: LocalDate, to: LocalDate): Int? {
        // 달력 400일 초과는 거래일로 126 을 확실히 넘는다 — 오래된 모르는 평일이 새 공시를 영영 막지 않게 원장을 보지 않는다.
        if (ChronoUnit.DAYS.between(from, to) > FAR_CALENDAR_DAYS) return Int.MAX_VALUE
        return days.knownTradingDays(from, to.minusDays(1))?.size
    }

    private fun eligibility(e: BuybackEvent): Verdict {
        val asOf = days.previous(e.rceptDt) ?: return Verdict.Pending
        val window = days.knownTradingDays(asOf.minusDays(WINDOW_CALENDAR_DAYS), asOf) ?: return Verdict.Pending
        // 거래일 원장은 KOSPI 키만 본다 — KOSDAQ 행이 아직 안 들어온 날을 "행 없음(no_price 등)"으로 영구 판정하지 않고 보류한다.
        val loaded = daily.kosdaqDates(window.takeLast(VALUE_DAYS).first(), asOf)
        if (!loaded.containsAll(window.takeLast(VALUE_DAYS))) return Verdict.Pending
        val rows = daily.readSymbol(e.symbol, asOf.minusDays(WINDOW_CALENDAR_DAYS), asOf).toMap()

        fun no(reason: String) = Verdict.Done(BuybackStatus.ineligible, reason, asOf)
        val row = rows[asOf]
        if (row == null || row.close == null || row.marketCap == null) return no("no_price")
        if (row.market != "KOSDAQ") return no("not_kosdaq")
        // 주권 종류: asOf 이하 30일(달력) 안의 마지막 비어 있지 않은 값(H7 의 `not stock_kind` — 빈 문자열도 빈칸). 없으면 보통주가 아니다.
        val kind = rows.filterKeys { !it.isBefore(asOf.minusDays(KIND_FILL_DAYS)) }.entries.sortedBy { it.key }.lastOrNull { !it.value.stockKind.isNullOrBlank() }?.value?.stockKind
        if (kind != COMMON_STOCK) return no("not_common")
        // 행이 없는 날은 0. 252거래일 창이 모자라면 있는 만큼(H7 의 누적합과 같다), 20일 평균은 항상 20 으로 나눈다.
        val last252 = window.takeLast(VALID_DAYS)
        val value20 = window.takeLast(VALUE_DAYS).sumOf { (rows[it]?.tradingValue ?: 0L).toDouble() } / VALUE_DAYS
        if (value20 < MIN_VALUE) return no("low_value")
        if (last252.count { (rows[it]?.volume ?: 0L) > 0 } < MIN_VALID) return no("few_valid_days")
        return Verdict.Done(BuybackStatus.adopted, null, asOf)
    }

    private companion object {
        const val GAP_DAYS = 126
        const val FAR_CALENDAR_DAYS = 400L
        const val VALUE_DAYS = 20
        const val VALID_DAYS = 252
        const val MIN_VALID = 120
        const val MIN_VALUE = 1e9
        const val KIND_FILL_DAYS = 30L
        const val WINDOW_CALENDAR_DAYS = 400L
        const val COMMON_STOCK = "보통주"
    }
}
