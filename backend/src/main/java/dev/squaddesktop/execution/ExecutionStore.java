package dev.squaddesktop.execution;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.persistence.Row;
import dev.squaddesktop.persistence.Tx;
import dev.squaddesktop.shared.ApiException;
import dev.squaddesktop.shared.Ids;
import dev.squaddesktop.shared.JsonCodec;
import dev.squaddesktop.shared.JsonValues;

/** Estado durável; cada mutação de admissão ou posse passa pela transação serializada do SQLite. */
public final class ExecutionStore {
    private final Database db;
    private final JsonCodec json;
    private final Clock clock;
    public ExecutionStore(Database db, JsonCodec json, Clock clock) { this.db = db; this.json = json; this.clock = clock; }
    public String now() { return clock.instant().toString(); }
    public Database database() { return db; }

    public ExecutionPolicy policy(String scope, String id) {
        String value = db.read(tx -> tx.scalarString("SELECT policy FROM execution_policy WHERE scope=? AND scope_id=?", scope, id));
        return value == null ? "GLOBAL".equals(scope) ? ExecutionPolicy.defaults() : policy("GLOBAL","*") : decodePolicy(value);
    }
    public ExecutionPolicy resolve(String runId) {
        return db.read(tx -> {
            var row = tx.queryOne("SELECT r.project_id,r.agent_id,coalesce(s.feature_id,r.session_id) AS task_id FROM run r JOIN session s ON s.id=r.session_id WHERE r.id=?", r ->
                    List.of(r.str("project_id"), r.str("agent_id"), r.str("task_id")), runId).orElseThrow();
            for (var key : List.of(List.of("TASK", row.get(2)), List.of("AGENT", row.get(1)), List.of("PROJECT", row.get(0)), List.of("GLOBAL", "*"))) {
                String value = tx.scalarString("SELECT policy FROM execution_policy WHERE scope=? AND scope_id=?", key.get(0), key.get(1));
                if (value != null) return decodePolicy(value);
            }
            return ExecutionPolicy.defaults();
        });
    }
    public void savePolicy(String scope, String id, ExecutionPolicy policy) {
        if (!List.of("GLOBAL", "PROJECT", "AGENT", "TASK").contains(scope) || id == null || id.length() > 100
                || (scope.equals("GLOBAL") && !id.equals("*"))) throw ApiException.invalid("invalid_scope", "Escopo inválido.");
        db.writeVoid(tx -> tx.update("INSERT INTO execution_policy VALUES(?,?,?,?) ON CONFLICT(scope,scope_id) DO UPDATE SET policy=excluded.policy,updated_at=excluded.updated_at",
                scope, id, json.write(policy), now()));
    }
    private ExecutionPolicy decodePolicy(String value) {
        Object p = json.parse(value);
        return new ExecutionPolicy(ExecutionPolicy.Mode.valueOf(JsonValues.str(p, "mode")), target(JsonValues.at(p,"preferred")),
                JsonValues.list(p,"reserves").stream().map(this::target).toList(), JsonValues.doubleValue(p,"switchPercent"),
                JsonValues.intValue(p,"maxMeasurementAgeSeconds"), JsonValues.longValue(p,"reserveTokens"),
                JsonValues.longValue(p,"reserveMicros"), JsonValues.intValue(p,"cooldownSeconds"), limits(JsonValues.at(p,"limits")));
    }
    private ExecutionPolicy.Limits limits(Object p) {
        if (!(p instanceof Map<?,?>)) return ExecutionPolicy.Limits.defaults();
        String after = JsonValues.str(p,"afterRenewal");
        return new ExecutionPolicy.Limits(JsonValues.doubleValue(p,"alertPercent"), JsonValues.doubleValue(p,"checkpointMarginPercent"),
                JsonValues.doubleValue(p,"hardPercent"), JsonValues.doubleValue(p,"hysteresisPercent"), (Boolean)((Map<?,?>)p).get("forecast"),
                JsonValues.intValue(p,"rateLimitRetries"), JsonValues.intValue(p,"rateLimitBackoffSeconds"), (Boolean)((Map<?,?>)p).get("waitForRenewal"),
                (Boolean)((Map<?,?>)p).get("autoResume"), JsonValues.intValue(p,"maxWaitMinutes"), after == null ? null : ExecutionPolicy.AfterRenewal.valueOf(after));
    }
    private ExecutionPolicy.Target target(Object p) {
        return new ExecutionPolicy.Target(JsonValues.str(p,"executor"), JsonValues.str(p,"account"), JsonValues.str(p,"model"),
                JsonValues.bool(p,"enabled"), JsonValues.bool(p,"shareProjectContext"), JsonValues.intValue(p,"contextTokens"), JsonValues.str(p,"qualityProfile"),JsonValues.strOr(p,"default","memoryProfile"));
    }
    public void decision(String run, int generation, String executor, String decision, String reason) {
        db.writeVoid(tx -> tx.update("INSERT INTO routing_decision(run_id,generation,executor,decision,reason,created_at) VALUES(?,?,?,?,?,?)",
                run, generation, executor, decision, reason, now()));
    }
    public String createAttempt(String run, int generation, ExecutionPolicy.Target target, String provider) {
        String id = Ids.newId();
        db.writeVoid(tx -> tx.update("INSERT INTO execution_attempt VALUES(?,?,?,?,?,?,?,?,?,?,?)", id, run, generation,
                target.executor(), provider, target.account(), target.model(), "PREPARING", null, now(), null));
        return id;
    }
    public boolean owns(String id) {
        return db.read(tx -> tx.scalarLong("SELECT count(*) FROM execution_attempt WHERE id=? AND ended_at IS NULL AND state IN ('PREPARING','CHECKPOINT','RESUMING','RUNNING')", id)) == 1;
    }
    public void state(String id, String state, String reason, boolean ended) {
        db.writeVoid(tx -> {
            if(tx.update("UPDATE execution_attempt SET state=?,reason=?,ended_at=? WHERE id=? AND ended_at IS NULL", state, reason, ended ? now() : null, id)==1) {
                tx.update("INSERT INTO routing_decision(run_id,generation,executor,decision,reason,created_at) SELECT run_id,generation,executor,?,?,? FROM execution_attempt WHERE id=?",state,reason==null?state:reason,now(),id);
            }
        });
    }
    public String nativeSession(String session, ExecutionPolicy.Target target) {
        return db.read(tx -> tx.scalarString("SELECT native_id FROM executor_session WHERE session_id=? AND executor=? AND account=?", session, target.executor(), target.account()));
    }
    public void nativeSession(String session, ExecutionPolicy.Target target, String nativeId) {
        db.writeVoid(tx -> tx.update("INSERT INTO executor_session VALUES(?,?,?,?,?) ON CONFLICT(session_id,executor,account) DO UPDATE SET native_id=excluded.native_id,updated_at=excluded.updated_at",
                session, target.executor(), target.account(), nativeId, now()));
    }
    // Só a última tentativa da sessão pode servir de base. Uma troca ou falha invalida a continuidade.
    Map<String,Object> previousContext(String session, String attempt, ExecutionPolicy.Target target, String nativeId, String workspace) {
        if (nativeId == null || nativeId.isBlank()) return null;
        String manifest = db.read(tx -> tx.scalarString("""
                WITH previous AS (
                    SELECT a.* FROM execution_attempt a JOIN run r ON r.id=a.run_id
                    WHERE r.session_id=? AND a.id<>? ORDER BY a.rowid DESC LIMIT 1
                )
                SELECT json_extract(c.payload,'$.context') FROM previous a
                JOIN task_checkpoint c ON c.run_id=a.run_id AND c.generation=a.generation
                WHERE a.state='COMPLETED' AND a.executor=? AND a.account=?
                  AND json_extract(c.payload,'$.nativeId')=? AND json_extract(c.payload,'$.workspace')=?
                  AND json_extract(c.payload,'$.memoryProfile')=?
                """, session, attempt, target.executor(), target.account(), nativeId, workspace, target.memoryProfile()));
        return manifest == null ? null : JsonValues.map(json.parse(manifest));
    }

