-- Histórico append-only: cada medição permanece com fonte, classificação e instante; nunca é somada entre janelas.
CREATE TABLE quota_measurement_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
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
    UNIQUE (executor, account, bucket, window, collected_at)
);
INSERT INTO quota_measurement_history(executor,account,bucket,window,used_percent,duration_minutes,resets_at,source,classification,collected_at) SELECT executor,account,bucket,window,used_percent,duration_minutes,resets_at,source,classification,collected_at FROM quota_measurement;
-- Alertas independentes da troca; um por nível e ciclo da janela.
CREATE TABLE quota_alert (
    id TEXT PRIMARY KEY,
    executor TEXT NOT NULL,
    account TEXT NOT NULL,
    bucket TEXT NOT NULL,
    window TEXT NOT NULL,
    level TEXT NOT NULL CHECK (level IN ('ALERT','SWITCH','HARD','FORECAST')),
    used_percent REAL,
    threshold REAL NOT NULL,
    classification TEXT NOT NULL,
    cycle TEXT NOT NULL,
    message TEXT NOT NULL,
    created_at TEXT NOT NULL,
    acknowledged_at TEXT,
    UNIQUE (executor, account, bucket, window, level, cycle)
);
-- Espera recuperável: a tarefa pausada aguarda renovação ou intervenção sem perder checkpoint nem etapa do workflow.
CREATE TABLE task_wait (
    id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('FEATURE','SESSION')),
    project_id TEXT NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    run_id TEXT REFERENCES run(id) ON DELETE SET NULL,
    checkpoint_id TEXT,
    reason TEXT NOT NULL,
    resume_after TEXT,
    auto_resume INTEGER NOT NULL DEFAULT 0,
    state TEXT NOT NULL CHECK (state IN ('WAITING','READY','RESUMED','CANCELLED')),
    note TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE UNIQUE INDEX one_open_task_wait ON task_wait(task_id) WHERE state IN ('WAITING','READY');
-- Liberação manual e auditada de uma pasta cujo escritor anterior não teve encerramento confirmado.
CREATE TABLE writer_release (
    id TEXT PRIMARY KEY,
    cwd TEXT NOT NULL,
    run_ids TEXT NOT NULL,
    note TEXT NOT NULL,
    released_at TEXT NOT NULL
);
