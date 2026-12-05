CREATE TABLE terminal_session (
    id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    cwd TEXT NOT NULL,
    state TEXT NOT NULL,
    output TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
-- Histórico legado é contabilizado uma única vez, sem inventar categorias ausentes nem atribuir uso externo.
INSERT INTO execution_attempt(id,run_id,generation,executor,provider,account,model,state,reason,started_at,ended_at)
SELECT 'legacy-' || id,id,0,'claude-code','anthropic','local',model,status,'Histórico anterior à coordenação portátil',coalesce(started_at,queued_at),coalesce(finished_at,queued_at) FROM run WHERE demo=0;
INSERT INTO usage_entry(attempt_id,event_id,input_tokens,output_tokens,cache_read_tokens,cache_creation_tokens,estimated_micros,currency,source,classification,duration_ms,collected_at)
SELECT 'legacy-' || id,'total',input_tokens,output_tokens,cache_read_tokens,cache_creation_tokens,CASE WHEN cost_usd IS NULL THEN NULL ELSE cast(round(cost_usd*1000000) AS INTEGER) END,'USD','claude-code','CONFIRMED',duration_ms,coalesce(finished_at,queued_at) FROM run WHERE demo=0 AND (input_tokens IS NOT NULL OR output_tokens IS NOT NULL OR cost_usd IS NOT NULL);
