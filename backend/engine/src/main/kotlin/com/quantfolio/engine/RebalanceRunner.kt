package com.quantfolio.engine

import com.quantfolio.alert.pyIsoformat
import com.quantfolio.backtest.RiskCaps
import com.quantfolio.backtest.Signals
import com.quantfolio.backtest.Tracking
import com.quantfolio.common.MarketClock
import com.quantfolio.common.RedisKeys
import com.quantfolio.domain.alert.AlertSeverity
import com.quantfolio.factor.FactorScores
import com.quantfolio.market.official.MarketDataNotLoaded
import com.quantfolio.market.store.closeSeries
import com.quantfolio.metrics.MetricsCommon
import com.quantfolio.metrics.UniverseScoreParams
import com.quantfolio.quant.Cfg
import com.quantfolio.quant.Panel
import com.quantfolio.quant.Series
import com.quantfolio.quant.pyFixed
import com.quantfolio.quant.pyJsonDumps
import com.quantfolio.rebalance.Rebalance
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.math.BigDecimal
import java.math.MathContext
import java.sql.Timestamp
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * 리밸런싱 실행기(원본 `engine/rebalance_runner.py`). 60초마다 점검:
 * MDD 킬스위치(발동 중이면 즉시 청산·현금 대피) → panic_overlay 거부 → 레짐 히스테리시스(위험회피면 청산) → 발화 판정
 * (정기 cadence·레짐 재진입·콜드스타트·킬스위치 재가동) → 목표비중 → 드리프트 초과분 주문(매도 → 매수).
 * 멱등 키에 실행일·사유 태그가 들어가 같은 날 중복 발화해도 이중 주문이 없다.
 */
class RebalanceRunner(strategyId: Int, ctx: RunnerContext, override val tickTimeoutSec: Long = 300L) : BaseRunner(strategyId, ctx) {
    override val log = LoggerFactory.getLogger("engine.rebalance_runner")!!
    override val label = "리밸런싱 전략"
    override val tickWord = "점검"
    override val pollIntervalSec = 60L

    private val json = JsonMapper.builder().build()
    private var panicAlerted = false
    private var regimeGapAlerted = false // 경로별 에피소드 플래그 — 각자 자기 경로가 정상 반환하면 초기화
    private var planGapAlerted = false

    private val selection get() = Cfg.map(cfg, "selection")

    @Suppress("UNCHECKED_CAST")
    private val rule get() = (selection["universe_rule"] as? Map<String, Any?>).orEmpty()

    /** 후보풀 출처(`universe_rule.source`): fixed·KOSPI_MCAP·KOSDAQ_BUYBACK. */
    private val source get() = Cfg.get(rule, "source", "fixed").toString()

    override fun logStart() {
        val pool = if (source != "fixed") source else "${(cfg["universe"] as? List<*>).orEmpty().size}종목"
        log.info("리밸런싱 전략 {} 실행 시작 (universe={}, {})", strategyId, pool, cfg["cadence"])
    }

    override fun tickOnce() {
        val now = MarketClock.nowKst(ctx.clock)
        val rf = Cfg.map(cfg, "regime_filter")
        val regimeEnabled = Cfg.truthy(rf["enabled"])
        val marketOpen = ctx.calendar.isMarketOpen(now)
        log.info("전략 {} 틱 시작 (now={}, regime_enabled={}, market_open={})", strategyId, now, regimeEnabled, marketOpen)

        val riskLayer = Cfg.map(cfg, "risk_layer")
        val mddKill = riskLayer["mdd_kill_pct"]?.takeIf { Cfg.truthy(it) }?.let { Cfg.num(it) }
        if (mddKill != null && marketOpen) {
            if (evaluateMddKill(mddKill, Cfg.int(Cfg.or(riskLayer, "mdd_rearm_days", 20)))) {
                log.info("리밸런싱 전략 {} MDD 킬스위치 활성 — 즉시 청산·현금 대피(쿨다운 유지)", strategyId)
                rebalanceOnce(now, riskOff = true, barTag = "mdd", liqKind = "mdd")
                return
            }
        }
        if (Cfg.truthy(Cfg.map(cfg, "panic_overlay")["enabled"])) {
            alertPanicUnsupported()
            clearRearmPending()
            return
        }

        var riskOff = false
        var reentry = false
        if (regimeEnabled && marketOpen) {
            riskOff = try {
                isRiskOff().also { regimeGapAlerted = false }
            } catch (e: MarketDataNotLoaded) {
                // 국면을 모른다 — 새 매수·리밸런싱을 멈추고 알린다. 청산도 하지 않는다(MDD 킬스위치는 위에서 이미 평가됨).
                alertDataGap(e, "국면(레짐) 판정에 필요한 지수 데이터가 없어 이번 점검의 매매를 모두 중단합니다(청산·신규 매수 없음, MDD 킬스위치는 계속 동작)", regime = true)
                return
            }
            val prev = getRegime()
            setRegime(riskOff)
            if (!riskOff && prev == true && !hasHoldings()) reentry = true
        }
        if (riskOff) {
            log.info("리밸런싱 전략 {} 레짐 위험회피 — 즉시 청산 점검", strategyId)
            rebalanceOnce(now, riskOff = true, barTag = "regime")
            return
        }

        val trigger = fireTrigger(now, marketOpen, mddKill != null, reentry) ?: return
        log.info("리밸런싱 전략 {} {} ({})", strategyId, trigger.kind, now)
        if (!rebalanceOnce(now, riskOff = false, barTag = trigger.tag)) return // 시장데이터 미적재 — 주기를 소비하지 않고 다음 점검에서 재시도
        if (tickAbandoned) {
            log.warn("리밸런싱 전략 {} 틱 중단됨 — 이번 주기를 실행됨으로 기록하지 않고 다음 점검에서 재시도", strategyId)
            return
        }
        if (trigger.consumesCadence) setLast(now) // 재진입은 cadence 스케줄을 소비하지 않는다
        if (trigger.rearm) clearRearmPending()
    }

