package dev.squaddesktop.execution;

import java.util.List;
import dev.squaddesktop.runs.RunSpec;

public record ExecutorCapabilities(String executor, String provider, boolean implemented, boolean discovery,
        boolean authentication, boolean models, boolean read, boolean edit, boolean tools, boolean resume,
        boolean cancel, boolean streaming, boolean toolAllowlist, boolean quotaTelemetry,
        boolean usageTelemetry, List<String> limitations) {
    public ExecutorCapabilities { limitations = List.copyOf(limitations); }

    public String incompatibility(RunSpec spec) {
        if (!implemented) return "Integração não implementada.";
        if (!toolAllowlist && ((spec.disallowedTools() != null && !spec.disallowedTools().isEmpty())
                || (spec.allowedTools() != null && !spec.allowedTools().isEmpty())
                || spec.tools() != null)) {
            return "O destino não garante a lista de ferramentas e regras de comandos deste agente.";
        }
        if ("bypassPermissions".equals(spec.permissionMode())) return "Transferência com bypass de permissões não é permitida.";
        return null;
    }

    public static ExecutorCapabilities claude() {
        return new ExecutorCapabilities("claude-code", "anthropic", true, true, true, false, true, true, true,
                true, true, true, true, false, true, List.of("Cota de assinatura não disponível na interface suportada utilizada."));
    }
    public static ExecutorCapabilities codex() {
        return new ExecutorCapabilities("codex", "openai", true, true, true, true, true, true, true,
                true, true, true, false, true, true, List.of("Regras de ferramentas Claude não são traduzidas; agentes com essas restrições são incompatíveis.",
                "Somente a conta local autenticada; contexto configurado pelo usuário, sem equivalência automática de modelos."));
    }
}