    void confirmContext(String checkpoint, String nativeId) {
        db.writeVoid(tx -> tx.update("UPDATE task_checkpoint SET payload=json_set(payload,'$.nativeId',?) WHERE id=?",
                nativeId, checkpoint));
    }

    public String checkpoint(String run, int generation, Object payload) {
        String id = Ids.newId();
        db.writeVoid(tx -> tx.update("INSERT INTO task_checkpoint VALUES(?,?,?,?,?,?)", id, run, generation, 1, json.write(payload), now()));
        return id;
    }
    public void measure(String executor, String account, String bucket, String window, Double percent, Integer duration,
            String reset, String source, String classification, String collected) {
        if (!List.of("CONFIRMED","ESTIMATED","MANUAL","UNAVAILABLE","STALE").contains(classification)
                || bucket == null || bucket.isBlank() || bucket.length()>100 || window == null || window.isBlank() || window.length()>100 || source == null || collected == null
                || (percent != null && (!Double.isFinite(percent) || percent < 0 || percent > 100)))
            throw ApiException.invalid("invalid_measurement", "Medição inválida.");
        Instant.parse(collected);
        if (reset != null) Instant.parse(reset);
        db.writeVoid(tx -> tx.update("INSERT INTO quota_measurement VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(executor,account,bucket,window) DO UPDATE SET used_percent=excluded.used_percent,duration_minutes=excluded.duration_minutes,resets_at=excluded.resets_at,source=excluded.source,classification=excluded.classification,collected_at=excluded.collected_at WHERE julianday(excluded.collected_at) >= julianday(quota_measurement.collected_at)",
                executor, account, bucket, window, percent, duration, reset, source, classification, collected));
        db.writeVoid(tx -> tx.update("INSERT OR IGNORE INTO quota_measurement_history(executor,account,bucket,window,used_percent,duration_minutes,resets_at,source,classification,collected_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                executor, account, bucket, window, percent, duration, reset, source, classification, collected));
    }
    public Clock clock() { return clock; }
    /** Mantido por compatibilidade: delega à avaliação por janela de {@link QuotaGovernor}. */
    public String quotaBlock(ExecutionPolicy.Target target, ExecutionPolicy policy) {
        var assessment = new QuotaGovernor(this).assess(target, policy);
        return assessment.blocked() ? assessment.reason() : null;
    }
    public List<Map<String,Object>> quotas(String executor, String account) {
        return db.read(tx -> tx.query("SELECT * FROM quota_measurement WHERE executor=? AND account=?", r -> map(r,
                "executor","account","bucket","window","used_percent","duration_minutes","resets_at","source","classification","collected_at"), executor, account));
    }
    public List<Map<String,Object>> attempts(String run) { return db.read(tx -> tx.query("SELECT * FROM execution_attempt WHERE run_id=? ORDER BY generation", r -> map(r,
            "id","run_id","generation","executor","provider","account","model","state","reason","started_at","ended_at"), run)); }
    public List<Map<String,Object>> checkpoints(String run) { return db.read(tx -> tx.query("SELECT * FROM task_checkpoint WHERE run_id=? ORDER BY created_at", r -> {
        var m=map(r,"id","run_id","generation","version","created_at"); m.put("payload",json.parse(r.str("payload"))); return m;
    }, run)); }
    public List<Map<String,Object>> decisions(String run) { return db.read(tx -> tx.query("SELECT * FROM routing_decision WHERE run_id=? ORDER BY id", r -> map(r,"generation","executor","decision","reason","created_at"), run)); }
    public List<Map<String,Object>> activity(String project) {
        return db.read(tx->tx.query("SELECT a.*,r.project_id,r.agent_id,r.session_id,(SELECT id FROM task_checkpoint c WHERE c.run_id=a.run_id AND c.generation=a.generation ORDER BY created_at DESC LIMIT 1) AS checkpoint_id,(SELECT count(*) FROM usage_entry u WHERE u.attempt_id=a.id) AS measurements FROM execution_attempt a JOIN run r ON r.id=a.run_id WHERE (? IS NULL OR r.project_id=?) ORDER BY a.started_at DESC LIMIT 200",
                r->map(r,"id","run_id","project_id","agent_id","session_id","generation","executor","account","model","state","reason","started_at","ended_at","checkpoint_id","measurements"),project,project));
    }
    public String unavailable(String run,String executor,int cooldownSeconds) {
        if(cooldownSeconds==0) return null;
        return db.read(tx->tx.scalarString("SELECT d.reason FROM routing_decision d JOIN run r ON r.id=d.run_id JOIN session s ON s.id=r.session_id WHERE d.executor=? AND d.decision='UNAVAILABLE' AND coalesce(s.feature_id,s.id)=(SELECT coalesce(s2.feature_id,s2.id) FROM run r2 JOIN session s2 ON s2.id=r2.session_id WHERE r2.id=?) AND julianday(d.created_at)>julianday(?)-?/86400.0 ORDER BY d.id DESC LIMIT 1",executor,run,now(),cooldownSeconds));
    }
    public void reconcile() {
        db.writeVoid(tx -> {
            tx.update("UPDATE execution_attempt SET state='PAUSED',reason='Reinício: confira processos e efeitos externos antes de retomar.',ended_at=? WHERE ended_at IS NULL", now());
            tx.update("UPDATE budget_reservation SET state='UNCERTAIN' WHERE state='RESERVED'");
            tx.update("UPDATE terminal_session SET state='INTERRUPTED',updated_at=? WHERE state IN ('OPEN','STARTING')",now());
            tx.update("UPDATE agent_message SET state='BLOCKED',response='Aplicativo reiniciado; confira o estado antes de continuar.',updated_at=? WHERE state IN ('PENDING','RUNNING')",now());
        });
    }
    public static Map<String,Object> map(Row row, String... keys) throws java.sql.SQLException {
        var m = new LinkedHashMap<String,Object>();
        for (String key:keys) m.put(key,row.object(key));
        return m;
    }
}
