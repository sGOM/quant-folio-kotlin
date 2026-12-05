# 전략 연구실(strategy-lab) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 배분기 × 슬리브 묶음 조합을 과적합 방지 관문으로 거르는 Python 검증 도구, 전문가 에이전트 4종, 라운드 단위 스킬을 만든다. 라운드 0(관문 검정력)까지 돌린다.

**Architecture:** 관문·장부·봉인·자료 적재는 `research/lab/` 한 패키지에만 둔다. 에이전트와 스킬은 이 패키지를 부르기만 한다.
- L1: JKP 월간 국가별 자료로 시뮬레이션한 뒤 국가 등가중으로 합친다.
- L2: Kotlin 백테스트 API 로 받은 일별 슬리브를 Python 으로 배분 합성한다(`research/r1_screen.py` 방식).
- L3: KOSDAQ 2010 ~ 2013 과 DART 자료로 `a1_screen` 시뮬레이터를 다시 쓴다.

**Tech Stack:** Python 3(numpy 2.5, scipy 1.18, pytest 9.1, 표준 라이브러리 urllib), Claude Code agents/skills(markdown), 기존 Kotlin 백테스트 HTTP API.

**Spec:** `docs/superpowers/specs/2026-12-04-strategy-lab-design.md`

## Global Constraints

- **미래참조 금지.**
  - 월 t 의 비중은 t−1 월말까지의 자료로만 정하고 t 월 수익에 적용한다.
  - 일별은 직전 거래일 종가까지만 쓴다.
- `research/` 는 gitignore 다.
  - lab 코드와 실수치는 커밋하지 않는다. 각 모듈의 sha256 앞 16자를 장부에 남긴다.
  - `.claude/agents/`·`.claude/skills/` 는 커밋한다. 이 파일들에 실수치는 쓰지 않는다.
- **내려받은 자료**
  - 받은 자료는 `research/data/external/` 아래, 자료마다 새 폴더에 둔다.
  - zip 안 이름을 검증한 뒤 푼다.
  - 스크립트는 자료 폴더 밖(`research/lab/`)에 둔다.
- KRX 는 Open API(`https://data-dbg.krx.co.kr/svc/apis/sto/…`, `AUTH_KEY` 헤더, 키 `secrets/krx_openapi_key.txt`)만 쓴다. MDC 는 쓰지 않는다. DART 호출 간격은 1초 이상이다.
- **시크릿:** 키 값은 출력·로그·장부에 남기지 않는다. qf-paper 로그인 비밀번호는 `secrets/qf_password.txt`.
- 운영 DB 에 쓰지 않는다. 읽기 전용 내보내기만 한다.
- **연구 전략**
  - Kotlin 연구 전략은 새로 만들어 백테스트만 한다. 엔진 시작은 금지다.
  - 전략 37·38·23 은 건드리지 않는다.
- **봉인 예산:** L1 봉인 개봉 5회, L3 봉인 개봉 2회. 다 차면 그 경로는 닫힌다.
- **관문 문턱(설계 고정)**
  - G1: 학습 · 시험 사이 12개월 간격
  - G3: DSR ≥ 0.95
  - G4: PBO ≤ 0.2 (라운드 단위)
  - G5: ±25% 격자의 70% 이상이 기준선을 이김, 12개월 블록 부트스트랩 1,000회 Sharpe 5 백분위 > 0
  - 라운드 상한: 배분기 4 × 묶음 4. 앙상블 k ≤ 3
- **L2 구현 확인**
  - 대리 수익과 월 상관 ≥ 0.5
  - 비용 차감 누적 > 0
  - 최대낙폭 ≤ 같은 묶음 고정 위험 균등
  - 연수익(CAGR) ≥ 12%
  - 최대낙폭 ≤ 30%
- **판정 기준(사용자 고정 2026-12-05)**
  - L1 봉인: 앙상블 Sharpe > 같은 묶음 고정 위험 균등, 최대낙폭이 그보다 얕다.
  - L3 봉인: 비용 차감 누적 > 0 이고 대조군 이상.
- **봉인 구성**
  - 봉인 국가: 고정 시드로 약 30% 를 고른다(선진·신흥 층화). 선진 국가 목록은 `research/r1_pool.py` 의 `DEVELOPED` 를 쓴다.
  - JKP 한국: 1990-01 ~ 2010-12 만 봉인으로 쓴다. 한국 2011 ~ 은 L1 에서 반환하지 않는다.
