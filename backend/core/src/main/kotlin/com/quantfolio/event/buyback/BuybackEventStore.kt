package com.quantfolio.event.buyback

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime

enum class BuybackKind { direct, trust }

enum class BuybackStatus { pending, adopted, duplicate, ineligible }

/** 자사주 취득 결정 공시 한 건. [entryFloor] 이상 첫 거래일이 진입일이다. */
data class BuybackEvent(
    val rceptNo: String,
    val corpCode: String,
    val symbol: String,
    val corpName: String,
    val reportNm: String,
    val rceptDt: LocalDate,
    val kind: BuybackKind,
    val fetchedAt: Instant,
    val backfill: Boolean,
    val entryFloor: LocalDate,
    val status: BuybackStatus = BuybackStatus.pending,
    val reason: String? = null,
    val asOf: LocalDate? = null,
)

@Component
class BuybackEventStore(private val jdbc: NamedParameterJdbcTemplate) {
    /** 새로 들어가면 true, 이미 있으면 false(기존 행·판정은 건드리지 않는다). */
    fun insertIfAbsent(e: BuybackEvent): Boolean = jdbc.update(
        """
        INSERT INTO buyback_events (rcept_no, corp_code, symbol, corp_name, report_nm, rcept_dt, kind, fetched_at, backfill, entry_floor)
        VALUES (:no, :corp, :symbol, :name, :report, :dt, :kind, :fetchedAt, :backfill, :floor)
        ON CONFLICT (rcept_no) DO NOTHING
        """.trimIndent(),
        MapSqlParameterSource()
            .addValue("no", e.rceptNo).addValue("corp", e.corpCode).addValue("symbol", e.symbol)
            .addValue("name", e.corpName).addValue("report", e.reportNm).addValue("dt", e.rceptDt)
            .addValue("kind", e.kind.name).addValue("fetchedAt", Timestamp.from(e.fetchedAt))
            .addValue("backfill", e.backfill).addValue("floor", e.entryFloor),
    ) == 1

    fun pending(): List<BuybackEvent> = query("WHERE status = 'pending'", emptyMap())

    fun bySymbol(symbol: String): List<BuybackEvent> = query("WHERE symbol = :symbol", mapOf("symbol" to symbol))

    /** 확정된 판정은 바꾸지 않는다 — pending 인 행만 갱신. */
    fun judge(rceptNo: String, status: BuybackStatus, reason: String?, asOf: LocalDate?) {
        jdbc.update(
            "UPDATE buyback_events SET status = :status, reason = :reason, as_of = :asOf, judged_at = now() WHERE rcept_no = :no AND status = 'pending'",
            MapSqlParameterSource().addValue("status", status.name).addValue("reason", reason).addValue("asOf", asOf).addValue("no", rceptNo),
        )
    }

    /** [day] 에 보유 후보인 사건: entry_floor 가 [day − 400일, day] 이고 pending·adopted. */
    fun openFrom(day: LocalDate): List<BuybackEvent> = query(
        "WHERE entry_floor <= :day AND entry_floor >= :from AND status IN ('pending', 'adopted')",
        mapOf("day" to day, "from" to day.minusDays(400)),
    )

    private fun query(where: String, params: Map<String, Any>): List<BuybackEvent> =
        jdbc.query("SELECT * FROM buyback_events $where ORDER BY rcept_dt, rcept_no", params, MAPPER)

    private companion object {
        val MAPPER = RowMapper { rs, _ ->
            BuybackEvent(
                rceptNo = rs.getString("rcept_no"), corpCode = rs.getString("corp_code"), symbol = rs.getString("symbol"),
                corpName = rs.getString("corp_name"), reportNm = rs.getString("report_nm"),
                rceptDt = rs.getObject("rcept_dt", LocalDate::class.java), kind = BuybackKind.valueOf(rs.getString("kind")),
                fetchedAt = rs.getObject("fetched_at", OffsetDateTime::class.java).toInstant(), backfill = rs.getBoolean("backfill"),
                entryFloor = rs.getObject("entry_floor", LocalDate::class.java), status = BuybackStatus.valueOf(rs.getString("status")),
                reason = rs.getString("reason"), asOf = rs.getObject("as_of", LocalDate::class.java),
            )
        }
    }
}
