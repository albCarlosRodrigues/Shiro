package dev.squaddesktop.execution;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import dev.squaddesktop.claude.ProcessLauncher;
import dev.squaddesktop.runs.*;
import dev.squaddesktop.shared.JsonCodec;
import dev.squaddesktop.shared.JsonValues;

/** App Server local autenticado; nenhuma chave ou sessão Claude é enviada ao Codex. */
public final class CodexRunExecutor implements RunExecutor {
    private final Supplier<List<String>> launcher;
    private final JsonCodec json;
    private final ExecutionStore store;
    private final ProcessLauncher processes;
    private java.util.function.Predicate<List<String>> sandboxSupport=command->true;
    public void requireSandboxSupport(java.util.function.Predicate<List<String>> support) {sandboxSupport=support;}
    public boolean supportsSandbox(List<String> command) {return sandboxSupport.test(command);}
    public CodexRunExecutor(Supplier<List<String>> launcher, JsonCodec json, ExecutionStore store, ProcessLauncher processes) {
        this.launcher=launcher;this.json=json;this.store=store;this.processes=processes;
    }
    @Override public RunOutcome execute(RunSpec spec,Consumer<AgentEvent> sink,RunControl control) {
        String incompatible=ExecutorCapabilities.codex().incompatibility(spec);
        if(incompatible!=null) return RunOutcome.failure(null,FailureCodes.CLI_UNSUPPORTED,incompatible,List.of());
        var command=launcher.get();
        if(command.isEmpty()) return RunOutcome.failure(null,FailureCodes.CLI_NOT_FOUND,"Codex não encontrado. Instale a CLI oficial ou configure um executável local.",List.of());
        if(!sandboxSupport.test(command)) return RunOutcome.failure(null,FailureCodes.CLI_UNSUPPORTED,"A versão instalada do Codex não publica as restrições de leitura exigidas pelo Shiro. Atualize a CLI; nenhuma chamada foi enviada.",List.of());
        var done=new CompletableFuture<Object>();
        var result=new StringBuilder();
        var usageTracker=new CodexUsageTracker(spec.resumeSessionId()==null);
        Set<String> completedItems=ConcurrentHashMap.newKeySet();
        try(var rpc=new CodexRpc(command,spec.cwd(),json,processes,event->{
            String method=JsonValues.strOr(event,"","method");Object p=JsonValues.at(event,"params");
            switch(method) {
                case "item/agentMessage/delta" -> sink.accept(new AgentEvent.TextDelta(JsonValues.strOr(p,"","delta")));
                case "item/completed" -> {
                    Object item=JsonValues.at(p,"item");String id=JsonValues.str(item,"id");
                    if(id!=null && !completedItems.add(id)) return;
                    String type=JsonValues.strOr(item,"","type");
                    if(type.equals("agentMessage")) {
                        String text=JsonValues.strOr(item,"","text");result.append(text).append('\n');sink.accept(new AgentEvent.Message(text,null,null));
                    } else if(type.equals("commandExecution")) sink.accept(new AgentEvent.ToolResult(id,"commandExecution",JsonValues.strOr(item,"","aggregatedOutput"),
                            JsonValues.intValue(item,"exitCode")!=null && JsonValues.intValue(item,"exitCode")!=0,false));
                }
                case "item/started" -> {
                    Object item=JsonValues.at(p,"item");String type=JsonValues.strOr(item,"","type");
                    if(List.of("commandExecution","fileChange","mcpToolCall","webSearch").contains(type))
                        sink.accept(new AgentEvent.ToolCall(JsonValues.str(item,"id"),type,Map.of(),null));
                }
                case "thread/tokenUsage/updated" -> {
                    var usage=usageTracker.accept(JsonValues.at(p,"tokenUsage"));
                    if(usage!=null) sink.accept(usage);
                }
                case "account/rateLimits/updated" -> recordLimits(p);
                case "shiro/permissionDenied" -> sink.accept(new AgentEvent.PermissionDenied(JsonValues.str(p,"method"),null,Map.of(),"Permissão não autorizada pelo Shiro.",null));
                case "turn/completed" -> done.complete(JsonValues.at(p,"turn"));
                case "error" -> sink.accept(new AgentEvent.Notice("warning","codex_error","Codex informou erro; detalhes privados permanecem na CLI."));
                default -> { }
            }
        })) {
            control.onCancel(()->{rpc.close();done.complete(Map.of("status","interrupted"));});
            if(control.cancelled()) return new RunOutcome(null,false,null,null,null,List.of("codex","app-server"));
            rpc.initialize();
            Object account=rpc.request("account/read",Map.of("refreshToken",false),Duration.ofSeconds(15));
            if(JsonValues.at(account,"account")==null && !Boolean.FALSE.equals(JsonValues.at(account,"requiresOpenaiAuth")))
                return RunOutcome.failure(null,FailureCodes.NOT_AUTHENTICATED,"Codex sem autenticação. Entre na conta pela CLI local.",List.of());
            try { recordLimits(rpc.request("account/rateLimits/read",Map.of(),Duration.ofSeconds(10))); }
            catch(IllegalStateException e) { sink.accept(new AgentEvent.Notice("warning","quota_unavailable","Cota Codex indisponível nesta versão ou autenticação.")); }
            String quotaBlock=store.quotaBlock(new ExecutionPolicy.Target("codex","local",spec.model(),true,true,200000,"standard"),store.resolve(spec.runId()));
            if(quotaBlock!=null) return RunOutcome.failure(null,FailureCodes.RATE_LIMITED,quotaBlock,List.of());
            boolean write=spec.kind().access()==RunAccess.WRITE;
            var params=new LinkedHashMap<String,Object>();
            params.put("cwd",spec.cwd().toString());params.put("approvalPolicy","never");
            params.put("sandbox",write?"workspaceWrite":"readOnly");
            params.put("baseInstructions",Objects.toString(spec.systemPrompt(),""));
            if(spec.model()!=null) params.put("model",spec.model());
            if(spec.resumeSessionId()!=null) params.put("threadId",spec.resumeSessionId());
            Object started=rpc.request(spec.resumeSessionId()==null?"thread/start":"thread/resume",params,Duration.ofSeconds(30));
            String thread=JsonValues.str(started,"thread","id");
            if(thread==null) return RunOutcome.failure(null,FailureCodes.NO_RESULT,"Codex não confirmou uma sessão nativa.",List.of());
            String actualModel=JsonValues.strOr(started,spec.model(),"model");
            sink.accept(new AgentEvent.Started(thread,actualModel,spec.cwd().toString(),"never",List.of(),null,spec.resumeSessionId()!=null));
            var turn=new LinkedHashMap<String,Object>();turn.put("threadId",thread);
            turn.put("input",List.of(Map.of("type","text","text",spec.prompt())));turn.put("approvalPolicy","never");
            // Rede das ferramentas desligada; autenticação/inferência continuam sob responsabilidade da CLI.
            turn.put("sandboxPolicy",write?Map.of("type","workspaceWrite","writableRoots",List.of(spec.cwd().toString()),"networkAccess",false,
                    "readOnlyAccess",Map.of("type","restricted","includePlatformDefaults",true,"readableRoots",List.of(spec.cwd().toString()))):
                    Map.of("type","readOnly","access",Map.of("type","restricted","includePlatformDefaults",true,"readableRoots",List.of(spec.cwd().toString()))));
            usageTracker.startTurn();
            if(spec.resumeSessionId()!=null) sink.accept(new AgentEvent.Notice("info","codex_usage_scope","Consumo da retomada exige baseline da thread; sem ele, os tokens desta tentativa ficam indisponíveis."));
            rpc.request("turn/start",turn,Duration.ofSeconds(30));
            Object finished=done.get(spec.timeout().toMillis(),TimeUnit.MILLISECONDS);
            String status=JsonValues.str(finished,"status");
            if(control.cancelled()) return new RunOutcome(null,false,null,null,null,List.of("codex","app-server"));
            if(!"completed".equals(status)) return RunOutcome.failure(null,FailureCodes.CLI_ERROR,"Codex encerrou o turno como "+status+"; estado preservado.",List.of("codex","app-server"));
            return RunOutcome.success(0,result.toString().strip(),List.of("codex","app-server"));
        } catch(CodexRpc.WriterUnconfirmed e) {return RunOutcome.failure(null,"writer_unconfirmed",e.getMessage(),List.of());}
        catch(TimeoutException e) { return RunOutcome.timeout(List.of("codex","app-server")); }
        catch(InterruptedException e) { Thread.currentThread().interrupt();return RunOutcome.failure(null,FailureCodes.INTERNAL,"Execução interrompida.",List.of()); }
        catch(java.io.IOException|ExecutionException|IllegalStateException e) {
            return RunOutcome.failure(null,FailureCodes.CLI_UNSUPPORTED,"Codex não concluiu o protocolo. Confira versão e login da CLI. Nenhuma escalada foi autorizada.",List.of());
        }
    }
    public void recordLimits(Object payload) {
        Map<String,Object> buckets=JsonValues.map(payload,"rateLimitsByLimitId");
        if(buckets==null) {
            Object legacy=JsonValues.at(payload,"rateLimits");
            if(legacy==null) return;
            buckets=Map.of(JsonValues.strOr(legacy,"codex","limitId"),legacy);
        }
        for(var bucket:buckets.entrySet()) for(String window:List.of("primary","secondary")) {
            Object w=JsonValues.at(bucket.getValue(),window);if(w==null) continue;
            Long reset=JsonValues.longValue(w,"resetsAt");
            store.measure("codex","local",bucket.getKey(),window,JsonValues.doubleValue(w,"usedPercent"),JsonValues.intValue(w,"windowDurationMins"),
                    reset==null?null:Instant.ofEpochSecond(reset).toString(),"codex-app-server","CONFIRMED",store.now());
        }
    }
}
