package dev.squaddesktop.execution;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.shared.ApiException;
import dev.squaddesktop.shared.Ids;

/**
 * Esperas recuperáveis criadas quando nenhum destino elegível existe antes de qualquer envio. A retomada automática
 * só acontece com política explícita, prazo conhecido e sem pausa ou cancelamento do usuário; ela reabre a mesma
 * tarefa na etapa preservada do workflow, sem reiniciar o trabalho.
 */
public final class TaskWaits implements AutoCloseable {
    /** Retoma a tarefa; devolve null quando retomou ou o motivo da recusa. */
    public interface Resumer { String resume(String kind, String taskId, String note); }

    private final Database db;
    private final Clock clock;
    private volatile Resumer resumer;
    private ScheduledExecutorService ticker;

    public TaskWaits(Database db, Clock clock) { this.db = db; this.clock = clock; }
    public void setResumer(Resumer resumer) { this.resumer = resumer; }
    private String now() { return clock.instant().toString(); }

    /** Registra (ou atualiza) a espera aberta da tarefa do run. */
    public String register(String runId, String reason, Instant resumeAfter, ExecutionPolicy policy) {
        return db.write(tx -> {
            var row = tx.queryOne("SELECT r.project_id,s.feature_id,s.id AS session_id FROM run r JOIN session s ON s.id=r.session_id WHERE r.id=?",
                    r -> new String[]{ r.str("project_id"), r.str("feature_id"), r.str("session_id") }, runId).orElseThrow();
            String kind = row[1] != null ? "FEATURE" : "SESSION";
            String task = row[1] != null ? row[1] : row[2];
            String checkpoint = tx.scalarString("SELECT id FROM task_checkpoint WHERE run_id=? ORDER BY created_at DESC LIMIT 1", runId);
            boolean auto = policy.limits().autoResume() && resumeAfter != null && "FEATURE".equals(kind)
                    && !resumeAfter.isAfter(clock.instant().plus(Duration.ofMinutes(policy.limits().maxWaitMinutes())));
            String note = resumeAfter == null ? "Renovação não informada pela fonte: retome manualmente após conferir a cota."
                    : auto ? "Retomada automática após a renovação informada."
                    : policy.limits().autoResume() && "FEATURE".equals(kind) ? "Renovação além do tempo máximo de espera: retome manualmente." : "Retomada manual.";
            String existing = tx.scalarString("SELECT id FROM task_wait WHERE task_id=? AND state IN ('WAITING','READY')", task);
            String at = resumeAfter == null ? null : resumeAfter.toString();
            if (existing != null) {
                tx.update("UPDATE task_wait SET run_id=?,checkpoint_id=coalesce(?,checkpoint_id),reason=?,resume_after=?,auto_resume=?,state='WAITING',note=?,updated_at=? WHERE id=?",
                        runId, checkpoint, reason, at, auto, note, now(), existing);
                return existing;
            }
            String id = Ids.newId();
            tx.update("INSERT INTO task_wait VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", id, task, kind, row[0], runId, checkpoint, reason, at, auto, "WAITING", note, now(), now());
            return id;
        });
    }

    public List<Map<String,Object>> list(String project, boolean open) {
        return db.read(tx -> tx.query("SELECT w.*,f.code AS feature_code,f.title AS feature_title FROM task_wait w LEFT JOIN feature f ON f.id=w.task_id WHERE (? IS NULL OR w.project_id=?) AND (?=0 OR w.state IN ('WAITING','READY')) ORDER BY w.updated_at DESC LIMIT 200",
                r -> ExecutionStore.map(r, "id","task_id","kind","project_id","run_id","checkpoint_id","reason","resume_after","auto_resume","state","note","created_at","updated_at","feature_code","feature_title"),
                project, project, open ? 1 : 0));
    }

    private Map<String,Object> get(String id) {
        return db.read(tx -> tx.queryOne("SELECT * FROM task_wait WHERE id=?", r -> ExecutionStore.map(r, "id","task_id","kind","state","checkpoint_id","resume_after"), id))
                .orElseThrow(() -> ApiException.notFound("Espera", id));
    }

    /** Retomada pedida pelo usuário. */
    public Map<String,Object> resume(String id) {
        var w = get(id);
        if (!List.of("WAITING","READY").contains(w.get("state"))) throw ApiException.conflict("wait_closed", "Esta espera já foi encerrada.");
        if (!"FEATURE".equals(w.get("kind"))) {
            close(id, "RESUMED", "Conversa liberada: envie a próxima mensagem para continuar com o estado preservado.");
            return Map.of("resumed", false, "message", "Envie a próxima mensagem na conversa; o estado e o checkpoint foram preservados.");
        }
        Resumer r = resumer;
        if (r == null) throw ApiException.unavailable("resume_unavailable", "Retomada indisponível neste momento.");
        // Fecha antes de reabrir: uma nova pausa da mesma tarefa precisa poder registrar outra espera.
        close(id, "RESUMED", "Retomada solicitada por você.");
        String refused = r.resume("FEATURE", (String) w.get("task_id"), "Retomada após espera (checkpoint " + w.get("checkpoint_id") + ")");
        if (refused != null) {
            close(id, "CANCELLED", refused);
            throw ApiException.conflict("resume_refused", refused);
        }
        return Map.of("resumed", true);
    }

