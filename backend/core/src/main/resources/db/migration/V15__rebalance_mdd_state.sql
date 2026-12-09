-- 리밸런싱 MDD 킬스위치 상태의 영속 사본. Redis(rebalance:mdd:{strategy}:{account})가 지워지면 엔진이 여기서 되살린다
-- — Redis 만 있으면 볼륨 유실·FLUSH 때 쿨다운 중 킬스위치가 조용히 풀렸다. state 는 Redis 값과 같은 JSON 문자열.
CREATE TABLE public.rebalance_mdd_state (
    strategy_id        integer     NOT NULL REFERENCES public.strategies (id) ON DELETE CASCADE,
    broker_account_key varchar(64) NOT NULL,
    state              text        NOT NULL,
    updated_at         timestamptz NOT NULL,
    PRIMARY KEY (strategy_id, broker_account_key)
);
