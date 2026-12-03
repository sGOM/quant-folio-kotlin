CREATE TABLE buyback_events (
    rcept_no    varchar(14) PRIMARY KEY,
    corp_code   varchar(8)  NOT NULL,
    symbol      varchar(6)  NOT NULL,
    corp_name   text        NOT NULL,
    report_nm   text        NOT NULL,
    rcept_dt    date        NOT NULL,
    kind        varchar(8)  NOT NULL CHECK (kind IN ('direct', 'trust')),
    fetched_at  timestamptz NOT NULL,
    backfill    boolean     NOT NULL,
    entry_floor date        NOT NULL,
    status      varchar(12) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'adopted', 'duplicate', 'ineligible')),
    reason      text,
    as_of       date,
    judged_at   timestamptz
);
CREATE INDEX ix_buyback_events_symbol ON buyback_events (symbol, rcept_dt);
CREATE INDEX ix_buyback_events_entry ON buyback_events (entry_floor);
