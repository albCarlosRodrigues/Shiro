package dev.squaddesktop.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.support.GenericApplicationContext;

@ExtendWith(OutputCaptureExtension.class)
class AppLifecycleTest {

    @Test
    void registraAsFasesEOTotalMesmoDepoisDeFecharOSpring(CapturedOutput output) {
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            int code = AppLifecycle.shutdown(System.nanoTime(), () -> assertThat(context.isActive()).isTrue(), context);
            assertThat(context.isActive()).isFalse();
            assertThat(code).isZero();
            assertThat(output.getOut().lines().filter(line -> line.startsWith("shutdown ")))
                    .satisfiesExactly(
                            line -> assertThat(line).matches("shutdown fase=runs ms=\\d+ total_ms=\\d+ origem=backend"),
                            line -> assertThat(line).matches("shutdown fase=spring ms=\\d+ total_ms=\\d+ origem=backend"),
                            line -> assertThat(line).matches("shutdown fase=total ms=(\\d+) total_ms=\\1 origem=backend"));
        }
    }

    @Test
    void registraSomenteAsFasesExecutadasSemExporAExcecao(CapturedOutput output) {
        try (var context = new GenericApplicationContext()) {
            assertThatThrownBy(() -> AppLifecycle.shutdown(System.nanoTime(), () -> {
                throw new IllegalStateException("conteudo privado");
            }, context)).isInstanceOf(IllegalStateException.class);
            assertThat(output.getOut()).containsSubsequence("fase=runs", "fase=total")
                    .doesNotContain("fase=spring", "conteudo privado");
        }
    }
}