    /** 위험회피가 아닐 때의 발화 사유. [consumesCadence] 면 실행 후 마지막 발화 시각을 갱신, [rearm] 이면 쿨다운 해제 표식을 지운다. */
    private data class Trigger(val kind: String, val tag: String, val consumesCadence: Boolean, val rearm: Boolean)

    /** 정기·콜드스타트·레짐 재진입·MDD 쿨다운 해제 중 무엇으로 발화하는지. 발화하지 않으면 null. */
    private fun fireTrigger(now: ZonedDateTime, marketOpen: Boolean, mddKillOn: Boolean, reentry: Boolean): Trigger? {
        val last = getLast()
        val due = Rebalance.isRebalanceDue(cfg, last, now, marketOpen)
        var rearm = false
        if (mddKillOn && marketOpen) {
            val state = mddState()
            if (state?.get("rearm_pending") == true) {
                rearm = !hasHoldings()
                if (!rearm) clearRearmPending()
            }
        }
        log.info("전략 {} 발화 판정: last={} due={} reentry={} rearm={}", strategyId, last, due, reentry, rearm)
        val bootstrap = !due && Cfg.truthy(cfg["initial_fill_immediate"]) && last == null && marketOpen && !hasHoldings()
        return when {
            due -> Trigger("정기 발화", "rebal", consumesCadence = true, rearm = rearm)
            bootstrap -> Trigger("콜드스타트 즉시 발화", "rebal", consumesCadence = true, rearm = rearm)
            reentry -> Trigger("레짐 재진입", "regime", consumesCadence = false, rearm = rearm)
            rearm -> Trigger("MDD 쿨다운 해제 재진입", "rearm", consumesCadence = false, rearm = rearm)
            else -> null
        }
    }

    // ── Redis 상태 ──
    private fun getLast(): ZonedDateTime? = ctx.redis.opsForValue().get(RedisKeys.rebalanceLast(strategyId))?.let {
        runCatching { OffsetDateTime.parse(it).atZoneSameInstant(MarketClock.KST) }.getOrNull()
    }

    private fun setLast(t: ZonedDateTime) = ctx.redis.opsForValue().set(RedisKeys.rebalanceLast(strategyId), pyIsoformat(t), STATE_TTL)

    private fun getRegime(): Boolean? = ctx.redis.opsForValue().get(RedisKeys.rebalanceRegime(strategyId))?.let { it == "1" }

    private fun setRegime(off: Boolean) = ctx.redis.opsForValue().set(RedisKeys.rebalanceRegime(strategyId), if (off) "1" else "0", STATE_TTL)

    /** Redis 가 우선, 없으면 DB 사본([STATE_TTL] 안에 쓴 것만 — Redis TTL 과 같은 수명)을 Redis 에 되살려 쓴다. */
    fun mddState(): Map<String, Any?>? {
        val key = RedisKeys.mddState(strategyId, accountKey)
        val raw = ctx.redis.opsForValue().get(key) ?: restoreMddState(key) ?: return null
        return runCatching { json.readValue<Map<String, Any?>>(raw) }.getOrNull()?.takeIf { s -> "hwm" in s }
    }

