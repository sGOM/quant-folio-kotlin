package com.quantfolio.engine

import com.quantfolio.backtest.PriceData
import com.quantfolio.backtest.Signals
import com.quantfolio.common.MarketClock
import com.quantfolio.common.RedisKeys
import com.quantfolio.domain.alert.AlertSeverity
import com.quantfolio.market.official.MarketDataNotLoaded
import com.quantfolio.market.store.Bar
import com.quantfolio.quant.Series
import com.quantfolio.quant.pyFixed
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.MathContext
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * 단일종목 live 전략 실행기(원본 `engine/runner.py`): 과거 일봉 시드(KST 날짜마다) → 30초마다 현재가로 오늘 봉 갱신 → 신호 평가 → 주문.
 * 우선순위: 리스크 손절(RiskLimit) → config 익절/손절/트레일링 → 신호. 신호는 백테스트와 같은 [Signals].
 * 현재가는 실시간 캐시 우선, 없으면 REST. 0 이하·결측은 "유효 시세 없음"으로 그 틱을 건너뛴다(0 으로 흘리면 −100% 폭락으로 오독).
 */
class StrategyRunner(strategyId: Int, ctx: RunnerContext) : BaseRunner(strategyId, ctx) {
    override val log = LoggerFactory.getLogger("engine.runner")!!
    override val label = "전략"
    override val tickWord = "tick"
    override val pollIntervalSec = 30L
    override val tickTimeoutSec = 120L

    private var bars: List<Bar> = emptyList()
    private var ohlc = false
    /** 마지막으로 시드한 KST 날짜 — 러너는 몇 달 살아 있어 날짜가 바뀌면 다시 읽는다(안 그러면 기동 뒤 일봉이 빠진 시계열로 신호를 낸다). */
    private var seededOn: LocalDate? = null
    private var gapAlerted = false
    private lateinit var symbol: String

    override fun onLoad() {
        symbol = cfg["symbol"].toString()
        ohlc = Signals.requiresOhlc(cfg)
    }

    override fun logStart() = log.info("전략 {} 실행 시작 ({})", strategyId, symbol)

    /**
     * 지표용 과거 일봉 시드(로컬만). 거래일 누락이면 [MarketDataNotLoaded] - 틱마다 재시도해 늦게 들어온 데이터를 집는다.
     * 커버리지 창은 필요 봉 수의 3배 달력일(리밸런싱 시드와 같은 기준) - 로드 창(8배)보다 좁혀 불필요하게 깊은 이력을 요구하지 않는다.
     */
    private fun seed() {
        val needBars = Signals.minPeriods(cfg)
        val end = ctx.clock.instant()
        val start = end.minus(Duration.ofDays(needBars * 4L * 2))
        ctx.market.coverage.require(symbol, end.minus(Duration.ofDays(needBars * 3L)).atZone(ZoneOffset.UTC).toLocalDate(), ctx.common.lastBusinessDay())
        bars = localBars(symbol, start, end, needBars + 1, "시드")
    }

    /**
     * 오늘(KST) 시드 시도. 못 했으면 false - 이력 없이도 리스크 손절·익절은 현재가·평단만으로 계속 동작한다.
     * 날짜가 바뀌면 전날 시드는 쓰지 않는다 - 새 날의 시드가 될 때까지 신호 매매는 멈춘다(dataReadyBy 전 T-1 대기도 같은 경로).
     */
    private fun trySeed(): Boolean {
        val today = MarketClock.todayKst(ctx.clock)
        if (seededOn == today) return true
        try {
            seed()
            seededOn = today
            gapAlerted = false
        } catch (e: MarketDataNotLoaded) {
            if (awaitingPreviousDay(e)) {
                log.info("전략 {} 직전 거래일 데이터 적재 대기 중(dataReadyBy 전) - 신호 매매 없이 넘김, 경보 없음: {}", strategyId, e.message)
            } else {
                alertGap(e)
            }
        }
        return seededOn == today
    }

