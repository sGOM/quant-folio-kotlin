# A1 공시 수집·사건 판정 + A1a 리밸런스형 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** KOSDAQ 자사주 취득 공시를 매일 수집·판정해 DB 에 두고, 그 판정으로 유니버스를 만드는 A1a 리밸런스형 전략을 모의로 시작할 수 있게 한다.

**Architecture:** `core` 에 공시 테이블(V14)·수집기·판정기·유니버스를 두고, `worker` 가 매 영업일 저녁 수집→판정을 돌린다. 엔진 `RebalanceRunner` 는 새 유니버스 소스 `KOSDAQ_BUYBACK` 으로 판정 결과를 **읽기만** 한다. A1b 사건형 러너는 이 계획의 인터페이스 위에 **별도 계획**으로 만든다(설계 순서 5).

**Tech Stack:** Kotlin, Spring Boot, JdbcTemplate, Flyway, Redis, Testcontainers(Docker 필요).

**Spec:** `docs/superpowers/specs/2026-12-03-a1-buyback-paper-design.md` (사건 규칙의 원본은 `research/h7_dart.py`·`h7_rules.py`·`a1_screen.py`)

## Global Constraints

- 날짜는 `MarketClock.todayKst()`·`nowKst()` 로만 얻는다. 새 Redis 키는 `RedisKeys` 에만 둔다.
- 미래참조 금지: 결정일 d 에는 `rcept_dt < d` 이고 d 09:30 전에 수집된 사건만 쓴다.
- 결측은 null, "수집 실패"·"사건 0건"·"판정 보류(자료 미적재)"는 서로 다른 사건이다.
- 판정 상수(H7 그대로): 중복 간격 126거래일, 보유 126거래일, 20일 평균 거래대금 ≥ 1,000,000,000원, 252거래일 중 거래량 > 0 인 날 ≥ 120, 주권 종류는 앞 30일(달력) 안의 마지막 값이 `보통주`, 진입 기준 시각 09:30.
- DART 는 기존 `OpenDartClient.get`(키 마스킹·한도 처리)만 쓴다. 호출 간격 1초 이상.
- 전략 37·38·23 시작 금지. 전략 시작은 사용자 확인 뒤. 실수치(수익·건수)는 커밋하지 않고 `research/` 에만 적는다.
- Docker 가 꺼져 있으면 켜기 전에 사용자에게 묻는다.

## 이 계획에서 정한 것 (설계가 빌더에게 맡긴 부분)

- **진입일을 날짜 하나(`entry_floor`)로 저장한다.** `entry_floor = max(rcept_dt + 1일, 수집일(09:30 전 수집) 또는 수집일 + 1일(09:30 이후))`, 과거 적재분은 `rcept_dt + 1일`. 실제 진입일 e = `entry_floor` 이상 첫 거래일이다.
  보유 판정은 원장 거래일로 센다: 결정일 d 에서 `n = [entry_floor, d) 의 거래일 수` 가 126 미만이면 보유, 126 이면 그날 09:30 매도(=유니버스에서 빠짐). 미래 휴장 달력을 쓰지 않으므로 임시 휴장에도 틀리지 않는다. 설계의 e·e+126 정의와 같다.
- 종목코드는 공시 목록 행의 `stock_code`(6자리)를 쓴다. 비어 있으면 사건이 아니다.
- 수집 성공 표시는 기존 `RedisKeys.workerLastRun("collect_buyback")`(배치가 성공 때만 남긴다). 엔진은 이 시각이 **결정일 직전 거래일 18:00 KST 이후**여야 매매한다.
- 판정은 확정되면 바꾸지 않는다. 늦게 들어온(7일 재조회) 더 이른 공시는, 이미 채택된 같은 종목 공시와 126거래일 안이면 중복으로 버린다(사유 `late_overlap`) — 한 종목 보유 기간이 겹치지 않게.
- `KOSDAQ_BUYBACK` 은 백테스트에서 명시적으로 거부한다(설계 비목표).

## Review Focus