- 비용: `h7_rules.BUY`(0.315%)·`h7_rules.SELL`(0.615%) 를 배분 변경분에 물린다.
- 사용자에게 하는 보고는 한국어로 한다.

## Review Focus

1. **결측이 섞인 국가 시계열**
   - 상황: JKP 의 `''`·`'NA'`·`'NaN'` 값, 국가마다 다른 시작월.
   - 기대: 그 국가·그 달만 빠진다. 국가 평균은 그달 값이 있는 국가로 내고, 한 나라도 없으면 그달은 결측이다. 0 으로 채우지 않는다.
   - 테스트: Task 2 `test_aggregate_skips_missing`.
2. **배분기가 t 월 자료를 엿보는 경우**
   - 기대: 엔진이 t−1 까지 자른 배열만 넘기므로 엿볼 수 없다.
   - 테스트: Task 3 `test_allocator_cannot_see_current_month`.
3. **봉인을 연구자 역할로 열거나 예산을 넘기는 경우**
   - 기대: 예외가 나고, 시도도 장부에 남는다.
   - 테스트: Task 1 `test_seal_role_and_budget`.
4. **같은 라운드의 기준을 다시 등록하는 경우(결과를 본 뒤 문턱 변경)**
   - 기대: 거부한다.
   - 테스트: Task 1 `test_register_round_once`.
5. **Kotlin 백테스트 API 실패(로그인 만료 401, 타임아웃, 500)**
   - 기대: 실패 종류별로 예외를 낸다. 빈 곡선이나 0 수익으로 넘어가지 않는다.
   - 테스트: Task 6 `test_api_failure_kinds`.

---

### Task 1: 장부와 봉인 (`research/lab/ledger.py`)

**Files:**
- Create: `research/lab/__init__.py`(빈 파일), `research/lab/ledger.py`
- Test: `research/lab/tests/test_ledger.py`

**Interfaces:**
- Produces:
  - `Ledger(path: Path)`. 기본 경로는 `research/lab/ledger.jsonl`. 한 줄에 JSON 하나를 추가만 한다.
  - `Ledger.register_round(rnd: int, candidates: list[dict], thresholds: dict, module_hashes: dict[str, str]) -> None`
    - 같은 `rnd` 가 이미 있으면 `ValueError`.
  - `Ledger.record_trial(rnd: int, cid: str, layer: Literal['L1','L2','L3'], result_path: str) -> None`
  - `Ledger.trial_count(layer: str) -> int`: 그 layer 의 서로 다른 `cid` 수.
  - `Ledger.open_seal(seal: Literal['L1','L3'], cid: str, role: str) -> int`
    - 남은 예산을 돌려준다.
    - `role != 'validator'` 이면 `PermissionError`. 예산(L1 5, L3 2)을 넘으면 `SealExhausted(Exception)`.
    - 성공·실패 모두 장부에 기록한다.
  - `Ledger.sealed_countries(all_locs: list[str], developed: set[str], seed: int = 20261205) -> list[str]`
    - 첫 호출 때 층화 무작위로 약 30% 를 골라 기록한다.
    - 이후에는 기록된 목록을 그대로 돌려준다(입력이 달라도).
  - `file_hash(path: Path) -> str`: sha256 앞 16자.

- [ ] **Step 1: 실패하는 테스트 작성**
  - `test_register_round_once`: 두 번째 `register_round(1, …)` 가 `ValueError`.
  - `test_trial_count`: L1 시행 cid 3개(하나는 두 번 기록), L2 1개 → `trial_count('L1') == 3`, `trial_count('L2') == 1`.
  - `test_seal_role_and_budget`
    - `open_seal('L1','c', 'researcher')` → `PermissionError`.
    - validator 로 5회 → 남은 값 4,3,2,1,0. 6회째 → `SealExhausted`.
    - 장부의 seal 줄이 7개다(거부 포함).
  - `test_sealed_countries_stable`
    - 선진 10 · 신흥 20 개 목록 → 선진 3 · 신흥 6.
    - 두 번째 호출에 다른 목록을 넘겨도 첫 결과와 같다.
