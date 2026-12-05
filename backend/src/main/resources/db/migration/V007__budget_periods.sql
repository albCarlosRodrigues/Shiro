CREATE TABLE budget_schedule (
    id TEXT PRIMARY KEY,
    scope TEXT NOT NULL,
    scope_id TEXT NOT NULL,
    period TEXT NOT NULL CHECK (period IN ('DAY','WEEK','MONTH')),
    timezone TEXT NOT NULL,
    token_limit INTEGER,
    money_limit_micros INTEGER,
    currency TEXT NOT NULL,
    hard INTEGER NOT NULL,
    unknown_cost TEXT NOT NULL,
    created_at TEXT NOT NULL
);
ALTER TABLE local_budget ADD COLUMN schedule_id TEXT REFERENCES budget_schedule(id) ON DELETE CASCADE;