1. **판정 보류 사건이 조용히 빠지는 것** — 자료 미적재로 `pending` 인 사건이 있는데 유니버스가 그것 없이 매매하면 안 된다. `entry_floor ≤ d` 인 `pending` 이 하나라도 있으면 그날 매매 중단(Task 5 테스트 `pendingEventBlocks`).
2. **수집이 어제 실패했는데 그제 성공 표시로 매매** — 표시 시각을 날짜가 아니라 "직전 거래일 18:00 이후"로 비교(Task 5 테스트 `staleMarkerBlocks`, 월요일 결정일에 금요일 19:00 표시는 통과).
3. **같은 날 같은 종목 공시 두 건·취득+신탁 동시 공시** — 하나만 채택(Task 3 테스트 `sameDayTwoFilingsAdoptOne`).
4. **늦게 들어온 더 이른 공시가 이미 채택된 공시와 겹침** — `late_overlap`(Task 3 테스트 `lateEarlierFilingIsDuplicate`).
5. **`universe_rule.type` 기본값 momentum 이 KOSDAQ_BUYBACK 에서 상위 20 으로 자르는 것** — 30종목 활성일 때 목표가 30종목·종목당 0.10 상한 그대로인지(Task 5 테스트 `buybackSourceIgnoresMomentumType`).

---

### Task 1: 공시 테이블(V14)과 저장소, 원장 거래일 목록

**Files:**
- Create: `backend/core/src/main/resources/db/migration/V14__buyback_events.sql`
- Create: `backend/core/src/main/kotlin/com/quantfolio/event/buyback/BuybackEventStore.kt`
- Modify: `backend/core/src/main/kotlin/com/quantfolio/market/official/LocalTradingDays.kt` (함수 추가)
- Test: `backend/core/src/test/kotlin/com/quantfolio/event/buyback/BuybackEventStoreTest.kt`, `.../market/official/LocalTradingDaysTest.kt`

**Interfaces:**
- Produces:
  - `enum class BuybackKind { direct, trust }`, `enum class BuybackStatus { pending, adopted, duplicate, ineligible }`
  - `data class BuybackEvent(val rceptNo: String, val corpCode: String, val symbol: String, val corpName: String, val reportNm: String, val rceptDt: LocalDate, val kind: BuybackKind, val fetchedAt: Instant, val backfill: Boolean, val entryFloor: LocalDate, val status: BuybackStatus = pending, val reason: String? = null, val asOf: LocalDate? = null)`
  - `BuybackEventStore.insertIfAbsent(e: BuybackEvent): Boolean` (새로 들어가면 true)
  - `BuybackEventStore.pending(): List<BuybackEvent>` — `rcept_dt, rcept_no` 순
  - `BuybackEventStore.bySymbol(symbol: String): List<BuybackEvent>` — `rcept_dt, rcept_no` 순
  - `BuybackEventStore.judge(rceptNo: String, status: BuybackStatus, reason: String?, asOf: LocalDate?)` — `status = 'pending'` 인 행만 갱신(조건부 update)
  - `BuybackEventStore.openFrom(day: LocalDate): List<BuybackEvent>` — `entry_floor ≤ day` 이고 `entry_floor ≥ day − 400일`, status ∈ {pending, adopted}
  - `LocalTradingDays.knownTradingDays(from: LocalDate, to: LocalDate): List<LocalDate>?` — 오름차순, 구간 안 평일 중 원장이 모르는 날이 하나라도 있으면 null(`ledger.getAll` 한 번)

- [ ] **Step 1: 실패하는 테스트**
  - `insertIsIdempotentByRceptNo`: 같은 `rceptNo` 두 번 → 첫째 true, 둘째 false, 행 1개.
  - `judgeOnlyUpdatesPending`: `judge(adopted)` 뒤 `judge(duplicate)` → 상태는 adopted 그대로.
  - `openFromFiltersByEntryFloor`: entry_floor 가 d+1 인 행은 `openFrom(d)` 에 없고, duplicate·ineligible 도 없다.
  - `knownTradingDaysNullWhenUnknown`: `InMemoryFetchLedger` 에 평일 하루를 모르게 두면 null, 모두 알면 휴장 확정일을 뺀 목록.
  - 테스트 날짜는 공유 DB 와 겹치지 않는 먼 미래(`McapUniverseTest` 처럼 2330년대).
