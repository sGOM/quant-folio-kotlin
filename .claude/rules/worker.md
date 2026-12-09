---
paths:
  - "backend/worker/**"
  - "backend/core/src/main/kotlin/com/quantfolio/alert/**"
  - "backend/core/src/main/kotlin/com/quantfolio/news/**"
---

# 워커(배치)·알림

원본 Celery beat 9개(시장데이터 적재는 공식 경로 잡으로 교체 — `docs/migration-notes.md`) → `WorkerSchedule`.
스케줄 층은 중복 실행을 막고 실행 시각(`workerLastRun`, 놓친 작업 판정 근거)을 남긴다 — 본체가 `"ok" to false` 를 돌려주면 남기지 않아 다음 기동 때 다시 돈다. 테스트는 본체를 직접 부른다(`quantfolio.scheduling.enabled=false`).

## 실패는 알림으로 넘긴다

- 사람이 알아야 하는 실패는 `AlertPublisher.publish` — DB(알림함) + 사용자 채널(WS). 전역 알림(`user_id = null`)은 WS 로 나가지 않고 알림함에만 쌓인다(워커 알림은 전부 전역). 외부 푸시 채널은 없다(`docs/migration-notes.md` 의도적 차이).
  DB 적재 실패도 Redis 발행 실패도 삼킨다(로그) — 전파하면 주문 접수 직후의 작업이 끊긴다(원본과 다름, `docs/migration-notes.md` 결함 #18). 되돌리지 말 것.
- DB 적재는 **자체 트랜잭션(REQUIRES_NEW)** — 호출자(체결 기록 등) 롤백에 알림이 휩쓸리지도, 알림 실패가 체결을 롤백시키지도 않는다.
- 상태형 경보(매 주기 재발하는 것)는 **dedup 창**을 준다. 값은 원본 값 그대로다(코드 주석) — 바꾸면 알림 피로/누락이 생긴다.
- 전역 알림은 `user_id = null`, `strategy_id = 0`. `alerts.user_id` 는 users FK 라 임의 id 로는 적재가 실패한다.
- 새 알림 코드는 프론트 `AlertCenter.CODE_LABEL`·`api.ts AlertCode` 에도 넣는다 — 없으면 화면엔 "엔진 알림"뿐이다(`CodeRulesTest.alertCodesHaveFrontendLabels`, 2026-12-09 12개 누락 발견).
- 이벤트 페이로드는 원본 `json.dumps` 문자열 그대로(`pyJsonDumps`, ensure_ascii) — 엔진·프론트가 같은 채널을 공유.

## 함정

- 백업의 DB 비밀번호는 `PGPASSWORD` 로만(명령 인자는 프로세스 목록에 보인다).
- 백업은 끝까지 풀어 pg_dump 완료 표식(`-- PostgreSQL database dump complete`)을 확인한 뒤에만 성공이다 — 표식 뒤에 줄이 붙는 버전이 있어 마지막 줄이 아니라 꼬리 구간에서 찾는다.
- 백업 신선도 감시(`BackupFreshness`)는 **엔진** 루프에서 KST 9시대에 돈다 — 워커를 감시하는 일을 워커 안에 두지 않는다.
- 뉴스 XML 은 DOCTYPE 금지(XXE). 원본 의미: XML 이 엔티티를 풀고 HTML unescape 가 한 번 더 — "고치지" 말 것.
- **공식 일일 적재는 30분마다 반복**(KRX Open API 공개 시각 미실측). 멱등은 원장에 맡긴다 — "목표일 끝났으면 skip" 을
  넣지 말 것. 최근 미확정 날(휴장 0행)을 7일 확정 전까지 매번 다시 받아야 잠정 휴장 판정이 성립한다(`LocalTradingDays`).
- **OpenDART 일 한도(20,000, 미실측)를 나눠 쓴다:** 05:00 `backfillDart` 예산 10,000 + 웹 원격 조회. 수동 `quantfolio.dart-backfill.from-year`
  를 같은 날 돌리면 한도를 다 쓰고, 설정을 남겨 두면 재기동마다 또 쓴다 — 끝나면 지운다. 겹침은 `RedisKeys.DART_BACKFILL_LOCK`.
- **하루 1회 이하로 도는 작업을 새로 더하면 `catchUpMissed` 에도 넣는다**(알림 정리는 제외 — 다음 주기가 메운다. `WorkerCatchUpTest` 가 검사).
  DART 만 시작할 때 기록한다 — 재시작마다 예산을 새로 쓰지 않게. 절전은 타이머가 밀릴 뿐 잃지 않고, 재시작만 잃는다(2026-11-28 로그).
- **월간 점검(`MonthlyReview`)은 데이터 적재만 본다.** 가설·전략 성과를 넣지 말 것 — 확인 구간을 소모한다.
- **오래 도는 작업의 락은 `withRenewingLockOrElse`(TTL 60초 + 연장).** `docker stop` 은 기동 스레드의 `finally` 를 돌리지 않아, 긴 TTL 락이 남아 05:00 정기 백필이 `{busy=true}` 로 건너뛴 적이 있다(2026-12-06). OpenDART 재무는 FY2015~ 뿐 — 그 전 연도는 013 을 final 0행으로 굳히는 것만 한다.
