CREATE TABLE feature_workflow (
    feature_id TEXT PRIMARY KEY REFERENCES feature(id) ON DELETE CASCADE,
    reviewer_id TEXT NOT NULL REFERENCES agent(id),
    max_iterations INTEGER NOT NULL CHECK (max_iterations BETWEEN 1 AND 20),
    iteration INTEGER NOT NULL DEFAULT 0,
    commands TEXT NOT NULL,
    authorized INTEGER NOT NULL DEFAULT 1,
    stage TEXT NOT NULL DEFAULT 'IMPLEMENT',
    reviewed_tree TEXT,
    verified_tree TEXT,
    note TEXT,
    updated_at TEXT NOT NULL
);
CREATE TABLE workflow_evidence (
    id TEXT PRIMARY KEY,
    feature_id TEXT NOT NULL REFERENCES feature(id) ON DELETE CASCADE,
    run_id TEXT REFERENCES run(id) ON DELETE SET NULL,
    kind TEXT NOT NULL,
    actor TEXT NOT NULL,
    code_version TEXT,
    payload TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE TABLE agent_message (
    id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    task_id TEXT REFERENCES feature(id) ON DELETE CASCADE,
    sender_id TEXT NOT NULL REFERENCES agent(id),
    recipient_id TEXT NOT NULL REFERENCES agent(id),
    correlation_id TEXT NOT NULL,
    intent TEXT NOT NULL,
    content TEXT NOT NULL,
    response TEXT,
    state TEXT NOT NULL,
    run_id TEXT REFERENCES run(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE context_asset (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('CONVENTION','SKILL','MCP')),
    content TEXT NOT NULL,
    executors TEXT NOT NULL,
    origin TEXT NOT NULL,
    version TEXT NOT NULL,
    validated INTEGER NOT NULL DEFAULT 0,
    package_id TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE context_binding (
    asset_id TEXT NOT NULL REFERENCES context_asset(id) ON DELETE CASCADE,
    scope TEXT NOT NULL,
    scope_id TEXT NOT NULL,
    stage TEXT NOT NULL DEFAULT '*',
    PRIMARY KEY(asset_id,scope,scope_id,stage)
);
CREATE TABLE imported_package (
    id TEXT PRIMARY KEY,
    manifest TEXT NOT NULL,
    before_state TEXT NOT NULL,
    created_at TEXT NOT NULL,
    undone_at TEXT
);