- [ ] **Step 2:** `python -m pytest research/lab/tests/test_ledger.py -q` → FAIL(모듈 없음)
- [ ] **Step 3:** 구현.
  - 층화 개수는 `round(len(group) * 0.3)` 이다.
  - 고를 때는 `random.Random(seed).sample(sorted(group), k)` 를 쓴다.
- [ ] **Step 4:** 같은 명령 → PASS
- [ ] **Step 5:** 커밋 없음(gitignore).

### Task 2: L1 자료 수집·적재 (`research/lab/fetch.py`, `research/lab/data.py`)

**Files:**
- Create: `research/lab/fetch.py`, `research/lab/data.py`
- Test: `research/lab/tests/test_data.py`

**Interfaces:**
- Consumes: `Ledger.sealed_countries`
- Produces:
  - `fetch.jkp(kind: Literal['themes','factors','pf'], loc: str, name: str | None = None) -> Path`
    - 저장 위치는 `research/data/external/jkp/<kind>/<loc>[_<name>].csv` 이고, 있으면 다시 받지 않는다.
    - URL:
      - themes: `public/[loc]_[all_themes]_[monthly]_[vw_cap].zip`
      - factors: `public/[loc]_[all_factors]_[monthly]_[vw_cap].zip`
      - pf: `public/portfolios/[loc]_[<name>]_[monthly]_[vw_cap].zip`
      - 대괄호는 `%5B`·`%5D` 로 쓴다.
    - zip 안 이름이 기대한 `[...].csv` 하나가 아니면 `ValueError`.
  - `data.Monthly`: dataclass `(months: list[str] 'YYYY-MM', locs: list[str], r: np.ndarray[T, L] float with nan)`
  - `data.load_l1(split: Literal['train','seal'], source: tuple[str, str], ledger: Ledger, seal_token: int | None = None) -> Monthly`
    - `source` 는 `('themes','low_risk')`·`('pf','be_me:3')`·`('mkt','')` 같은 형식이다.
    - `'train'`: 봉인 국가와 한국을 뺀 전 국가.
    - `'seal'`: 봉인 국가 + 한국 1990-01 ~ 2010-12. `seal_token is None` 이면 `PermissionError`.
    - 한국 2011-01 이후 행은 어느 split 에서도 반환하지 않는다.
  - `data.country_mean(x: np.ndarray[T, L]) -> np.ndarray[T]`: 행별로 nan 을 뺀 평균. 전부 nan 이면 nan.
  - `data.load_korea_l2(source: tuple[str, str]) -> Monthly`: 한국 2011-01 이후만 반환한다. L2 대리 수익 상관 계산 전용이다(L2 는 소진 구간이라 판정에 쓰지 않는다). `l2.py` 외에는 부르지 않는다.

- [ ] **Step 1: 실패하는 테스트 작성**
  - `test_aggregate_skips_missing`: `[[1, nan], [nan, nan], [2, 4]]` → `[1, nan, 3]`.
  - `test_parse_missing_tokens`: 값 `'', 'NA', 'NaN'` 이 든 임시 csv → 그 칸이 nan.
  - `test_korea_after_2010_never_returned`: `kor` 2010-12·2011-01 행이 든 임시 자료 → `'seal'` 결과에 2011-01 의 kor 값이 없다(nan 이거나 열 없음).
  - `test_seal_requires_token`: `load_l1('seal', …, seal_token=None)` → `PermissionError`.
  - `test_zip_member_checked`: 엉뚱한 이름이 든 zip → `ValueError`.
  - 테스트는 임시 폴더 자료만 쓴다. 네트워크는 쓰지 않는다.
- [ ] **Step 2:** `python -m pytest research/lab/tests/test_data.py -q` → FAIL
- [ ] **Step 3:** 구현.
  - pf 의 `name:pf` 는 3분위 번호(`pf` 열 `'1.0'·'2.0'·'3.0'`)를 고른다.
  - csv 열은 `location,name,…,date,ret` 이다. 테마는 `name` 으로, pf 는 `pf` 로 거른다.
  - 국가 목록은 그 소스의 파일이 있는 국가 전부다.
