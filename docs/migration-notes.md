# 마이그레이션 노트 — 원본 동작 보존 기록

설계 §11 원칙: 원본에서 발견한 버그·의심 동작은 **동작을 보존**하고 여기 기록한다. 수정은 컷오버 이후 별도 결정.

2026-11-16 단일 소유자 전환은 사용자가 “혼자 쓰는 서비스”라고 확인한 데 따른 예외다.
원본 `broker/factory.py`의 사용자 DB 자격증명 우선·서버 설정 폴백을 없애고 KIS 주문·토스 시세 모두 서버 설정만 읽는다.
`TRADING_OWNER_USER_ID`로 지정한 사용자만 이 자격증명을 사용하고 API 전략 시작·엔진 복구·주문 실행도 같은 소유자 조건으로 제한한다. 미설정이면 차단한다.
사용자는 이어 “접속 비밀번호만 유지”를 선택했다. 로그인은 이메일 없이 기존 운영 비밀번호만 검증하고 회원가입은 거부한다. 기존 비소유자 세션도 HTTP·WS에서 거부한다.
기존 사용자 ID·비밀번호 해시는 데이터 연결과 접속 보호에 유지한다. 사용자 응답의 연결 상태·계좌 표시는 서버 설정을 반영하며 비소유자에게 소유자 계좌는 노출하지 않는다.
로그인·회원가입 상세: 원본은 `POST /api/auth/login` 이 form `username`(이메일)+`password` 로 아무 사용자나 로그인시켰고 `POST /api/auth/register` 로 누구나 가입할 수 있었다. 이제 로그인은 `password` 만 받아 `TRADING_OWNER_USER_ID` 사용자 행의 기존 bcrypt 해시와 대조하고 `username` 은 읽지 않는다(보내도 오류 없음).
틀린 비밀번호는 401 `비밀번호가 올바르지 않습니다.`(원본 `이메일 또는 비밀번호가 올바르지 않습니다.`), 소유자 미설정·행 없음은 503 `로그인을 사용할 수 없습니다. 서버 설정을 확인하세요.`(원인은 로그로만 구분), 회원가입 API(`/api/auth/register`)는 없앴다(404).
시도 제한의 사용자 키는 이메일 대신 고정 키(Redis `login:fail:email:owner`)이고 IP 키는 그대로라, 15분 안에 10회 틀리면 소유자도 15분간 로그인할 수 없다.
소유자가 아닌 사용자의 기존 세션은 HTTP 401 / WS 4401 로 거부된다(소유자 미설정이면 모든 세션). 해당 사용자 행과 데이터는 삭제하지 않는다. 빈 DB 에서 최초 사용자를 만드는 수단은 앱에 없다(CI 는 SQL 시드).
자격증명 등록 API(원본 `PUT /api/kis/credentials`·`/toss-quote`)는 삭제돼 404 다. 화면은 서버 관리 상태를 안내한다(등록 폼은 1단계에서 제거).
2026-11-17 Flyway V6 가 `users` 의 자격증명 컬럼 6개(`kis_app_key`·`kis_app_secret`·`kis_account_no`·`toss_app_key`·`toss_app_secret`·`toss_account_no`)와 V2 트리거·함수를 지웠다. 원본 Python 스택은 더 쓰지 않으므로(같은 날 소유자 결정) 원본 DB 호환을 위해 남길 이유가 없다.
원본의 Fernet 암호화(`CREDENTIAL_ENC_KEY`, `core/security.py`)도 Kotlin 에서 삭제했다 — 시크릿 `credential_enc_key` 없이 기동한다. `SECRET_KEY`(시크릿 `secret_key`)도 2026-11-17 삭제했다 — 세션이 Redis 저장이라 어디에도 쓰이지 않았고, prod 부팅 검증은 이제 `COOKIE_SECURE` 만 본다.
기존 주문·포지션 계좌 키와 잔고 추정 차단은 보존한다. 과거 계좌의 장부를 새 시크릿 계좌에 자동 연결하지 않는다.
엔진 정합(주기·체결통보 트리거)은 비소유자 주문을 조회·통계·알림 없이 건너뛰고, 주문 실행은 전략이 그 사용자 것이 아니면 예약 없이 보류한다(원본은 둘 다 사용자 구분이 없다).
계좌는 이제 시크릿 교체로 바뀌므로 V2 트리거는 V6 이전에도 발화하지 않았다. V6 는 트리거만 지우고 이미 선 `kis_balance_reconcile_blocked` 는 남겨 계속 잔고 추정을 막는다(새로 서지는 않는다). 이전 장부와 새 계좌 잔고의 혼합은 기존 계좌 키 조건이 막는다 —
사용자의 주문 중 계좌 키가 NULL 이거나 다른 것이 하나라도 있으면 KIS 모의 잔고 추정(배정·종결 근거)을 하지 않는다. 원본 DB 의 과거 주문은 계좌 키가 NULL 이라 컷오버 뒤 그 사용자의 잔고 추정은 플래그와 무관하게 꺼진다(V8 이 그 주문을 지웠다 — 아래 "의도적 차이").

