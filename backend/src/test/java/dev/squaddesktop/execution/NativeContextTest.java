package dev.squaddesktop.execution;

import static org.assertj.core.api.Assertions.assertThat;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import dev.squaddesktop.documents.*;
import dev.squaddesktop.runs.*;
import dev.squaddesktop.sessions.Message;
import dev.squaddesktop.testsupport.*;

class NativeContextTest {
    @TempDir Path dir;
    private final List<RunSpec> sent = new ArrayList<>();
    private final RunExecutor fake = (spec, sink, control) -> {
        sent.add(spec);
        String id = spec.resumeSessionId() == null ? UUID.randomUUID().toString() : spec.resumeSessionId();
        sink.accept(new AgentEvent.Started(id, "fixture", spec.cwd().toString(), "dontAsk", List.of(), null,
                spec.resumeSessionId() != null));
        return RunOutcome.success(0, "ok", List.of());
    };
    private ExecutionStore store;
    private ExecutorRouter router;
    private String project, session;

    private void setup(Fixture f) throws Exception {
        f.runs.pauseQueue();
        var p = f.project("Teste de contexto");
        project = p.id();
        session = f.session(p, f.operator()).id();
        store = new ExecutionStore(f.database, TestJson.CODEC, f.clock);
        router = new ExecutorRouter(Map.of(
                "claude-code", new ExecutorRouter.Adapter(ExecutorCapabilities.claude(), fake),
                "codex", new ExecutorRouter.Adapter(ExecutorCapabilities.codex(), fake)),
                store, new UsageLedger(f.database, f.clock), new PortableContext(f.database, f.clock), TestJson.CODEC);
    }

    private RunSpec turn(Fixture f, String prompt) {
        var run = f.runs.submit(session, prompt, RunKind.EXECUTION, null).run();
        var spec = new RunSpec(run.id(), run.kind(), Path.of(run.cwd()), prompt, "Regras", null, null,
                "dontAsk", null, List.of(), List.of(), null, null, null, Duration.ofSeconds(5), "Teste");
        var result = router.execute(spec, e -> {}, new RunControl());
        assertThat(result.failureCode()).isNull();
        f.database.writeVoid(tx -> {
            f.sessions.appendMessage(tx, session, run.id(), Message.Role.AGENT, "resposta ".repeat(341), store.now());
            tx.update("UPDATE run SET status='COMPLETED' WHERE id=?", run.id());
        });
        return sent.getLast();
    }

    @Test void sixTurnsHaveBoundedUtf8Payloads() throws Exception {
        try (var f = new Fixture(dir, fake)) {
            setup(f);
            f.documents.create(project, DocumentKind.FREE, "Manual", "documento ".repeat(2048), Author.USER);
            for (int i = 1; i <= 6; i++) {
                String prompt = "Pergunta " + i + " " + "ação ".repeat(144);
                var spec = turn(f, prompt);
                int bytes = spec.prompt().getBytes(StandardCharsets.UTF_8).length;
                System.out.printf("Turno %d: %d bytes%n", i, bytes);
                if (i == 1) {
                    assertThat(spec.resumeSessionId()).isNull();
                    assertThat(spec.prompt()).contains("documento ").containsOnlyOnce(prompt);
                } else {
                    assertThat(spec.resumeSessionId()).isNotBlank();
                    assertThat(bytes).isLessThanOrEqualTo(1024);
                    assertThat(spec.prompt()).isEqualTo(prompt);
                    assertThat(store.checkpoints(spec.runId()).toString()).doesNotContain("documento ", "resposta ");
                }
            }
        }
    }

    @Test void onlyChangesTravelUntilTheExecutorSwitches() throws Exception {
        try (var f = new Fixture(dir, fake)) {
            setup(f);
            var doc = f.documents.create(project, DocumentKind.ADR, "ADR", "versão antiga", Author.USER);
            f.documents.create(project, DocumentKind.FREE, "Guia", "guia estável", Author.USER);
            turn(f, "primeiro pedido");
            f.documents.save(doc.id(), doc.title(), "versão nova", doc.version(), Author.USER, "Revisão");
            var context = new PortableContext(f.database, f.clock);
            var id = context.save(new PortableContext.Memory(null, project, "default", "DECISION",
                    "Decisão aprovada", "ata", true, null, false));
            assertThat(turn(f, "segundo pedido").prompt()).contains("versão nova", "Decisão aprovada")
                    .doesNotContain("guia estável", "primeiro pedido", "versão antiga");
            context.save(new PortableContext.Memory(id, project, "default", "DECISION",
                    "Decisão aprovada", "ata", true, null, true));
            assertThat(turn(f, "terceiro pedido").prompt()).contains("memory:" + id).doesNotContain("Decisão aprovada");
            assertThat(turn(f, "quarto pedido").prompt()).isEqualTo("quarto pedido");
            var codex = new ExecutionPolicy.Target("codex", "local", "fixture", true, true, 200000, "standard");
            store.savePolicy("GLOBAL", "*", new ExecutionPolicy(ExecutionPolicy.Mode.SINGLE, codex, List.of(), 90, 300, 100, 100, 0));
            assertThat(turn(f, "transferência").prompt()).contains("guia estável", "versão nova", "primeiro pedido");
            assertThat(turn(f, "continuação").prompt()).isEqualTo("continuação");
            store.savePolicy("GLOBAL", "*", ExecutionPolicy.defaults());
            var back = turn(f, "de volta");
            assertThat(back.resumeSessionId()).isNotBlank();
            assertThat(back.prompt()).contains("guia estável", "continuação").containsOnlyOnce("de volta");
        }
    }

    @Test void unconfirmedAttemptAndSessionResetRequireFullContext() throws Exception {
        try (var f = new Fixture(dir, fake)) {
            setup(f);
            f.documents.create(project, DocumentKind.ADR, "ADR", "regra obrigatoria", Author.USER);
            var first = turn(f, "inicial");
            f.database.writeVoid(tx -> tx.update("UPDATE execution_attempt SET state='PAUSED' WHERE run_id=?", first.runId()));
            assertThat(turn(f, "repetir").prompt()).contains("regra obrigatoria", "inicial");
            assertThat(turn(f, "seguir").prompt()).isEqualTo("seguir");
            f.sessions.resetContext(session);
            var reset = turn(f, "reiniciar");
            assertThat(reset.resumeSessionId()).isNull();
            assertThat(reset.prompt()).contains("regra obrigatoria");
        }
    }
}