- [ ] **Step 4:** 같은 명령 → PASS
- [ ] **Step 5: 실제 수집 1회**
  - 실행: `python -I research/lab/fetch.py themes-all`
    - JKP `availability.json` 의 `factors` 국가 목록 전부에 대해 themes 를 받는다.
    - 출력: 국가 수, 실패 국가와 HTTP 코드.
    - **수익률 값은 출력하지 않는다.**
  - 기대: 국가 90개 이상 OK.
  - 통화 확인: 같은 zip 의 csv 열 목록과 JKP 문서를 보고 USD/현지통화를 `research/data/external/README.md` 에 한 줄로 적는다.

### Task 3: 시뮬레이션 엔진·기준선 (`research/lab/core.py`)

**Files:**
- Create: `research/lab/core.py`
- Test: `research/lab/tests/test_core.py`

**Interfaces:**
- Consumes: `data.Monthly`, `data.country_mean`, `h7_rules.BUY/SELL`
- Produces:
  - `Sleeve`: Protocol.
    - `id: str`, `kind: Literal['factor','event']`, `params: dict[str, float]`
    - `proxy(m: dict[str, Monthly]) -> np.ndarray[T, L]`: L1 대리 월수익. event 는 `NotImplementedError`.
    - `l2: dict`: `{'kotlin_config': {...}}` 또는 `{'python': 'a1a'}`.
  - `Allocator`: Protocol.
    - `id: str`, `params: dict[str, float]`
    - `weights(sleeve_hist: np.ndarray[t, k], market_hist: np.ndarray[t]) -> np.ndarray[k + 1]`: 마지막 원소는 현금이다. 합은 1, 모두 ≥ 0.
  - `simulate(alloc: Allocator, sleeves: np.ndarray[T, k], market: np.ndarray[T], warmup: int = 12) -> np.ndarray[T]`
    - 국가 하나의 월수익. `warmup` 이전은 nan.
    - t 에서 `alloc.weights(sleeves[:t], market[:t])` 를 부른다.
    - 배분 변경 비용을 BUY/SELL 로 그 달에 뺀다.
    - 5%p 유지 규칙을 적용한다(세 비중 모두 ≤ .05 차이면 유지, 첫 배분은 실행).
    - 슬리브 값이 nan 인 달은 그 슬리브 수익을 0 으로 보지 않는다. 그 달 국가 수익 전체를 nan 으로 둔다.
  - `run_countries(alloc, sleeve_ids: list[str], m: dict[str, Monthly], sleeves_by_id) -> np.ndarray[T]`: 국가별 `simulate` 뒤 `country_mean`.
  - 기준선:
    - `EqualWeight`: 1/k, 현금 0.
    - `FixedRiskParity`: 직전 36개월(최소 12) 월수익 표준편차의 역수 비례, 현금 0.
    - `MarketHold`: 시장 1.0. 시장 수익 열을 슬리브처럼 넘긴다.
  - `sharpe(x) -> float`(연율 √12, nan 제외), `mdd(x) -> float`(단리 누적 1+cumsum 기준, 음수).
    - (결정) L1 은 r1_screen·a1_screen 과 같이 자본 1 고정 단리로 잰다.

- [ ] **Step 1: 실패하는 테스트 작성**
  - `test_allocator_cannot_see_current_month`: 넘겨받은 `sleeve_hist` 길이를 기록하는 배분기 → t 번째 호출의 길이가 정확히 t.
  - `test_band_keeps_allocation`: 비중을 [.50,.50,0] → [.53,.47,0] 으로 내는 배분기 → 두 번째 달 비용 0, 비중 유지.
  - `test_switch_cost`: [.5,.5,0] → [.6,.4,0] → 그달 비용 = .1·BUY + .1·SELL.
  - `test_nan_sleeve_month_is_nan`: 슬리브 하나가 nan 인 달 → 결과 nan.
  - `test_fixed_risk_parity_weights`: 변동성 1:2 인 두 슬리브 → 비중 2/3·1/3 (허용 오차 1e-9).
- [ ] **Step 2:** `python -m pytest research/lab/tests/test_core.py -q` → FAIL
- [ ] **Step 3:** 구현.
- [ ] **Step 4:** 같은 명령 → PASS

### Task 4: 통계·관문 (`research/lab/stats.py`, `research/lab/gates.py`)

**Files:**
- Create: `research/lab/stats.py`, `research/lab/gates.py`
- Test: `research/lab/tests/test_stats.py`, `research/lab/tests/test_gates.py`