- [ ] **Step 2: 실행해 실패 확인** — `cd backend && ./gradlew :core:test --tests '*BuybackEventStoreTest*' --tests '*LocalTradingDaysTest*'` → 컴파일 실패.
- [ ] **Step 3: 구현.** 테이블:

```sql
CREATE TABLE buyback_events (
    rcept_no    varchar(14) PRIMARY KEY,
    corp_code   varchar(8)  NOT NULL,
    symbol      varchar(6)  NOT NULL,
    corp_name   text        NOT NULL,
    report_nm   text        NOT NULL,
    rcept_dt    date        NOT NULL,
    kind        varchar(8)  NOT NULL CHECK (kind IN ('direct', 'trust')),
    fetched_at  timestamptz NOT NULL,
    backfill    boolean     NOT NULL,
    entry_floor date        NOT NULL,
    status      varchar(12) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'adopted', 'duplicate', 'ineligible')),
    reason      text,
    as_of       date,
    judged_at   timestamptz
);
CREATE INDEX ix_buyback_events_symbol ON buyback_events (symbol, rcept_dt);
CREATE INDEX ix_buyback_events_entry ON buyback_events (entry_floor);
```

  `insertIfAbsent` 는 `ON CONFLICT (rcept_no) DO NOTHING`.
- [ ] **Step 4: 통과 확인** — 같은 명령 → PASS.
- [ ] **Step 5: 커밋** — `feat(core): 자사주 공시 테이블(V14)·저장소와 원장 거래일 목록`

### Task 2: 공시 해석과 수집기

**Files:**
- Create: `backend/core/src/main/kotlin/com/quantfolio/event/buyback/BuybackCollector.kt`
- Test: `backend/core/src/test/kotlin/com/quantfolio/event/buyback/BuybackCollectorTest.kt`

**Interfaces:**
- Consumes: `OpenDartClient.get(path, params): JsonNode?`, Task 1 `BuybackEventStore.insertIfAbsent`
- Produces:
  - `object BuybackDisclosures { fun classify(reportNm: String): BuybackKind? ; fun entryFloor(rceptDt: LocalDate, fetchedAt: Instant, backfill: Boolean): LocalDate }`
  - `data class CollectResult(val calls: Int, val seen: Int, val inserted: Int)`
  - `BuybackCollector.collect(from: LocalDate, to: LocalDate, backfill: Boolean): CollectResult` — 실패는 예외(`DataSourceError`) 그대로 던진다. 키 미설정(`get` 이 null 이고 `enabled()` false)이면 `IllegalStateException("OpenDART 미설정")` — 미설정을 "0건"으로 뭉개지 않는다.

- [ ] **Step 1: 실패하는 테스트**
  - `classifyFollowsH7`: 공백 제거 뒤 판정 — `"주요사항보고서(자기주식취득결정)"` → direct, `"주요사항보고서(자기주식 취득 신탁계약 체결 결정)"` → trust, `"[기재정정]주요사항보고서(자기주식취득결정)"` → null, `"주요사항보고서(자회사의 주요경영사항)(자기주식취득결정)"` → null, `"주요사항보고서(자기주식처분결정)"`·`"…(자기주식취득신탁계약해지결정)"`·`"자기주식취득결과보고서"` → null.
  - `entryFloorRules`: rcept 2330-03-04(화), 수집 03-04 19:00 KST → 03-05; 수집 03-06 09:29 KST → 03-06; 09:30 KST → 03-07; backfill=true → 03-05.
  - `collectPagesAndSkipsBlankStockCode`: `FakeExternalHttp` 로 `list.json` 2쪽(`total_page`=2) → 두 쪽 모두 요청, `stock_code` 빈 행·비사건 행은 저장 안 됨, `calls`=2.
  - `collectSplitsIntoThreeMonthWindows`: 2330-01-01~2330-07-15 → 요청 구간 3개(`h7_dart.windows` 와 같은 89일 간격: 01-01~03-31, 04-01~06-29, 06-30~07-15).
  - `collectNoDataIsZeroNotFailure`: status 013 → `CollectResult(calls=1, seen=0, inserted=0)`.
  - `collectQuotaThrows`: status 020 → `SourceQuotaError`.
