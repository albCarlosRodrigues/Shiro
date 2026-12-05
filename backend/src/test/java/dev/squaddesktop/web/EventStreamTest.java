package dev.squaddesktop.web;

import static dev.squaddesktop.testsupport.Fixture.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import dev.squaddesktop.runs.EventBus;
import dev.squaddesktop.runs.EventStore;
import dev.squaddesktop.runs.StoredEvent;
import jakarta.servlet.http.HttpServletResponseWrapper;

@Timeout(30)
class EventStreamTest {

    private final EventBus bus = new EventBus();
    private final CompletableFuture<Thread> sender = new CompletableFuture<>();
    private final CountDownLatch resumeReplay = new CountDownLatch(1);
    private List<StoredEvent> history = List.of();
    private volatile boolean disconnected;
    private volatile String sent = "";
    private MvcResult stream;

    private final EventStore store = new EventStore(null) {
        @Override
        public long lastId() {
            sender.complete(Thread.currentThread());
            return 0;
        }

        @Override
        public List<StoredEvent> after(long afterId, int limit) {
            sender.complete(Thread.currentThread());
            try {
                resumeReplay.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return history.stream().filter(event -> event.id() > afterId).limit(limit).toList();
        }
    };

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new EventStreamController(bus, store))
            .addFilters((request, response, chain) -> {
                MockHttpServletResponse output = (MockHttpServletResponse) response;
                chain.doFilter(request, new HttpServletResponseWrapper(output) {
                    @Override
                    public void flushBuffer() throws IOException {
                        if (disconnected) {
                            throw new IOException("cliente desconectado");
                        }
                        super.flushBuffer();
                        sent = output.getContentAsString(StandardCharsets.UTF_8);
                    }
                });
            }).build();

    @AfterEach
    void fechaStream() {
        resumeReplay.countDown();
        if (stream != null && stream.getRequest().isAsyncStarted()) {
            stream.getRequest().getAsyncContext().complete();
        }
    }

    @Test
    void clienteOciosoDesconectadoLiberaAssinaturaEThread() throws Exception {
        open(get("/api/events"));
        Thread senderThread = sender.get(5, TimeUnit.SECONDS);
        assertThat(bus.subscriberCount()).isEqualTo(1);

        long started = System.nanoTime();
        disconnected = true;
        boolean stopped = senderThread.join(Duration.ofSeconds(20));
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        System.out.printf("SSE ocioso com falha de escrita simulada: %d ms%n", elapsed.toMillis());
        assertThat(stopped).isTrue();
        assertThat(bus.subscriberCount()).isZero();
        assertThat(elapsed).isLessThan(Duration.ofSeconds(6));
    }

    @Test
    void desconectaClienteComFilaCheia() throws Exception {
        open(get("/api/events").header("Last-Event-ID", "0"));
        Thread senderThread = sender.get(5, TimeUnit.SECONDS);
        StoredEvent pending = event(1);
        // O remetente está ocupado com o replay. Os próximos eventos aguardam na fila.
        for (int i = 0; i < 10_000; i++) {
            bus.publish(pending);
        }
        assertThat(bus.subscriberCount()).isEqualTo(1);

        bus.publish(pending);
        assertThat(stream.getAsyncResult(5_000)).isInstanceOf(IOException.class);
        stream.getRequest().getAsyncContext().complete();
        assertThat(senderThread.join(Duration.ofSeconds(5))).isTrue();
        assertThat(bus.subscriberCount()).isZero();
    }

    @Test
    void retomaDoLastEventIdEEntregaEventosNovosSemDuplicarOReplay() throws Exception {
        history = List.of(event(1), event(2), event(3));
        open(get("/api/events").param("after", "0").header("Last-Event-ID", "1"));
        bus.publish(event(3));
        bus.publish(event(4));
        resumeReplay.countDown();

        await("entregar evento novo", () -> sent.contains("id:4\n"));
        assertThat(sent.lines().filter(line -> line.startsWith("id:")).toList())
                .containsExactly("id:2", "id:3", "id:4");
    }

    private void open(MockHttpServletRequestBuilder request) throws Exception {
        stream = mvc.perform(request).andReturn();
        assertThat(stream.getRequest().isAsyncStarted()).isTrue();
        await("receber o evento hello", () -> sent.contains("event:hello"));
    }

    private static StoredEvent event(long id) {
        return new StoredEvent(id, null, null, "test", "{}", null);
    }
}