package com.quantfolio.engine

import com.quantfolio.market.dart.DartFinancials
import com.quantfolio.market.official.LocalPriceHistory
import com.quantfolio.market.official.LocalSectorMap
import com.quantfolio.market.official.MarketDataNotLoaded
import com.quantfolio.market.official.SnapshotSource
import com.quantfolio.market.ohlcv.LocalOhlcvCoverage
import com.quantfolio.metrics.LiveFactorInputs
import com.quantfolio.metrics.TechIndicatorLoader
import com.quantfolio.metrics.UniverseScores
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * 실매매 엔진이 쓰는 시장데이터는 로컬 DB 뿐이다(원격 KRX MDC·Naver 로 내려가지 않는다). 비어 있으면 [MarketDataNotLoaded] —
 * 러너가 이를 받아 주문 없이 멈추고 critical 로 알린다. 지수·시총·업종·일봉·점수가 모두 여기를 거친다.
 */
@Component
class LocalMarketData(
    @Qualifier("local") val snapshots: SnapshotSource,
    val coverage: LocalOhlcvCoverage,
    private val prices: LocalPriceHistory,
    private val sectorMaps: LocalSectorMap,
    dart: DartFinancials,
) {
    /** 점수 계산(로컬 소스 전용). */
    val scores = UniverseScores(snapshots, TechIndicatorLoader(prices), LiveFactorInputs(dart, snapshots, sectorMaps, remote = false), prices)

    /** 종목 → 업종(로컬 PIT 스냅샷). 없으면 [MarketDataNotLoaded]. */
    fun sectorMap(asOf: LocalDate): Map<String, String> = sectorMaps.sectorMap(asOf)
}
