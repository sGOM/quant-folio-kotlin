package com.quantfolio.worker

import com.quantfolio.common.RedisKeys
import com.quantfolio.event.buyback.BuybackUniverse
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.support.CronExpression
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * 배치 스케줄(원본 `worker/celery_app.py` beat_schedule 와 같은 시각, KST). 작업 예외는 여기서 로그로 끝낸다 —
 * 사람이 알아야 하는 실패는 각 작업이 이미 알림으로 넘겼다. `quantfolio.scheduling.enabled=false` 면 꺼진다(테스트).
 */
@Component
@ConditionalOnProperty("quantfolio.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class WorkerSchedule(
    private val jobs: WorkerJobs,
    private val backup: DbBackup,
    private val review: MonthlyReview,
    private val redis: StringRedisTemplate,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = ConcurrentHashMap.newKeySet<String>()

    /** [markAtStart] 면 시작할 때, 아니면 성공했을 때 실행 시각을 남긴다([catchUpMissed] 의 판정 근거). */
    private fun run(name: String, markAtStart: Boolean = false, block: () -> Any?) {
        if (!running.add(name)) return log.info("배치 건너뜀(이미 실행 중): {}", name)
        try {
            if (markAtStart) mark(name)
            log.info("배치 시작: {}", name)
            val result = block()
            log.info("배치 종료: {} {}", name, result)
            if (!markAtStart && (result as? Map<*, *>)?.get("ok") != false) mark(name)
        } catch (e: Exception) {
            log.error("배치 실패: {}", name, e)
        } finally {
            running.remove(name)
        }
    }

    private fun mark(name: String) = redis.opsForValue().set(RedisKeys.workerLastRun(name), clock.instant().toString())

    /** 마지막 실행 기록 다음의 예정 시각이 이미 지났으면(기록이 없어도) 놓친 것이다. */
    private fun missed(name: String, cron: String): Boolean {
        val last = redis.opsForValue().get(RedisKeys.workerLastRun(name)) ?: return true
        val next = CronExpression.parse(cron).next(Instant.parse(last).atZone(ZoneId.of(KST))) ?: return false
        return !next.toInstant().isAfter(clock.instant())
    }

    /**
     * 워커가 꺼져 있던 동안 지나간 배치를 기동 1분 뒤 한 번 실행한다 — `@Scheduled` 는 재시작하면 지난 시각을 잃는다.
     * 30분·1시간 주기 작업과 알림 정리는 다음 주기가 메우므로 뺐다. 오래 걸리는 DART 가 마지막.
     */
    @Scheduled(initialDelay = 60_000, zone = KST)
    fun catchUpMissed() {
        if (missed("snapshot_kis_stock_master", KIS_MASTER_CRON)) snapshotKisStockMaster()
        if (missed("ingest_dividends", DIVIDENDS_CRON)) ingestDividends()
        if (missed("check_fill_quality_drift", FILL_QUALITY_CRON)) checkFillQualityDrift()
        if (missed("backup_database", BACKUP_CRON)) backupDatabase()
        // DART 앞에 두되 점검은 그 시점의 기록을 본다 — 백업·배당을 먼저 따라잡은 뒤라야 거짓 이상이 줄어든다.
        // 말일 일봉은 다음 30분 주기에야 들어온다 — 점검이 먼저 돌면 "빠진 날"로 거짓 이상이 난다(2026-12-01). 확정된 날은 API 를 부르지 않는다.
        if (missed("monthly_review", MONTHLY_REVIEW_CRON)) { ingestOfficialDaily(); monthlyReview() }
        if (missed(BuybackUniverse.COLLECT_JOB, BUYBACK_CRON)) collectBuyback()
        if (missed("backfill_dart", DART_CRON)) backfillDart()
    }

    // 평일 19:00 KST - 당일 공시가 대부분 올라온 뒤(공식 일일 적재 마지막 회차 20:00 과 별개). 7일 창을 매번 다시 받아 늦은 공시를 메운다.
    @Scheduled(cron = BUYBACK_CRON, zone = KST)
    fun collectBuyback() = run(BuybackUniverse.COLLECT_JOB) { jobs.collectBuyback() }

    // KRX Open API 공개 시각은 미실측(Task 1 에서 확정) - 그래서 한 번이 아니라 평일 07:00~20:00 30분마다 부른다. 목표일(직전 평일)이 끝나면
    // daily() 는 원장만 읽고 API 를 부르지 않는다(5개 서비스 확정 날은 건너뜀). 최근 휴장 0행 같은 미확정 날은 7일 확정 전까지 매번 다시 받는다.
    @Scheduled(cron = "0 0,30 7-19 * * MON-FRI", zone = KST)
    @Scheduled(cron = "0 0 20 * * MON-FRI", zone = KST)
    fun ingestOfficialDaily() = run("ingest_official_daily") { jobs.ingestOfficialDaily() }

    // 매일 05:00 KST - 사용자 조회가 적은 시간대, 03:00 백업 뒤. 초기 적재는 수만 호출이라 며칠에 걸쳐 이어받고, 끝나면 원장 조회만 한다.
    // 예산 10,000 은 OpenDART 일 한도(공식 문서 기준 20,000, 미실측)의 절반 - 나머지는 웹의 원격 조회용으로 남긴다.
    @Scheduled(cron = DART_CRON, zone = KST)
    // 실행 기록은 시작할 때 남긴다 - 중간에 꺼졌다 켜질 때마다 예산을 새로 쓰면 일 한도를 넘긴다.
    fun backfillDart() = run("backfill_dart", markAtStart = true) { jobs.dartBackfill(2015, DART_DAILY_BUDGET) }

    @Scheduled(cron = DIVIDENDS_CRON, zone = KST)
    fun ingestDividends() = run("ingest_dividends") { jobs.ingestDividends() }

    @Scheduled(cron = KIS_MASTER_CRON, zone = KST)
    fun snapshotKisStockMaster() = run("snapshot_kis_stock_master") { jobs.snapshotKisStockMaster() }

    @Scheduled(cron = FILL_QUALITY_CRON, zone = KST)
    fun checkFillQualityDrift() = run("check_fill_quality_drift") { jobs.checkFillQualityDrift() }

    @Scheduled(cron = MONTHLY_REVIEW_CRON, zone = KST)
    fun monthlyReview() = run("monthly_review") { review.run() }

    @Scheduled(cron = BACKUP_CRON, zone = KST)
    fun backupDatabase() = run("backup_database") { backup.backup() }

    @Scheduled(cron = "0 10 * * * *", zone = KST)
    fun ingestNews() = run("ingest_news") { jobs.ingestNews() }

    @Scheduled(cron = "0 0 4 * * *", zone = KST)
    fun cleanupOldAlerts() = run("cleanup_old_alerts") { jobs.cleanupOldAlerts() }

    private companion object {
        const val KST = "Asia/Seoul"
        const val DART_CRON = "0 0 5 * * *"
        const val BUYBACK_CRON = "0 0 19 * * MON-FRI"
        const val DIVIDENDS_CRON = "0 0 7 * * SUN"
        const val KIS_MASTER_CRON = "0 40 18 * * *"
        const val FILL_QUALITY_CRON = "0 0 9 * * MON"
        const val MONTHLY_REVIEW_CRON = "0 0 9 1 * *"
        const val BACKUP_CRON = "0 0 3 * * *"
        const val DART_DAILY_BUDGET = 10_000
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty("quantfolio.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class SchedulingConfig