**Interfaces:**
- Consumes: `core.*`, `Ledger.trial_count`
- Produces:
  - `stats.dsr(r: np.ndarray, n_trials: int, v_sr: float, ann: int) -> float | None`
    - `DeflatedSharpe.compute`(`backend/core/src/main/kotlin/com/quantfolio/backtest/DeflatedSharpe.kt:85`)와 같은 식이다.
    - 일별·월별 샤프(연율 아님)로 계산하고, N_eff 상관 보정도 같다.
  - `stats.pbo(m: np.ndarray[months, trials], s: int = 8) -> float | None`: `Pbo.cscv` 와 같다.
  - `stats.boot_sharpe_p5(x: np.ndarray, block: int = 12, n: int = 1000, seed: int = 0) -> float`
  - `gates.GateResult`: dataclass `(cid: str, passed: dict[str, bool | None], detail: dict)`. None 은 해당 없음.
  - `gates.walk_forward(alloc, …) -> np.ndarray`
    - 확장 창. 첫 시험 시작은 자료 시작 + 120개월.
    - 시험 블록은 5개 연속 구간으로 나눈다.
    - 블록마다 `alloc` 에 `fit(hist)` 메서드가 있으면 블록 시작 − 12개월까지의 자료로 부른다.
    - 시험 블록 수익만 이어 붙여 돌려준다.
  - `gates.run_round(cands: list[tuple[Allocator, list[str]]], ctx) -> list[GateResult]`
    - G1 ~ G6 을 설계 문턱대로 돌린다.
    - G4 는 라운드 하나에 값 하나다. 실패하면 모든 결과의 `passed['G4']=False` 로 둔다.
    - G2 는 Sharpe 와 최대낙폭 **둘 다** 이겨야 통과다.
    - G6 은 국가 하나 빼기 전부와 10년 구간 하나 빼기 전부에서 G2 가 유지돼야 통과다.
  - `gates.ensemble(results, series) -> np.ndarray`: G1 ~ G6 통과 조합 중 G1 시험 Sharpe 상위 k ≤ 3 개 월수익의 균등 평균.

- [ ] **Step 1: 실패하는 테스트 작성**
  - `test_dsr_matches_kotlin`, `test_pbo_matches_kotlin`
    - `backend/core/src/test/kotlin/com/quantfolio/backtest/DeflatedSharpeOracleTest.kt`·`PboTest.kt` 의 입력과 기대값을 그대로 옮긴다.
    - 허용 오차는 Kotlin 테스트와 같게 한다.
  - `test_boot_p5_positive_for_strong_series`: 평균 2%·표준편차 1% 월수익 240개 → p5 > 0. 평균 0 → p5 < 0.
  - `test_walk_forward_purge`: `fit` 이 받은 자료 끝 + 12 ≤ 그 블록 시작.
  - `test_g4_fails_round`: PBO 가 1 에 가깝게 나오는 행렬(학습·시험 순위가 뒤집힌 합성 자료) → 모든 결과 G4 False.
  - `test_g2_needs_both`: Sharpe 만 이기고 최대낙폭은 지는 합성 시계열 → G2 False.
- [ ] **Step 2:** `python -m pytest research/lab/tests/test_stats.py research/lab/tests/test_gates.py -q` → FAIL
- [ ] **Step 3:** 구현. G5 격자는 각 파라미터에 ×{0.75, 1, 1.25} 의 데카르트 곱(최대 27점)이고, 시행 수에 넣지 않는다.
- [ ] **Step 4:** 같은 명령 → PASS

### Task 5: 라운드 0 — 관문 검정력 (`research/lab/power.py`)

**Files:**
- Create: `research/lab/power.py`
- Test: `research/lab/tests/test_power.py`

**Interfaces:**
- Consumes: `core.*`, `gates.run_round`, `data.load_l1('train', …)`
- Produces: `power.measure(n_sims: int = 200, delta_annual: float = 0.02, seed: int = 0) -> dict`. 결과는 `research/lab/round0.json` 에 저장한다.
  - 기준 배분기: R1 규칙(추세 점수 s → f = .5 + .5s, a = min(1, 2·s·b), b 는 고정 위험 균등)
  - 기준 묶음: themes `low_risk` + `momentum` (학습 국가)
  - **효과 0 세계:** 국가마다 슬리브 수익 열을 시장 수익과 무관한 무작위 순환 이동으로 어긋나게 해서 국면 정보를 없앤다.
  - **효과 세계:** 효과 0 세계에, 직전 달 시장 추세 점수 s 에 비례하는 수익을 심는다. 공격 슬리브에는 +, 안정 슬리브에는 −, 크기는 `delta_annual`. 2% 는 H9 측정치다.
  - 반환: 관문별·전체 통과율 두 세계 각각, `{'null': {...}, 'effect': {...}}`.

