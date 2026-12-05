-- Estado portátil e telemetria: não modifica nem reinterpreta sessões Claude antigas.
CREATE TABLE execution_policy (
    scope TEXT NOT NULL CHECK (scope IN ('GLOBAL','PROJECT','AGENT','TASK')),
    scope_id TEXT NOT NULL,
    policy TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (scope, scope_id)
);
CREATE TABLE executor_session (
    session_id TEXT NOT NULL REFERENCES session(id) ON DELETE CASCADE,
    executor TEXT NOT NULL,
    account TEXT NOT NULL,
    native_id TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (session_id, executor, account)
);
CREATE TABLE execution_attempt (
    id TEXT PRIMARY KEY,
    run_id TEXT NOT NULL REFERENCES run(id) ON DELETE CASCADE,
    generation INTEGER NOT NULL,
    executor TEXT NOT NULL,
    provider TEXT NOT NULL,
    account TEXT NOT NULL,
    model TEXT,
    state TEXT NOT NULL,
    reason TEXT,
    started_at TEXT NOT NULL,
    ended_at TEXT,
    UNIQUE (run_id, generation)
);
CREATE UNIQUE INDEX one_attempt_writer ON execution_attempt(run_id) WHERE state IN ('PREPARING','CHECKPOINT','RESUMING','RUNNING','TRANSFERRING');
CREATE TABLE task_checkpoint (
    id TEXT PRIMARY KEY,
    run_id TEXT NOT NULL REFERENCES run(id) ON DELETE CASCADE,
    generation INTEGER NOT NULL,
    version INTEGER NOT NULL,
    payload TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE TABLE routing_decision (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id TEXT NOT NULL REFERENCES run(id) ON DELETE CASCADE,
    generation INTEGER NOT NULL,
    executor TEXT NOT NULL,
    decision TEXT NOT NULL,
    reason TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE TABLE quota_measurement (
    executor TEXT NOT NULL,
    account TEXT NOT NULL,
    bucket TEXT NOT NULL,
    window TEXT NOT NULL,
    used_percent REAL CHECK (used_percent IS NULL OR (used_percent >= 0 AND used_percent <= 100)),
    duration_minutes INTEGER,
    resets_at TEXT,
    source TEXT NOT NULL,
    classification TEXT NOT NULL CHECK (classification IN ('CONFIRMED','ESTIMATED','MANUAL','UNAVAILABLE','STALE')),
    collected_at TEXT NOT NULL,
    PRIMARY KEY (executor, account, bucket, window)
);
CREATE TABLE usage_entry (
    attempt_id TEXT NOT NULL REFERENCES execution_attempt(id) ON DELETE CASCADE,
    event_id TEXT NOT NULL,
    input_tokens INTEGER,
    output_tokens INTEGER,
    cache_read_tokens INTEGER,
    cache_creation_tokens INTEGER,
    estimated_micros INTEGER,
    reconciled_micros INTEGER,
    currency TEXT NOT NULL DEFAULT 'USD',
    source TEXT NOT NULL,
    classification TEXT NOT NULL,
    duration_ms INTEGER,
    collected_at TEXT NOT NULL,
    PRIMARY KEY (attempt_id, event_id)
);
CREATE TABLE local_budget (
    id TEXT PRIMARY KEY,
    scope TEXT NOT NULL CHECK (scope IN ('GLOBAL','PROJECT','ACCOUNT','TASK')),
    scope_id TEXT NOT NULL,
    starts_at TEXT NOT NULL,
    ends_at TEXT NOT NULL,
    timezone TEXT NOT NULL,
    token_limit INTEGER,
    money_limit_micros INTEGER,
    currency TEXT NOT NULL DEFAULT 'USD',
    hard INTEGER NOT NULL DEFAULT 1,
    unknown_cost TEXT NOT NULL CHECK (unknown_cost IN ('BLOCK','RESERVE')),
    created_at TEXT NOT NULL
);
CREATE TABLE budget_reservation (
    budget_id TEXT NOT NULL REFERENCES local_budget(id) ON DELETE CASCADE,
    attempt_id TEXT NOT NULL REFERENCES execution_attempt(id) ON DELETE CASCADE,
    tokens INTEGER NOT NULL,
    money_micros INTEGER NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('RESERVED','RECONCILED','UNCERTAIN')),
    PRIMARY KEY (budget_id, attempt_id)
);
CREATE TABLE project_memory (
    id TEXT NOT NULL,
    version INTEGER NOT NULL,
    project_id TEXT NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    profile TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('FACT','DECISION','SUGGESTION')),
    content TEXT NOT NULL,
    source TEXT NOT NULL,
    approved INTEGER NOT NULL DEFAULT 0,
    valid_until TEXT,
    removed INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    PRIMARY KEY (id, version)
);
