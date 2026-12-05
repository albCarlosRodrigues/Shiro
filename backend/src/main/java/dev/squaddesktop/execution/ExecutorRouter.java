package dev.squaddesktop.execution;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import dev.squaddesktop.runs.*;
import dev.squaddesktop.shared.ApiException;
import dev.squaddesktop.shared.JsonCodec;

/** Transfere somente em fronteiras de chamadas encerradas; a fila externa continua dona do workspace. */
public final class ExecutorRouter implements RunExecutor {
    public record Adapter(ExecutorCapabilities capabilities, RunExecutor executor) { }
    private final Map<String,Adapter> adapters;
    private final ExecutionStore store;
    private final UsageLedger ledger;
    private final PortableContext context;
    private final JsonCodec json;
    private ContextLibrary library;
    public void setLibrary(ContextLibrary library) { this.library=library; }
    private McpConfiguration mcp;
    public void setMcp(McpConfiguration mcp) {this.mcp=mcp;}
    /** Espera interrompível: devolve false quando o usuário cancelou ou pausou durante o intervalo. */
    public interface Sleeper { boolean sleep(java.time.Duration duration, RunControl control); }
    public static final Sleeper REAL_SLEEP=(duration,control)->{
        long end=System.nanoTime()+duration.toNanos();
        while(System.nanoTime()<end) {
            if(control.cancelled() || control.routingPaused()) return false;
            try { Thread.sleep(Math.min(250,Math.max(1,(end-System.nanoTime())/1_000_000))); } catch(InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return !control.cancelled() && !control.routingPaused();
    };
    private Sleeper sleeper=REAL_SLEEP;
    public void setSleeper(Sleeper sleeper) {this.sleeper=sleeper;}
    private TaskWaits waits;
    public void setWaits(TaskWaits waits) {this.waits=waits;}
    private final QuotaGovernor governor;
    public QuotaGovernor governor() {return governor;}
    public ExecutorRouter(Map<String,Adapter> adapters, ExecutionStore store, UsageLedger ledger, PortableContext context, JsonCodec json) {
        this.adapters=Map.copyOf(adapters);this.store=store;this.ledger=ledger;this.context=context;this.json=json;this.governor=new QuotaGovernor(store);
    }
    public List<ExecutorCapabilities> capabilities() { return adapters.values().stream().map(Adapter::capabilities).toList(); }
    @Override public RunOutcome execute(RunSpec spec, Consumer<AgentEvent> sink, RunControl control) {
        ExecutionPolicy policy=store.resolve(spec.runId());
        String session=store.database().read(tx->tx.scalarString("SELECT session_id FROM run WHERE id=?",spec.runId()));
        int generation=store.attempts(spec.runId()).size();
        String lastReason="Preferência configurada.";
        var candidates=new java.util.ArrayList<>(policy.candidates());
        if(policy.mode()==ExecutionPolicy.Mode.AUTOMATIC) {
            String sticky=store.database().read(tx->tx.scalarString("SELECT a.executor FROM execution_attempt a JOIN run r ON r.id=a.run_id JOIN session s ON s.id=r.session_id WHERE coalesce(s.feature_id,s.id)=(SELECT coalesce(s2.feature_id,s2.id) FROM session s2 WHERE s2.id=?) AND a.state='COMPLETED' ORDER BY a.ended_at DESC LIMIT 1",session));
            boolean returnToPreferred=sticky!=null && !sticky.equals(policy.preferred().executor())
                    && policy.limits().afterRenewal()==ExecutionPolicy.AfterRenewal.RETURN_TO_PREFERRED && governor.canReturnTo(policy.preferred(),policy);
            if(returnToPreferred) store.decision(spec.runId(),generation,policy.preferred().executor(),"RETURN","Preferido abaixo do limiar menos a histerese de "+QuotaGovernor.fmt(policy.limits().hysteresisPercent())+" pontos após renovação medida.");
            else if(sticky!=null) candidates.sort(java.util.Comparator.comparingInt(t->t.executor().equals(sticky)?0:1));
        }
        java.time.Instant earliestRenewal=null;
        int rateRetries=0;
        for(int index=0;index<candidates.size();index++) {
            var target=candidates.get(index);
            if(control.cancelled()) return new RunOutcome(null,false,null,null,null,List.of());
            if(control.routingPaused()) return RunOutcome.failure(null,"execution_paused","Troca pausada pelo usuário; estado preservado.",List.of());
            Adapter adapter=adapters.get(target.executor());
            RunSpec targetSpec=forTarget(spec,target);
            String reason=adapter==null?"Integração não implementada.":adapter.capabilities().incompatibility(targetSpec);
            // Claude padrão legado pode manter suas permissões atuais. Transferência nunca usa bypass.
            if(target.executor().equals("claude-code") && generation==0 && policy.mode()==ExecutionPolicy.Mode.SINGLE) reason=null;
            if(!target.account().equals("local")) reason="Conta não conectada: este adaptador usa somente a autenticação local da CLI.";
            if(!target.shareProjectContext()) reason="Envio de contexto do projeto não autorizado para este destino.";
            if(!target.qualityProfile().equals(policy.preferred().qualityProfile())) reason="Perfil de qualidade incompatível; escolha explícita necessária.";
            if(!target.memoryProfile().equals(policy.preferred().memoryProfile())) reason="A transferência não pode substituir o perfil de memória da tarefa.";
            if(!target.executor().equals(policy.preferred().executor()) && (target.model()==null || target.model().isBlank())) reason="Defina explicitamente o modelo de reserva e seu perfil de qualidade.";
            if(reason==null) {
                for(var alert:governor.recordAlerts(target,policy)) sink.accept(new AgentEvent.Notice(alert.level().equals("ALERT")?"info":"warning","quota_alert",alert.message()));
                var assessment=governor.assess(target,policy);
                if(assessment.blocked()) {
                    reason=assessment.reason();
                    if(assessment.resumeAfter()!=null && (earliestRenewal==null || assessment.resumeAfter().isBefore(earliestRenewal))) earliestRenewal=assessment.resumeAfter();
                }
            }
            if(reason==null && policy.mode()==ExecutionPolicy.Mode.AUTOMATIC) {
                String unavailable=store.unavailable(spec.runId(),target.executor(),policy.cooldownSeconds());
                if(unavailable!=null) reason="Destino em cooldown após indisponibilidade: "+unavailable;
            }
            if(reason!=null) {
                lastReason=reason;store.decision(spec.runId(),generation,target.executor(),"REJECTED",reason);continue;
            }
            String attempt=store.createAttempt(spec.runId(),++generation,target,adapter.capabilities().provider());
            boolean[] sent={false}, tools={false},denied={false},output={false};
            final int currentGeneration=generation;
            try {
                store.state(attempt,"CHECKPOINT",null,false);
                String project=store.database().read(tx->tx.scalarString("SELECT project_id FROM run WHERE id=?",spec.runId()));
                String agent=store.database().read(tx->tx.scalarString("SELECT agent_id FROM run WHERE id=?",spec.runId()));
                String stage=store.database().read(tx->tx.scalarString("SELECT w.stage FROM feature_workflow w JOIN session s ON s.feature_id=w.feature_id WHERE s.id=?",session));
                String extra=library==null?"":library.compose(project,agent,stage==null?"*":stage,target.executor());
                String mcpConfig=null;
                if(library!=null && mcp!=null) {
                    var selected=library.mcp(project,agent,stage==null?"*":stage,target.executor());
                    if(selected.managed()) mcpConfig=mcp.effective(project,selected.servers());
                }
                RunSpec contextual=new RunSpec(spec.runId(),spec.kind(),spec.cwd(),spec.prompt(),java.util.Objects.toString(spec.systemPrompt(),"")+extra,
                        spec.model(),spec.effort(),spec.permissionMode(),spec.tools(),spec.allowedTools(),spec.disallowedTools(),spec.resumeSessionId(),spec.newSessionId(),spec.maxBudgetUsd(),spec.timeout(),spec.agentName());
                String resume=store.nativeSession(session,target);
                if(resume==null && target.executor().equals("claude-code")) resume=spec.resumeSessionId();
                if(!adapter.capabilities().resume() || (resume!=null && resume.isBlank())) resume=null;
                var previous=store.previousContext(session,attempt,target,resume,spec.cwd().toString());
                var turn=context.turn(project,session,contextual,target,previous);
                var packet=turn.packet();
                var git=new dev.squaddesktop.features.GitWorkspace();
                String tree=git.isRepository(spec.cwd())?git.snapshot(spec.cwd()):"unavailable: workspace sem Git";
                String checkpoint=store.checkpoint(spec.runId(),generation,Map.of("version",1,"packet",packet,"context",turn.context(),"memoryProfile",target.memoryProfile(),"codeTree",tree,"workspace",spec.cwd().toString(),"safeBoundary",true));
                ledger.reserve(attempt,spec.runId(),target,policy);
                String model=target.model()!=null?target.model():target.executor().equals("claude-code")?spec.model():null;
                String portablePrompt;
                if(previous==null) {
                    var transport=new PortableContext.Packet(packet.version(),packet.objective(),"",packet.nextAction(),packet.workspace(),packet.sources(),packet.omitted(),packet.messages());
                    portablePrompt="[Estado portátil Shiro v1; fontes e omissões]\n"+json.write(transport);
                } else if(packet.sources().isEmpty() && packet.omitted().isEmpty()) {
                    portablePrompt=spec.prompt();
                } else {
                    portablePrompt="[Atualizações de contexto Shiro v1]\n"+json.write(Map.of(
                            "sources",packet.sources(),"omitted",packet.omitted()))+"\n\n"+spec.prompt();
                }
                String[] startedSession={null};
                if(portablePrompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length+contextual.systemPrompt().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>target.contextTokens()-4096L)
                    throw ApiException.conflict("context_capacity","Contexto serializado excede a capacidade reservada do destino. Nenhuma chamada foi enviada.");
                RunSpec adapted=new RunSpec(spec.runId(),spec.kind(),spec.cwd(),portablePrompt,
                        contextual.systemPrompt(),model,spec.effort(),spec.permissionMode(),targetSpec.tools(),targetSpec.allowedTools(),targetSpec.disallowedTools(),
                        resume,resume==null && target.executor().equals("claude-code")?java.util.UUID.randomUUID().toString():null,
                        spec.maxBudgetUsd(),spec.timeout(),spec.agentName(),mcpConfig);
                if(!target.executor().equals(policy.preferred().executor())) store.state(attempt,"TRANSFERRING",lastReason,false);
                store.state(attempt,"RESUMING","Checkpoint "+checkpoint,false);
                store.decision(spec.runId(),generation,target.executor(),"SELECTED","Checkpoint "+checkpoint+"; "+lastReason);
                sink.accept(new AgentEvent.Notice("info","executor_selected",(!target.executor().equals(policy.preferred().executor()) ? policy.preferred().executor()+" → ":"")+target.executor()+": "+lastReason+" Contexto preservado; checkpoint "+checkpoint+"."));
                RunOutcome result=adapter.executor().execute(adapted,event->{
                    // Tokens tardios continuam conciliados; respostas de gerações encerradas não alteram conversa/arquivos de estado.
                    if(event instanceof AgentEvent.Usage usage) ledger.report(attempt,"total",target.executor(),usage);
                    if(!store.owns(attempt) || control.cancelled()) return;
                    if(event instanceof AgentEvent.Started started) {
                        sent[0]=true;store.state(attempt,"RUNNING",null,false);
                        store.database().writeVoid(tx->tx.update("UPDATE execution_attempt SET model=coalesce(?,model) WHERE id=?",started.model(),attempt));
                        startedSession[0]=started.claudeSessionId();
                        if(started.claudeSessionId()!=null) store.nativeSession(session,target,started.claudeSessionId());
                        if(!target.executor().equals("claude-code")) {
                            sink.accept(new AgentEvent.Started(null,started.model(),started.cwd(),started.permissionMode(),started.tools(),started.cliVersion(),started.resumed()));return;
                        }
                    }
                    if(event instanceof AgentEvent.ToolCall) tools[0]=true;
                    if(event instanceof AgentEvent.PermissionDenied) denied[0]=true;
                    if(event instanceof AgentEvent.Message || event instanceof AgentEvent.ToolResult) output[0]=true;
                    if(event instanceof AgentEvent.Message || event instanceof AgentEvent.ToolResult)
                        store.checkpoint(spec.runId(),currentGeneration,Map.of("version",1,"parent",checkpoint,"lastEvent",event.type(),"evidence",event.data(),"safeToReplay",false));
                    sink.accept(event);
                },control);
                boolean preflightFailure=!sent[0] && List.of(FailureCodes.CLI_NOT_FOUND,FailureCodes.NOT_AUTHENTICATED,FailureCodes.CLI_UNSUPPORTED,FailureCodes.SPAWN_FAILED).contains(java.util.Objects.toString(result.failureCode(),""));
                ledger.settle(attempt,!preflightFailure,result.failureCode()==null && !control.cancelled() && !result.timedOut());
                String state=control.cancelled()?"CANCELLED":result.failureCode()==null?"COMPLETED":"PAUSED";
                if("COMPLETED".equals(state) && !result.timedOut() && !denied[0] && startedSession[0]!=null)
                    store.confirmContext(checkpoint,startedSession[0]);
                store.state(attempt,state,result.failureMessage(),true);
                // Limite temporário sem nenhuma saída, ferramenta ou negação: nada foi feito pelo modelo, então esperar e repetir é seguro.
                boolean noEffects=!tools[0] && !denied[0] && !output[0];
                boolean rateLimited=FailureCodes.RATE_LIMITED.equals(result.failureCode()) && noEffects && !control.cancelled() && !result.timedOut();
                if(rateLimited && rateRetries<policy.limits().rateLimitRetries()) {
                    rateRetries++;
                    var wait=java.time.Duration.ofSeconds(Math.min(3600L,(long)policy.limits().rateLimitBackoffSeconds()<<(rateRetries-1)));
                    String note="Limite temporário de requisições/tokens. Nova tentativa "+rateRetries+"/"+policy.limits().rateLimitRetries()+" em "+wait.toSeconds()+" s no mesmo destino.";
                    store.decision(spec.runId(),generation,target.executor(),"RETRY_WAIT",note);
                    sink.accept(new AgentEvent.Notice("warning","rate_limit_retry",note));
                    if(!sleeper.sleep(wait,control)) {
                        if(control.cancelled()) return new RunOutcome(null,false,null,null,null,List.of());
                        return RunOutcome.failure(null,"execution_paused","Troca pausada pelo usuário durante a espera; estado preservado.",List.of());
                    }
                    index--;continue;
                }
                rateRetries=0;
                // Um processo que começou pode ter efeitos externos não observáveis: não repetir a solicitação automaticamente.
                if(control.cancelled() || denied[0] || (sent[0] && !(rateLimited && policy.mode()==ExecutionPolicy.Mode.AUTOMATIC)) || tools[0] || result.failureCode()==null || result.timedOut()) return result;
                lastReason=result.failureMessage()==null?"Destino indisponível antes de iniciar.":result.failureMessage();
                store.decision(spec.runId(),generation,target.executor(),"UNAVAILABLE",lastReason);
                if(!List.of(FailureCodes.CLI_NOT_FOUND,FailureCodes.NOT_AUTHENTICATED,FailureCodes.CLI_UNSUPPORTED,FailureCodes.RATE_LIMITED).contains(result.failureCode())) return result;
            } catch(ApiException e) {
                ledger.settle(attempt,sent[0],false);store.state(attempt,"PAUSED",e.getMessage(),true);lastReason=e.getMessage();
                store.decision(spec.runId(),generation,target.executor(),"BLOCKED",lastReason);
                if(sent[0] || tools[0] || denied[0]) return RunOutcome.failure(null,"execution_paused",lastReason,List.of());
                if("budget_blocked".equals(e.code())) return RunOutcome.failure(null,e.code(),lastReason,List.of());
            } catch(RuntimeException e) {
                ledger.settle(attempt,sent[0],false);store.state(attempt,"FAILED","Falha interna; estado preservado.",true);throw e;
            }
        }
        String waitNote="";
        if(waits!=null && policy.limits().waitForRenewal()) {
            waits.register(spec.runId(),lastReason,earliestRenewal,policy);
            waitNote=earliestRenewal==null?" Aguardando: a fonte não informou a renovação.":" Aguardando renovação informada para "+earliestRenewal+".";
        }
        sink.accept(new AgentEvent.Notice("warning","execution_paused",lastReason+waitNote));
        return RunOutcome.failure(null,"execution_paused","Pausado com estado recuperável. "+lastReason+waitNote,List.of());
    }
    private RunSpec forTarget(RunSpec spec,ExecutionPolicy.Target target) {
        // A lista de leitura padrão é uma tradução interna para Claude. Uma lista explícita do agente permanece obrigatória.
        if(target.executor().equals("codex") && spec.kind().access()==RunAccess.READ_ONLY
                && store.database().read(tx->tx.scalarLong("SELECT count(*) FROM agent a JOIN run r ON r.agent_id=a.id WHERE r.id=? AND a.tools IS NULL",spec.runId()))==1) {
            return new RunSpec(spec.runId(),spec.kind(),spec.cwd(),spec.prompt(),spec.systemPrompt(),spec.model(),spec.effort(),spec.permissionMode(),null,spec.allowedTools(),spec.disallowedTools(),spec.resumeSessionId(),spec.newSessionId(),spec.maxBudgetUsd(),spec.timeout(),spec.agentName(),spec.mcpConfig());
        }
        return spec;
    }
}