- [ ] **Step 1: 실패하는 테스트 작성**
  - `test_null_world_breaks_link`: 합성 자료에서 효과 0 세계의 (시장 추세, 다음 달 슬리브 수익) 상관 절댓값 < .05.
  - `test_effect_world_plants_delta`: 심은 효과의 연평균 크기가 `delta_annual` 의 ±10% 안.
- [ ] **Step 2:** `python -m pytest research/lab/tests/test_power.py -q` → FAIL
- [ ] **Step 3:** 구현.
- [ ] **Step 4:** 같은 명령 → PASS
- [ ] **Step 5: 실제 측정 1회**
  - 실행: `python research/lab/power.py`
  - 출력: 두 세계의 관문별 통과율.
  - 판정
    - 효과 0 세계 전체 통과율 > 5% 이거나 효과 세계 전체 통과율 < 50% 이면 **멈추고 사용자에게 보고한다.** 문턱은 고치지 않는다.
    - 아니면 장부에 `round0` 줄을 남긴다.

### Task 6: L2 구현 확인 (`research/lab/l2.py`)

**Files:**
- Create: `research/lab/l2.py`
- Test: `research/lab/tests/test_l2.py`

**Interfaces:**
- Consumes: `core.Allocator`, `a1_screen`(`load`·`judged`·`active_sets`·`run_a1a`·`Cohorts`), Kotlin API
- Produces:
  - `l2.ApiError(Exception)`. 하위 예외는 `AuthExpired`(401/403), `Timeout`, `ServerError`(5xx), `BadResponse`(201 인데 `equity_curve` 없음·비어 있음).
  - `l2.kotlin_daily(config: dict, name: str, start: str, end: str, cookie: str) -> dict[date, float]`
    - 처음 쓰는 config 면 `POST /api/strategies` 로 연구 전략을 만들고, 그 id 를 `research/lab/l2_strategies.json` 에 config 해시와 함께 기록한다.
    - 이미 있으면 그 전략을 다시 쓴다.
    - 백테스트 요청: `POST /api/strategies/{id}/backtest` 에 `{"period_start","period_end"}`, 헤더 `Origin: http://localhost:13000`, 타임아웃 3600초. 예시는 `research/s1_windows.sh`.
    - **`/start` 는 부르지 않는다.**
  - `l2.combine(alloc, sleeve_daily: dict[str, dict[date, float]], kospi: dict[date, float]) -> np.ndarray`
    - 배분일은 매월 첫 거래일이다.
    - 비중은 직전 거래일까지의 자료로 정하고, 배분일 **다음 날**부터 적용한다(`r1_screen` 과 같다).
  - `l2.check(series, proxy_monthly, frp_series) -> dict`: 위 Global Constraints 의 L2 문턱 5개 각각의 통과 여부와 값. `proxy_monthly` 는 `data.load_korea_l2` 로 만든다.
  - CAGR 은 일수익을 복리로 쌓은 값이다.

- [ ] **Step 1: 실패하는 테스트 작성**
  - `test_api_failure_kinds`: 가짜 HTTP 처리기(`http.server`, 로컬 임시 포트)가 401·500·지연·빈 곡선을 돌려줄 때 → 각각 `AuthExpired`·`ServerError`·`Timeout`(타임아웃 1초로 주입)·`BadResponse`.
  - `test_combine_applies_next_day`: 배분일 d 에 바뀐 비중이 d 수익에는 이전 비중으로, d+1 수익부터 새 비중으로 들어간다.
  - `test_check_thresholds`: CAGR 11.9% → `cagr_ok False`. 최대낙폭 −30.1% → `mdd_ok False`.
- [ ] **Step 2:** `python -m pytest research/lab/tests/test_l2.py -q` → FAIL
- [ ] **Step 3:** 구현.
- [ ] **Step 4:** 같은 명령 → PASS