    public void cancel(String id) {
        var w = get(id);
        if (!List.of("WAITING","READY").contains(w.get("state"))) throw ApiException.conflict("wait_closed", "Esta espera já foi encerrada.");
        close(id, "CANCELLED", "Cancelada por você.");
    }

    private void close(String id, String state, String note) {
        db.writeVoid(tx -> tx.update("UPDATE task_wait SET state=?,note=?,updated_at=? WHERE id=? AND state IN ('WAITING','READY')", state, note, now(), id));
    }

    /** Processa esperas vencidas. Devolve quantas foram retomadas automaticamente. */
    public int tick() {
        var due = db.read(tx -> tx.query("SELECT id,task_id,kind,auto_resume,checkpoint_id FROM task_wait WHERE state='WAITING' AND resume_after IS NOT NULL AND julianday(resume_after)<=julianday(?)",
                r -> ExecutionStore.map(r, "id","task_id","kind","auto_resume","checkpoint_id"), now()));
        int resumed = 0;
        for (var w : due) {
            String id = (String) w.get("id");
            boolean auto = ((Number) w.get("auto_resume")).intValue() == 1;
            Resumer r = resumer;
            if (!auto || r == null || !"FEATURE".equals(w.get("kind"))) {
                db.writeVoid(tx -> tx.update("UPDATE task_wait SET state='READY',note=?,updated_at=? WHERE id=? AND state='WAITING'",
                        "Prazo de renovação atingido. Confira a cota e retome quando quiser.", now(), id));
                continue;
            }
            close(id, "RESUMED", "Retomada automática após a renovação informada.");
            String refused = r.resume("FEATURE", (String) w.get("task_id"), "Retomada após espera (checkpoint " + w.get("checkpoint_id") + ")");
            if (refused != null) {
                db.writeVoid(tx -> tx.update("UPDATE task_wait SET state='READY',note=?,updated_at=? WHERE id=?", "Retomada automática não realizada: " + refused, now(), id));
            } else resumed++;
        }
        return resumed;
    }

    public synchronized void start(Duration every) {
        if (ticker != null) return;
        ticker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("task-wait").factory());
        ticker.scheduleWithFixedDelay(() -> { try { tick(); } catch (RuntimeException ignored) { } }, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override public synchronized void close() { if (ticker != null) ticker.shutdownNow(); }

    /* ---------- escritores sem encerramento confirmado ---------- */

    public List<Map<String,Object>> blockedWriters() {
        return db.read(tx -> tx.query("SELECT cwd,group_concat(id) AS run_ids,max(finished_at) AS last_at,count(*) AS runs FROM run WHERE failure_code='writer_unconfirmed' GROUP BY lower(cwd) ORDER BY last_at DESC",
                r -> ExecutionStore.map(r, "cwd","run_ids","last_at","runs")));
    }

    /**
     * Libera a pasta somente com confirmação explícita, nota de inspeção e nenhuma execução ou terminal ativo do Shiro
     * nela. O histórico das execuções é mantido; apenas o bloqueio deixa de valer, com registro auditável.
     */
    public Map<String,Object> releaseWriter(String cwd, boolean confirmed, String note) {
        if (!confirmed || note == null || note.isBlank() || note.length() > 2000 || cwd == null || cwd.isBlank())
            throw ApiException.invalid("release_unconfirmed", "Confirme que inspecionou os processos e descreva o que verificou.");
        return db.write(tx -> {
            if (tx.scalarLong("SELECT count(*) FROM run WHERE lower(cwd)=lower(?) AND status IN ('STARTING','RUNNING','CANCELLING')", cwd) > 0
                    || tx.scalarLong("SELECT count(*) FROM terminal_session t WHERE lower(t.cwd)=lower(?) AND t.state IN ('OPEN','STARTING')", cwd) > 0)
                throw ApiException.conflict("writer_active", "Há uma execução ou terminal do Shiro ativo nesta pasta.");
            var ids = tx.query("SELECT id FROM run WHERE failure_code='writer_unconfirmed' AND lower(cwd)=lower(?)", r -> r.str("id"), cwd);
            if (ids.isEmpty()) throw ApiException.conflict("writer_not_blocked", "Esta pasta não está bloqueada.");
            tx.update("UPDATE run SET failure_code='writer_released' WHERE failure_code='writer_unconfirmed' AND lower(cwd)=lower(?)", cwd);
            String id = Ids.newId();
            tx.update("INSERT INTO writer_release VALUES(?,?,?,?,?)", id, cwd, String.join(",", ids), note.strip(), now());
            return Map.<String,Object>of("id", id, "runs", ids.size());
        });
    }
}
