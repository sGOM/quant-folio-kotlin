# KOSDAQ 사건형 전략 검증(H7) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 자사주 취득(E1)·실적 서프라이즈(E2)를 2015~2022 KOSDAQ 에서 한 번만 판정하는 Python 스크립트를 만든다.

**Architecture:** 순수 계산(`h7_rules.py`), 수집(`h7_dart.py`), 합성 검정력(`h7_power.py`)을 나눈다. 합성 검정력이 통과해야 수집하고, 자료 점검이 통과해야 등록·판정한다. 운영 코드·DB·스키마는 바꾸지 않는다.

**Tech Stack:** Python 3.14, numpy, scipy(H6 와 같은 환경), 표준 라이브러리 `urllib`. 추가 설치 없음. 테스트는 `assert` 함수를 `python -X utf8 test_h7.py` 로 실행한다.

**Spec:** `docs/superpowers/specs/2026-11-30-kosdaq-event-strategy-design.md`

## Global Constraints

- `research/` 는 git 제외다. 커밋 대신 sha256 앞 16자를 `research/hypotheses.md` 에 적는다. 실수치와 받은 자료는 커밋하지 않는다.
- 왕복 비용 0.93%(수수료 0.015%×2 + 슬리피지 0.30%×2 + 매도세 0.30%). 사건 포트폴리오에만 부과한다.
- E1 보유 126, E2 보유 60 거래일. 접수일 다음 거래일 시가 진입, 보유일 뒤 종가 청산. 마지막 청산 ≤ 2022-12-29.
- 유니버스: KOSDAQ 보통주, 직전 20일 평균 거래대금 ≥ 10억원, 직전 252일 중 유효 ≥ 120일. 접수일 **직전** 거래일까지의 값만 쓴다.
- 보유 10종목 미만인 날은 종목당 10%, 나머지는 현금.
- 수익률 = `종가 ÷ (종가 − 전일대비) − 1`(원자료 `stock_daily_snapshots`). 시장 평균에만 가격제한폭(H6 `market_return`).
- 단측, Newey-West lag 3, Holm(2개, 전체 5%). 순위 IC 금지.
- **Task 5 전에는 수익률의 평균·부호를 출력하거나 저장하는 명령이 없다.** 산포만 쓴다.
- API 키는 호출 함수 안에서 변수로만 읽는다. 020·401·오류는 즉시 멈추고 보고하며 재시도하지 않는다. 호출 사이 1초.
- 휴장일 0원 행 정리가 끝나기 전에는 코드와 테스트만 작성한다. 합성·실자료 계산은 그 뒤.

## Review Focus

1. 금액이 빈칸·`-`·쉼표·괄호 → 결측 또는 음수로 정확히(0 아님) — Task 3
2. 12월 결산이 아닌 회사 → E2 에서 제외하고 건수를 보고 — Task 3
3. 보유 중 KOSPI 이전 → 종목코드로 수익률을 잇는다 — Task 1
4. 시가 0·거래량 0 → 진입하지 않는다(0% 로 채우지 않음) — Task 1
5. 사건이나 대조군이 빈 날 → 그 날을 빼고 건수를 보고(0 나눗셈 없음) — Task 1

---

### Task 1: 규칙과 포트폴리오

**Files:** Create `research/h7_rules.py`, `research/test_h7.py`

**Interfaces — Produces:**
- `Event(symbol: str, rcept: date, kind: str)` — kind ∈ `E1`, `E1c`, `E2`, `E2c`
- `Panel(days: list[date], symbols: list[str], o, c, prev, vol, value, cap: ndarray[T,N], kind: ndarray[T,N])` — `prev` = 종가 − 전일대비
- `first_events(events, gap_days: int, days) -> list[Event]`
- `eligible(p: Panel, symbol: str, asof: int) -> bool` — `asof` = 접수 직전 거래일 인덱스
- `calendar_portfolio(p, events, hold: int) -> tuple[ndarray, ndarray, dict]` — (일 초과수익, 일 포트폴리오 수익, 진단)
- `monthly(daily, days) -> ndarray`(산술 합), `nw_t(x, lag=3) -> float`, `holm(p: list[float], alpha=.05) -> list[bool]`