### Task 7: L3 봉인 자료와 실행기 (`research/lab/l3.py`)

**Files:**
- Create: `research/lab/l3.py`
- Test: `research/lab/tests/test_l3.py`

**Interfaces:**
- Consumes: `Ledger.open_seal`, `a1_screen`, `h7_dart`, `h7_rules`, `h7_data.panel`
- Produces:
  - `l3.fetch_prices() -> Path`
    - KRX Open API `ksq_bydd_trd` 를 2010-01-04 ~ 2013-12-30 평일마다 1회, `ksq_isu_base_info` 를 월초 1회 부른다.
    - 결과를 `research/data/l3/prices.csv.gz` 에 H7 가격 파일과 같은 열(`trade_date,symbol,market,open,close,volume,trading_value,market_cap,prev_diff,stock_kind`)로 쓴다.
    - 빈 응답(휴장일)은 건너뛴다.
    - 받은 날짜 수, 빈 날짜 수, 오류 날짜를 출력한다.
  - `l3.fetch_b001() -> Path`: DART B001(`last_reprt_at=N`) 2009-06-01 ~ 2013-12-31 을 `h7_dart` 수집 함수로 받는다. 호출 간격 1초 이상. 결과는 `research/data/l3/b001.json.gz`.
  - `l3.run(cid: str, ledger: Ledger, role: str) -> dict`
    - 먼저 `ledger.open_seal('L3', cid, role)` 을 부른다.
    - 그다음 `a1_screen` 과 같은 판정·A1a 시뮬레이션을 구간 2011-01-03 ~ 2013-12-30(앞 1년은 준비)으로 돌린다.
    - 반환: `{'누적','초과누적','최대낙폭','통과'}`. 통과 = 누적 > 0 이고 초과누적 ≥ 0.
- 수집 함수는 받기만 하고 수익률을 계산하지 않는다. `run` 만 봉인을 연다.

- [ ] **Step 1: 실패하는 테스트 작성**
  - `test_run_requires_validator`: `role='researcher'` → `PermissionError`, 자료 읽기 전에 막힌다(가격 파일이 없어도 같은 예외).
  - `test_krx_row_mapping`: KRX 응답 한 행(열 `BAS_DD, ISU_CD, MKT_NM, TDD_OPNPRC, TDD_CLSPRC, CMPPREVDD_PRC, ACC_TRDVOL, ACC_TRDVAL, MKTCAP`)이 H7 가격 열로 바뀐다. `trade_date` 는 ISO 다. `stock_kind` 는 기본정보의 `KIND_STKCERT_TP_NM` 이다.
- [ ] **Step 2:** `python -m pytest research/lab/tests/test_l3.py -q` → FAIL
- [ ] **Step 3:** 구현.
- [ ] **Step 4:** 같은 명령 → PASS
- [ ] **Step 5: 수집 1회 실행**
  - 실행: `python research/lab/l3.py fetch`
  - 기대: 약 990 거래일, 오류 날짜 0. B001 건수만 출력한다.
  - 수익률은 계산하지 않는다.

### Task 8: 전문가 에이전트 4종 (`.claude/agents/`)

**Files:**
- Create: `.claude/agents/allocator-researcher.md`, `.claude/agents/strategy-researcher.md`, `.claude/agents/feasibility-checker.md`, `.claude/agents/validator.md`

**Interfaces:**
- Consumes: Task 1 ~ 7 의 함수 이름(프롬프트에 그대로 적는다)
- Produces: 스킬(Task 9)이 `subagent_type` 으로 부를 이름 4개. 각 파일의 frontmatter 는 `name`, `description`, `tools`, `model` 이다.