- [ ] **Step 2: 실행해 실패 확인** — `./gradlew :core:test --tests '*BuybackCollectorTest*'`
- [ ] **Step 3: 구현.** 요청 파라미터는 H7 과 같다: `bgn_de`, `end_de`(yyyyMMdd), `pblntf_detail_ty=B001`, `last_reprt_at=N`, `page_no`, `page_count=100`. 호출 사이 1초 대기(테스트에서는 0 — 생성자 인자 `pause: Duration`). `fetchedAt` 은 주입된 `Clock` 의 현재 시각.
- [ ] **Step 4: 통과 확인**
- [ ] **Step 5: 커밋** — `feat(core): 자사주 공시 수집기(OpenDART B001)`

### Task 3: 사건 판정 (중복·자격)

**Files:**
- Create: `backend/core/src/main/kotlin/com/quantfolio/event/buyback/BuybackJudge.kt`
- Test: `backend/core/src/test/kotlin/com/quantfolio/event/buyback/BuybackJudgeTest.kt`

**Interfaces:**
- Consumes: Task 1 저장소·`LocalTradingDays.knownTradingDays`·`previous`, `StockDailyStore.readSymbol(symbol, from, to)`
- Produces:
  - `data class JudgeResult(val adopted: Int, val duplicate: Int, val ineligible: Int, val stillPending: Int)`
  - `BuybackJudge.judgePending(): JudgeResult` — `pending()` 을 `rcept_dt, rcept_no` 순으로 처리. 같은 종목에 앞선 `pending` 이 남아 있으면 뒤 건도 보류.
  - 사유 문자열(고정): `duplicate`·`late_overlap`(중복), `no_price`·`not_kosdaq`·`not_common`·`low_value`·`few_valid_days`(자격, 이 순서로 처음 걸린 것)

규칙(H7 `first_events`·`eligibility` 그대로):
- **중복:** 같은 종목의 duplicate 아닌(adopted·ineligible) 공시 중 `rcept_dt` 가 이 건 이하인 가장 최근 건 L 에 대해 `knownTradingDays(L.rcept_dt, rcept_dt − 1일).size ≤ 126` 이면 `duplicate`. 이 건보다 늦은 adopted 건 M 이 있고 `knownTradingDays(rcept_dt, M.rcept_dt − 1일).size ≤ 126` 이면 `late_overlap`. 같은 `rcept_dt` 면 거리 0 이라 중복이다.
- **자격(asOf = `previous(rcept_dt)`):** 252거래일 창 = `knownTradingDays(asOf − 400일, asOf)` 의 마지막 252개, 20일 창 = 그중 마지막 20개. 행이 없는 날의 거래대금·거래량은 0.
  asOf 행이 없거나 `close`·`marketCap` 이 null → `no_price`; asOf 행 `market` ≠ `KOSDAQ` → `not_kosdaq`; asOf 이하 30일(달력) 안 마지막 `stockKind` ≠ `보통주`(없으면 포함) → `not_common`; 20일 평균 거래대금 < 10억 → `low_value`; 거래량 > 0 인 날 < 120 → `few_valid_days`.
- `previous` 나 `knownTradingDays` 가 null(원장이 모름)이면 그 건은 `pending` 그대로 두고 `stillPending` 에 센다.