- [ ] **Step 1: 실패하는 테스트**

| 테스트 | 단언 |
|---|---|
| `no_lookahead` | 접수 당일 이후 값을 흔들어도 `eligible`·시총 분위가 같다 |
| `entry_next_open` | 접수일 d → d+1 시가 진입. 첫날 수익 = 종가/시가 − 1, 비용은 매수 0.315%·매도 0.615% |
| `hold_and_exit` | hold=3 → 진입일 포함 3번째 종가에 청산 |
| `limit_up_skipped` | 시가 ≥ 기준가×(1+제한폭)×0.995 → 진입 안 함, 진단에 1건 |
| `halt_not_filled` | 시가 0·거래량 0 → 진입 안 함, 진단에 1건 |
| `delisted_exit` | 마지막 행 종가에 청산, 예외 없음 |
| `market_move` | 시장이 KOSPI 로 바뀌어도 수익률이 이어진다 |
| `weight_cap` | 보유 4종목 → 각 10%, 현금 60% |
| `matched_control` | 같은 시총 분위 등가중에서 사건 종목 제외, 빈 분위면 그 사건을 빼고 진단에 1건 |
| `empty_day` | 사건이 없는 날은 결과에서 빠지고 진단에 건수 |
| `first_events` | 126거래일 안 재공시 제거, 밖이면 유지 |
| `nw_and_holm` | `nw_t` 가 H6 판과 같다. `holm([.01,.04])==[True,True]`, `holm([.03,.04])==[False,False]` |

- [ ] **Step 2:** `cd research && python -X utf8 test_h7.py` → 실패 확인.
- [ ] **Step 3:** 구현 → 같은 명령 통과.
- [ ] **Step 4:** 변이 5종(당일 진입, 정지일 0 채움, 분위를 접수 당일로, 재공시 제거 삭제, 매도세 누락)을 하나씩 넣어 테스트가 잡는지 확인하고 되돌린다.

### Task 2: 판정 함수와 합성 검정력 — 멈춤 관문 1

**Files:** Create `research/h7_power.py`; Modify `research/h7_rules.py`, `research/test_h7.py`

**Interfaces — Produces:** `decide(excess: dict[str, ndarray], port: dict[str, ndarray], half: int) -> dict` — E1·E2 마다 `{검정, 크기, 기간, 대조, 절대, 통과}`. `run()` 은 **이 시점에** `h7_rules.py`·`h7_dart.py`·자료 파일의 sha256 을 `research/h7/registered.json` 과 대조하고, 다르거나 파일이 없으면 계산 전에 종료한다(등록 뒤 스크립트를 고칠 일이 없게).

- [ ] **Step 1: 실패하는 테스트** — `decide` 의 다섯 조건을 하나씩 어기면 `통과` 가 False(조건마다 1건). 월평균×12 = .0999 → 크기 False, .1001 → True. 대조군이 단측 5% 로 유의하게 양수면 False. 포트폴리오 연복리 ≤ 0 이면 False. `run()` 은 등록 파일이 없으면 자료를 읽기 전에 종료.
- [ ] **Step 2:** 실패 확인 → 구현 → 통과.
- [ ] **Step 3:** `power()`: 개별·시총 분위·시장 세 요인과 2020-03 사건 몰림. 사건 수는 E1 연 200·E2 연 550(어림)과 각각의 절반. 참 초과수익 연 0·10·15·20·30%.
- [ ] **Step 4:** 2014~2022 KOSDAQ 원자료에서 **표준편차만** 잰다. 평균은 출력·저장하지 않는다. 여유 메모리 2GB 미만이면 시작하지 않는다.
- [ ] **Step 5 (관문 1):** 귀무에서 하나라도 통과 ≤ 5%, 연 20% 에서 하나라도 통과 ≥ 80%(사건 수 절반일 때도 표에 함께). 아니면 멈추고 사용자에게 돌아온다. 통과해도 보고하고 수집 승인을 받는다.