    private fun restoreMddState(key: String): String? {
        val now = ctx.clock.instant()
        val row = ctx.jdbc.query(
            "select state, updated_at from rebalance_mdd_state where strategy_id = :s and broker_account_key = :a and updated_at > :since",
            MapSqlParameterSource("s", strategyId).addValue("a", accountKey).addValue("since", Timestamp.from(now.minus(STATE_TTL))),
        ) { rs, _ -> rs.getString(1) to rs.getTimestamp(2).toInstant() }.firstOrNull() ?: return null
        val remaining = STATE_TTL.minus(Duration.between(row.second, now))
        if (remaining.isPositive) ctx.redis.opsForValue().set(key, row.first, remaining)
        log.warn("전략 {} MDD 상태가 Redis 에 없어 DB 사본으로 복구: {}", strategyId, row.first)
        return row.first
    }

    /** Redis(화면·빠른 조회)와 DB 사본에 같은 값을 쓴다. DB 쓰기 실패는 틱 실패로 올린다 — 다음 틱이 Redis 값으로 이어간다. */
    private fun setMddState(hwm: Double, killed: Boolean, killDate: LocalDate?, rearmPending: Boolean = false) {
        val state = pyJsonDumps(linkedMapOf("hwm" to hwm, "killed" to killed, "kill_date" to killDate?.toString(), "rearm_pending" to rearmPending))
        ctx.redis.opsForValue().set(RedisKeys.mddState(strategyId, accountKey), state, STATE_TTL)
        ctx.jdbc.update(
            "insert into rebalance_mdd_state (strategy_id, broker_account_key, state, updated_at) values (:s, :a, :st, :t) " +
                "on conflict (strategy_id, broker_account_key) do update set state = excluded.state, updated_at = excluded.updated_at",
            MapSqlParameterSource("s", strategyId).addValue("a", accountKey).addValue("st", state).addValue("t", Timestamp.from(ctx.clock.instant())),
        )
    }

    private fun clearRearmPending() {
        val s = mddState() ?: return
        if (s["rearm_pending"] != true) return
        setMddState(Cfg.num(s["hwm"]), s["killed"] == true, (s["kill_date"] as String?)?.let(LocalDate::parse), false)
    }

