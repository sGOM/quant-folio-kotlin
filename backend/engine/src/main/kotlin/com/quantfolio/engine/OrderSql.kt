package com.quantfolio.engine

/**
 * 주문 상태 SQL 술어 — 실행기(신규 주문 보류)·정합(대상)·체결통보(매칭 대기)가 같은 집합을 보게 한 곳에 둔다(trading-safety.md "네 술어").
 * 주문번호 유무는 상태가 아니라 번호로 가른다: 번호가 있으면 접수된 주문, 없으면 접수불명.
 */
internal object OrderSql {
    const val NO_ORDER_NO = "coalesce(trim(kis_order_id), '') = ''"
    const val HAS_ORDER_NO = "coalesce(trim(kis_order_id), '') <> ''"
    private const val UNFINISHED = "status in ('pending', 'submitted', 'partial') and closed_at is null"

    /** 접수불명 — 실행기는 이 종목의 신규 주문을 막고(유예 없음), 정합은 유예 뒤 목록·잔고로 밝힌다. */
    const val UNKNOWN = "$UNFINISHED and $NO_ORDER_NO"

    /** 주문번호 있는 미완료 — 정합 open 대상. 실행기 live 는 여기에 당일·같은 포지션 조건을 더한 부분집합. */
    const val OPEN_WITH_ORDER_NO = "$UNFINISHED and $HAS_ORDER_NO"
}