    /** 시장데이터 미적재 critical - 에피소드당 한 번, 시드가 성공하면 초기화. */
    private fun alertGap(e: MarketDataNotLoaded) {
        log.error("전략 {} 시장데이터 미적재 - 신호 매매 중단(리스크 손절·익절은 유지): {}", strategyId, e.message)
        if (gapAlerted) return
        gapAlerted = true
        ctx.alerts.publish(userId, strategyId, AlertSeverity.critical, "일봉 이력이 적재되지 않아 이 전략의 신호 매매를 중단합니다(보유 종목의 손절·익절은 계속 동작): ${e.message}. 데이터 적재 후 다음 틱에서 재시도합니다.", "market_data_not_loaded")
    }

    private fun currentPrice(): BigDecimal? {
        ctx.redis.opsForValue().get(RedisKeys.price(symbol))?.let { cached ->
            val px = runCatching { BigDecimal(cached) }.getOrNull()
            if (px != null) {
                if (px.signum() > 0) return px
                log.warn("{} 가격 캐시 값이 비정상({}) — REST 폴백", symbol, px)
            }
        }
        val q = try {
            broker.getQuote(symbol)
        } catch (e: Exception) {
            log.warn("{} 현재가 조회 실패: {}", symbol, e.message)
            return null
        }
        if (q.price.signum() <= 0) {
            log.warn("{} 현재가가 0 이하({}) — 유효 시세 없음으로 보고 이번 틱 건너뜀", symbol, q.price)
            return null
        }
        return q.price
    }

    /** 시드 + 오늘(KST) 봉(현재가 반영). 원본 `date.today()` 는 UTC 였지만 장중엔 날짜가 같아 매매 영향은 없었다(migration-notes #6). */
    private fun dataWithToday(px: Double): PriceData {
        val today = MarketClock.todayKst(ctx.clock)
        val rows = bars.associateBy { it.date }.toSortedMap()
        val prev = rows[today]
        rows[today] = if (ohlc && prev != null) {
            Bar(prev.time, prev.open, maxOf(prev.high, px), minOf(prev.low, px), px, prev.volume)
        } else {
            Bar(today.atStartOfDay().toInstant(ZoneOffset.UTC), px, px, px, px, 0)
        }
        val idx = rows.keys.toList()
        fun col(f: (Bar) -> Double) = Series(idx, DoubleArray(idx.size) { f(rows.getValue(idx[it])) })
        return if (ohlc) PriceData.ohlcv(col { it.open }, col { it.high }, col { it.low }, col { it.close }, col { it.volume.toDouble() }) else PriceData.close(col { it.close })
    }

    override fun tickOnce() {
        if (!ctx.calendar.isMarketOpen(MarketClock.nowKst(ctx.clock))) return
        val ready = trySeed()
        val price = currentPrice() ?: return
        val data = if (ready) dataWithToday(price.toDouble()) else null
        val sig = data?.let { Signals.latestSignal(it, cfg) }
        val barTs = MarketClock.todayKst(ctx.clock).toString()
        val (acquired, _) = withPositionLock(symbol) { decide(price, data, sig, barTs) }
        if (!acquired) log.info("포지션 락 경합 — 이번 tick 건너뜀 ({})", symbol)
    }

    private fun decide(price: BigDecimal, data: PriceData?, sig: String?, barTs: String) {
        val held = holdingQty(symbol)
        if (held.signum() > 0 && ctx.risk.checkStopLoss(userId!!, strategyId, symbol, price, accountKey)) {
            clearTrail()
            doSell(price, "$barTs:stop", stopLossReason(price), held)
            return
        }
        if (held.signum() > 0) {
            configExit(price)?.let { (kind, reason) ->
                clearTrail()
                doSell(price, "$barTs:$kind", reason, held)
                return
            }
        } else {
            clearTrail()
        }
        if (sig == "buy" && held.signum() <= 0) {
            val daily = ctx.risk.checkDailyLoss(userId!!, strategyId, mapOf(symbol to price), accountKey)
            if (!daily.approved) {
                log.info("매수 차단: {}", daily.reason)
                return
            }
            val decision = ctx.risk.evaluateBuy(userId!!, strategyId, symbol, price, BigDecimal(cfg["cash"]?.toString() ?: "10000000"), accountKey)
            if (decision.approved) {
                val reason = signalReason(data!!, "buy") +
                    " · 진입 ${grouped(decision.qty)}주 @ ${won(price.toDouble())}(약 ${won(decision.qty * price.toDouble())}원)"
                place(symbol, "buy", decision.qty, price, barTs, reason, heldQty = held)
            } else {
                log.info("매수 보류: {}", decision.reason)
            }
        } else if (sig == "sell" && held.signum() > 0) {
            clearTrail()
            doSell(price, barTs, signalReason(data!!, "sell"), held)
        }
    }

