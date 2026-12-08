package com.quantfolio.quant

/** JSON 안전 숫자(원본 `services/_num.py`). NaN/±Inf/변환 불가 → null. */
object Num {
    fun safe(v: Double?): Double? = v?.takeIf { it.isFinite() }
}
