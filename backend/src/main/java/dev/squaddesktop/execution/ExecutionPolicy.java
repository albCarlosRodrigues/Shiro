package dev.squaddesktop.execution;

import java.util.List;
import java.util.Set;

import dev.squaddesktop.shared.ApiException;

/** Política explícita: cadastrar um destino não o habilita como reserva. */
public record ExecutionPolicy(Mode mode, Target preferred, List<Target> reserves, double switchPercent,
        int maxMeasurementAgeSeconds, long reserveTokens, long reserveMicros, int cooldownSeconds, Limits limits) {
    public enum Mode { SINGLE, AUTOMATIC, MANUAL }
    public enum AfterRenewal { STAY_ON_RESERVE, RETURN_TO_PREFERRED }
    /**
     * Limiares por janela (nunca somados entre janelas). Campos ausentes recebem padrões que preservam o comportamento anterior:
     * troca/pausa em {@code switchPercent}, sem margem, sem previsão, sem retentativas e permanência na reserva.
     */
    public record Limits(Double alertPercent, Double checkpointMarginPercent, Double hardPercent, Double hysteresisPercent,
            Boolean forecast, Integer rateLimitRetries, Integer rateLimitBackoffSeconds, Boolean waitForRenewal,
            Boolean autoResume, Integer maxWaitMinutes, AfterRenewal afterRenewal) {
        public Limits {
            if (checkpointMarginPercent == null) checkpointMarginPercent = 0d;
            if (hardPercent == null) hardPercent = 100d;
            if (hysteresisPercent == null) hysteresisPercent = 10d;
            if (forecast == null) forecast = false;
            if (rateLimitRetries == null) rateLimitRetries = 0;
            if (rateLimitBackoffSeconds == null) rateLimitBackoffSeconds = 30;
            if (waitForRenewal == null) waitForRenewal = true;
            if (autoResume == null) autoResume = false;
            if (maxWaitMinutes == null) maxWaitMinutes = 10080;
            if (afterRenewal == null) afterRenewal = AfterRenewal.STAY_ON_RESERVE;
            if ((alertPercent != null && (!Double.isFinite(alertPercent) || alertPercent < 1 || alertPercent > 100))
                    || !Double.isFinite(checkpointMarginPercent) || checkpointMarginPercent < 0 || checkpointMarginPercent > 50
                    || !Double.isFinite(hardPercent) || hardPercent < 1 || hardPercent > 100
                    || !Double.isFinite(hysteresisPercent) || hysteresisPercent < 0 || hysteresisPercent > 50
                    || rateLimitRetries < 0 || rateLimitRetries > 5 || rateLimitBackoffSeconds < 1 || rateLimitBackoffSeconds > 3600
                    || maxWaitMinutes < 1 || maxWaitMinutes > 44640) {
                throw ApiException.invalid("invalid_limits", "Limites inválidos: confira alerta, margem, limite rígido, histerese e retentativas.");
            }
        }
        public static Limits defaults() { return new Limits(null,null,null,null,null,null,null,null,null,null,null); }
    }
    public ExecutionPolicy(Mode mode, Target preferred, List<Target> reserves, double switchPercent,
            int maxMeasurementAgeSeconds, long reserveTokens, long reserveMicros, int cooldownSeconds) {
        this(mode, preferred, reserves, switchPercent, maxMeasurementAgeSeconds, reserveTokens, reserveMicros, cooldownSeconds, Limits.defaults());
    }
    /** Ponto em que a troca (ou pausa, no modo de executor único) começa, reservando margem para o checkpoint. */
    public double effectiveSwitchPercent() { return Math.max(1, switchPercent - limits.checkpointMarginPercent()); }
    /** Alerta padrão 10 pontos antes do ponto efetivo de troca. */
    public double effectiveAlertPercent() { return limits.alertPercent() != null ? limits.alertPercent() : Math.max(1, effectiveSwitchPercent() - 10); }
    public record Target(String executor, String account, String model, boolean enabled, boolean shareProjectContext,
            int contextTokens, String qualityProfile, String memoryProfile) {
        public Target(String executor,String account,String model,boolean enabled,boolean shareProjectContext,int contextTokens,String qualityProfile) {
            this(executor,account,model,enabled,shareProjectContext,contextTokens,qualityProfile,"default");
        }
        public Target {
            if(memoryProfile==null) memoryProfile="default";
            if (executor == null || !executor.matches("[a-z][a-z0-9-]{0,39}") || account == null
                    || !account.matches("[a-zA-Z0-9_-]{1,80}") || contextTokens < 1024 || contextTokens > 2_000_000
                    || qualityProfile == null || qualityProfile.isBlank() || memoryProfile.isBlank() || memoryProfile.length()>100 || (model != null && model.length() > 160)) {
                throw ApiException.invalid("invalid_target", "Destino, conta local, contexto ou perfil de qualidade inválido.");
            }
        }
    }
    public ExecutionPolicy {
        if (limits == null) limits = Limits.defaults();
        if (mode == null || preferred == null || reserves == null || reserves.size() > 10 || !preferred.enabled()
                || !Double.isFinite(switchPercent) || switchPercent < 1 || switchPercent > 100
                || maxMeasurementAgeSeconds < 1 || maxMeasurementAgeSeconds > 86400 || reserveTokens < 0
                || reserveMicros < 0 || cooldownSeconds < 0 || cooldownSeconds > 86400) {
            throw ApiException.invalid("invalid_policy", "Política de execução inválida.");
        }
        if (limits.hardPercent() < switchPercent) throw ApiException.invalid("invalid_limits", "O limite rígido não pode ficar abaixo do limiar de troca.");
        reserves = List.copyOf(reserves);
        Set<String> keys = new java.util.HashSet<>();
        keys.add(preferred.executor() + ":" + preferred.account());
        for (Target target : reserves) {
            if (!keys.add(target.executor() + ":" + target.account())) {
                throw ApiException.invalid("duplicate_target", "Não repita executor e conta na política.");
            }
        }
    }
    public static ExecutionPolicy defaults() {
        return new ExecutionPolicy(Mode.SINGLE, new Target("claude-code", "local", null, true, true, 200000, "standard"),
                List.of(), 90, 300, 4096, 1000000, 300);
    }
    public List<Target> candidates() {
        var result = new java.util.ArrayList<Target>();
        result.add(preferred);
        if (mode == Mode.AUTOMATIC) result.addAll(reserves.stream().filter(Target::enabled).toList());
        return List.copyOf(result);
    }
}
