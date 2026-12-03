# 안정형 S1 저변동 리밸런스 모의 운영 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** S1 설정으로 전략을 만들어 거르기 백테스트 1회를 통과시키고, qf-paper 모의 계좌에서 운영을 시작해 12개월 뒤 평가할 기록을 남긴다.

**Architecture:** 엔진 코드 변경 없음. qf-paper web API(18000)로 전략 생성·백테스트·시작, 비교 계산은 `research/`(비공개) 스크립트 하나가 백테스트 응답과 DB `index_ohlcv`(1028)를 읽어 한다.

**Tech Stack:** curl(쿠키 로그인), Python(`research/` 관례, `-X utf8`), psql(qf-paper DB 15432), `kisProbe balance`.

**Spec:** `docs/superpowers/specs/2026-12-03-s1-lowvol-paper-design.md`

## Global Constraints

- 설정은 스펙 표 그대로 — 거르기·모의 결과를 보고 바꾸지 않는다. 바꾸면 새 전략으로 다시 센다.
- 전략 37·38·23 시작 금지. S1 은 새 전략 번호.
- 수치 결과는 `research/trials.md`·`research/paper-log.md` 에만(커밋 금지 폴더). 공개 저장소에는 상태만.
- 로그인·비밀번호 취급은 메모리 `qf-paper-stack` 방법 그대로(값 출력 금지, 10회 오류 잠김).
- **주문이 나가는 동작(전략 start)은 사용자 확인 후.** `kisProbe` 는 `balance` 만.
- 날짜는 KST(Git Bash `date` 는 UTC — PowerShell `Get-Date` 로).

## Review Focus

1. 백테스트 응답 `equity_curve` 날짜와 KOSPI200 지수 날짜가 어긋남 → 공통 거래일로만 맞춰 비교(한쪽에만 있는 날은 버리고 개수 보고).
2. KOSPI_MCAP 유니버스 시총 미적재 구간 → 백테스트가 오류/빈 결과면 판정하지 않고 보고(0 수익으로 취급 금지).
3. 모의 계좌 잔고 < 3,000만원 또는 보유 종목이 남아 있음 → 시작하지 않고 보고.
4. 시작 다음 거래일 주문이 0건 → 실패로 보고(조용히 대기 금지). `initial_fill_immediate` 값에 따라 기대 시각이 다르다(Task 2 Step 3).
5. 같은 계좌의 다른 live 전략 존재 → 목록 확인 후 보고(현재 live 0 이 전제).

---

### Task 1: 전략 생성 + 거르기 백테스트

**Files:**
- Create: `research/s1_screen.py`(비교 계산), `research/s1/config.json`(제출한 설정 사본), `research/s1/backtest.json`(응답 원문)
- Modify: `research/trials.md`(시행 1행 추가)

**Interfaces:**
- Produces: 전략 id(`research/s1/strategy_id`), 판정 `PASS`/`FAIL` — Task 2 는 PASS 일 때만.

- [ ] **Step 1: 설정 파일 작성** — `research/s1/config.json`:

```json
{"type":"rebalance","universe":[],
 "selection":{"method":"score","top_n":20,
   "factor_weights":{"momentum":0,"value":0,"lowvol":1.0,"quality":0,"growth":0,"residual_momentum":0,"pead":0},
   "universe_rule":{"type":"momentum","source":"KOSPI_MCAP","pick":100}},
 "weighting":"equal","cadence":"monthly","rebalance_dom":1,"rebalance_time":"14:30",
 "drift_band_pct":0.05,"risk_layer":{"max_position_pct":0.10,"mdd_kill_pct":0.25},
 "capital":30000000,"benchmark_index":"KOSPI200"}
```

