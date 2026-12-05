CREATE TABLE model_price (
    id TEXT PRIMARY KEY,
    executor TEXT NOT NULL,
    model TEXT NOT NULL,
    modality TEXT NOT NULL,
    currency TEXT NOT NULL,
    valid_from TEXT NOT NULL,
    valid_until TEXT,
    input_per_million TEXT NOT NULL,
    output_per_million TEXT NOT NULL,
    cached_per_million TEXT,
    source TEXT NOT NULL,
    created_at TEXT NOT NULL
);
ALTER TABLE usage_entry ADD COLUMN price_id TEXT REFERENCES model_price(id);
ALTER TABLE usage_entry ADD COLUMN cost_classification TEXT NOT NULL DEFAULT 'ESTIMATED';
ALTER TABLE usage_entry ADD COLUMN billing_type TEXT NOT NULL DEFAULT 'EQUIVALENT';
ALTER TABLE usage_entry ADD COLUMN reconciliation_source TEXT;
