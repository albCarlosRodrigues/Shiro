package dev.squaddesktop.execution;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import dev.squaddesktop.claude.ProcessLauncher;
import dev.squaddesktop.claude.ProcessTrees;
import dev.squaddesktop.shared.JsonCodec;
import dev.squaddesktop.shared.JsonValues;

/** Transporte documentado JSON-RPC por stdio; não grava respostas de autenticação nem stderr. */
public final class CodexRpc implements AutoCloseable {
    private final Process process;
    private final JsonCodec json;
    private final BufferedWriter writer;
    private final AtomicLong ids=new AtomicLong();
    private final Map<Long,CompletableFuture<Object>> pending=new ConcurrentHashMap<>();
    private volatile Consumer<Object> notifications;
    private volatile boolean closed;
    private volatile boolean closing;
    public static final class WriterUnconfirmed extends IllegalStateException {
        public WriterUnconfirmed(String message) {super(message);}
    }
    public CodexRpc(List<String> launcher, Path cwd, JsonCodec json, ProcessLauncher processes, Consumer<Object> notifications) throws IOException {
        this.json=json;this.notifications=notifications;
        var command=new java.util.ArrayList<>(launcher);command.add("app-server");
        process=processes.start(command,cwd);
        writer=new BufferedWriter(new OutputStreamWriter(process.getOutputStream(),StandardCharsets.UTF_8));
        Thread.ofVirtual().name("codex-rpc").start(()->read());
        Thread.ofVirtual().name("codex-stderr").start(()->{
            try(var in=process.getErrorStream()) { in.transferTo(OutputStream.nullOutputStream()); } catch(IOException ignored) { }
        });
    }
    public void onNotification(Consumer<Object> sink) { notifications=sink; }
    public Object initialize() {
        Object result=request("initialize",Map.of("clientInfo",Map.of("name","shiro","title","Shiro","version","0.1.2")),Duration.ofSeconds(15));
        send(Map.of("method","initialized","params",Map.of()));return result;
    }
    public Object request(String method,Object params,Duration timeout) {
        long id=ids.incrementAndGet();var future=new CompletableFuture<Object>();pending.put(id,future);
        try {
            if(closed || closing) throw new IllegalStateException("Conexão Codex encerrada.");
            send(Map.of("id",id,"method",method,"params",params));
            return future.get(timeout.toMillis(),TimeUnit.MILLISECONDS);
        } catch(InterruptedException e) { Thread.currentThread().interrupt();throw new IllegalStateException("Requisição Codex interrompida.",e); }
        catch(ExecutionException|TimeoutException e) { throw new IllegalStateException("Codex não concluiu "+method+". Confira versão e autenticação locais.",e); }
        finally { pending.remove(id); }
    }
    private synchronized void send(Object value) {
        try { writer.write(json.write(value));writer.newLine();writer.flush(); }
        catch(IOException e) { throw new IllegalStateException("Canal Codex fechado.",e); }
    }
    private void read() {
        try(var reader=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8))) {
            String line;
            while((line=reader.readLine())!=null) {
                Object message=json.parse(line);
                Long id=JsonValues.longValue(message,"id");
                String method=JsonValues.str(message,"method");
                if(id!=null && method!=null) {
                    // Uma solicitação de permissão não é autorização do usuário. Não pedir nem conceder escalada.
                    send(Map.of("id",id,"error",Map.of("code",-32601,"message","Shiro: ferramenta ou ampliação não autorizada.")));
                    notifications.accept(Map.of("method","shiro/permissionDenied","params",Map.of("method",method)));
                } else if(id!=null) {
                    var future=pending.get(id);
                    if(future!=null) {
                        if(JsonValues.at(message,"error")!=null) future.completeExceptionally(new IllegalStateException("Método recusado pelo App Server."));
                        else future.complete(JsonValues.at(message,"result"));
                    }
                } else notifications.accept(message);
            }
        } catch(IOException|RuntimeException e) {
            failPending();
        } finally { failPending(); }
    }
    private void failPending() { pending.values().forEach(f->f.completeExceptionally(new IllegalStateException("App Server desconectado."))); }
    @Override public synchronized void close() {
        if(closed) return;
        closing=true;
        var descendants=process.descendants().toList();
        ProcessTrees.kill(process);
        try {
            if(!process.waitFor(5,TimeUnit.SECONDS)) throw new WriterUnconfirmed("Escritor Codex ainda ativo; retomada bloqueada.");
            for(var child:descendants) if(child.isAlive()) {
                try {child.onExit().get(3,TimeUnit.SECONDS);} catch(ExecutionException|TimeoutException e) {throw new WriterUnconfirmed("Processo descendente ainda ativo; retomada bloqueada.");}
            }
            closed=true;
        } catch(InterruptedException e) { Thread.currentThread().interrupt();throw new WriterUnconfirmed("Encerramento Codex interrompido; confirme os processos antes de retomar."); }
        failPending();
    }
}
