package com.quantfolio.worker

import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.boot.DefaultApplicationArguments
import java.time.LocalDate

class BuybackBackfillRunnerTest {
    @Test
    fun `unexpected exception does not fail worker startup`() {
        val jobs = Mockito.mock(WorkerJobs::class.java) { throw IllegalStateException("OpenDART 미설정") }
        BuybackBackfillRunner(jobs, LocalDate.of(2022, 6, 1)).run(DefaultApplicationArguments())
    }
}
