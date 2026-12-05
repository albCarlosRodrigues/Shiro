-- Apagar conversas não deve devolver ao orçamento despesas ou reservas já comprometidas.
CREATE TABLE budget_archived_charge (
    budget_id TEXT NOT NULL REFERENCES local_budget(id) ON DELETE CASCADE,
    attempt_ref TEXT NOT NULL,
    tokens INTEGER NOT NULL,
    money_micros INTEGER NOT NULL,
    state TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY(budget_id,attempt_ref)
);
-- Uma linha mantém o corpo do trigger inteiro na mesma unidade do parser de migrações.
CREATE TRIGGER archive_attempt_budget BEFORE DELETE ON execution_attempt BEGIN INSERT OR IGNORE INTO budget_archived_charge SELECT r.budget_id,OLD.id,CASE WHEN r.state='RECONCILED' THEN coalesce((SELECT sum(coalesce(u.input_tokens,0)+coalesce(u.output_tokens,0)+CASE WHEN u.source='claude-code' THEN coalesce(u.cache_read_tokens,0)+coalesce(u.cache_creation_tokens,0) ELSE 0 END) FROM usage_entry u WHERE u.attempt_id=OLD.id),0) ELSE max(r.tokens,coalesce((SELECT sum(coalesce(u.input_tokens,0)+coalesce(u.output_tokens,0)+CASE WHEN u.source='claude-code' THEN coalesce(u.cache_read_tokens,0)+coalesce(u.cache_creation_tokens,0) ELSE 0 END) FROM usage_entry u WHERE u.attempt_id=OLD.id),0)) END,CASE WHEN r.state='RECONCILED' THEN coalesce((SELECT sum(coalesce(u.reconciled_micros,u.estimated_micros,0)) FROM usage_entry u WHERE u.attempt_id=OLD.id),0) ELSE max(r.money_micros,coalesce((SELECT sum(coalesce(u.reconciled_micros,u.estimated_micros,0)) FROM usage_entry u WHERE u.attempt_id=OLD.id),0)) END,r.state,coalesce(OLD.ended_at,OLD.started_at) FROM budget_reservation r WHERE r.attempt_id=OLD.id; END;