    private fun clearTrail() {
        ctx.redis.delete(RedisKeys.trail(strategyId, symbol, accountKey))
    }

    private fun avgPrice(): BigDecimal? = position(symbol)?.takeIf { it.qty.signum() > 0 && it.avgPrice.signum() > 0 }?.avgPrice

    private fun pct(v: Any?) = v?.let { BigDecimal(it.toString()) }

    /** config 의 익절%/손절%/트레일링 — 평단 대비, 트레일링은 보유 중 고점(Redis) 대비. (종류, 감사 사유) 또는 null. */
    private fun configExit(price: BigDecimal): Pair<String, String>? {
        val avg = avgPrice() ?: return null
        val sl = pct(cfg["stop_loss_pct"])
        val tp = pct(cfg["take_profit_pct"])
        val trail = pct(cfg["trailing_stop_pct"])
        val mc = MathContext.DECIMAL128
        if (tp != null && (price - avg).divide(avg, mc) >= tp) {
            val gain = (price - avg).divide(avg, mc).toDouble()
            log.info("익절 도달: {} +{}", symbol, pyFixed(gain, 4))
            return "tp" to "익절: 현재가 ${won(price.toDouble())}가 평균단가 ${won(avg.toDouble())} 대비 +${pyFixed(gain * 100, 2)}%로 익절 기준 +${pyFixed(tp.toDouble() * 100, 1)}% 도달"
        }
        if (sl != null && (avg - price).divide(avg, mc) >= sl) {
            val drop = (avg - price).divide(avg, mc).toDouble()
            log.info("손절 도달: {} -{}", symbol, pyFixed(drop, 4))
            return "sl" to "손절: 현재가 ${won(price.toDouble())}가 평균단가 ${won(avg.toDouble())} 대비 −${pyFixed(drop * 100, 2)}%로 손절 기준 −${pyFixed(sl.toDouble() * 100, 1)}% 이하로 하락"
        }
        if (trail != null) {
            val key = RedisKeys.trail(strategyId, symbol, accountKey)
            var peak = ctx.redis.opsForValue().get(key)?.let { BigDecimal(it) } ?: avg
            if (price > peak) peak = price
            ctx.redis.opsForValue().set(key, peak.toPlainString(), Duration.ofDays(7))
            if (peak.signum() > 0 && (peak - price).divide(peak, mc) >= trail) {
                val fall = (peak - price).divide(peak, mc).toDouble()
                log.info("트레일링 스탑 도달: {} 고점 {} 대비 -{}", symbol, peak, pyFixed(fall, 4))
                return "trail" to "트레일링 스탑: 현재가 ${won(price.toDouble())}가 보유 중 고점 ${won(peak.toDouble())} 대비 −${pyFixed(fall * 100, 2)}%로 기준 −${pyFixed(trail.toDouble() * 100, 1)}% 이하로 하락"
            }
        }
        return null
    }

    private fun stopLossReason(price: BigDecimal): String {
        val avg = avgPrice() ?: return "리스크 손절 한도 도달(RiskLimit stop_loss_pct 이하로 하락)"
        val drop = (avg - price).divide(avg, MathContext.DECIMAL128).toDouble()
        return "리스크 손절 한도 도달: 현재가 ${won(price.toDouble())}가 평균단가 ${won(avg.toDouble())} 대비 −${pyFixed(drop * 100, 2)}% 하락(RiskLimit 손절선 이하)"
    }

    /** 신호 설명 문장. 실패해도 매매를 막지 않는다. */
    private fun signalReason(data: PriceData, side: String): String = try {
        Signals.explain(data, cfg, side)
    } catch (e: Exception) {
        "${cfg["type"] ?: "전략"} ${if (side == "buy") "매수" else "매도"} 신호"
    }

    private fun doSell(price: BigDecimal, barTs: String, reason: String, held: BigDecimal) {
        val d = ctx.risk.evaluateSell(userId!!, symbol, strategyId, accountKey)
        if (!d.approved) return
        place(symbol, "sell", d.qty, price, barTs, reason, heldQty = held)
    }
}
