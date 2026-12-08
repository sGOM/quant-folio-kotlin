package com.quantfolio.worker

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * 수동 자사주 공시 과거 적재. `quantfolio.buyback-backfill.from=2022-06-01` 로 워커를 띄우면 기동 직후 한 번 실행한다.
 * 끝나면 설정을 지운다 - 남겨 두면 재기동마다 OpenDART 를 다시 호출한다.
 */
@Component
@ConditionalOnProperty("quantfolio.buyback-backfill.from")
class BuybackBackfillRunner(
    private val jobs: WorkerJobs,
    @Value("\${quantfolio.buyback-backfill.from}") private val from: LocalDate,
) : ApplicationRunner {
    override fun run(args: ApplicationArguments) {
        val log = LoggerFactory.getLogger(javaClass)
        // 예외가 새면 워커 기동이 실패해 재기동이 반복된다 - 로그만 남기고 계속 간다.
        try {
            log.info("수동 자사주 과거 적재 결과: {}", jobs.backfillBuyback(from))
        } catch (e: Exception) {
            log.error("수동 자사주 과거 적재 실패 [{}~]", from, e)
        }
    }
}
