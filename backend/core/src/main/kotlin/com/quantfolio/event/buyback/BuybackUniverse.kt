package com.quantfolio.event.buyback

import com.quantfolio.common.MarketClock
import com.quantfolio.common.RedisKeys
import com.quantfolio.market.official.LocalTradingDays
import com.quantfolio.market.official.MarketDataNotLoaded
import com.quantfolio.market.official.contiguousRanges
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/**
 * 유니버스 소스 `KOSDAQ_BUYBACK` — 결정일 [day] 에 자사주 사건으로 보유 중인 종목. 라이브 리밸런싱이 이 목록을 그대로 산다.
 * 모르는 것을 빈 목록·일부 목록으로 돌려주지 않는다: 수집 미확인·판정 보류·거래일 원장 결측은 모두 [MarketDataNotLoaded](주문 없음).
 * 보유 판정은 원장 거래일로 센다: n = [entry_floor, day) 의 거래일 수, n < 126 이면 보유(126 이면 그날 09:30 매도 = 빠짐).
 */
@Component
class BuybackUniverse(
    private val store: BuybackEventStore,
    private val days: LocalTradingDays,
    private val redis: StringRedisTemplate,
) {
    /** 종목코드 오름차순. */
    fun members(day: LocalDate): List<String> {
        val prev = days.previous(day) ?: throw unknownDays(day.minusDays(10), day.minusDays(1), nearestOnly = true)
        requireCollected(prev)
        val open = store.openFrom(day)
        if (open.any { it.status == BuybackStatus.pending }) throw MarketDataNotLoaded(JUDGE_KIND, KEY)
        val adopted = open.filter { it.status == BuybackStatus.adopted }
        if (adopted.isEmpty()) return emptyList()
        val floor = adopted.minOf { it.entryFloor }
        val ledgerDays = days.knownTradingDays(floor, day.minusDays(1)) ?: throw unknownDays(floor, day.minusDays(1), nearestOnly = false)
        return adopted.filter { e -> ledgerDays.count { it >= e.entryFloor } < HOLD_TRADING_DAYS }.map { it.symbol }.distinct().sorted()
    }

    /** 수집 성공 표시가 직전 거래일 18:00 KST 이후여야 한다 — 없거나 읽을 수 없으면 수집 여부를 모르는 것. */
    private fun requireCollected(prev: LocalDate) {
        val marker = redis.opsForValue().get(RedisKeys.workerLastRun(COLLECT_JOB))?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val needed = prev.atTime(LocalTime.of(18, 0)).atZone(MarketClock.KST).toInstant()
        if (marker == null || marker.isBefore(needed)) throw MarketDataNotLoaded(COLLECT_KIND, KEY)
    }

    /**
     * 원장이 모르는 평일을 `trading_days` 결손으로 알린다(엔진의 T-1 조용한 대기 판별이 이 범위를 본다).
     * [nearestOnly] 면 직전 거래일 계산이 막힌 가장 가까운 날 하나(McapUniverse 와 같은 규약).
     */
    private fun unknownDays(from: LocalDate, to: LocalDate, nearestOnly: Boolean): MarketDataNotLoaded {
        if (nearestOnly) {
            val d = days.expected(from, to).lastOrNull() ?: to
            return MarketDataNotLoaded("trading_days", "KOSPI", listOf(d to d))
        }
        val weekdays = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.filter { it.dayOfWeek.value <= 5 }.toList()
        val unknown = weekdays.filter { days.isTradingDay(it) == null }
        return MarketDataNotLoaded("trading_days", "KOSPI", contiguousRanges(unknown, weekdays))
    }

    companion object {
        const val KEY = "KOSDAQ_BUYBACK"

        /** 워커 일일 수집 작업 이름 — 스케줄 기록·수집 시작일·엔진 수집 확인이 모두 이 이름으로 같은 Redis 키를 본다. */
        const val COLLECT_JOB = "collect_buyback"
        const val COLLECT_KIND = "buyback_collect"
        const val JUDGE_KIND = "buyback_judge"
        const val HOLD_TRADING_DAYS = 126
    }
}
