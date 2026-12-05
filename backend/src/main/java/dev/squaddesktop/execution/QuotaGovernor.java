package dev.squaddesktop.execution;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.shared.Ids;

/**
 * Avalia cada janela de cota separadamente. Somente medições CONFIRMED ou MANUAL, recentes e dentro do ciclo atual
 * podem bloquear; ausência não é zero nem uso ilimitado. Previsões são ESTIMATED e só bloqueiam quando a política pede.
 */
public final class QuotaGovernor {
    public enum Level { OK, ALERT, BLOCKED }
    public record Window(String bucket, String window, Double usedPercent, String classification, String source,
            String collectedAt, String resetsAt, String status) { }
    public record Assessment(String executor, String account, Level level, boolean hard, String reason, Instant resumeAfter,
            Double forecastPercent, String forecastClassification, int concurrentAttempts, List<Window> windows) {
        public boolean blocked() { return level == Level.BLOCKED; }
    }
    public record Alert(String id, String executor, String account, String bucket, String window, String level,
            Double usedPercent, double threshold, String classification, String message) { }

    private static final List<String> ACTIVE = List.of("PREPARING","CHECKPOINT","RESUMING","RUNNING","TRANSFERRING");
    private final ExecutionStore store;
    private final Database db;
    private final Clock clock;

    public QuotaGovernor(ExecutionStore store) { this.store = store; this.db = store.database(); this.clock = store.clock(); }

    private String status(Map<String,Object> m, ExecutionPolicy policy) {
        String classification = (String) m.get("classification");
        if (!List.of("CONFIRMED","MANUAL").contains(classification)) return classification;
        Instant collected = Instant.parse((String) m.get("collected_at"));
        if (collected.isAfter(clock.instant())) return "FUTURE";
        if (collected.plusSeconds(policy.maxMeasurementAgeSeconds()).isBefore(clock.instant())) return "STALE";
        String resets = (String) m.get("resets_at");
        if (resets != null && !Instant.parse(resets).isAfter(clock.instant())) return "RENEWED";
        if (m.get("used_percent") == null) return "UNAVAILABLE";
        return "VALID";
    }

    public Assessment assess(ExecutionPolicy.Target target, ExecutionPolicy policy) {
        var windows = new ArrayList<Window>();
        int concurrent = concurrent(target);
        String reason = null; boolean hard = false; Level level = Level.OK;
        Instant resumeAfter = null; boolean resumeUnknown = false;
        Double worstForecast = null;
        for (var m : store.quotas(target.executor(), target.account())) {
            String status = status(m, policy);
            Double used = m.get("used_percent") == null ? null : ((Number) m.get("used_percent")).doubleValue();
            windows.add(new Window((String) m.get("bucket"), (String) m.get("window"), used, (String) m.get("classification"),
                    (String) m.get("source"), (String) m.get("collected_at"), (String) m.get("resets_at"), status));
            if (!"VALID".equals(status)) continue;
            String label = m.get("bucket") + "/" + m.get("window") + " (" + fmt(used) + "%, " + m.get("classification") + ")";
            boolean blocks = false;
            if (used >= policy.limits().hardPercent()) {
                hard = true; blocks = true;
                reason = "Limite rígido atingido: " + label + ".";
            } else if (used >= policy.effectiveSwitchPercent()) {
                blocks = true;
                if (reason == null) reason = (policy.limits().checkpointMarginPercent() > 0 && used < policy.switchPercent()
                        ? "Margem de checkpoint atingida: " : "Limiar atingido: ") + label + ".";
            } else if (policy.limits().forecast()) {
                Double perAttempt = perAttemptIncrease(target, (String) m.get("bucket"), (String) m.get("window"));
                if (perAttempt != null) {
                    double projected = Math.min(100, used + (concurrent + 1) * perAttempt);
                    worstForecast = worstForecast == null ? projected : Math.max(worstForecast, projected);
                    if (projected >= policy.effectiveSwitchPercent()) {
                        blocks = true;
                        if (reason == null) reason = "Previsão estimada (não oficial) ultrapassa o limiar em " + m.get("bucket") + "/" + m.get("window")
                                + ": " + fmt(used) + "% medido + " + (concurrent + 1) + " chamada(s) ≈ " + fmt(projected) + "%.";
                    }
                }
            }
            if (!blocks && used >= policy.effectiveAlertPercent() && level == Level.OK) level = Level.ALERT;
            if (blocks) {
                level = Level.BLOCKED;
                String resets = (String) m.get("resets_at");
                if (resets == null) resumeUnknown = true;
                else if (resumeAfter == null || Instant.parse(resets).isAfter(resumeAfter)) resumeAfter = Instant.parse(resets);
            }
        }
        return new Assessment(target.executor(), target.account(), level, hard, reason, resumeUnknown ? null : resumeAfter,
                worstForecast, worstForecast == null ? "UNAVAILABLE" : "ESTIMATED", concurrent, List.copyOf(windows));
    }

    /** Histerese: volta ao preferido somente com medição válida abaixo de (troca − histerese) em todas as janelas conhecidas. */
    public boolean canReturnTo(ExecutionPolicy.Target preferred, ExecutionPolicy policy) {
        boolean any = false;
        double ceiling = policy.effectiveSwitchPercent() - policy.limits().hysteresisPercent();
        for (var m : store.quotas(preferred.executor(), preferred.account())) {
            String status = status(m, policy);
            if ("RENEWED".equals(status)) continue;
            if (!"VALID".equals(status)) return false;
            any = true;
            if (((Number) m.get("used_percent")).doubleValue() > ceiling) return false;
        }
        return any;
    }