### Task 3: DART 수집과 해석

**Files:** Create `research/h7_dart.py`; Modify `research/test_h7.py`

**Interfaces — Produces:** `windows(a, b) -> list[tuple[date, date]]`, `parse_list(items) -> list[Event]`, `parse_report(report_nm) -> tuple[int, str] | None`, `parse_amount(s) -> int | None`, `collect(outdir, get)`(`get(path, params) -> dict` 주입), `surprises(...) -> list[Event]`

- [ ] **Step 1: 실패하는 테스트**

| 테스트 | 단언 |
|---|---|
| `windows` | 겹침·빈틈 없이 각 3개월 이하 |
| `parse_list` | `[기재정정]`·`[첨부정정]` 제외, 취득·신탁체결 → E1, 처분 → E1c, 시장 K 만 |
| `parse_report` | `사업보고서 (2016.12)`→(2016,'11011'), `분기보고서 (2016.03)`→'11013', `반기보고서 (2016.06)`→'11012', `분기보고서 (2016.09)`→'11014', `사업보고서 (2016.03)`→None |
| `parse_amount` | `''`·`'-'`·None → None, `'1,234'`→1234, `'(1,234)'`→−1234 |
| `stop_on_020` | status 020 → 예외, 그 뒤 호출 0 |
| `q4` | 4분기 = 연간 − 3분기 누적, 한쪽이 없으면 None |
| `prior_quarter_cutoff` | 상·하위 10% 경계가 직전 분기 사건에서만 나온다 |
| `amended` | `rcept_no` 가 최초 접수번호와 다르면 정정 표시 |
| `resume` | 이미 받은 창·묶음은 다시 부르지 않는다 |
| `key_not_logged` | 예외 메시지와 출력에 키가 없다 |

- [ ] **Step 2:** 실패 확인 → 구현(네트워크 없음) → 통과.

### Task 4: 시험 호출·수집·자료 점검 — 멈춤 관문 2 (사용자 승인 필요)

- [ ] **Step 1:** 시험 호출 2회(공시목록 2016-01 시장 K, 다중회사 2개사 2016 사업보고서). 필드 이름만 출력해 영업이익·접수번호를 확인하고, 설계와 다르면 멈춘다.
- [ ] **Step 2:** DART 백필이 돌지 않을 때 `python -X utf8 h7_dart.py collect`.
- [ ] **Step 3:** KOSDAQ 원자료 2014-01-02~2022-12-31 을 읽기 전용으로 `research/h7/prices.csv.gz` 에 저장하고 행 수를 대조한다.
- [ ] **Step 4:** 수익률을 뺀 점검 보고: 사건 수 4종, 정정 비율, 보통주 빈칸 비율, 2015~2022 에 사라진 종목의 공시 연결 비율, 12월 결산 아닌 회사 수.
- [ ] **Step 5 (관문 2):** 연결 비율 < 80%, 정정 비율 > 10%(E2), 사건 < 400(E1·E2) 이면 멈추고 보고한다.

### Task 5: 등록과 판정 1회 (사용자 승인 필요)

- [ ] **Step 1:** `hypotheses.md` H7 에 규칙·기준·해시를 적고 `registered.json` 을 만든다. 이 뒤로 스크립트와 자료를 바꾸지 않는다.
- [ ] **Step 2:** `python -X utf8 h7_rules.py run` 을 **한 번** 실행한다. 정정 제외(본)·포함(민감도)을 함께 계산하고 **둘 다** 통과해야 통과다.
- [ ] **Step 3:** 결과를 `trials.md` 에, 판정을 `hypotheses.md` 에 추가한다. 통과가 없으면 종료, 있으면 엔진 설계를 새로 제안한다.
- [ ] **Step 4:** 메모리 `strategy-research` 와 설계 문서의 상태 줄을 갱신한다.