- [ ] **Step 2: 로그인 → `POST /api/strategies`** `{"name":"S1 안정형 저변동","config":<위 파일>}`. 201 이고 응답 `config.selection.universe_rule.pick == 100`, `status` 가 live 아님을 확인. id 를 `research/s1/strategy_id` 에 저장. 422 면 메시지 그대로 보고하고 멈춤(설정을 임의로 고치지 않는다).
- [ ] **Step 3: `POST /api/strategies/{id}/backtest`** `{"period_start":"2023-01-02","period_end":"2026-11-30"}` → 응답 전체를 `research/s1/backtest.json`. 1회만.
- [ ] **Step 4: `research/s1_screen.py` 작성** — 인자 `backtest.json`. `equity_curve` 일수익률과 qf-paper DB `index_ohlcv` ticker `1028` 종가 일수익률을 **공통 날짜로** 맞춰 각각 연율 변동성(일 표준편차 × √252)·최대낙폭을 내고 `PASS` = (S1 변동성 < KOSPI200) and (S1 MDD 가 더 얕음). 공통 날짜 수·버린 날짜 수도 출력. 파일 끝 `__main__` 에 합성 곡선 assert 자체검사 1개(상수 곡선 vs 흔들리는 곡선 → 변동성·MDD 비교가 맞게 나옴).
- [ ] **Step 5: 자체검사 → 실제 실행**
  Run: `python -X utf8 research/s1_screen.py --selftest` 후 `python -X utf8 research/s1_screen.py research/s1/backtest.json`
  Expected: 자체검사 OK, 이어 두 지표와 `PASS` 또는 `FAIL`.
- [ ] **Step 6: 기록** — `research/trials.md` 에 "S1 거르기(2026-12-03)" 절: 기간·변동성 둘·MDD 둘·총수익·판정. **FAIL 이면 여기서 멈추고 사용자에게 보고**(설정 수정 금지).
- [ ] **Step 7: 커밋(공개 쪽 없음)** — `research/` 는 무시 폴더라 커밋할 것 없음. 확인: `git status --short` 가 비어 있다.

### Task 2: 모의 계좌 확인 + 운영 시작

**Interfaces:**
- Consumes: Task 1 의 `strategy_id`, PASS.
- Produces: 운영 시작일(KST), 첫 체결 확인.

- [ ] **Step 1: 잔고 조회** — `kisProbe balance`(메모리 `kis-vts-probe` 방법, 읽기 전용). 예수금 ≥ 3,000만원이고 보유 0 인지. 아니면 멈추고 보고.
- [ ] **Step 2: live 전략 확인** — `GET /api/strategies` 에서 status live 인 것이 없는지. 있으면 보고.
- [ ] **Step 3: 사용자 확인 받기** — 질문에 넣을 것: 전략 id, 자본, 첫 매수 시점. `initial_fill_immediate` 는 스펙 기본(false)이면 첫 매수는 2027-01 첫 리밸런스, true 로 `PATCH` 하면 시작일 14:30. **추천: true**(기록이 한 달 일찍 시작, 설정의 다른 값은 그대로). 사용자 답대로.
- [ ] **Step 4: `POST /api/engine/strategies/{id}/start`** → `{"status":"live"}`.
- [ ] **Step 5: 첫 리밸런스 확인(해당 거래일 15:40 KST 이후)** — 그 전략 주문이 20건 안팎으로 생겼고 체결·포지션이 기록됐는지, critical 알림이 없는지(`GET /api/alerts`). 주문 0건이면 엔진 로그 `docker compose -p qf-paper logs engine --since 6h` 에서 이 전략 줄을 찾아 보고.

### Task 3: 평가 기록 고정

**Files:**
- Modify: `research/paper-log.md`, `docs/superpowers/specs/2026-12-03-s1-lowvol-paper-design.md`(상태 줄만), 메모리 `strategy-research.md`

- [ ] **Step 1: `research/paper-log.md` 에 S1 절** — 전략 id, 시작일, `config.json` sha256 앞 16자, 거르기 결과 요약, **평가일 = 시작일 + 12개월**, 스펙의 전환 조건 5개를 문턱 그대로 복사.
- [ ] **Step 2: 스펙 상태 줄** → `상태: 승인(2026-12-03), 모의 운영 중(시작 YYYY-MM-DD, 평가 YYYY-MM-DD).`
- [ ] **Step 3: 메모리 갱신** — `strategy-research.md` 에 "2026-12-03 재개: 안정형 S1 모의 운영(전략 id, 평가일), 공격형 A1 설계 예정" 한 줄과 "모의 자체를 검증으로 쓴다" 결정.
- [ ] **Step 4: 커밋**

```bash
git add docs/superpowers/specs/2026-12-03-s1-lowvol-paper-design.md docs/superpowers/plans/2026-12-03-s1-lowvol-paper.md
git commit -m "docs(spec): 안정형 S1 모의 운영 시작으로 상태 갱신"
```