    /** 이 전략·주문 계좌의 보유(qty > 0) 포지션 (종목, 수량, 평단). 순서는 DB 반환 순서 그대로. */
    private fun heldPositions(): List<Triple<String, BigDecimal, BigDecimal>> = ctx.jdbc.query(
        "select symbol, qty, avg_price from positions where user_id = :u and strategy_id = :s and broker_account_key = :a and qty > 0",
        MapSqlParameterSource("u", userId).addValue("s", strategyId).addValue("a", accountKey),
    ) { rs, _ -> Triple(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3)) }

    private fun hasHoldings(): Boolean = heldPositions().isNotEmpty()

    // ── MDD 킬스위치 ──

    /** 실시간 자산가치 = 체결 재생 현금 + 보유 평가(현재가 → 로컬 최근 종가 → 평단 순, 평단은 과대평가 위험 경고). */
    private fun liveEquity(): Double {
        val capital = Cfg.num(Cfg.get(cfg, "capital", 10_000_000))
        val execs = ctx.jdbc.query(
            """select o.symbol, o.side, e.account_position_qty, e.filled_price,
                      e.fee * e.account_position_qty / nullif(e.filled_qty, 0), e.executed_at
               from executions e join orders o on e.order_id = o.id
               where o.user_id = :u and o.strategy_id = :s and o.broker_account_key = :a and e.account_position_qty > 0
               order by e.executed_at, e.id""",
            MapSqlParameterSource("u", userId).addValue("s", strategyId).addValue("a", accountKey),
        ) { rs, _ ->
            Tracking.Execution(MarketClock.kstDate(rs.getTimestamp(6).toInstant()), rs.getString(1), rs.getString(2), rs.getBigDecimal(3).toDouble(), rs.getBigDecimal(4).toDouble(), rs.getBigDecimal(5).toDouble())
        }.filter { it.qty > 0 && it.price > 0 }
        val cash = Tracking.replayCashBalance(execs, capital)
        val positions = heldPositions()
        if (positions.isEmpty()) return cash
        val prices = quotes(positions.map { it.first }.toSet())
        val missing = positions.map { it.first }.filter { it !in prices }
        val lastCloses = if (missing.isEmpty()) emptyMap() else lastKnownCloses(missing)
        var mv = 0.0
        for ((sym, qty, avg) in positions) {
            val price = prices[sym]?.toDouble() ?: lastCloses[sym] ?: run {
                log.warn("전략 {} {} 현재가·로컬 종가 모두 없음 — 평단가로 평가(자산가치 과대평가 위험)", strategyId, sym)
                avg.toDouble()
            }
            mv += qty.toDouble() * price
        }
        return cash + mv
    }

    private fun lastKnownCloses(symbols: List<String>): Map<String, Double> {
        val end = ctx.clock.instant()
        val start = end.minus(Duration.ofDays(30))
        return symbols.mapNotNull { s -> ctx.ticks.bars(s, start, end).lastOrNull()?.let { s to it.close } }.toMap()
    }

    private fun businessDaysSince(start: LocalDate, end: LocalDate): Int {
        if (!end.isAfter(start)) return 0
        var n = 0
        var d = start.plusDays(1)
        while (!d.isAfter(end)) {
            if (ctx.calendar.isBusinessDay(d)) n++
            d = d.plusDays(1)
        }
        return n
    }

    /**
     * 고점(HWM) 대비 낙폭이 임계를 넘으면 발동(전량 청산·현금 대피), 영업일 rearm_days 경과하면 재가동(고점 리셋 + 강제 재진입 예약).
     * 상태가 없으면 현재 자산가치를 고점으로 시작한다(안전측 — 오발동 방지). 발동 중이면 true.
     */
    private fun evaluateMddKill(killPct: Double, rearmDays: Int): Boolean {
        val equity = liveEquity()
        val today = MarketClock.todayKst(ctx.clock)
        val s = mddState()
        var hwm = s?.let { Cfg.num(it["hwm"]) } ?: equity
        var killed = s?.get("killed") == true
        var killDate = (s?.get("kill_date") as String?)?.let(LocalDate::parse)
        var rearmPending = s?.get("rearm_pending") == true
        if (equity > hwm) hwm = equity
        if (killed && killDate != null && businessDaysSince(killDate, today) >= rearmDays) {
            killed = false
            killDate = null
            hwm = equity
            rearmPending = true
            log.info("리밸런싱 전략 {} MDD 킬스위치 쿨다운 경과 — 재가동(고점 리셋 {}), cadence 무관 재진입 예약", strategyId, pyFixed(hwm, 0))
        }
        if (!killed && hwm > 0 && equity / hwm - 1.0 <= -killPct) {
            killed = true
            killDate = today
            rearmPending = false
            val dd = (equity / hwm - 1.0) * 100
            log.warn("리밸런싱 전략 {} MDD 킬스위치 발동 — 자산가치 {} / 고점 {} (낙폭 {}% ≤ −{}%) → 전량 청산·현금 대피", strategyId, pyFixed(equity, 0), pyFixed(hwm, 0), pyFixed(dd, 2), pyFixed(killPct * 100, 2))
            ctx.alerts.publish(
                userId, strategyId, AlertSeverity.critical,
                "MDD 킬스위치 발동 — 고점 ${won(hwm)} 대비 낙폭 ${pyFixed(dd, 2)}%가 임계 −${pyFixed(killPct * 100, 1)}%를 넘어 전량 청산·현금 대피", "mdd_kill",
            )
        }
        setMddState(hwm, killed, killDate, rearmPending)
        return killed
    }

    // ── 계획·주문 ──

    /** 목표비중. 위험회피(청산)는 이 계획을 거치지 않는다 — 시장데이터 없이도 보유를 정리해야 하므로. */
    private fun computePlan(asOf: LocalDate): Plan {
        val pool = resolveUniverse()
        log.info("전략 {} 후보풀 확보: {}종목", strategyId, pool.size)
        val method = selection["method"]
        val weighting = Cfg.get(cfg, "weighting", "equal")
        val riskLayer = Cfg.map(cfg, "risk_layer")
        val hasRuleType = hasMomentumRule()
        val history = historyBarsNeeded(method, weighting, riskLayer)?.let { seedHistory(pool, it, asOf) } ?: emptyMap()
        val universe = if (hasRuleType) Rebalance.dynamicUniverse(Panel.fromSeries(history), pool, rule) else pool
        val planCfg = cfg + ("universe" to universe)
        var scores: Map<String, Double>? = null
        if (method == "score") {
            @Suppress("UNCHECKED_CAST")
            val fw = (selection["factor_weights"] as? Map<String, Any?>)?.mapValues { Cfg.num(it.value) }
            val w = fw?.takeIf { it.isNotEmpty() } ?: FactorScores.DEFAULT_WEIGHTS
            Rebalance.unsupportedFactor(w)?.let { throw MarketDataNotLoaded("unsupported_in_phase1", "$it 팩터(공식 경로에 입력 없음) — 가중치를 0 으로 두세요") }
            scores = ctx.market.scores.compute(universe, asOf, scoreParams(fw))
        }
        var targets = Rebalance.targetWeights(history, planCfg, scores)
        if (riskLayer.isNotEmpty() && targets.isNotEmpty()) {
            val smap = if (Cfg.truthy(riskLayer["max_sector_pct"])) sectors() else null
            targets = RiskCaps.apply(targets, Panel.fromSeries(history), riskLayer, smap)
        }
        // 이벤트 소스의 빈 후보풀은 확정된 "사건 0건"(만기 보유 전량 매도)이지 데이터 장애가 아니다. 풀이 있는데 목표가 빈 것은 장애.
        return Plan(targets, confirmedEmpty = pool.isEmpty() && source == BUYBACK_SOURCE)
    }

    private class Plan(val targets: Map<String, Double>, val confirmedEmpty: Boolean)

    /** 모멘텀 좁히기(universe_rule.type) 적용 여부. 이벤트 소스(KOSDAQ_BUYBACK)는 사건 종목 전부를 쓰므로 type 이 있어도 좁히지 않는다. */
    private fun hasMomentumRule(): Boolean = Cfg.truthy(rule["type"]) && source != BUYBACK_SOURCE

    /** 가격 히스토리가 필요하면 최소 봉 수(동적 유니버스·모멘텀·역변동성·변동성 타깃·변동성 게이트 중 최대), 필요 없으면 null. */
    private fun historyBarsNeeded(method: Any?, weighting: Any?, riskLayer: Map<String, Any?>): Int? {
        val wantVolTarget = Cfg.truthy(riskLayer["target_vol"])
        @Suppress("UNCHECKED_CAST")
        val volGate = (selection["vol_gate"] as? Map<String, Any?>).orEmpty()
        val hasRuleType = hasMomentumRule()
        if (!(hasRuleType || method in setOf("momentum", "custom", "all") || weighting == "inverse_vol" || wantVolTarget || volGate.isNotEmpty())) return null
        var minBars = if (hasRuleType) Cfg.int(Cfg.get(rule, "lookback", 0)) + 1 else 0
        if (weighting == "inverse_vol") minBars = maxOf(minBars, 253)
        if (wantVolTarget) minBars = maxOf(minBars, Cfg.int(Cfg.or(riskLayer, "vol_lookback", 20)) + 1)
        if (volGate.isNotEmpty()) minBars = maxOf(minBars, Cfg.int(Cfg.or(volGate, "base_lookback", 252)) + 1)
        return minBars
    }

    private fun scoreParams(factorWeights: Map<String, Double>?) = UniverseScoreParams(
        factorWeights, Cfg.get(selection, "neutralize", "none").toString(), Cfg.get(cfg, "financial_period", "annual").toString(),
        Cfg.int(Cfg.get(selection, "resid_mom_reg_window", 36)), Cfg.int(Cfg.get(selection, "resid_mom_window", 11)),
        Cfg.int(Cfg.get(selection, "resid_mom_skip", 1)), Cfg.int(Cfg.get(selection, "pead_lookback_q", 8)), requireCoverage = true,
    )

    /** 계획마다 다시 읽는다 — 러너는 몇 달 살아 있어 한 번 읽어 두면 업종 재분류를 못 본다. */
    private fun sectors(): Map<String, String> {
        val smap = ctx.market.sectorMap(MarketClock.todayKst(ctx.clock)) // 로컬 스냅샷이 없으면 MarketDataNotLoaded — 캡을 조용히 빼지 않고 리밸런싱을 멈춘다
        if (smap.isEmpty()) log.warn("전략 {} 섹터 한도 설정됨이나 업종 매핑 미확보 — 섹터 캡 미적용.", strategyId)
        return smap
    }

    /**
     * 계획 계산 중 시장데이터 미적재([MarketDataNotLoaded]: 유니버스·업종·시총·일봉)면 주문 없이 건너뛰고 critical 경보(fail-closed).
     * MCAP 유니버스는 config.universe 로 대체하지 않는다. 건너뛰었으면 false.
     * [riskOff](청산)는 계획·시장데이터 없이 이 전략·계좌의 보유 전부를 판다 — 후보풀 밖 보유도 포함.
     * 정기 리밸런싱도 보유 전부를 본다 — 후보풀에서 밀려난 종목은 목표비중 0 으로 청산(원본은 풀 안 보유만 봐서 영구 잔류, migration-notes #16①).
     */
    fun rebalanceOnce(now: ZonedDateTime, riskOff: Boolean, barTag: String = "rebal", liqKind: String = "regime"): Boolean {
        val asOf = ctx.common.lastBusinessDay()
        var confirmedEmpty = false
        val targets = if (riskOff) {
            emptyMap()
        } else {
            try {
                computePlan(asOf).also { planGapAlerted = false; confirmedEmpty = it.confirmedEmpty }.targets // 해소 — 다음 결손은 새 에피소드
            } catch (e: MarketDataNotLoaded) {
                alertDataGap(e, "시장데이터가 적재되지 않아 이번 리밸런싱을 건너뜁니다(주문 없음, 기존 보유는 그대로)", regime = false)
                return false
            }
        }
        if (riskOff) {
            log.info("리밸런싱 전략 {} 레짐 위험회피 — 보유 청산·신규 매수 중단", strategyId)
        } else if (confirmedEmpty) {
            log.info("리밸런싱 전략 {} 후보풀 0종목(확정) — 전 보유를 목표비중 0 으로 청산", strategyId)
        } else if (targets.isEmpty()) {
            log.warn("리밸런싱 전략 {} 선정 종목 없음(데이터 부족) — 건너뜀", strategyId)
            ctx.alerts.publish(userId, strategyId, AlertSeverity.warning, "리밸런싱 발화 시점에 선정 종목이 하나도 산정되지 않아 이번 리밸런싱을 건너뜁니다(팩터/가격 데이터 조회 장애 가능). 다음 주기 재시도.", "factor_outage")
            return true
        }
        val positions = heldPositions().associate { it.first to it.second }
        if (targets.isEmpty() && positions.isEmpty()) {
            log.info("리밸런싱 전략 {} 레짐 위험회피 & 보유 없음 — 매매 없음", strategyId)
            return true
        }
        val prices = quotes(targets.keys + positions.keys)
        val drift = if (riskOff) 0.0 else Cfg.num(Cfg.get(cfg, "drift_band_pct", 0.05))
        val orders = Rebalance.orders(targets, positions.mapValues { it.value.toInt() }, prices.mapValues { it.value.toDouble() }, Cfg.num(Cfg.get(cfg, "capital", 10_000_000)), drift)
        if (orders.isEmpty()) {
            log.info("리밸런싱 전략 {} 드리프트 밴드 내 — 매매 없음", strategyId)
            return true
        }
        executeOrders(orders, prices, "${now.toLocalDate()}:$barTag", targets, riskOff, liqKind, positions)
        return true
    }

    private fun sellReason(sym: String, targets: Map<String, Double>, riskOff: Boolean, qty: Int, liqKind: String): String {
        if (riskOff) {
            return if (liqKind == "mdd") "MDD 킬스위치 발동(고점 대비 낙폭 임계 초과): ${grouped(qty)}주 전량 청산·현금 대피" else "레짐 위험회피(현금화): ${grouped(qty)}주 전량 청산"
        }
        val w = targets[sym] ?: 0.0
        if (w <= 0) return "리밸런싱 선정 제외(목표비중 0%): ${grouped(qty)}주 전량 청산"
        return "리밸런싱 비중 축소: 목표비중 ${pyFixed(w * 100, 1)}%로 조정 (드리프트 밴드 초과분 ${grouped(qty)}주 매도)"
    }

    /**
     * 기준지수 vs 이동평균 히스테리시스(백테스트 `regimeOnFlags` 와 같은 규약): 직전 상태가 없으면 무상태 판정,
     * on 이면 MA×(1−exit) 아래로 내려갈 때만 off, off 면 MA×(1+reentry) 이상 회복할 때만 on. 조회 실패·데이터 부족은 투자 유지.
     */
    private fun isRiskOff(): Boolean {
        val rf = Cfg.map(cfg, "regime_filter")
        if (!Cfg.truthy(rf["enabled"])) return false
        val ma = Cfg.int(Cfg.get(rf, "ma_period", 200))
        val exitB = maxOf(0.0, Cfg.num(Cfg.or(rf, "exit_buffer_pct", 0.0)))
        val reB = maxOf(0.0, Cfg.num(Cfg.or(rf, "reentry_buffer_pct", 0.0)))
        val ticker = Rebalance.regimeIndexCode(rf)
        val asOf = ctx.common.lastBusinessDay()
        val bars = ctx.market.snapshots.indexOhlcv(MetricsCommon.approxStart(asOf, ma + 10), asOf, ticker)
        if (bars.isNullOrEmpty()) {
            log.warn("리밸런싱 전략 {} 레짐 기준지수 조회 실패 — 오버레이 미적용(투자 유지)", strategyId)
            return false
        }
        val close = bars.mapNotNull { it.close?.takeIf { c -> !c.isNaN() } }
        if (close.size < ma) {
            log.warn("리밸런싱 전략 {} 레짐 기준지수 데이터 부족({}<{}) — 투자 유지", strategyId, close.size, ma)
            return false
        }
        val avg = close.takeLast(ma).average()
        val last = close.last()
        val off = when (getRegime()) {
            null -> last < avg
            false -> last < avg * (1.0 - exitB)
            true -> !(last >= avg * (1.0 + reB))
        }
        log.info("리밸런싱 전략 {} 레짐 판정(히스테리시스): 지수={} MA{}={} → {}", strategyId, pyFixed(last, 1), ma, pyFixed(avg, 1), if (off) "위험회피(현금화)" else "위험선호(투자)")
        return off
    }

    /**
     * 유니버스. KOSPI_MCAP 은 로컬 시총 상위 (pool_size ?: pick)(미적재면 [MarketDataNotLoaded] — 폴백 없음, 호출자가 정지·경보).
     * pick 으로 좁히는 모멘텀 단계는 [computePlan] 의 `Rebalance.dynamicUniverse` 가 한다.
     */
    private fun resolveUniverse(): List<String> {
        if (source == "fixed") {
            @Suppress("UNCHECKED_CAST")
            return (cfg["universe"] as? List<String>).orEmpty()
        }
        if (source == BUYBACK_SOURCE) return ctx.buyback.members(MarketClock.todayKst(ctx.clock))
        // 결정일은 오늘(KST) — members 가 직전 거래일 시총을 읽는다. asOf(전 영업일)를 넘기면 하루 더 묵은 데이터로 매매한다.
        val size = rule["pool_size"]?.let { Cfg.int(it) } ?: Cfg.int(Cfg.get(rule, "pick", 20))
        return ctx.mcap.members(MarketClock.todayKst(ctx.clock), size)
    }

    /** 시장데이터 미적재 critical — 에피소드당 한 번(경보를 읽어도 매 점검 다시 쌓지 않는다). 해당 경로(국면·계획)가 다시 정상 반환하면 초기화. */
    private fun alertDataGap(e: MarketDataNotLoaded, what: String, regime: Boolean) {
        if (awaitingPreviousDay(e)) {
            log.info("리밸런싱 전략 {} 직전 거래일 데이터 적재 대기 중(dataReadyBy 전) — 이번 점검은 매매 없이 넘김, 경보 없음: {}", strategyId, e.message)
            return
        }
        log.error("리밸런싱 전략 {} 시장데이터 미적재 — 주문 없이 중단: {}", strategyId, e.message)
        if (if (regime) regimeGapAlerted else planGapAlerted) return
        if (regime) regimeGapAlerted = true else planGapAlerted = true
        ctx.alerts.publish(userId, strategyId, AlertSeverity.critical, "$what: ${e.message}. 데이터 적재 후 다음 점검에서 재시도합니다.", "market_data_not_loaded")
    }

    /** panic_overlay 는 백테스트에만 구현 — 실거래에서 재현할 수 없으니 매매를 중단한다(보유 유지, 킬스위치는 계속). 1회 경보. */
    private fun alertPanicUnsupported() {
        if (panicAlerted) return
        panicAlerted = true
        log.error("리밸런싱 전략 {} panic_overlay 가 설정돼 있으나 실거래 엔진에 구현이 없어 매매를 중단한다(보유 유지).", strategyId)
        ctx.alerts.publish(
            userId, strategyId, AlertSeverity.critical,
            "panic_overlay 는 백테스트에만 구현돼 있어 실거래에서 재현할 수 없습니다. 무시하고 매매하면 base_exposure·event_only 를 반영하지 않아 백테스트보다 " +
                "공격적으로 운용되므로, 이 전략의 매매를 중단합니다(기존 보유는 유지, MDD 킬스위치는 계속 동작). 실거래하려면 panic_overlay 를 해제하십시오.",
            "panic_overlay_unsupported",
        )
    }

    private fun seedHistory(universe: List<String>, minBars: Int, asOf: LocalDate): Map<String, Series> {
        var need = Cfg.int(Cfg.get(selection, "lookback", 120)) + 1
        if (selection["method"] == "custom") need = maxOf(need, Signals.minPeriods(mapOf("type" to "custom", "entry" to selection["entry"], "exit" to selection["exit"])))
        need = maxOf(need, minBars)
        val end = ctx.clock.instant()
        val start = end.minus(Duration.ofDays(need * 3L))
        val out = linkedMapOf<String, Series>()
        universe.forEachIndexed { i, sym ->
            ctx.market.coverage.require(sym, start.atZone(ZoneOffset.UTC).toLocalDate(), asOf) // 거래일 누락이면 MarketDataNotLoaded
            val bars = localBars(sym, start, end, need, "리밸런싱 시드")
            out[sym] = bars.closeSeries()
            if ((i + 1) % 20 == 0 || i + 1 == universe.size) log.info("전략 {} 히스토리 시딩 진행: {}/{}", strategyId, i + 1, universe.size)
        }
        return out
    }

    /** 종목별 현재가. 실패·0 이하는 이번 리밸런싱에서 제외(결측을 0 원으로 흘리지 않는다). */
    private fun quotes(symbols: Set<String>): Map<String, BigDecimal> = symbols.sorted().mapNotNull { sym ->
        val q = try {
            broker.getQuote(sym)
        } catch (e: Exception) {
            log.warn("{} 현재가 조회 실패 — 이번 리밸런싱에서 제외: {}", sym, e.message)
            return@mapNotNull null
        }
        if (q.price.signum() <= 0) {
            log.warn("{} 현재가 0 이하({}) — 결측으로 간주해 제외", sym, q.price)
            null
        } else {
            sym to q.price
        }
    }.toMap()

    /**
     * 매도 먼저 → 매수(일일 손실 한도 초과면 매수 중단). 각 종목은 (사용자, 종목) 락 안에서.
     * [holdings] 는 주문 수량을 정한 보유(락 밖에서 읽음) — 예약 시점 장부와 다르면 실행기가 보류한다.
     */
    private fun executeOrders(orders: List<Triple<String, String, Int>>, prices: Map<String, BigDecimal>, barTs: String, targets: Map<String, Double>, riskOff: Boolean, liqKind: String, holdings: Map<String, BigDecimal>) {
        val ranked = targets.entries.sortedByDescending { it.value }.map { it.key }
        val rankOf = ranked.withIndex().associate { (i, s) -> s to i + 1 }
        val daily = ctx.risk.checkDailyLoss(userId!!, strategyId, prices, accountKey)
        if (!daily.approved) log.info("리밸런싱 매수 차단: {}", daily.reason)
        for ((sym, side, qty) in orders) {
            val price = prices[sym] ?: continue
            if (qty <= 0) continue
            val held = holdings[sym] ?: BigDecimal.ZERO
            val (acquired, _) = withPositionLock(sym) {
                if (side == "sell") {
                    val pos = position(sym)
                    val sellQty = minOf(qty, pos?.qty?.toInt() ?: 0)
                    if (sellQty <= 0) return@withPositionLock
                    var pnl = ""
                    val avg = pos?.avgPrice
                    if (avg != null && avg.signum() > 0) {
                        val r = (price - avg).divide(avg, MathContext.DECIMAL128).toDouble() * 100
                        pnl = " · 평단 ${won(avg.toDouble())} 대비 손익 ${if (r >= 0) "+" else ""}${pyFixed(r, 2)}%"
                    }
                    place(sym, "sell", sellQty, price, barTs, sellReason(sym, targets, riskOff, sellQty, liqKind) + pnl, heldQty = held)
                } else {
                    if (!daily.approved) return@withPositionLock
                    val d = ctx.risk.evaluateBuy(userId!!, strategyId, sym, price, BigDecimal(qty) * price, accountKey)
                    if (!d.approved) {
                        log.info("리밸런싱 매수 보류 {}: {}", sym, d.reason)
                        return@withPositionLock
                    }
                    val rank = rankOf[sym]?.let { "편입 $it/${ranked.size}위, " } ?: ""
                    place(sym, "buy", d.qty, price, barTs, "리밸런싱 ${rank}목표비중 ${pyFixed((targets[sym] ?: 0.0) * 100, 1)}% 구성 · ${grouped(d.qty)}주 @ ${won(price.toDouble())} 매수", heldQty = held)
                }
            }
            if (!acquired) log.info("포지션 락 경합 — {} 이번 리밸런싱 건너뜀", sym)
        }
    }

    private companion object {
        val STATE_TTL: Duration = Duration.ofDays(90)
        const val BUYBACK_SOURCE = "KOSDAQ_BUYBACK"
    }
}