- [ ] **Step 1: 실패하는 테스트** (합성 거래일·`stock_daily` 행, 2330년대)
  - `eligibleEventAdopted`: 252일 모두 거래량 > 0, 거래대금 매일 10억 → adopted, `asOf` = rcept 직전 거래일.
  - `valueJustBelowThresholdIneligible`: 20일 중 하루 거래대금 0, 나머지 10억 → `low_value`(평균 9.5억).
  - `validDays119Ineligible` / `validDays120Adopted`.
  - `kindFilledWithin30Days`: asOf 행 `stockKind` null, 25일 전 `보통주` → adopted; 31일 전이면 `not_common`.
  - `kospiOnAsOfIneligible`: asOf 행 market KOSPI → `not_kosdaq`.
  - `secondFilingWithin126Duplicate`: 같은 종목, 첫 공시 뒤 126거래일째 공시 → duplicate, 127거래일째 → 판정 진행.
  - `ineligibleFilingStillBlocksLater`: 첫 공시 `low_value`, 50거래일 뒤 공시 → duplicate(H7: 자격 미달도 뒤를 막는다).
  - `sameDayTwoFilingsAdoptOne`: 같은 날 direct·trust → 하나 adopted(작은 `rcept_no`), 하나 duplicate.
  - `lateEarlierFilingIsDuplicate`: adopted 건보다 3거래일 이른 공시가 나중에 insert → `late_overlap`.
  - `unknownLedgerDayKeepsPending`: 창 안 평일 하루를 원장이 모름 → status pending, `stillPending`=1.
- [ ] **Step 2: 실행해 실패 확인** — `./gradlew :core:test --tests '*BuybackJudgeTest*'`
- [ ] **Step 3: 구현** — 종목당 `readSymbol` 한 번(asOf − 400일 ~ asOf).
- [ ] **Step 4: 통과 확인**
- [ ] **Step 5: 커밋** — `feat(core): 자사주 사건 판정(H7 중복·자격 규칙)`

### Task 4: worker 일일 수집·과거 적재

**Files:**
- Modify: `backend/worker/src/main/kotlin/com/quantfolio/worker/WorkerJobs.kt` (함수 추가, 생성자에 `BuybackCollector`·`BuybackJudge`)
- Modify: `backend/worker/src/main/kotlin/com/quantfolio/worker/WorkerSchedule.kt` (`@Scheduled` + `catchUpMissed`)
- Create: `backend/worker/src/main/kotlin/com/quantfolio/worker/BuybackBackfillRunner.kt` (기존 `DartBackfillRunner` 와 같은 수동 실행 방식)
- Modify: `backend/core/src/main/kotlin/com/quantfolio/common/RedisKeys.kt` (락 키 `BUYBACK_COLLECT_LOCK` = `"lock:buyback_collect"`, TTL 상수)
- Test: `backend/worker/src/test/kotlin/com/quantfolio/worker/WorkerJobsTest.kt`, `WorkerScheduleTest.kt`, `WorkerCatchUpTest.kt`

**Interfaces:**
- Consumes: Task 2 `collect`, Task 3 `judgePending`
- Produces:
  - `WorkerJobs.collectBuyback(): Map<String, Any?>` — 범위 = 오늘(KST) − 7일 ~ 오늘, `backfill=false` 수집 → 판정. 성공이면 `ok`=true. 수집 예외면 `ok`=false + critical 알림 code `buyback_collect_failure`(dedup 20h), 판정 보류가 남으면 warning `buyback_judge_pending`(dedup 20h). 락(`withLockOrElse`)으로 과거 적재와 겹치지 않는다.
  - `WorkerJobs.backfillBuyback(from: LocalDate): Map<String, Any?>` — `from` ~ 어제, `backfill=true`, 그 뒤 판정.
  - 스케줄 `BUYBACK_CRON = "0 0 19 * * MON-FRI"`, 배치 이름 `"collect_buyback"`(성공 때만 `workerLastRun` 표시 — 기존 `run` 동작).
  - 수동 실행 설정 `quantfolio.buyback-backfill.from`(예: `2022-06-01`).

- [ ] **Step 1: 실패하는 테스트**
  - `collectBuybackFailureAlertsCriticalAndNotOk`: 수집기가 `SourceQuotaError` → 결과 `ok`=false, critical `buyback_collect_failure` 1건.
  - `collectBuybackRunsJudgeAfterCollect`: 성공 → 판정 호출, `ok`=true.
  - `scheduleMarksOnlyOnSuccess`: `ok`=false 면 `workerLastRun("collect_buyback")` 미기록(기존 `run` 규칙 확인).
  - `catchUpRunsMissedBuybackCollect`: 표시가 없으면 기동 따라잡기에서 실행.