| 파일 | tools | model | 프롬프트에 반드시 들어갈 것 |
|---|---|---|---|
| allocator-researcher | Read, Write, Edit, Bash, Grep, Glob, WebSearch | opus | `core.Allocator` 형식, 모듈 위치 `research/lab/cands/r<N>/alloc_*.py`, 자유 파라미터 ≤ 3·관례값과 문헌 링크, `load_l1('train')` 만 사용, 봉인·`open_seal`·L2·L3 금지, 라운드 상한 4, 끝에 후보 목록(id·근거·파라미터) 반환 |
| strategy-researcher | 위와 같음 | opus | `core.Sleeve` 형식(proxy + l2), 묶음 2 ~ 3개 제안(상한 4), 기본 슬리브 S1(전략 39 설정 `research/s1/config.json`)·A1a(`research/a1/a1a_config.json`, event), 위 금지 사항 동일 |
| feasibility-checker | Read, Grep, Glob, Bash | sonnet | 후보마다 `자료 있음/없음`·`엔진 지원/미지원(필요 기능)`·`비용·유동성 가능/불가` 판정. Kotlin 설정 문법은 `backend/core/src/main/kotlin/com/quantfolio/strategy/StrategySchemas.kt` 기준. 쓰기 금지 |
| validator | Read, Write, Bash, Grep, Glob | opus | `register_round` → `run_round` → `ensemble` → `open_seal`(role='validator') → L2·L3 순서. 개봉 전 예산 확인. 결과표 경로. 후보 설계·수정 금지. 결과를 본 뒤 문턱 변경 금지 |

- 공통 문구(네 파일): 미래참조 금지, 시크릿 출력 금지, 전략 37·38·23 금지, 엔진 시작 금지, 보고는 한국어.

- [ ] **Step 1:** 네 파일 작성.
- [ ] **Step 2:** `node .claude/hooks/md-lint.mjs` → 오류 0
- [ ] **Step 3: 커밋**

```bash
git add .claude/agents/
git commit -m "feat(lab): 전략 연구실 전문가 에이전트 4종"
```

### Task 9: 스킬 (`.claude/skills/strategy-lab/SKILL.md`)

**Files:**
- Create: `.claude/skills/strategy-lab/SKILL.md`

**Interfaces:**
- Consumes: Task 8 에이전트 이름, Task 1 ~ 7 함수

- 내용(설계 "한 라운드" 1 ~ 9 를 그대로 절차로)
  - frontmatter `name: strategy-lab`, `description`: "국면 배분기 × 전략 조합 탐색 라운드 실행 — '전략 연구실', '다음 라운드', 'strategy-lab' 요청 시".
  - 시작 점검:
    - `research/lab/round0.json` 이 있고 통과 상태여야 한다. 없으면 Task 5 부터.
    - 장부의 남은 봉인 예산을 확인한다.
    - qf-paper 스택이 떠 있어야 한다. Docker 가 꺼져 있으면 사용자에게 묻는다.
  - 절차:
    1. 연구자 2명을 병렬로 부른다.
    2. feasibility-checker
    3. validator 가 `register_round`
    4. G1 ~ G6
    5. 앙상블
    6. L1 봉인
    7. L2
    8. L3(event 슬리브가 있을 때)
    9. 보고
  - 보고 표 형식: 후보별 관문 결과, 자료 부족·구현 불가 목록(필요 자료·엔진 기능), 앙상블 결과, 누적 시행 수(L1·L2), 남은 봉인 예산.
  - 라운드 사이 정보 규칙: 넘기는 것과 넘기지 않는 것(설계 그대로).
  - 정지 조건과 숫자 기준(Global Constraints 의 판정 기준).
  - 정지 조건 충족 또는 봉인 소진 시: 루프를 끝내고 보고한다. 모의 시작은 사용자 확인 뒤 별도로 한다.
  - 라운드가 끝날 때마다 다음 라운드 여부를 사용자에게 묻는다(자동 반복 금지).

- [ ] **Step 1:** 작성.
- [ ] **Step 2:** `node .claude/hooks/md-lint.mjs` → 오류 0
- [ ] **Step 3: 커밋**

```bash
git add .claude/skills/strategy-lab/ docs/superpowers/specs/2026-12-04-strategy-lab-design.md docs/superpowers/plans/2026-12-05-strategy-lab.md
git commit -m "feat(lab): strategy-lab 스킬과 설계·계획"
```

### Task 10: 라운드 1 실행 (컨트롤러)

- [ ] **Step 1:** Task 5 의 라운드 0 결과가 통과 상태인지 확인한다. 아니면 멈추고 보고한다.
- [ ] **Step 2:** `strategy-lab` 스킬로 라운드 1 을 실행한다. 기본 슬리브는 S1·A1a.
- [ ] **Step 3:** 사용자에게 라운드 보고를 하고 다음 라운드 여부를 묻는다.
