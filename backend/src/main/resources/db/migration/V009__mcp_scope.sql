-- Uma desativação não pode restaurar implicitamente todos os servidores nativos do executor.
CREATE TABLE mcp_managed_scope (
    scope TEXT NOT NULL,
    scope_id TEXT NOT NULL,
    PRIMARY KEY(scope,scope_id)
);
INSERT INTO mcp_managed_scope SELECT DISTINCT b.scope,b.scope_id FROM context_binding b JOIN context_asset a ON a.id=b.asset_id WHERE a.kind='MCP';