    /** Registra alertas uma única vez por nível e ciclo; devolve somente os novos. */
    public List<Alert> recordAlerts(ExecutionPolicy.Target target, ExecutionPolicy policy) {
        var created = new ArrayList<Alert>();
        Assessment a = assess(target, policy);
        for (Window w : a.windows()) {
            if (!"VALID".equals(w.status())) continue;
            String cycle = w.resetsAt() != null ? w.resetsAt() : "dia:" + w.collectedAt().substring(0, 10);
            var levels = new ArrayList<Object[]>();
            if (w.usedPercent() >= policy.effectiveAlertPercent()) levels.add(new Object[]{"ALERT", policy.effectiveAlertPercent(), "Alerta de consumo"});
            if (w.usedPercent() >= policy.effectiveSwitchPercent()) levels.add(new Object[]{"SWITCH", policy.effectiveSwitchPercent(),
                    policy.mode() == ExecutionPolicy.Mode.AUTOMATIC ? "Limiar de troca" : "Limiar de pausa"});
            if (w.usedPercent() >= policy.limits().hardPercent()) levels.add(new Object[]{"HARD", policy.limits().hardPercent(), "Limite rígido"});
            for (Object[] l : levels) {
                String message = l[2] + ": " + target.executor() + " " + w.bucket() + "/" + w.window() + " em " + fmt(w.usedPercent()) + "% ("
                        + w.classification() + ", coletado " + w.collectedAt() + ").";
                String id = Ids.newId();
                int n = db.write(tx -> tx.update("INSERT OR IGNORE INTO quota_alert VALUES(?,?,?,?,?,?,?,?,?,?,?,?,NULL)", id, target.executor(), target.account(),
                        w.bucket(), w.window(), l[0], w.usedPercent(), l[1], w.classification(), cycle, message, clock.instant().toString()));
                if (n == 1) created.add(new Alert(id, target.executor(), target.account(), w.bucket(), w.window(), (String) l[0], w.usedPercent(), (Double) l[1], w.classification(), message));
            }
        }
        if (a.forecastPercent() != null && a.forecastPercent() >= policy.effectiveSwitchPercent()) {
            String id = Ids.newId(); String message = "Previsão estimada (não oficial): " + target.executor() + " pode chegar a " + fmt(a.forecastPercent()) + "% com as chamadas em andamento.";
            int n = db.write(tx -> tx.update("INSERT OR IGNORE INTO quota_alert VALUES(?,?,?,?,?,?,?,?,?,?,?,?,NULL)", id, target.executor(), target.account(),
                    "forecast", "next-step", "FORECAST", a.forecastPercent(), policy.effectiveSwitchPercent(), "ESTIMATED", "hora:" + clock.instant().toString().substring(0, 13), message, clock.instant().toString()));
            if (n == 1) created.add(new Alert(id, target.executor(), target.account(), "forecast", "next-step", "FORECAST", a.forecastPercent(), policy.effectiveSwitchPercent(), "ESTIMATED", message));
        }
        return created;
    }

    public List<Map<String,Object>> alerts(boolean includeAcknowledged) {
        return db.read(tx -> tx.query("SELECT * FROM quota_alert WHERE (?=1 OR acknowledged_at IS NULL) ORDER BY created_at DESC LIMIT 200",
                r -> ExecutionStore.map(r, "id","executor","account","bucket","window","level","used_percent","threshold","classification","cycle","message","created_at","acknowledged_at"),
                includeAcknowledged ? 1 : 0));
    }
    public void acknowledge(String id) {
        db.writeVoid(tx -> tx.update("UPDATE quota_alert SET acknowledged_at=coalesce(acknowledged_at,?) WHERE id=?", clock.instant().toString(), id));
    }

    int concurrent(ExecutionPolicy.Target target) {
        return db.read(tx -> (int) tx.scalarLong("SELECT count(*) FROM execution_attempt WHERE executor=? AND account=? AND ended_at IS NULL AND state IN ('"
                + String.join("','", ACTIVE) + "')", target.executor(), target.account()));
    }

    /**
     * Aumento médio por chamada observado entre medições consecutivas válidas do mesmo ciclo. Precisa de ao menos duas
     * amostras com chamadas iniciadas no intervalo; caso contrário a previsão fica indisponível.
     */
    Double perAttemptIncrease(ExecutionPolicy.Target target, String bucket, String window) {
        var rows = db.read(tx -> tx.query("SELECT used_percent,resets_at,collected_at FROM quota_measurement_history WHERE executor=? AND account=? AND bucket=? AND window=? AND classification IN ('CONFIRMED','MANUAL') AND used_percent IS NOT NULL AND julianday(collected_at)>julianday(?)-14 ORDER BY collected_at DESC LIMIT 20",
                r -> new Object[]{ r.object("used_percent"), r.str("resets_at"), r.str("collected_at") }, target.executor(), target.account(), bucket, window, clock.instant().toString()));
        double sum = 0; int samples = 0;
        for (int i = rows.size() - 1; i > 0; i--) {
            Object[] older = rows.get(i), newer = rows.get(i - 1);
            if (!java.util.Objects.equals(older[1], newer[1])) continue;
            double delta = ((Number) newer[0]).doubleValue() - ((Number) older[0]).doubleValue();
            if (delta < 0) continue;
            long calls = db.read(tx -> tx.scalarLong("SELECT count(*) FROM execution_attempt WHERE executor=? AND account=? AND julianday(started_at)>=julianday(?) AND julianday(started_at)<julianday(?)",
                    target.executor(), target.account(), older[2], newer[2]));
            if (calls == 0) continue;
            sum += delta / calls; samples++;
        }
        return samples < 2 ? null : sum / samples;
    }

    static String fmt(Double v) { return v == null ? "?" : new java.math.BigDecimal(v).setScale(1, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString(); }
}
