package com.quantfolio.worker

import com.quantfolio.common.RedisKeys
import com.quantfolio.test.ContainersConfig
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.BDDMockito.given
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals

/** PC 가 꺼져 있던 동안 놓친 배치를 기동 시 한 번 실행한다(마지막 실행 기록 이후 예정 시각이 지났으면 놓친 것). */
@SpringBootTest(properties = ["quantfolio.scheduling.enabled=false"])
@Import(ContainersConfig::class)
class WorkerCatchUpTest(@Autowired private val redis: StringRedisTemplate) {
    @MockitoBean lateinit var jobs: WorkerJobs
    @MockitoBean lateinit var backup: DbBackup
    @MockitoBean lateinit var review: MonthlyReview

    private val kst = ZoneId.of("Asia/Seoul")
    private val all = listOf("snapshot_kis_stock_master", "ingest_dividends", "check_fill_quality_drift", "backup_database", "monthly_review", "backfill_dart")

    private fun at(s: String) = LocalDateTime.parse(s).atZone(kst).toInstant()
    private fun schedule(now: String) = WorkerSchedule(jobs, backup, review, redis, Clock.fixed(at(now), ZoneId.of("UTC")))
    private fun ranAt(job: String, s: String) = redis.opsForValue().set(RedisKeys.workerLastRun(job), at(s).toString())
    private fun lastRun(job: String) = redis.opsForValue().get(RedisKeys.workerLastRun(job))

    @BeforeEach
    fun clean() {
        redis.delete(all.map { RedisKeys.workerLastRun(it) })
        given(backup.backup()).willReturn(mapOf("ok" to true))
    }

    /** 나머지 작업은 방금 돈 것으로 둔다. */
    private fun othersDone(except: String, now: String) = all.filter { it != except }.forEach { ranAt(it, now) }

    @Test
    fun `runs a daily job whose scheduled time passed while the worker was off`() {
        othersDone("snapshot_kis_stock_master", "2026-11-30T11:00:00")
        ranAt("snapshot_kis_stock_master", "2026-11-28T18:40:05")
        schedule("2026-11-30T11:00:00").catchUpMissed()
        verify(jobs, times(1)).snapshotKisStockMaster()
        verify(jobs, never()).ingestDividends()
        verify(backup, never()).backup()
    }

    @Test
    fun `does not run a job that already ran after its last scheduled time`() {
        othersDone("snapshot_kis_stock_master", "2026-11-30T11:00:00")
        ranAt("snapshot_kis_stock_master", "2026-11-29T18:40:05")
        schedule("2026-11-30T11:00:00").catchUpMissed() // KST 18:40 은 아직 — UTC 로 세면 01:40·09:40 차이로 틀린다
        verify(jobs, never()).snapshotKisStockMaster()
    }

    @Test
    fun `weekly dividends are missed only once sunday 07 kst has passed`() {
        othersDone("ingest_dividends", "2026-11-29T06:59:00")
        ranAt("ingest_dividends", "2026-11-22T07:00:10")
        schedule("2026-11-29T06:59:00").catchUpMissed()
        verify(jobs, never()).ingestDividends()
        schedule("2026-11-29T07:01:00").catchUpMissed()
        verify(jobs, times(1)).ingestDividends()
    }

    @Test
    fun `monthly review is missed only once the first of the month 09 kst has passed`() {
        othersDone("monthly_review", "2026-12-01T08:59:00")
        ranAt("monthly_review", "2026-11-01T09:00:10")
        schedule("2026-12-01T08:59:00").catchUpMissed()
        verify(review, never()).run()
        schedule("2026-12-01T09:01:00").catchUpMissed()
        verify(review, times(1)).run()
    }

    /** 말일 일봉이 아직 없을 때 점검이 먼저 돌면 거짓 이상이 난다(2026-12-01 실제로 그랬다) — 점검 앞에서 한 번 적재한다. */
    @Test
    fun `a missed monthly review ingests the latest daily bars first`() {
        othersDone("monthly_review", "2026-12-01T18:16:00")
        ranAt("monthly_review", "2026-11-01T09:00:10")
        schedule("2026-12-01T18:16:00").catchUpMissed()
        inOrder(jobs, review).apply {
            verify(jobs).ingestOfficialDaily()
            verify(review).run()
        }
    }

    @Test
    fun `daily bars are not ingested when the monthly review was not missed`() {
        all.forEach { ranAt(it, "2026-12-01T18:16:00") }
        schedule("2026-12-01T18:16:00").catchUpMissed()
        verify(jobs, never()).ingestOfficialDaily()
    }

    @Test
    fun `the monthly review still runs when the daily ingest fails`() {
        othersDone("monthly_review", "2026-12-01T18:16:00")
        ranAt("monthly_review", "2026-11-01T09:00:10")
        given(jobs.ingestOfficialDaily()).willThrow(IllegalStateException("네트워크 없음"))
        schedule("2026-12-01T18:16:00").catchUpMissed()
        verify(review, times(1)).run()
    }

    @Test
    fun `a job with no record runs once and is then recorded`() {
        val s = schedule("2026-11-30T11:00:00")
        s.catchUpMissed()
        s.catchUpMissed()
        verify(jobs, times(1)).snapshotKisStockMaster()
        verify(jobs, times(1)).ingestDividends()
        verify(jobs, times(1)).checkFillQualityDrift()
        verify(backup, times(1)).backup()
        verify(review, times(1)).run()
        verify(jobs, times(1)).dartBackfill(anyInt(), anyInt())
    }

    @Test
    fun `a failed job stays missed and does not stop the others`() {
        given(jobs.snapshotKisStockMaster()).willThrow(IllegalStateException("네트워크 없음"))
        val s = schedule("2026-11-30T11:00:00")
        s.catchUpMissed()
        assertEquals(null, lastRun("snapshot_kis_stock_master"))
        s.catchUpMissed()
        verify(jobs, times(2)).snapshotKisStockMaster()
        verify(jobs, times(1)).ingestDividends()
    }

    @Test
    fun `a backup that reports failure stays missed`() {
        given(backup.backup()).willReturn(mapOf("ok" to false))
        schedule("2026-11-30T11:00:00").catchUpMissed()
        assertEquals(null, lastRun("backup_database"))
    }

    @Test
    fun `an interrupted dart backfill is not restarted the same day`() {
        given(jobs.dartBackfill(anyInt(), anyInt())).willThrow(IllegalStateException("중단"))
        val s = schedule("2026-11-30T11:00:00")
        s.catchUpMissed()
        s.catchUpMissed() // 재기동마다 다시 돌면 OpenDART 일 한도를 넘긴다
        verify(jobs, times(1)).dartBackfill(anyInt(), anyInt())
    }

    @Test
    fun `a scheduled run is recorded so catch up does not repeat it`() {
        val s = schedule("2026-11-30T18:40:00")
        s.snapshotKisStockMaster()
        s.catchUpMissed()
        verify(jobs, times(1)).snapshotKisStockMaster()
    }

    @Test
    fun `a job already running is not started again`() {
        val s = schedule("2026-11-30T18:40:00")
        given(jobs.snapshotKisStockMaster()).willAnswer { s.snapshotKisStockMaster(); emptyMap<String, Any?>() }
        s.snapshotKisStockMaster()
        verify(jobs, times(1)).snapshotKisStockMaster()
    }
}