예외: 2026-11-07~08 사용자 지시로 주문 안전성 #13·#14를 Kotlin에서 먼저 수정했다. 아래 표는 원본 결함의 이력이며, 이 두 행은 현재 Kotlin 동작이 아니다.
선택 증권사 기준의 실전 게이트, 접수 정보 선저장(호출자 롤백과 분리), 사용자·종목별 접수불명 재주문 차단,
주문번호 누락·HTTP 5xx/408의 접수불명 분류를 적용했다. 잔고 추정 복구는 KIS vts로 한정했다.
즉시 체결 조회는 주문 락 밖에서 하고 반영 직전에 기록 수량을 확인해 체결통보와의 중복을 막는다.
2026-11-08에는 #15②도 수정했다. REST 누적 체결금액에서 해당 주문의 기기록 금액을 차감해 증분 단가를 계산한다.
추가 수량이 있는데 장부 정밀도로 계산한 증분 단가가 0 이하면 장부·상태를 변경하지 않고 다음 정합을 기다린다. 체결통보의 개별 단가 해석은 유지했다.
Python 원본과 과거 장부는 변경하지 않았다. 평균가 누락 시 주문가 폴백과 DB 소수 4자리 정밀도는 유지한다.
#15④도 수정했다. 같은 사용자·전략·종목의 포지션은 DB 트랜잭션 잠금으로 첫 생성과 갱신을 직렬화한다. 잠금을 잡은 뒤 주문의 체결 기록 수량을 다시 확인하고, 초과매도 알림은 체결 기록이 커밋된 뒤 발행한다.
#15③도 수정했다. KIS 체결 조회는 현재 날짜 대신 주문 생성 시각의 KST 날짜를 지정한다. 응답의 주문일이 명시되면 같은 날짜인지 확인한다.
#15①도 수정했다. KIS 모의 잔고 교차확인은 같은 사용자·종목의 매수 체결 수량에서 매도 체결 수량을 뺀 순보유를 사용한다. 장부 순보유가 음수이거나 잔고 조회 전후 매도 기록이 달라지면 해당 잔고만으로 체결을 추정하지 않는다.
Flyway V2는 등록 KIS 계좌나 주문 브로커가 변경되면 해당 사용자의 잔고 기반 추정을 지속 차단한다. 계좌를 되돌려도 자동 해제하지 않는다. 전략이나 주문 이력이 있는 사용자가 처음 자격증명을 등록할 때도 기존 환경 계좌를 사용했을 수 있어 차단한다. (V6 에서 트리거는 삭제, 이미 선 차단은 유지.)
Flyway V3 이후 새 주문에는 주문 클라이언트의 계좌 비교 키를 예약 시점에 기록한다. KIS 모의·실전을 구분하고, 토스는 클라이언트 ID 범위의 계좌 식별자를 쓴다.
환경변수로 계좌를 바꿔도 이전 계좌의 주문을 현재 계좌로 조회하지 않는다. 잔고 추정은 현재 계좌 체결만 합산하며, 사용자의 주문 중 계좌 미상 또는 다른 계좌에 기록된 주문이 하나라도 있으면 잔고만으로는 추정하지 않는다.
기존 주문은 계좌를 추정해 채우지 않는다. 미확인 주문은 수동 확인이 필요하다. V2의 등록 계좌 변경 후 잔고 추정 차단은 유지한다.
Flyway V4부터 포지션은 사용자·계좌·전략·종목별로 분리한다. 기존 포지션에 계좌를 추정해서 채우지 않으며, 주문 판단과 화면의 로컬 잔고에서 제외한다.
평가손익과 포지션 기반 매매 판단은 같은 계좌의 장부로 한정한다. MDD 현금 재생도 새 계좌별 포지션에 실제 반영된 수량만 사용한다. MDD·트레일 고점은 계좌별로 새로 쌓고, 계좌 정보가 없는 기존 Redis 고점과 MDD 발동 상태는 가져오지 않는다.
2026-11-12에는 정합의 접수불명 대상을 주문번호 없는 pending·submitted·partial로 넓혀 신규 주문 차단 집합과 맞췄다. 원본은 잔고로 일부 회수돼 partial이 된 접수불명 주문과 #14④의 submitted·주문번호 없음 주문을 다시 정합하지 않는다. Kotlin의 접수불명 재주문 차단과 겹치면 알림 없이 해당 종목 주문이 멈추므로, 이 주문들도 매 정합에서 잔고 교차확인을 받고 못 밝히면 critical 알림을 낸다.
같은 날 분산 락(`withLockOrElse`)의 해제도 바꿨다. 원본은 값 `"1"`로 잡고 무조건 `delete`하지만, Kotlin은 호출마다 고유 토큰을 값으로 넣고 값이 내 토큰일 때만 지운다. 락 안의 증권사 HTTP가 TTL을 넘겨 락이 만료된 뒤 늦게 끝난 쪽이 다른 보유자의 락을 지우지 않게 하려는 것이다. 키 문자열은 원본과 같다. 만료 뒤 두 보유자가 겹치는 것 자체는 막지 못하며 DB 방어선(멱등 키 UNIQUE, `Fills.record`의 잠금·기록 수량 재확인)에 맡긴다.
2026-11-13에는 세 가지를 바꿨다. 첫째, 주문 예약 때 같은 사용자·계좌·전략·종목에 오늘(KST) 낸 주문번호 있는 submitted·partial 이 있으면 멱등 키가 다른 새 주문도 보류한다. 원본(`executor.py:84-113`)은 멱등 키만 봐서, 앞 주문의 체결이 장부에 오기 전에 손절(`:stop`) 등 키가 다른 신호가 낡은 보유수량으로 다시 주문할 수 있다. 주문일로 한정한 것은 장 마감으로 잔량이 소멸한 주문도 상태가 남아(`cancelled`를 설정하는 곳이 없다) 한정하지 않으면 영구 보류가 되기 때문이며, 이 집합은 `Reconciler`의 open 대상의 부분집합이라 60초 정합이 계속 본다. 둘째, 토큰 발급 락(`cachedToken`)도 값 `"1"`+무조건 `delete`(원본 `kis/client.py:146,165`, `broker/toss.py:94,111`) 대신 고유 토큰+소유자 확인 해제로 바꿨다. 키·TTL(10초)·락을 못 잡으면 최대 4초 기다린 뒤 락 없이 발급하는 동작은 그대로다. 셋째, 주문·포지션 락 TTL을 원본 30초(`executor.py:50`, `base_runner.py:39`, `channels.py:68`)에서 락 안 증권사 HTTP의 코드 상한 합(HTTP 타임아웃·시도 횟수·백오프·throttle 간격 상수에서 유도, 측정값 아님)인 주문 92초·포지션 125초로 늘렸다. 정합 락은 늘렸다가 아래 같은 날 후반 변경(증권사 조회를 락 밖으로)으로 원본 30초로 되돌렸다. 응답 본문 수신, 같은 계좌 키를 쓰는 다른 호출자 뒤의 throttle 대기, DB 잠금·커넥션 풀·Redis 명령 대기는 TTL로 덮지 못해 만료는 여전히 가능하고 DB 방어선이 필요하다. 대가로 보유자가 죽으면 키가 TTL 동안 남고 리밸런싱은 락을 못 잡은 종목을 그 주기에서 건너뛴다.
같은 날 추가로 다섯 가지를 바꿨다. 첫째, 러너가 수량·방향을 정할 때 읽은 이 전략·종목 보유수량을 `place`·`execute`의 필수 인자(`heldQty`)로 넘기고, 예약 트랜잭션에서 미완료 주문 검사 뒤에 읽은 장부(사용자·계좌·전략·종목, 없으면 0)와 다르면 주문을 보류한다(다음 틱이 새 장부로 다시 판단). 원본(`executor.py:77-113`, `rebalance_runner.py:677,1139-1156`)은 판단과 주문 사이에 기록된 체결을 보지 않아 리밸런싱이 락 밖에서 읽은 보유로 이미 체결된 수량을 다시 매수하거나 초과 매도할 수 있다. 검사 순서는 `Fills.record`가 주문 상태와 포지션을 한 트랜잭션에서 커밋한다는 점에 기댄다. 둘째, 주문 POST를 만들기 전 단계(KIS hashkey·토큰 확보, 토스 계좌 검사·토큰 확보)의 실패는 `OrderNotSent`로 올라가 주문을 `rejected`로 확정하고 critical 알림 `order_not_sent`를 낸다. 원본(`executor.py:11-22,128-149`, `kis/client.py:321,351-352`, `toss.py:139`)은 전송 전 실패도 접수불명으로 둔다. Kotlin 에서는 접수불명이 critical 알림과 그 종목 주문 보류를 만들기 때문에, 나간 적 없는 주문을 그 상태로 두지 않으려는 것이다. 증권사의 명시적 거절은 그대로 알림 없는 rejected이고, 인터럽트·주문 POST 자체의 모든 실패·토스 `request()` 안의 토큰 재조회 실패는 접수불명(pending + critical)이다. 대가로 rejected는 멱등 키를 소비해 그 신호(리밸런싱은 그 주기)의 주문이 빠진다. 셋째, 정합에서 잔고 조회 실패(`BrokerError`)와 단가 불명(평균가·주문가 모두 없음)은 보유 없음·접수불명이 아니라 판단 불가로 보고 그 주문을 알림·기록 없이 건너뛰며 `errors`로 센다(잔고 조회 실패는 사용자당 pass에 한 번). 원본(`reconcile.py:150-157`)은 조회 실패를 빈 잔고로 캐시해 접수불명 critical 알림의 근거로 삼고 errors로 세지 않는다. 넷째, 정합의 상태 보정은 증권사 조회 전에 읽은 엔티티를 `save`하지 않고 `update orders set status = :new where id = :id and status = :읽은 값`으로 한다. 락 만료 뒤 체결통보가 만든 `filled`를 `partial`로 되돌리지 않게 하려는 것이다. 다섯째, 체결통보(`FillNoticeApplier`)는 주문 락이 바쁘면 즉시 버리지 않고 250ms 간격으로 최대 20번(약 5초, 측정값 아님) 다시 잡는다. 정합·executor의 DB 반영과 락이 겹쳐 잠시 바쁠 수 있고, 통보는 재전달되지 않으며, KIS 모의 매도는 체결통보가 유일한 반영 경로이기 때문이다. 원본(`fill_notice.py:150-153`)은 즉시 스킵한다. 대가로 그동안 그 사용자의 통보 처리 스레드가 최대 약 5초 멈추고, 5초를 넘기면 여전히 버려진다. 통보 단가가 0이고 주문가도 없으면 기록하지 않는다.
같은 날 이어서 아홉 가지를 바꿨다. 첫째, 정합은 주문별 증권사 근거(체결조회·주문일 주문 목록·잔고)를 락 밖에서 얻고, 락 안에서는 주문 행·기기록 수량을 다시 읽어 증분만 DB에 반영하며 알림은 락을 놓은 뒤 발행한다. 원본(`reconcile.py:269-276`)은 락 안의 `_process_one`(`:223`)이 `get_order_execution`(`:245`)·`get_balance`(`:153`)를 기다린다. 둘째, 주문 하나의 `BrokerError` 가 아닌 예외는 그 주문의 errors 로 세고 다음 주문으로 넘어가며(인터럽트는 전파) 잔고 조회의 그런 실패도 판단 불가로 사용자당 한 번 캐시한다. 원본(`reconcile.py:269-276`)은 try/finally 뿐이라 pass 전체가 중단된다. 셋째, KIS 잔고는 응답 헤더 `tr_cont` F/M 이면 본문 `ctx_area_fk100`·`nk100` 과 요청 헤더 `tr_cont=N` 으로 다음 페이지를 받아 최대 10페이지를 합친다. 상한 초과·규약 위반은 부분 잔고가 아니라 `KisError`, 헤더가 없으면 한 페이지로 본다. 원본(`kis/client.py:421-443`)은 첫 페이지만 읽는다. 넷째, 토스 주문·체결조회·보유 응답은 공식 스펙의 `{"result": {...}}` 봉투가 있으면 벗기고 없으면 최상위에서 읽는다. 원본(`broker/toss.py:210,222,245`)은 최상위만 읽고, 실응답이 어느 모양인지는 미확인이다. 다섯째, 토스 보유 정규화는 스펙 `HoldingsItem` 의 `quantity`/`averagePurchasePrice` 도 읽는다. 원본(`broker/base.py:136,141`)은 `qty`/`avg_price` 만 읽어 토스 보유가 전부 수량 0 이 된다(원본 버그). 여섯째, 주문일 주문 목록 조회(`BrokerClient.dailyOrders`)를 새로 두었다. 주문번호·종목 조건 없이 그 하루를 끝까지 받고 마지막 응답 `tr_cont` 가 D/E 가 아니면(헤더 없음 포함) `KisError` 다 — "없음"이 근거로 쓰이기 때문이다. 주문번호 빈 행은 제외하고(정정·취소 행은 아래 후속 문단에서 표시해 돌려준다) 토스는 미구현이다. 원본은 주문번호 한 건만 조회한다. 일곱째, 체결통보는 `CNTG_YN`=2 이고 `RFUS_YN`≠1 인 통보만 체결로 쓴다. 접수·정정·취소·거부 접수 통보의 `CNTG_QTY` 는 주문수량이라(KIS 공식 예제) 원본(`fill_notice.py:91-115`, 수량 > 0 만 확인)은 접수되는 순간 전량 체결로, 거부 주문도 체결로 기록한다. 또 주문번호로 매칭되지 않으면 같은 사용자·계좌·종목·방향의 오늘(KST) 번호 없는 최근(주문 락 TTL 이내 생성) pending 이 있을 때만 250ms 간격 최대 20번(약 5초, 측정값 아님) 다시 찾는다. 원본(`fill_notice.py:156-164`)은 즉시 버려 POST 응답보다 먼저 온 시장가 체결통보를 잃는다. 반영은 락 안에서 다시 읽은 행으로 하고 주문번호·계좌 키가 바뀌었으면 반영하지 않는다(원본 `fill_notice.py:156-191` 은 락 전에 읽은 엔티티). 수량 해석(증분 = 통보 수량 − 기기록)은 원본과 같은데 `CNTG_QTY` 가 누적인지 건별인지 공식 문서가 밝히지 않아, 판정용으로 모든 통보의 `CNTG_YN·RFUS_YN·ACPT_YN·CNTG_QTY·ODER_QTY·CNTG_UNPR·STCK_CNTG_HOUR` 를 info 로그(`체결통보 수신 odno=…`)로 남긴다. 건별이 사실이면 분할 체결의 뒤 체결이 과소 기록된다(REST 정합이 복구, KIS 모의 매도는 복구 경로 없음). 여덟째, 주문 종결 `orders.closed_at`(Flyway V5)을 두었다. 주문일(KST)이 지난 미완료 주문을 확실한 근거가 있을 때만 종결한다(체결 0 → `cancelled`, 일부 → `partial` 유지 + `closed_at`). 근거는 (가) 주문일 목록에 그 주문번호 행이 정확히 하나(종목·방향 일치)이고 총 체결 == 기록, (나) 목록 행이 없을 때 주문일 뒤 받은 체결조회 누적 > 0 == 기록, (다) 목록 행이 없을 때 KIS 모의 매수 잔고가 "더 배정할 수량 없음"을 확정하는 경우다. 조회 실패·목록 미완결·행 없음·체결 0 은 근거가 아니다. 목록 행의 총 체결 > 기록이면 누적 근거로 증분 반영 뒤 종결하고, < 기록이면 기록을 줄이지 않고 critical `order_fill_mismatch` 를 낸다. 종결은 executions·포지션·`qty` 를 바꾸지 않는 락 안 조건부 update 한 문장이며, 정합 open·stale 쿼리와 `OrderExecutor` 의 unknown·live 술어 네 곳이 모두 `closed_at is null` 로 종결 주문을 뺀다. 접수불명 주문을 종결하면 warning `order_closed_unconfirmed` 다. 원본은 `CANCELLED`(`models.py:46`)를 설정하는 곳이 없고 정합이 SUBMITTED·PARTIAL(`reconcile.py:49,105-110`)과 주문번호 없는 PENDING(`:113-118`)을 영원히 다시 본다. 이 근거 목록은 아래 후속 문단에서 넓어졌다(모의 매도·토스 종료 상태·접수불명 목록 근거). 그래도 근거가 없는 주문은 종결되지 않고 계속 정합 대상이다. 아홉째, 접수불명 주문번호 회수다. 주문일 주문 목록에서 종목·방향·주문수량이 같고 주문 시각이 주문 행 생성 시각의 −2초~+120초(측정값 아님) 안이며 같은 사용자·계좌·주문일의 다른 주문에 붙지 않은 번호의 후보가 정확히 하나일 때만 조건부 update 로 붙이고(pending → submitted) 그 pass 는 끝낸다. warning 알림 `order_number_recovered`. 후보 0·복수·목록 미지원·조회 실패면 기존대로 잔고 교차확인 → 접수불명 알림이며, 회수·종결 경로에서 주문 전송은 없다. 한편 주문 POST 의 연결 수립 실패(`ConnectException` 등)는 미전송으로 분류하지 않고 접수불명으로 두기로 했다 — 요청 전 실패임은 구현 세부일 뿐 공개 계약이 아니고, 재사용 연결 실패는 요청 도착 여부와 무관하게 같은 `IOException` 이라 줄어드는 접수불명이 적다.
이후 정합의 종결·알림을 다음과 같이 바꿨다(원본 `engine/reconcile.py`·`broker/kis.py`·`broker/toss.py` 와 다른 동작). 첫째, KIS 주문 목록의 정정·취소 행(`orgn_odno` 있음)을 버리지 않고 `originalOrderNo`(trim 원문, 정규화 없음)로 표시해 돌려준다. 주문번호 회수 후보와 "이 주문번호의 행"은 원주문 행만 쓰고, 원주문번호 사슬(문자열 일치, 정정의 정정 포함)로 이어진 정정·취소 행의 체결 합이 0 보다 크면 자동 기록·종결 없이 critical `order_modified_externally` 로 사람에게 넘긴다(원본은 주문번호 한 건만 조회해 정정 체결을 보지 못한다). 둘째, 접수불명 주문은 주문일이 지났고 완결된 주문일 목록에 증인(같은 사용자·계좌·주문일의 다른 주문에 붙은 번호의 원주문 행)이 있으며 같은 종목·방향의 주인 없는 행이 없으면 목록 근거로 종결하고 warning `order_closed_unconfirmed` 를 낸다(잔고가 체결을 배정했거나 판단 불가인 pass 는 제외). 원본은 접수불명 주문을 영원히 다시 본다. 셋째, KIS 모의 매도는 주문일이 지난 뒤 잔고 보유수량(없으면 0) == 장부 순보유일 때만 종결 근거로 쓰고(종결 직전 사용자 행 잠금 아래 계좌 재확인) 매도 체결을 잔고로 추정해 기록하지는 않는다 — 원본도 매수만 추정한다. 같은 종목의 미기록 매수와 미기록 매도가 같은 수량이면 구분하지 못한다(기존 매수 경로도 같은 구멍). 넷째, 토스 체결조회 결과에 `Fill.terminal` 을 새로 두었다(원본 `toss.py` 에 없는 필드). 공식 스펙 `OrderStatus` 가 FILLED·CANCELED·REJECTED 이고 `filledQuantity` 를 0 이상의 정수로 읽었을 때만 true 이며 REPLACED·`*_REJECTED`·진행 중·모르는 값은 false 다. 주문일이 지난 주문이 terminal 이면 누적 == 기록(0 포함)일 때 종결하고 누적 < 기록이면 `order_fill_mismatch` 다. KIS 는 항상 false. 다섯째, 주문일이 지났는데 한 pass 에서 진전(종결·회수·체결 기록·상태 보정) 없이 끝난 주문은 메모리 맵으로 3600초(`PAST_DAY_RECHECK_SECONDS`) 뒤까지 증권사 조회를 건너뛴다(락 바쁨·오늘 주문 제외, 재시작하면 맵이 비어 한 번 더 확인). 재확인에서도 미해결인 주문번호 있는 주문은 관측 사실만 담은 critical `order_unresolved`(24시간 dedup)를 낸다. 원본은 매 주기 조회하고 주문번호 있는 주문은 알림이 없다. 3600초·24시간은 측정값이 아니다. 실응답으로 확인하지 못한 가정: KIS `orgn_odno` 가 `odno` 와 같은 표기인지(다르면 사슬이 이어지지 않아 원주문 행만으로 판단 — 이전과 같은 동작), 취소 행의 수량 모양, 모의투자 주문 목록이 실제로 행을 돌려주는지(원본 관찰은 늘 빈 응답), 토스 `status` 실값. 여섯째, 엔진 제어 채널에 `resolve_order` 액션을 새로 두었다(원본은 start/stop 만 받는다). 자동 정합이 근거를 못 얻어 사람에게 넘긴 주문을, 사람이 증권사에서 확인한 최종 누적 체결(`filled_qty`·`avg_price`)과 종목(`symbol`)으로 장부 반영과 종결까지 한 트랜잭션으로 처리한다(`Reconciler.resolveManually`). 주문일(KST)이 지난 주문만, 기록을 줄이지 않는 방향으로만 받고 조건이 하나라도 어긋나면 아무것도 바꾸지 않고 warning `order_resolve_rejected` 를 낸다. 성공은 warning `order_resolved_manually`. 엔진은 입력값을 증권사에서 검증하지 않으며 증권사 조회·주문 전송이 없다. 불변식은 `trading-safety.md`, 절차는 컷오버 런북 "운영 중 수동 조치".
2026-11-16 KIS 모의 실측(아래 "KIS 실측" 절)으로 세 가지를 더 바꿨다. 위 2026-11-13 문단의 체결통보 락 재시도(다섯째)와 수량 해석(일곱째의 "증분 = 통보 수량 − 기기록"), 2026-11-13 이후 문단의 미확인 가정 중 `orgn_odno` 표기·취소 행 모양·모의 주문 목록 행 유무는 이것으로 대체·확인됐다. 첫째, 체결통보는 장부에 수량을 쓰지 않고 매칭된 주문 하나의 정합(`Reconciler.reconcileOrder` — 주기 정합과 같은 처리, 대상도 같은 open 술어)만 트리거한다. 실측에서 `CNTG_QTY` 는 체결 건별(300주 시장가 매수의 통보 14건 합 = 주문 목록 총 체결 50)이었고 체결 고유번호가 없으며 같은 초·같은 수량·단가의 별개 체결 통보가 연달아 왔다. 원본(`fill_notice.py`)처럼 누적으로 보고 빼면 두 번째 체결부터 버려지고, 건별로 더하면 정합이 REST 누적으로 이미 반영한 체결의 늦은 통보를 가를 키가 없어 이중 기록이 된다. 수량·단가는 단건 체결조회 누적에서 기기록 대비 증분으로만 쓴다(통보 단가는 쓰지 않는다). 통보의 락 재시도는 없앴다 — 락이 바쁘면 넘기고 60초 주기 정합이 잡는다. 통보 직후 조회가 그 체결을 아직 포함하지 않는 경우도 주기 정합에 맡기며, 그 지연은 측정하지 못했다. 둘째, KIS 단건 체결조회 TR 을 원본 `TTC8001R` 에서 `TTC0081R`(쿼리에 `EXCG_ID_DVSN_CD=ALL` 추가)로 바꿨다. 모의 `VTTC8001R` 은 전량·부분 체결 주문 모두 `rt_cd=0`·`msg_cd=70070000` "조회할 내역 없음"·행 0개라 체결 0 으로 읽혔고(원본 주석 "모의는 늘 빈 응답"의 실체), `VTTC0081R`+`ODNO` 는 그 주문의 행 하나를 돌려줬다. 실전 `TTTC8001R` 의 동작은 측정하지 못했고 KIS 공식 샘플은 3개월 이내 조회에 `TTC0081R` 을 쓴다. 잔고 교차확인 등 조회 0 에 대한 방어는 그대로다. 셋째, KIS WebSocket 기본 주소를 원본 `wss://ops.koreainvestment.com:31000`·`:21000` 에서 `ws://ops.koreainvestment.com:31000/tryitout`(모의)·`ws://ops.koreainvestment.com:21000/tryitout`(실전)으로 바꿨다. wss 는 두 포트 모두 TLS 핸드셰이크가 실패했고 모의 ws+`/tryitout` 은 구독·통보 수신을 확인했다. 실전 주소의 접속은 측정하지 못했다.
같은 날 이어서 세 가지를 더 바꿨다. 첫째, 체결통보 수신 루프는 프레임 파싱·PINGPONG 응답·key/iv 갱신만 하고, 체결 통보의 매칭·정합은 리스너당 처리 스레드(가상 스레드 1개)에 넘긴다. 원본(`fill_notice.py:339`)은 수신 루프에서 `await apply_fill_notice` 로 반영을 마친 뒤 다음 프레임을 읽는다. 원본 반영은 DB 만 쓰지만 Kotlin 은 위 첫째에 따라 통보마다 증권사 단건 조회(앱키별 호출 간격 500ms 직렬화, HTTP 타임아웃 10초 × 최대 3회)를 해, 그동안 다음 통보와 PINGPONG 응답이 밀렸다. 실측에서 한 주문(300주 시장가)의 체결 통보 14건이 약 2분에 걸쳐 왔고 같은 초에 3~6건이 몰린 구간이 있었다. 같은 (통보 계좌, 주문번호, 종목)의 통보는 처리 시작 전 대기가 있으면 더하지 않고, 시작 뒤 온 통보는 한 번 더 대기시켜 주문당 "실행 중 1 + 대기 1" 로 묶는다. 대기는 도착 순서이고 1000 키(측정값 아님)를 넘으면 새 키의 통보를 버리며, 리스너 정지 때 남은 대기도 버린다 — 둘 다 60초 주기 정합이 잡는다. KIS 가 PINGPONG 응답 지연을 얼마나 허용하는지는 측정하지 못했다. 둘째, 주문 POST 의 HTTP 5xx 라도 본문이 JSON 이고 `rt_cd`="1"·`msg_cd`="IGW00002"("인증 시점의 계좌번호와 요청 계좌번호가 일치하지 않습니다.")이면 접수불명이 아니라 명시적 거절(`KisError` → rejected)로 본다. 실측에서 이 응답은 주문 POST 에 HTTP 500 으로 왔고, 계좌·앱키 불일치라 주문이 접수될 수 없다. 접수불명으로 두면 그 종목이 다음 날까지 막히고 critical 알림이 난다. 거절로 보는 코드 집합(`KisClient.ORDER_REJECTED_ON_5XX`)에는 주문 POST 에서 실측한 코드만 넣고, 그 밖의 5xx(다른 코드·JSON 아님·`rt_cd` 없음)와 408 은 그대로 접수불명이다. 원본(`kis/client.py:196-202`)은 주문의 모든 non-200 을 `KisError`(거절)로 보고 본문에 EGW00201 이 있으면 주문 POST 도 다시 보낸다(위 #14 수정 전 동작). 셋째, 유량제한 재시도 판정을 메시지 문자열 포함(원본 `client.py:89` `"EGW00201" in str(exc)`)에서 본문 `msg_cd` 로 바꾸고, 주문 전송이 아닌 요청은 EGW00215(원장 초당 거래건수 초과)도 같은 백오프로 재시도한다. 주문 POST 의 EGW00215 는 재시도하지 않는다(HTTP 5xx 면 접수불명, HTTP 200 `rt_cd`="1" 이면 거절).
2026-11-16 e2e 스모크 실측에서 CORS 차이를 찾았다. 원본(FastAPI `CORSMiddleware`)은 허용 목록에 없는 `Origin` 의 단순 요청(POST 등)을 거절하지 않고 CORS 응답 헤더만 빼서 처리한다(이 PC 원본 스택 :8080 에 `Origin: http://localhost:8080` POST → 204). Kotlin(Spring `CorsConfig`)은 같은 출처가 아니고 `FRONTEND_ORIGIN` 도 아닌 `Origin` 을 403 `Invalid CORS request` 로 거절한다. 이 거절은 유지했다 — `SameSite=lax` 세션 쿠키는 같은 사이트의 다른 포트(예: 같은 IP 의 다른 서비스)에서 온 요청에도 실리므로 그 요청을 막는 방어선이다. 문제는 같은 출처 판정이었다. web 의 `forward-headers-strategy: native`(Tomcat `RemoteIpValve`)는 `X-Forwarded-Host` 의 포트를 버리고, `X-Forwarded-Proto` 가 있으면 포트를 `X-Forwarded-Port`(없으면 80/443)로 정한다. Caddy 는 `X-Forwarded-Port` 를 보내지 않아 프록시 호스트 포트가 80·443 이 아니면(`.env.example` 표준 `APP_PORT=8080`) web 이 자신을 :80 으로 보고 브라우저의 같은 출처 POST(로그인 포함)를 전부 403 으로 거절했다. `Caddyfile` 이 `X-Forwarded-Port {http.request.port}`(Host 의 포트)를 넘기게 고쳤다(`ProxyHttpsTest`). 프록시 없이 Next dev 서버(rewrites)로 접속하는 경로는 같은 출처로 판정되지 않으며(Next 는 `X-Forwarded-Host` 만 넘긴다) `FRONTEND_ORIGIN` 이 그 주소일 때만 통과한다.

| # | 위치(Kotlin) | 원본 | 내용 | 영향 |
|---|---|---|---|---|
| 1 | `DartFinancialStore.read` | `store/dart_store.py::_select` | 확정 판정이 `date.today()`(컨테이너 UTC) 기준. 다른 곳은 KST(`now_kst`). | KST 00~09시에 하루 늦게 확정 — 안전측(재조회 1회 더) **2026-11-26 Kotlin 수정**: KST 날짜(`MarketClock.todayKst`·KST 자정) |
| 2 | `DataSourceErrors.secondsUntilMidnight` | `errors.py` | 프로세스 로컬 시각 기준 자정(UTC 컨테이너면 KST 09시). DART 한도는 KST 자정 리셋. | 쿨다운이 길어지거나 짧아짐 — 원본 주석이 수용한 오차 **2026-11-26 Kotlin 수정**: KST 날짜(`MarketClock.todayKst`·KST 자정) |
| 3 | `KrxMdc.pykrx` | pykrx `KrxWebIo.read` | 730일 초과 조회에서 두 번째 조각부터 항상 `result["output"]` 에 이어붙여, `OutBlock_1` 응답(MDCSTAT01602 기간등락률)은 KeyError 로 실패 | 2년 초과 기간등락률 조회 불가(Unavailable) **2026-11-26 소멸**: KRX MDC 경로(`KrxMdc`)를 PR #1 에서 제거 |
| 4 | `KrxStockApi` int32 컬럼 | pykrx `astype(np.int32)` | 시가·종가·거래량 등 int32 컬럼이 2^31 을 넘으면 numpy OverflowError 로 그 시장 조회 전체가 실패 | 거래량 21억 주 초과 종목이 있는 날 해당 시장 데이터 누락(Unavailable) **2026-11-26 소멸**: `KrxStockApi` 를 PR #1 에서 제거(공식 Open API 적재는 Long) |
| 5 | `TrackingController` | `routes/tracking.py` + `tracking.reconstruct_realized_curve` | 가격 패널 인덱스(tz-aware UTC)와 체결일(tz-naive KST 날짜)을 한 집합에 섞어 정렬 → 체결 종목에 시세가 하나라도 있으면 `TypeError` 로 500(원본 컨테이너에서 재현 확인). **크래시는 보존 대상이 아니라고 판정** — 의도대로 날짜끼리 비교해 정상 응답 | 원본에선 사실상 항상 실패하던 화면이 동작. 원본 결과와 비교할 기준값이 없다 |
| 6 | `StrategyRunner`(오늘 봉·멱등 키 `barTs`) | `engine/runner.py` | 오늘 날짜가 `date.today()`(컨테이너 UTC). | KST 00~09시(장 밖)엔 전날 — 장중(09~15:30 KST)은 UTC 날짜와 같아 매매 영향 없음. 멱등 키가 UTC 날짜라 바꾸면 컷오버 당일 같은 신호가 재주문될 수 있어 함부로 고치지 말 것 **2026-11-26 Kotlin 수정**: KST 날짜(`MarketClock.todayKst`·KST 자정) |
| 7 | `WorkerJobs`(일봉 적재·체결 정합 점검 기간 끝) | worker 작업 | `date.today()`(UTC) 기준 기간. | KST 00~09시 실행분은 하루 덜 본다 — 스냅샷 선적재만 KST 전날(원본도 그렇다) **2026-11-26 Kotlin 수정**: KST 날짜(`MarketClock.todayKst`·KST 자정) |
| 8 | `KrxIndexService.todayUtc`(기준일 미지정 시) | KRX 지수·업종 조회 | `date.today()`(UTC). | `asOf` 없이 부른 호출만 KST 00~09시에 전날 기준 **2026-11-26 Kotlin 수정**: KST 날짜(`MarketClock.todayKst`·KST 자정) |
| 9 | `AuthController.login` | `routes/auth.py::login` | 가입은 EmailStr 로 정규화(공백 제거·도메인 소문자)해 저장하지만 로그인은 입력 그대로 조회. | `A@Example.COM` 으로 가입하면 저장은 `A@example.com` — 같은 문자열로 로그인하면 401 **2026-11-26 소멸**: 로그인은 비밀번호 하나로 소유자만 검증하고 가입은 거부 — 이메일 조회 경로가 없다 |
| 10 | `PortfolioBacktest.run`(`lastValid`) | `backtest/portfolio.py:865` | **미래참조.** 상장폐지 판정의 "마지막 유효 관측일"을 패널 전체(미래 포함)에서 잡는다. 원본 주석상 의도된 설계(거래정지 오판 방지). | ffill 한도를 넘는 결측이 d 이후 재개되면 d 에 청산하지 않고 동결 — 재개 여부를 미리 안다 **2026-11-26 Kotlin 수정**(사용자 지시): 그날 결측이면 재개 여부와 무관하게 상장폐지 현금화. 거래정지가 delisting_gap_days 를 넘으면 회수율로 현금화되는 비용을 받아들였다(재개 뒤 재편입 가능). 정답지 all_inverse_vol·score_vol_gate·risk_caps·limit_kill 은 2024-05-20(000110) 전까지만 대조. 실측(2026-11-26): 운영 일봉(KRX Open API)은 거래정지일도 행(거래량 0·종가 유지)이 있어 2023 이후 20일 넘는 중간 결측 0건 — 운영 백테스트 영향 없음. 2층 정답지는 픽스처의 데이터 공백(대형주 22개 2021-03~08 결측)에서 갈라져 원본에 없던 첫 delist 전까지만 대조 |
| 11 | `DartFinancials.metricsBySymbol` | `opendart.py` | **미래참조.** 공시 지연(`announcement_lagged_year`)만 반영하고 정정공시 접수일은 안 본다 — DART 는 최신 정정본을 준다. | 2024-07 정정된 2023 사업보고서를 2024-04 백테스트가 사용 **2026-11-26 Kotlin 수정**(사용자 지시): 판본 접수일 ≤ asOf 만 사용, 연간은 공시지연 연도가 아직이면 직전 연도, 각 연도·TTM 분기도 공개분만(원 판본은 결측). 실측: 저장된 사업보고서 판본의 21.5% 가 4/1 이후 접수(중앙값 102일 뒤 — 정정), 2017·2018 사업연도는 3/31 주말로 마감이 4/1~2 로 밀려 80~89% — 원본 4월 규칙 자체도 그 해 미래참조였다 |
| 12 | `KrxIndexService.sectorMap` | `krx_index.py:483` | **미래참조.** asOf 이전 PIT 스냅샷이 없으면 현재 업종 분류로 폴백(경고 로그만). 1단계부터 폴백 없이 `MarketDataNotLoaded`(`LocalSectorMap`). | (1단계 이전) 스냅샷 도입 이전 구간의 업종 중립화가 현재 분류 사용. 남은 미래참조: 백테스트 섹터 한도(`BacktestRunner.withSectorMap`, 원본 `portfolio._with_sector_map`)는 오늘(UTC) 기준으로 1회 조회해 구간 전체에 그 분류를 쓴다 **2026-11-26 Kotlin 수정**(사용자 결정): 섹터 캡은 결정일 이하 최신 업종 스냅샷만 쓴다. 과거 업종 이력은 출처가 없어 스냅샷 없는 결정일은 캡 없이 진행하고 결과 `assumptions` 에 적용 시작일을 적는다(409 로 멈추지 않는다) |
| 13 | `BaseRunner.place` 실전 게이트 | `base_runner.py:232` | 게이트 적용을 선택된 증권사가 아니라 전역 `KIS_ENV` 로 판단. | `KIS_ENV=vts` + 토스 계좌 → 실돈 주문이 게이트(승인·정합 등급·금액 상한) 없이 나감 **2026-11-07 Kotlin 수정**(위 본문 "예외" 문단) |
| 14 | `OrderExecutor.execute` | `executor.py:117-154` | ① 멱등은 신호 키 단위 — 접수불명 주문이 남아 있어도 다른 키(다음 날 리밸런싱)는 같은 매수를 다시 낸다. ② 주문번호를 체결 조회 전에 저장하지 않고, 조회의 비-`BrokerError` 예외는 그대로 전파 → pending 에 주문번호 없이 남는다. ③ 토스 성공 응답에 orderId 없으면 `BrokerError`→rejected 확정. ④ KIS 성공 응답에 `ODNO` 없으면 submitted + null 번호 → 어느 정합 쿼리에도 안 걸린다. | 이중 매수 / 접수된 주문의 장부 누락 **2026-11-07~08 Kotlin 수정**(위 본문 "예외" 문단) |
| 15 | `Reconciler`·`Fills.record` | `reconcile.py:80-199`·`record_fill` | ① 잔고 교차확인의 기록 수량 합이 매수·매도를 구분 없이 더한다. ② 증분 체결에 누적 평균가를 적용(증분 단가 아님). ③ 체결 조회가 당일 KST 만. ④ 포지션 read-modify-write 가 주문 단위 락뿐이라 같은 종목 다른 주문끼리 경쟁. | 회수 불가 체결 / 평단 왜곡 / 전날 체결 미회수 / 수량 유실 **2026-11-08 Kotlin 에서 ①~④ 수정**(위 본문) |
| 16 | `RebalanceRunner.holdings`·`RiskManager` 일손익·`LiveGate` 일일 상한 | `rebalance_runner.py:1027`·`risk.py:203`·`live_gate.py:145` | ① 청산 대상이 현재 후보 유니버스 안 보유분만. ② 실현손익이 매도대금 − 수수료(원가 미차감). ③ 일일 상한이 체결 합계만 보고 미체결 주문 명목을 안 더한다. | 유니버스 이탈 종목 미청산(MDD 킬스위치 포함) / 손실 매도가 이익으로 집계돼 손실 한도 미발동 / 상한 초과 체결 **2026-11-26 Kotlin 에서 셋 다 수정**(원본 은퇴 뒤 사용자 지시): ① 정기 리밸런싱도 이 전략·계좌 보유 전체를 본다(리스크오프는 이전부터) ② 실현손익 = (체결가 − 매도 시점 평단) × 포지션 반영 수량 − 수수료, 평단은 체결 이력 재생 — 매수대금은 더 이상 손실이 아니다 ③ 일일 사용액에 당일 미완료 주문의 미체결 잔량 × 주문가를 더한다 |
| 17 | `Signals.minPeriods`(sma/ema_crossover) | `signals.py:712` | `ema_crossover` 의 slow 기본값을 신호 계산(26)과 달리 20 으로 본다. | slow 미지정 ema 전략의 최소 봉 수(시드 길이·데이터 충분성)가 6봉 짧게 잡힌다 **2026-11-26 Kotlin 수정**: 타입별 기본값(`DEFAULTS`)을 읽어 ema 는 26. 정답지 `ema` 사례만 기대값을 26 으로 둔다 |
| 18 | `AlertPublisher.publishEvent` | `engine/alerts.py`·`fills.publish_event` | DB 적재 실패만 삼키고, Redis 발행 실패는 감싸지 않아 `publish` 호출자(주문 정합 등)로 예외가 전파된다. 보존(2026-11-17 리뷰에서 확인). | 알림 발행 실패가 호출한 작업을 중단시킬 수 있다 **2026-11-26 Kotlin 수정**: `publishEvent` 가 발행 실패를 로그로 삼킨다(주문 접수 직후·체결 기록에서도 부른다). 알림함(DB) 적재는 그대로 |
| 19 | `StrategiesController.delete` | `routes/strategies.py:391` | 삭제 거부 조건이 가동 중·엔진 활성·미청산 포지션뿐이고 미종결 주문(pending·submitted·partial, `closed_at` 없음)을 안 본다. 정지는 주문을 취소하지 않는다. | 삭제(`orders.strategy_id` SET NULL) 뒤 그 주문이 체결되면 전략 없는 포지션 — 막으려던 "유령 포지션" **2026-12-08 Kotlin 수정**(사용자 지시): 409 `체결 확인이 끝나지 않은 주문이 있어 삭제할 수 없습니다. …` |
| 20 | `StrategiesController.update` | `schemas/strategy.py:915` `StrategyUpdate` | 생성과 달리 이름·설명 길이 검증이 없다. | 빈 이름 저장, 255자 초과 이름은 DB 오류 500 **2026-12-08 Kotlin 수정**(사용자 지시): 생성과 같은 제한, 위반은 422 |
| 21 | `RebalanceRunner.sectors` | `rebalance_runner.py:630` `_get_sector_map` | 업종 매핑을 러너 수명 동안 한 번 읽어 캐시한다. | 몇 달 도는 전략이 업종 재분류를 못 보고 낡은 분류로 섹터 캡 적용 **2026-12-08 Kotlin 수정**(사용자 지시): 계획마다 다시 읽는다 |
| 22 | `RiskManager.limit`·`checkDailyLoss` | `risk.py:274` `_get_limit` 등 | `risk_limits` 에 UNIQUE 가 없는데 같은 범위 행 사이 순서를 정하지 않고 첫 행을 쓴다. | 중복 행이 있으면 적용 한도가 조회마다 달라질 수 있다 **2026-12-08 Kotlin 수정**(사용자 지시): 같은 범위에선 id 가 작은 행 |
| 23 | `Fills.record`(매도, 포지션 없음) | `fills.py:63` | 포지션 행이 없는 매도 체결은 체결만 기록하고 경고가 없다(보유 초과 매도는 경고). | 정합 경쟁·이중 체결이 조용히 지나간다 **2026-12-08 Kotlin 수정**(사용자 지시): 같은 `oversell_clamped` warning |
| 24 | `StrategyRunner.trySeed` | `engine/runner.py:70` `_on_load` → `_seed_series` | 과거 일봉을 기동 때 한 번만 읽는다. 러너는 몇 달 산다. | 기동 다음 날부터 그사이 일봉이 빠진 시계열(시드 + 오늘 현재가)로 신호 — 돌파·교차를 오인해 주문 **2026-12-08 Kotlin 수정**(사용자 지시): KST 날짜가 바뀌면 다시 시드하고, 그날 시드 전엔 신호 매매를 멈춘다(손절·익절은 유지) |
| 25 | `EngineRuntime.startStrategy` | `engine/main.py:122-129` | 러너가 정지 요청 없이 끝나도(적재 실패·예외) 실행 목록에 남는다. | 다시 시작해도 "이미 실행 중"으로 무시, 알림 없음, 그 종목 시세 구독 유지 **2026-12-08 Kotlin 수정**(사용자 지시): 목록·활성 집합에서 빼고 critical `runner_exited` |
| 26 | `EngineController.start`·`EngineRuntime` | `routes/engine.py:46` | web 이 시작 명령 때 상태를 live 로 바꾸고, 엔진이 거부해도(실전 게이트 차단·평가 실패, 러너 종료) 그대로 둔다. | 화면이 "실행 중"인데 매매하지 않는다 **2026-12-08 Kotlin 수정**(사용자 지시): 엔진이 그 경우 live 를 backtested 로 내린다(live 일 때만, 소유자가 아닌 사용자 전략은 그대로). 게이트 평가 실패에도 critical |
| 27 | `TradingController.positions`(DB 대체) | `routes/trading.py:37` `_db_positions` | 증권사 잔고 조회 실패 시 포지션 행을 그대로 — 행은 전략별이라 같은 종목이 여러 줄. | 잔고 화면에 같은 종목 중복 **2026-12-08 Kotlin 수정**(사용자 지시): 종목별 합계·수량 가중 평단 |
| 28 | `TradingController.orders` | `routes/trading.py:93` | `limit` 상한만 자르고 음수는 그대로 SQL 에 넣는다. | 500 **2026-12-08 Kotlin 수정**(사용자 지시): 0~200 으로 자른다 |
| 29 | `EventSocket` | `routes/ws.py` | 인증은 연결 때 한 번. | 로그아웃·세션 만료 뒤에도 열린 연결로 이벤트를 계속 받는다 **2026-12-08 Kotlin 수정**(사용자 지시): 보내기 전 세션 확인(만료 연장 없이), 없으면 4401 로 닫는다 |
| 30 | `EngineRuntime.syncFeeds` | `engine/main.py:154` `_sync_feeds` | 단일종목 전략이 없는(리밸런싱만 남은) 사용자를 건너뛴다. | 이전 종목의 시세 WS 구독이 남는다 **2026-12-08 Kotlin 수정**(사용자 지시): 그 사용자의 피드를 내린다 |
| 31 | 프론트 `RequireAuth` | `frontend/components/RequireAuth.tsx` | 사용자 조회의 모든 실패(500·네트워크 포함)를 미인증으로 보고 로그인으로 보낸다. | 서버 장애가 로그아웃처럼 보인다 **2026-12-08 Kotlin 수정**(사용자 지시): 401 만 로그인으로, 그 밖은 그 화면에서 다시 시도 |

## KIS 실측에서 확인한 접속 문제 (2026-11-16)

원본 `backend/app/core/config.py`와 Kotlin `QuantfolioProperties.Kis`의 모의 WebSocket 기본값은
`wss://ops.koreainvestment.com:31000`이다. 실측에서 TLS handshake가 실패했다.
[공식 설정](https://github.com/koreainvestment/open-trading-api/blob/main/kis_devlp.yaml)은 `ws://…:31000`이고,
[공식 실행 예제](https://github.com/koreainvestment/open-trading-api/blob/main/examples_user/domestic_stock/domestic_stock_examples_ws.py)는 `/tryitout`을 붙인다.
처음에는 확인 도구(`KisProbe`)에만 이 주소를 명시했고, 이후 같은 날 운영 기본값도 이 주소로 바꿨다(위 2026-11-16 문단 셋째).
수정한 주소에서도 초기 JDK 연결은 `HTTP/1.1 header parser received no bytes`로 실패했다.
설치된 Node `ws`로 접수 통보를 받은 뒤 그 연결이 종료되고, 11:45:35 KST에 JDK로도 구독 성공 응답과 AES 키를 받았다.
초기 연결 종료 원인은 미확정이다. 이후 JDK `KisSocket` 으로 `ws://…:31000/tryitout` 에 접속해 40분간 통보를 받았다.
실전 `ws://…:21000/tryitout`·경로 없는 `ws://…:31000` 은 측정하지 못했다. 원본 `.env` 의 `KIS_WS_URL_*` 는 Kotlin 이 읽지 않는다(`quantfolio-core.yml` 에 매핑 없음).

같은 날의 그 밖의 실측 관찰(고친 것은 표시):

- `rt_cd="2"` 가 실재한다 — 잔고 GET 에서 계좌·앱키 불일치 시 `OPSQ2000 INPUT INVALID_CHECK_ACNO`. 주문 POST 에서는 보지 못했다.
  주문 POST 의 명시적 거절은 `HTTP 200` `rt_cd="1"` 로 왔고(`40070000` 매매불가 종목, `40580000` 모의투자 장종료) `KisError` 로 거절 처리됐다.
  모의투자 매매불가 종목이 있다(예: 252670).
- 주문 POST 의 계좌·앱키 불일치는 `HTTP 500` `rt_cd="1"` `IGW00002` 였다 — 위 "같은 날 이어서" 둘째에서 거절로 바꿨다.
- 잔고 GET 첫 호출(토큰 발급 직후)에서 `HTTP 500` `rt_cd="1"` `EGW00215`(원장 초당 거래건수 초과) 1회, 재현 안 됨 — 위 셋째에서 조회 재시도 대상에 넣었다.
- 계좌 미신청·만료는 `rt_cd="1"` `41100000`("모의투자 신청내역을 확인하세요"), 토큰 재발급 분당 1회 초과는 `HTTP 403` `EGW00133`.
- 정상 주문 응답은 `HTTP 200` `rt_cd="0"`, `output`={`KRX_FWDG_ORD_ORGNO`("00950"), `ODNO`(10자리 0 채움), `ORD_TMD`}.
  구 TR `VTTC0802U`·`0801U`·`0803U` 는 모의에서 동작한다(공식 샘플은 신 TR `0012U`·`0011U`·`0013U`).
- 시장가 1주 주문의 체결 통보가 접수 34초 뒤에 왔다. 부분 취소 뒤 체결 통보의 `ODER_QTY` 는 300 → 50 으로 줄었다(주문 목록 원주문 행 `ord_qty` 는 300, `rmn_qty` 만 줄어듦).

## KIS 장중 실측 (2026-11-17)

격리 스택 엔진(모의투자)으로 확인한 것. 측정 사실만 적는다.

- 주문: 005930 5주를 매수(09:03)·매도(10:22)했다. 매수 때는 실시간 WS 가 끊긴 상태였고 `OrderExecutor` 의 주문 직후 체결 조회가 약 1.5초 뒤 장부에 기록했다(5주 @ 190,700).
  매도에서 체결통보 경로를 확인했다 — 주문 기록 10:22:46.424, 접수 통보 47.866, 체결 통보 5건(건별 1주) 47.966~48.275, 통보 정합이 48.780 에 5주 @ 193,600 을 한 번만 기록했다(중복 없음, 포지션 0). 마지막 통보에서 장부까지 약 0.5초.
- 실시간 시세(H0STCNT0)를 09:00 부터 수신했고 Redis 시세 캐시가 갱신됐다.
- 모의 WS(`ops.koreainvestment.com:31000`) 접속 거부를 관측했다. 08:23·09:00 에는 접속 성공, 09:02:59 전략 정지·09:03:02 재시작부터 핸드셰이크가 빈 응답으로 끊겼다(`HTTP/1.1 header parser received no bytes`, curl rc=52).
  09:03~10:21 엔진·호스트 curl 시도 약 25회 중 성공 1회(09:07), 15분 간격 단발 시도(09:36·09:51·10:06·10:21)도 전부 실패했다. 10:22:45 엔진 접속이 성공했고 이후 25초 간격 시도는 성공·실패가 섞였다(호스트와 컨테이너가 같은 시각에 함께 성공·실패한 경우가 대부분).
  인증 없는 핸드셰이크만으로 재현되고 같은 시각 실전 WS 포트(21000) 핸드셰이크와 모의 REST 는 정상이었다 — 자격증명·이 PC 네트워크 문제는 아니다.
  **원인 미확정**: 모의 WS 서버 측 수용 한계·불안정으로 추정하며, IP 별 접속 제한 가능성은 15분 간격 단발 실패와 일정 간격 시도의 혼재 결과와 잘 맞지 않는다. 그동안 엔진은 5→120초 백오프 재연결, 시세는 REST 폴백, 체결은 주문 직후 조회·주기 정합으로 기록했다. 실전 WS 에서도 같은지는 미측정.
- 연결 종료 수정 뒤 엔진으로 전략을 정지하자 엔진 컨테이너에 31000 포트 소켓이 0개였다.
- 003480 41주(2026-11-16 실측 잔여)는 10:24:49 시장가 매도 주문을 접수했고 기록 시점에는 미체결이었다(거래 드문 종목) — 재주문하지 않았다.
- KRX: 아침 로그인이 `CD010`(비밀번호 변경 필요)로 실패했다. 소유자가 비밀번호를 바꾸고 `secrets/krx_pw.txt` 를 갱신한 뒤 업종 지표 조회가 정상이었다(실패 경고 없음). (2단계에서 MDC 와 `krx_pw` 시크릿은 삭제됨.)
  KRX Open API(AUTH_KEY)는 지수 구성종목·업종 분류·PER/PBR·투자자별 순매수를 제공하지 않아 MDC 로그인 방식을 대체할 수 없다(조사 결론, 전환 안 함).
- 원본 스택(`quantfolio-*` 컨테이너)은 2026-11-17 소유자 결정으로 정지했다(볼륨 보존).

### 시간외·NXT 주문 (모의)

도구 `kisProbe xorder <buy|sell> <종목코드> <수량> <가격> <ORD_DVSN 2자리> [KRX|NXT|SOR]` (TR `VTTC0802U`/`VTTC0801U`, 본문에 `EXCG_ID_DVSN_CD` 를 선택적으로 실음, 실행당 1건)로 005930 1주를 냈다.

- 정규장 중 `ORD_DVSN` 05(장전 시간외)·06(장후 시간외)·07(시간외 단일가)은 모두 `msg_cd=40970000 "모의투자에서 제공하지 않는 주문유형입니다."` 로 거절됐다.
- 정규장 중 지정가(00)에 `EXCG_ID_DVSN_CD=NXT` 또는 `SOR` 를 주면 접수되지만 주문 내역에는 `excg_id_dvsn_cd="KRX"` 로 기록됐다(거래소 지정이 무시됨). 접수된 2건은 바로 취소했다.
- 장 마감 뒤 16:03(KST) 지정가(00) + `NXT`, 하한가 137,800원 1주 매수는 `rt_cd=1 msg_cd=40580000 "모의투자 장종료 입니다."` 로 거절됐다.
- 결론: 모의투자로는 정규장 밖 주문(시간외·NXT 프리/애프터마켓)을 낼 수 없어 이 경로는 모의에서 검증할 수 없다. 실전에서의 동작은 미측정.

## 공식 경로 시장데이터 1단계 — 의도적 변경 (2026-11-22~)

설계 `docs/superpowers/specs/2026-11-22-official-market-data-phase1-design.md`. 전략 경로(백테스트·리밸런싱·유니버스·패닉·달력·심볼·배치)만 바꿨고 UI 경로(스크리너·차트 등)의 MDC·네이버는 2단계까지 그대로다. (2단계에서 제거됨 — 아래 2단계 절.) 아래는 원본과 **일부러 다르게** 한 것이다.

- 소스 교체: 종목 일봉·시총·지수는 KRX MDC·네이버 대신 KRX Open API 를 `market/krxopen/` 이 적재한 로컬 테이블에서 읽는다. 수정주가는 외부 수정주가 대신 원주가 + 전일대비(`prevDiff`)로 로컬에서 계산한다(`AdjustedBars`). DART 재무는 로컬 전용(`remote=false`, 종목→corp_code 는 `dart_corp_codes`), 배당은 공공데이터포털 금융위원회_주식배당정보(`getDiviInfo_V2`)다.
  실측 결과는 아래 "공식 경로 실측 (2026-11)". 남은 미실측: 일일 공개 시각(워커는 평일 07:00~20:00 30분마다 적재, 엔진은 `quantfolio.engine.dataReadyBy`=10:30 KST 전까지 T-1 미적재를 경보 없이 대기).
- 미적재는 실패다: 로컬에 없으면 원격 폴백·조용한 저하 대신 `MarketDataNotLoaded`(백테스트 409, 원본은 비어 있으면 MDC·네이버로 내려가거나 빈 결과로 계속). 조회 실패(`DataSourceError`)와 구분된다.
- 백테스트에 배당 포함: 락일(기준일 이하 마지막 거래일의 직전 거래일)에 직전일 종가 보유분만 적립, 세율 0.154, 금액은 분할 단위를 환산한다(`.claude/rules/market-data.md`). 벤치마크는 배당 제외(TR 지수 미확인). 배당 출처는 공시일이 없어 `announcedOn=null`, Valuation 은 기준일+90일에 알려진 것으로 본다.
- Valuation: 원본은 KRX 가 준 PER/PBR/DVD_YLD 를 썼고, 지금은 DART 재무·시총·배당으로 로컬 계산한다. 무배당 `div=0.0` 은 원본 DVD_YLD 0 과 같은 의미(조건은 `market-data.md`).
- 업종 체계: KRX 업종명 대신 KIS 종목마스터 중분류(`sector_map_snapshots` 를 KIS 마스터가 채움). 섹터 캡 결과가 원본과 다를 수 있다. 값 형식이 `KOSPI:0013` 과 옛 KRX 업종명이 날짜별로 섞여 있다.
- 유니버스 `KOSPI_MCAP`: 직전 거래일 이하 최신 시총 상위 N 보통주(종목별 최신 `stock_kind`). 구성종목 조회(MDC) 대신이며 `pick` 기본값을 따른다. 보통주 여부를 아는 종목이 하나도 없으면 `MarketDataNotLoaded("stock_kind")`.
- 거래정지일 봉: KRX 는 시·고·저가 0, 종가 기준가로 준다. 거래량 0·시고저 ≤ 0 이면 o=h=l=종가로 저장한다(`AdjustedBars.flatIfHalted`, 봉은 버리지 않음). 원본 네이버 봉과 다를 수 있다.
- 라이브 엔진 fail-closed(규칙 정본 `.claude/rules/trading-safety.md`): 원본은 데이터가 비면 원격으로 받거나 `config.universe` 로 폴백해 매매를 계속했다. 지금은 주문 없이 멈추고 critical 을 보낸다. 원본과 다른 점이 더 있다: 엔진 점수에도 커버리지 관문, `StrategyRunner` 시드는 기동 1회가 아니라 KST 날짜마다, 그날 성공할 때까지 틱마다(#24), 리스크오프 청산 대상은 후보풀 보유가 아니라 전체 보유.
- 응답 `factor_warnings` 키 제거: 원본은 커버리지 낮음을 경고로 남기고 진행했다. 지금은 팩터 커버리지 < 50% 면 실패한다(value/quality 는 점수에 쓰는 컬럼 기준, 빈 유니버스는 별도 실패).
- 1단계 거부: `pead` 가중치(공시 달력이 원격 전용; flow 는 2단계에서 삭제)는 백테스트 422(`BacktestInputError`), 엔진은 `MarketDataNotLoaded("unsupported_in_phase1")` → 정지+critical. 문자열 팩터 가중치는 422(원본도 `ClassCastException` 으로 실패했다).
- `PanicService` UI: 시장별로 격리해 한 시장이 비면 그 시장만 `unavailable`(전체 503 아님). 백테스트의 패닉 시계열은 로컬 전용이며 priceChange 에서 기간 중 상폐 종목은 MDC 처럼 close 0·-100%·거래량 0 으로 보강한다. UI 의 `newLowRatio` 는 여전히 null.
- 거래일·휴장: 원본은 MDC 지수 일봉 날짜, 지금은 KRX Open API 적재 원장(규칙은 `market-data.md`). **열린 문제:** 휴장 다음 거래일 아침엔 뒷날 기록이 없어 '모름' → 엔진 정지·critical(Task 1 실측 뒤 결정). 적재 범위 밖 과거일은 KIS 국내휴장일조회(vts 미지원 → 평일 규칙 폴백+로그).
- 원본 동작 보존(고치지 않고 기록): 정기 리밸런싱의 `holdings(pool)` 필터 — 풀(상위 N)에서 빠진 보유 종목은 고아 포지션이 되어 정기 리밸런싱으로 팔리지 않는다(리스크오프만 전체 청산).
- 알려진 한계(미측정): `residual_momentum` 이 필요한 로컬 일봉 깊이(엔진 `(36+3)×22` 거래일 ≈ 3.4년), `DividendFeed` 전체 원주가 이력 로드 비용, 기존 `price_ticks` 보다 이른 날 백필 시 원주가·수정주가 혼입 가능.

## 공식 경로 실측 (2026-11)

KRX Open API(`data-dbg.krx.co.kr/svc/apis`, 헤더 `AUTH_KEY`)를 2026-11-23 서비스 7개 승인 직후 한 번씩 호출했다(총 15회). 응답은 커밋하지 않는다(재배포 제한).

- **필드명:** 구현 상수와 모두 일치. 일별매매(`sto/stk_bydd_trd`·`ksq_bydd_trd`)는 `BAS_DD, ISU_CD, ISU_NM, MKT_NM, SECT_TP_NM, TDD_CLSPRC, CMPPREVDD_PRC, FLUC_RT, TDD_OPNPRC, TDD_HGPRC, TDD_LWPRC, ACC_TRDVOL, ACC_TRDVAL, MKTCAP, LIST_SHRS`이다. 여기서 `ISU_CD` 는 6자리 단축코드다. 종목기본정보의 `ISU_CD` 는 ISIN 이고 단축코드는 `ISU_SRT_CD` 다. 지수(`idx/*_dd_trd`)는 `IDX_CLSS, IDX_NM, CLSPRC_IDX, CMPPREVDD_IDX, FLUC_RT, OPNPRC_IDX, HGPRC_IDX, LWPRC_IDX, ACC_TRDVOL, ACC_TRDVAL, MKTCAP` 이다. 숫자는 쉼표 없는 문자열이다.
- **지수명:** `코스피`·`코스피 200`·`코스닥` 원문이 있다. 매핑과 일치하며, `코스피 (외국주포함)` 같은 이름과 섞이지 않는다.
- **보통주 판정:** `KIND_STKCERT_TP_NM` 값은 `보통주`·`구형우선주`·`신형우선주`·`종류주권` 네 가지다. 2026-11-20 기준 건수는 다음과 같다.

  | 시장 | 보통주 | 구형우선주 | 신형우선주 | 종류주권 |
  |---|---|---|---|---|
  | KOSPI | 828 | 76 | 19 | 12 |
  | KOSDAQ | 1834 | 0 | 1 | 1 |

- **전일대비 전제:** 005930 은 액면분할 거래정지일인 2018-05-03 에 종가 2,650,000, 전일대비 0, 시·고·저가 0 이다. 재개일 2018-05-04 는 종가 51,900, 전일대비 −1,100(−2.08%)이다. 즉 전일대비는 조정된 기준가 대비다. 수정주가 체인 식은 `53,000/2,650,000 = 1/50` 로 분할을 잡는다. 설계 전제가 성립한다.
- **현금배당락:** 기준가가 조정되지 않는다. 2025-12-29 배당락일에 고배당 8종목(024110·033780·005940·088980·316140·055550·105560·086790)을 보면, 모두 `종가 − 전일대비 == 전일 종가` 다. 따라서 `DividendFeed` 현금 적립과 이중 계산이 아니다.
- **상폐 종목:** 과거 날짜 응답에 포함된다. 2012-01-02 KOSPI 코드 가운데 234개가 2026-11-20 응답에는 없다.
- **거래정지:** 시·고·저가 0, 거래량 0, 종가는 기준가로 온다(2026-11-20 KOSPI 23종목). `AdjustedBars.flatIfHalted` 의 근거다.
- **휴장일·미공개일:** 둘 다 HTTP 200 에 `OutBlock_1` 이 빈 배열이라 응답만으로는 구분할 수 없다. 휴장일 예는 2026-09-25 추석이다. 미공개일 예로, 2026-11-23 당일분을 같은 날 20:13 KST 에 조회했을 때도 0행이었다. 그래서 0행은 7일 확정 규칙과 잠정 휴장 판정이 필요하다.
- **공개 시각:** 당일 20:13 KST 에는 미공개였으므로 T+1 공개다. 정확한 시각은 2026-11-24 오전 관측 중이다.
- **TR 지수:** 일반 KOSPI200 총수익지수는 없다. `코스피 200 25/50 NTR 지수` 만 있는데, 비중 상한과 순배당을 반영한 별도 지수다. 그래서 벤치마크는 배당 제외로 유지한다.
- **한도 초과 응답:** 일부러 초과시키지 않았다. 미확인이다.
- **배당 출처 결정:** 공공데이터포털 금융위원회_주식배당정보(`getDiviInfo_V2`)를 쓴다. DART `alotMatter` 는 사업연도별 연간 주당배당 합계만 주고 배당기준일이 없어 배당락일을 정할 수 없다. 공공데이터포털은 `dvdnBasDt`(기준일)와 종목·종류별 주당배당금을 준다. 다만 공시일이 없고, 금액은 기준일 당시 주식 단위다(예: 005930 2018-03-31 은 분할 전 1주당 금액).

## 의도적 차이 (동작 동등, 표현만 다름)

- 텔레그램 알림 제거(2026-11-17 소유자 결정): 원본 `engine/alerts.publish_alert` 는 DB 적재가 dedup 으로 생략되지 않은 경우에 한해 `severity == "critical"` 이고 `TELEGRAM_BOT_TOKEN`·`TELEGRAM_CHAT_ID` 가 모두 비어 있지 않으면 사용자(WS) 유무와 무관하게 봇으로 추가 발송했다(타임아웃 5초, 실패는 로그만). Kotlin 은 그 경로를 지웠다 — 알림은 DB 저장·화면(WS)만. 되살리려면 이 제거 커밋을 되돌린다.
- 전략 공유 제거(2026-11-22 소유자 결정, 혼자 쓰는 서비스): 원본의 `PATCH /api/auth/me`(닉네임)·`GET /api/strategies/shared`·`POST|DELETE /api/strategies/{id}/share`·`/like`·`POST /{id}/copy`·`PUT /{id}/featured-backtest` 와 응답의 `display_name`·`is_shared`·`featured_backtest_id` 를 지웠다(프론트는 `6e586d6` 에서 먼저 제거). Flyway V7 이 `strategy_likes` 와 `strategies.is_shared`·`shared_at`·`copied_from_id`·`featured_backtest_id`, `users.display_name` 을 삭제한다 — 삭제 행은 CSV 로 백업했다.
- 계좌 미상 장부 삭제(2026-11-22 소유자 결정): 원본에 없던 Kotlin 유지보수 API `POST /api/trading/legacy-account-links`(키 NULL 주문·포지션을 증권사 증거로 현재 계좌에 연결)와 증거 조회(`BrokerClient.legacyFillEvidence`·`legacyBalanceEvidence`)를 지웠다. Flyway V8 이 `broker_account_key IS NULL` 인 주문(체결 CASCADE)·포지션과 부분 유니크 인덱스 `uq_positions_legacy_user_strategy_symbol` 을 지운다 — 당시 대상은 전략 23 의 2026-07-13 옛 모의 계좌 매수 14건(CSV 백업). 그 주문이 막던 KIS 모의 잔고 추정은 지우기 전에 그 사용자의 `kis_balance_reconcile_blocked` 를 세워 계속 막는다.
- 422 검증 오류 `msg` 는 pydantic 영문 대신 한국어/Bean Validation 메시지.
- `representative()` 메시지의 원인별 건수 표기 형식(`{A=1}` vs `{'A': 1}`).
- 성과귀속 롱숏(`Attribution.factorAttribution` 의 `ls_return`): 원본 `pair.sort_values(ascending=False)` 는 numpy quicksort 라
  **동점 순서가 구현(CPU SIMD 경로)마다 다르다.** Kotlin 은 안정 정렬. `score` 가 소수 4자리 반올림이라 실데이터에서
  상·하위 1/3 경계에 동점이 걸리면 값이 갈린다(2층 정답지에서 1건 관측). IC(평균순위)·매매 결정(안정 정렬 `list.sort`)은 무관.
- 스크리너 라우트 캐시: 원본은 Redis 조회 실패 시 500, Kotlin 은 다른 지표 라우트처럼 캐시 미스로 보고 계산(`JsonCache`). Redis 장애 때만 다르다.
- `/ws` 인증 실패: 원본은 accept 전에 close(4401) 해 uvicorn 이 핸드셰이크 403 으로 응답 → 브라우저엔 1006 이라 프론트의 4401(로그인 이동) 분기가 동작하지 않고 재연결을 반복했다. Kotlin 은 accept 후 4401 로 닫아 프론트 계약대로 동작한다.
- 뉴스 HTML 엔티티: 원본 `html.unescape` 는 HTML5 이름 엔티티 2,231개를 모두 푼다. Kotlin `NewsFeeds.htmlUnescape` 는 숫자 엔티티 전부 + 뉴스에 쓰이는 이름 44개만 — 표에 없는 드문 이름 엔티티는 원문 그대로 남는다(요약 표기만 다름).
- 뉴스 전체 실패 알림 문구의 확인 위치: 원본 `app/services/news.py::FEEDS` → `NewsIngestor.FEEDS`(이전 후 실제 위치).
- 워커 DB 대기(`wait_for_db`)는 옮기지 않았다 — Spring 은 기동 시 DB 연결(JPA 스키마 검증)을 요구하고 실패하면 컨테이너 재시작 정책으로 재기동된다. 원본처럼 "DB 없이 기동"하지 않는다.
- 엔진 제어 채널: 원본은 pubsub 폴링 루프가 실패하면 재구독하며 3회 연속 실패 시 경보. Kotlin 은 `RedisMessageListenerContainer` 가 재연결을 맡아 그 경보가 없다(연결 장애는 heartbeat·web 헬스로 드러난다).
- 접수불명 알림의 원인 표기 `{e!r}`(Python repr) → Kotlin `e.toString()`(예외 클래스명 + 메시지). 표기만 다름.
- `RebalanceRunner.preview()`(원본 스크립트용 미리보기)는 옮기지 않았다 — 호출하는 라우트·스크립트가 없다.
- 배포: 원본 `docker-compose.override.yml`(uvicorn `--reload`)은 옮기지 않았다 — JVM 에 해당 없음. 소스 볼륨 마운트(`./backend:/app`)도 제거(이미지에 jar 포함).
- 배포: worker 가 원본은 redis 만 기다렸지만 Kotlin 은 `web` healthy(=Flyway 완료) 뒤에 기동한다. engine 도 같다.
- frontend `Dockerfile`: 원본 `npm install`(lockfile 미사용)은 현재 레지스트리에서 `edgesOut` null 오류로 재현 가능하게 실패 → `package-lock.json` + `npm ci`. 앱 코드는 무수정.
- e2e-smoke: 원본은 시크릿 파일 11개만 만들어 `s3_backup_*` 누락으로 compose 가 기동하지 못했을 것 — 당시 13개 모두 생성. `alembic upgrade head` 단계는 web 기동 시 Flyway 로 대체.
- Caddy 의 `/docs`·`/openapi.json`·`/redoc` 라우트는 남겼지만 Kotlin web 은 해당 문서를 제공하지 않는다(404).
- 요청 DTO 의 `@Size` 는 UTF-16 단위, 원본 pydantic 은 코드포인트 단위 — 이모지 등 보조 평면 문자로 한도 근처를 채운 입력만 판정이 갈린다. 전략 설정(config) 검증기는 코드포인트로 맞췄다.
- KIS WS 종료: 원본은 `async with websockets.connect()` 종료 시 closing handshake 를 close_timeout(기본 10초)까지 기다린 뒤 TCP 를 닫는다. Kotlin `KisSocket.close()` 는 close 프레임 전송과 서버 close 대기에 각 2초 상한(측정값 아님)을 두고, 그 뒤 `abort` 와 HttpClient `shutdownNow` 로 소켓을 닫는다. 인터럽트되면 대기 없이 즉시 닫는다. JDK HttpClient 는 핸드셰이크 응답 없이 끊기면 한 번 재시도해 시도당 TCP 연결을 2개 만든다(원본 websockets 는 재시도 없음 — 바꾸지 않음).
- KIS 계좌번호·HTS ID: 원본은 환경변수(`KIS_ACCOUNT_NO`·`KIS_HTS_ID`)로 받았다. Kotlin 은 compose secret `kis_account_no`(`secrets/account_num`)·`kis_hts_id`(`secrets/hts_id.txt`)를 우선 읽고 환경변수는 로컬 실행용 폴백이다(2026-11-17 소유자 결정: 시크릿은 `secrets/` 한 곳에서만 관리).
- 유니버스 소스(2단계): 원본의 `KOSPI200`·`KOSPI100`·`KRX300`(지수 구성종목) 소스를 폐지했다. 스키마는 `fixed`·`KOSPI_MCAP` 만 받고 `pool_size`(1~300, 기본 null=pick)를 추가했다. 기존 전략은 Flyway V11 이 소스값 기준으로 `KOSPI_MCAP` + `pool_size`(200/100/300)로 옮기고 `pick`·나머지는 그대로 둔다. 후보는 직전 거래일 시총 상위 `pool_size` 에서 모멘텀 상위 `pick` 으로 좁힌다(지수 구성종목과 다른 집합). 엔진의 `pit_fallback`(구성종목 없을 때 고정 universe 폴백) 경로와 `min_market_cap`(KOSPI_MCAP 에서는 원래도 무시) 입력 UI 는 없앴다.
- `min_market_cap` 소실(2단계): V11 로 지수 소스(`KOSPI200`·`KOSPI100`·`KRX300`)에서 `KOSPI_MCAP` 으로 옮긴 전략은 원래 지수 경로가 적용하던 `min_market_cap`(시총 하한) 필터를 잃는다. 값은 설정에 남지만 `KOSPI_MCAP` 은 적용하지 않고 경고 로그만 남긴다(백테스트). 배포 후 해당 전략 수를 확인한다(계획 "배포 후 확인").
- V12 안전장치(2단계): flow 가중치 > 0 인 전략이 있으면 V12 는 키를 지우지 않고 `RAISE EXCEPTION` 으로 마이그레이션을 실패시킨다(조용히 지우면 가중치 합이 1 에서 어긋난다). 원본에는 없는 동작이다.
- 체결 정합 표본 부족 사유(2단계): 리포트 `sample.n_symbols_not_loaded` 에 종가 미적재(`MarketDataNotLoaded`)로 빠진 종목 수를 따로 세고, 실전 게이트의 표본 부족 사유에 0 보다 크면 "시장데이터 미적재로 제외된 종목 N개" 를 덧붙인다(차단은 그대로). 0 이면 원본 문구 그대로.
- universe_fingerprint(2단계): 스키마 덤프가 모든 `universe_rule` 에 `"pool_size": null` 을 넣으므로 지문 계산 전에 null `pool_size` 만 뺀다 — 키가 없던 이전 시행과 지문이 같다(DSR 시행 이력 유지). 값이 있으면 그대로 포함.
- flow 팩터 삭제(2단계): 원본의 투자자별 순매수 팩터(`factor_weights.flow`, `selection.flow_window`·`flow_denom`)를 지웠다. 공식 소스가 없고 쓰는 전략이 0개다. 스키마는 이제 팩터 키 7개(`momentum, value, lowvol, quality, growth, residual_momentum, pead`)만 받고, 합 검증 메시지에서도 flow 를 뺐다. V12 가 저장된 전략 설정에서 세 키를 제거한다. 원본 정답지의 flow 케이스(`strategy_config`·`factors` 일부)는 테스트 허용 목록으로 뺐다.

## 업종지수 적재 (공식 경로 2단계, Task 4)

- 일일 적재가 KOSPI·KOSDAQ 지수 응답의 모든 행을 `index_ohlcv` 에 저장한다(거래량·거래대금 포함). 키는 기존 3개가 `1001`·`1028`·`2001`, 나머지는 `KOSPI:<이름>`·`KOSDAQ:<이름>`(`OfficialIngest.indexKey`). KRX 계열은 저장하지 않는다. `index_code` 는 V13 에서 varchar(64).
- 소급은 `quantfolio.backfill.indexes-only=true`(+ from/to) — 거래일로 확인된 날만 하루 2호출, 원장·주식·수정주가는 건드리지 않는다. 적재는 `index_ohlcv_coverage` 를 쓰지 않는다(기존 3개와 동일).

## 화면의 로컬 스냅샷 전환 (공식 경로 2단계, Task 5)

- 종목 지표·턴어라운드 스크리너·섹터 화면의 `SnapshotSource` 가 로컬(`LocalSnapshots`)뿐이다. 원격 `KrxSnapshots`·`KrxStockApi`(pykrx `stock.*` 이식)를 지웠다. 미적재는 원본의 MDC 조회 대신 `MarketDataNotLoaded` 이고, `/api/metrics/*` 는 이를 계산 오류(503)로 감싸지 않고 409 로 돌려준다(`MetricsController.cached`).
- 섹터 화면 지수 목록: 원본은 MDC 업종지수 목록(그 시장 전 티커에서 기준지수 1001·2001 만 제외, 1028 등 대표지수 포함)·MDC 이름. 지금은 기준일(asOf)에 행이 있는 `index_ohlcv` 의 `KOSPI:`·`KOSDAQ:` 접두어 키(Task 4 적재)와 그날 저장된 원문 이름이다. 폐지·이름 변경된 옛 키는 기준일에 행이 없어 저절로 빠진다. 접두어 없는 `1001`·`1028`·`2001` 은 업종 행이 아니다(원본은 KOSPI200 행이 있었다). 행 순서는 키(=이름) 오름차순(원본은 지수코드 순).
- 섹터 결측 정책: 업종지수 키(`KOSPI:`·`KOSDAQ:`)의 첫 행 이전은 결측이 아니다(`LocalSnapshots.indexOhlcv` 는 `[max(start, 첫 행), end]` 만 본다). 기준지수 `1001`·`1028`·`2001` 은 전략 경로가 쓰므로 첫 행 이전도 미적재다. 첫 행 이후 빠진 거래일, 또는 요청 시장에 기준일 행이 있는 업종지수 키가 하나도 없음(백필 전·기준일 미적재)은 미적재이고 섹터 화면 전체가 409 다. 원본은 지수별 실패를 로그만 남기고 그 지수를 뺐다.
- `LiveFactorInputs.marketCaps`(`UniverseScores` 빈의 사이즈 중립화에만 쓰인다 — 스크리너·추천은 이 메서드를 부르지 않는다. 엔진은 자체 로컬 입력으로 `UniverseScores` 를 따로 만든다): 원본은 MDC 시총을 asOf 부터 최대 7일 뒤로 물러가며 찾았다. 지금은 asOf 당일 로컬 시총(엔진과 같다) — 휴장일이면 빈 맵(중립화 생략), 미적재면 `MarketDataNotLoaded` 로 전파(원본은 실패 시 중립화 생략).

## 추천 대상 변경과 KRX MDC 로그인 제거 (공식 경로 2단계, Task 6)

- 추천: 원본은 KRX MDC 의 KOSPI200 구성종목(미인증·무자료면 빈 추천)이었다. 지금은 기준일 **당일** KOSPI 보통주 시총 상위 200(`McapUniverse.membersOn`, 정렬·주권 종류 규칙은 `KOSPI_MCAP` 과 같다 — 화면용이라 직전 거래일이 아니라 당일)이다. 경로 `/api/recommend/kospi200` → `/api/recommend/mcap200`, 응답 `index` 는 `"KOSPI200"` → `"MCAP200"`, 캐시 키 `recommend:kospi200:<날짜>` → `recommend:mcap200:<날짜>`, 화면 문구는 "시총 상위 200". 당일 시총 미적재는 빈 추천이 아니라 409(`MarketDataNotLoaded`)다. 팩터 계산은 그대로이고, 정답지 대조에서는 지수 라벨만 허용 목록이다.
- KRX MDC 코드 전부(`market/krx/`: 로그인 세션·MDC 호출·구성종목/전종목/시총 조회)와 `IndexMembers`·`IndexConstituentStore`·`UniverseBuilder` 를 지웠다. 로그인 설정 `quantfolio.krx.id/pw` 와 compose 시크릿 `krx_id`·`krx_pw` 도 없앴다(남은 `secrets/krx_*.txt` 파일은 읽히지 않는다). `index_constituents` 테이블은 데이터 보존을 위해 남겼다. `CodeRulesTest` 가 main 소스의 `data.krx.co.kr`·`stock.naver.com` 호스트 문자열을 금지한다.