- [ ] **Step 2: 실행해 실패 확인** — `./gradlew :worker:test --tests '*WorkerJobsTest*' --tests '*WorkerSchedule*' --tests '*WorkerCatchUp*'`
- [ ] **Step 3: 구현**
- [ ] **Step 4: 통과 확인**
- [ ] **Step 5: 커밋** — `feat(worker): 자사주 공시 일일 수집·판정과 과거 적재`

### Task 5: 유니버스 소스 `KOSDAQ_BUYBACK` (엔진)

**Files:**
- Create: `backend/core/src/main/kotlin/com/quantfolio/event/buyback/BuybackUniverse.kt`
- Modify: `backend/core/src/main/kotlin/com/quantfolio/strategy/StrategySchemas.kt:125` (Lit 에 값 추가, 일관성 검사)
- Modify: `backend/core/src/main/kotlin/com/quantfolio/backtest/BacktestRunner.kt:218-219` (거부)
- Modify: `backend/engine/src/main/kotlin/com/quantfolio/engine/Runners.kt:59-80` (`RunnerContext.buyback: BuybackUniverse`)
- Modify: `backend/engine/src/main/kotlin/com/quantfolio/engine/RebalanceRunner.kt` (`resolveUniverse`, `computePlan`·`historyBarsNeeded` 의 `hasRuleType`)
- Test: `backend/core/src/test/kotlin/com/quantfolio/event/buyback/BuybackUniverseTest.kt`, `backend/core/src/test/kotlin/com/quantfolio/strategy/StrategySourceTest.kt`, `backend/core/src/test/kotlin/com/quantfolio/backtest/BacktestRunnerLocalTest.kt`, `backend/engine/src/test/kotlin/com/quantfolio/engine/RunnersTest.kt`

**Interfaces:**
- Consumes: Task 1 `openFrom`·`knownTradingDays`, `RedisKeys.workerLastRun("collect_buyback")`
- Produces: `BuybackUniverse.members(day: LocalDate): List<String>` — 종목코드 오름차순. 실패는 `MarketDataNotLoaded`:
  - 수집 표시가 없거나 `previous(day)` 18:00 KST 보다 이르면 kind `buyback_collect`
  - `openFrom(day)` 에 pending 이 있으면 kind `buyback_judge`
  - `knownTradingDays(entry_floor, day − 1일)` 이 null 이면 kind `trading_days`
  - 그 밖: adopted 중 `[entry_floor, day)` 거래일 수 < 126 인 종목
- 엔진: `source == "KOSDAQ_BUYBACK"` 이면 `resolveUniverse` = `ctx.buyback.members(todayKst)`, `hasRuleType` = false(모멘텀 좁히기·lookback 봉 요구 없음). `MarketDataNotLoaded` 는 기존 `alertDataGap` 경로(주문 없음, critical 에피소드 1회).
- 스키마: `source` Lit 에 `KOSDAQ_BUYBACK`. 이 소스면 `selection.method` 는 `all` 만 허용(아니면 `ValueError("universe_rule.source='KOSDAQ_BUYBACK' 은 selection.method='all' 만 지원합니다.")`).
- 백테스트: 이 소스면 `ValueError("KOSDAQ_BUYBACK 은 실거래 전용입니다(백테스트 미지원).")`.

- [ ] **Step 1: 실패하는 테스트**
  - `activeForExactly126TradingDays`: entry_floor = 거래일 E → E 부터 125거래일 뒤까지 포함, 126거래일 뒤 결정일에 빠짐.
  - `entryFloorOnHolidayStartsNextTradingDay`: entry_floor 가 휴장 확정일 → 다음 거래일부터 포함, 보유 일수도 그날부터 셈.
  - `pendingEventBlocks`: entry_floor ≤ d 인 pending 1건 → `MarketDataNotLoaded(kind="buyback_judge")`.
  - `staleMarkerBlocks`: 결정일 화요일, 표시 = 월요일 17:59 KST → `buyback_collect`; 월요일 19:00 → 통과; 결정일 월요일·표시 금요일 19:00 → 통과.
  - `buybackSourceIgnoresMomentumType`(엔진): 활성 30종목, `max_position_pct` 0.10, `method` all → 목표 30종목, 각 1/30. 활성 5종목 → 각 0.10, 합 0.5.
  - 스키마: `buybackSourceRequiresMethodAll`, `buybackSourceAllowsEmptyUniverse`; 백테스트: `backtestRejectsBuybackSource`.
