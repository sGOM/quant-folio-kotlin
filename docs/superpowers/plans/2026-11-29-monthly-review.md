# 월간 점검 구현 계획

> 실행: superpowers:executing-plans(한 세션, 서브에이전트 없음 — 사용자 승인 2026-11-29). 단계는 체크박스.

**Goal:** 매월 1일 09:00 KST 에 지난달 데이터 적재 상태를 점검하고, 이상이 있을 때만 알림함에 한 건 남긴다.

**Architecture:** 점검 본체 `MonthlyReview`(worker), 스케줄·따라잡기는 `WorkerSchedule`, 발행은 `AlertPublisher`. 조회만 한다.

**Spec:** `docs/superpowers/specs/2026-11-29-monthly-review-design.md`

## Global Constraints

- 스키마 변경 없음, 새 Redis 키 없음(`workerLastRun("backfill_dart")`·`BACKUP_LAST_SUCCESS` 읽기).
- 이상이 없으면 발행하지 않는다. 있으면 `warning` 한 건, 이상 항목이 앞.
- 조회 실패와 자료 없음을 구분한다 — 실패한 항목은 "확인 실패", 나머지는 계속.
- 날짜는 `MarketClock.todayKst(clock)`, `@Scheduled` 는 `zone = KST`.

## Review Focus

- KST 로는 1일인데 UTC 로는 전달 말일 → 지난달을 맞게 잡는다.
- 1월 1일 → 전년 12월.
- 주말 스냅샷이 거래일 누락을 가리지 않는다.
- Redis 값이 깨져 있어도 나머지 항목은 점검된다.
- 기록이 한 번도 없는 항목은 정상이 아니라 이상이다.

## Task 1: `MonthlyReview` + 스케줄

**Files:** Create `backend/worker/src/main/kotlin/com/quantfolio/worker/MonthlyReview.kt`,
`backend/worker/src/test/kotlin/com/quantfolio/worker/MonthlyReviewTest.kt`. Modify `WorkerSchedule.kt`, `WorkerCatchUpTest.kt`.

**Interfaces:** `class MonthlyReview(days: LocalTradingDays, sectors: SectorMapSnapshotRepository, ledger: FetchLedger, redis: StringRedisTemplate, alerts: AlertPublisher, clock: Clock)`,
`fun run(): Map<String, Any?>` → `month`(yyyy-MM)·`abnormal`(건수). 알림 code `monthly_data_review`. 배치 이름 `monthly_review`, cron `0 0 9 1 * *`.

- [x] 실패 테스트: Review Focus 5건 + 전부 정상이면 무알림 + 임계(업종 절반, 배당 14일, DART·백업 7일) + 따라잡기·cron
- [x] 실패 확인 → 구현 → 통과 확인 → 변이 확인
- [x] 전체 `./gradlew build`, `worker.md` 갱신, 커밋
- [x] 워커 배포(DART 백필이 끝난 뒤), 실동작 확인