- [ ] **Step 2: 실행해 실패 확인** — `./gradlew :core:test --tests '*Buyback*' --tests '*StrategySourceTest*' --tests '*BacktestRunnerLocalTest*'` 및 `./gradlew :engine:test --tests '*RunnersTest*'`
- [ ] **Step 3: 구현**
- [ ] **Step 4: 통과 확인** — 위 명령 + `./gradlew build` 전체 PASS
- [ ] **Step 5: 커밋** — `feat(engine): 유니버스 소스 KOSDAQ_BUYBACK(자사주 사건 활성 종목)`

### Task 6: 실자료 대사 (커밋 없음 — 결과는 `research/paper-log.md`)

모의 스택(`qf-paper`, 메모리 참고)에서 한다. 운영 DB 에 시세 과거 백필은 하지 않는다(공시 테이블 적재만).

- [ ] **Step 1:** 새 이미지로 worker 기동(Flyway V14 적용) → `quantfolio.buyback-backfill.from=2022-06-01` 로 과거 적재 1회. 기대: 실패 0, `stillPending` 0(아니면 빠진 거래일을 보고).
- [ ] **Step 2:** `research/a1_check_db.py`(새로, `research/` 는 git 제외)로 DB 판정과 `a1_screen.judged()` 를 2023-01-02 ~ 2026-11-30 진입분에서 비교: 채택 종목·진입일 일치 건수, 차이는 사유별(`rcept_no` 단위)로 표. 기대: 차이 0, 또는 사유가 전부 설명됨(예: 패널 시작 2022-01-03 때문에 252일 창이 짧았던 2023-01 초 사건, `stock_code` vs `corp.csv` 매핑 차이).
- [ ] **Step 3:** 결과를 `research/paper-log.md` 에 기록. 설명 안 되는 차이가 있으면 멈추고 사용자에게 보고(판정 코드 수정은 새 커밋으로, 정답은 H7 규칙).
- [ ] **Step 4:** 저녁 19:00 일일 수집이 한 번 돌고 `workerLastRun("collect_buyback")` 표시가 생기는지 확인.

### Task 7: A1a 전략 설정 고정 (시작은 사용자 확인 뒤)

- [ ] **Step 1:** 설정 JSON 을 `research/a1/a1a_config.json` 에 쓴다(설계 A1a 표 그대로):
  `type` rebalance, `cadence` daily, `rebalance_time` 09:30, `capital` 100000000, `weighting` equal, `drift_band_pct` 0.01,
  `selection` = { `method` all, `universe_rule` { `source` KOSDAQ_BUYBACK } }, `universe` [], `risk_layer` = { `max_position_pct` 0.10, `mdd_kill_pct` 0.40 }, 국면 필터·패닉 없음.
  키 이름은 `StrategySchemas` 의 리밸런스 스키마에 맞춘다(검증 API 로 통과 확인).
- [ ] **Step 2:** sha256 을 `research/paper-log.md` 의 A1 절에 적는다.
- [ ] **Step 3:** 모의 계좌에서 KOSDAQ 종목 현재가·잔고 읽기 전용 조회(`kisProbe`)로 주문 가능 시장인지 확인.
- [ ] **Step 4:** 사용자에게 시작 여부를 묻는다. 승인 뒤 새 전략 번호로 생성·시작하고 시작일을 paper-log 에 적는다(평가일 = 시작일 + 12개월).

## 이 계획 밖

- A1b 사건형 러너(사건 원장·09:40 매수·e+126 매도·킬 뒤 정지) — 이 계획의 `BuybackEventStore`·`entry_floor` 규칙 위에 별도 계획.
- 12개월 재현 평가용 Python 시뮬레이터의 DB 판정 읽기 — 평가 전에 만든다.
- R1 국면 배분기 — A1a 운영 뒤.
