package dev.squaddesktop.execution;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import dev.squaddesktop.runs.*;
import dev.squaddesktop.shared.ApiException;
import dev.squaddesktop.testsupport.*;

class ExecutionCoordinationTest {
    @TempDir Path dir;
    private final Clock clock=Clock.fixed(Instant.parse("2026-10-15T12:00:00Z"),ZoneOffset.UTC);
    private static final RunExecutor UNUSED=(s,e,c)->RunOutcome.success(0,"ok",List.of());
    private ExecutionPolicy.Target target(String executor,boolean enabled) {return new ExecutionPolicy.Target(executor,"local",executor.equals("codex")?"fixture-model":null,enabled,true,200000,"standard");}
    private ExecutionPolicy policy(ExecutionPolicy.Mode mode,boolean reserve) {
        return new ExecutionPolicy(mode,target("claude-code",true),List.of(target("codex",reserve)),90,300,100,1000000,300);
    }
    private RunSpec queued(Fixture f) throws Exception {
        f.runs.pauseQueue();var p=f.project("p"+UUID.randomUUID());var a=f.operator();var s=f.session(p,a);
        var r=f.runs.submit(s.id(),"Objetivo e critérios originais",RunKind.EXECUTION,null).run();
        return new RunSpec(r.id(),r.kind(),Path.of(r.cwd()),r.prompt(),"Instruções autorizadas",null,null,"dontAsk",null,List.of(),List.of(),"claude-original",null,null,Duration.ofSeconds(5),a.name());
    }
    private ExecutorRouter router(Fixture f,ExecutionStore store,RunExecutor claude,RunExecutor codex) {
        return new ExecutorRouter(Map.of("claude-code",new ExecutorRouter.Adapter(ExecutorCapabilities.claude(),claude),"codex",new ExecutorRouter.Adapter(ExecutorCapabilities.codex(),codex)),
                store,new UsageLedger(f.database,clock),new PortableContext(f.database,clock),TestJson.CODEC);
    }
    private void quota(ExecutionStore store,String window,double percent,String at,String reset,String classification) {
        store.measure("claude-code","local","subscription",window,percent,10080,reset,"fixture",classification,at);
    }
    @Test void defaultUsesClaudeAndDoesNotTouchCodex() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var count=new AtomicInteger();
            assertThat(router(f,store,(s,e,c)->{count.incrementAndGet();return RunOutcome.success(0,"ok",List.of());},(s,e,c)->{throw new AssertionError();})
                    .execute(spec,e->{},new RunControl()).failureCode()).isNull();
            assertThat(count.get()).isEqualTo(1);assertThat(store.checkpoints(spec.runId())).hasSize(1);
        }
    }
    @Test void singleDisabledAndManualNeverSelectReserves() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var store=new ExecutionStore(f.database,TestJson.CODEC,clock);quota(store,"weekly",91,clock.instant().toString(),"2026-10-20T00:00:00Z","CONFIRMED");
            for(var p:List.of(policy(ExecutionPolicy.Mode.SINGLE,true),policy(ExecutionPolicy.Mode.MANUAL,true),policy(ExecutionPolicy.Mode.AUTOMATIC,false))) {
                store.savePolicy("GLOBAL","*",p);var spec=queued(f);
                var result=router(f,store,(s,e,c)->{throw new AssertionError();},(s,e,c)->{throw new AssertionError();}).execute(spec,e->{},new RunControl());
                assertThat(result.failureCode()).isEqualTo("execution_paused");
            }
        }
    }
    @Test void ninetyOnePercentRoutesToCodexWithPortableMemoryAndOwnSession() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);store.savePolicy("GLOBAL","*",policy(ExecutionPolicy.Mode.AUTOMATIC,true));
            quota(store,"weekly",91,clock.instant().toString(),"2026-10-20T00:00:00Z","CONFIRMED");
            String project=f.runs.get(spec.runId()).projectId();
            new PortableContext(f.database,clock).save(new PortableContext.Memory(null,project,"default","DECISION","Manter os critérios originais","document:decisao-1",true,null,false));
            var captured=new AtomicReference<RunSpec>();
            RunExecutor codex=(s,e,c)->{captured.set(s);e.accept(new AgentEvent.Started("codex-native","model-test",s.cwd().toString(),"never",List.of(),null,false));return RunOutcome.success(0,"continuação",List.of());};
            assertThat(router(f,store,(s,e,c)->{throw new AssertionError();},codex).execute(spec,e->{},new RunControl()).resultText()).isEqualTo("continuação");
            assertThat(captured.get().resumeSessionId()).isNull();assertThat(captured.get().newSessionId()).isNull();
            assertThat(captured.get().prompt()).contains("Manter os critérios originais","document:decisao-1","Objetivo e critérios originais");
            assertThat(f.sessions.get(f.runs.get(spec.runId()).sessionId()).claudeSessionId()).isNull();
            assertThat(store.nativeSession(f.runs.get(spec.runId()).sessionId(),target("codex",true))).isEqualTo("codex-native");
            assertThat(store.attempts(spec.runId())).singleElement().extracting(a->a.get("executor")).isEqualTo("codex");
        }
    }
    @Test void windowsAreSeparateAndOldMissingOrExpiredMeasurementsAreNotOfficialZero() {
        try(var f=new Fixture(dir,UNUSED)) {
            var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var p=policy(ExecutionPolicy.Mode.AUTOMATIC,true);
            assertThat(store.quotaBlock(target("claude-code",true),p)).isNull();
            quota(store,"short",60,clock.instant().toString(),"2026-10-16T00:00:00Z","CONFIRMED");quota(store,"weekly",60,clock.instant().toString(),"2026-10-20T00:00:00Z","CONFIRMED");
            assertThat(store.quotaBlock(target("claude-code",true),p)).isNull();
            quota(store,"old",99,"2026-10-15T11:00:00Z",null,"CONFIRMED");quota(store,"estimate",99,clock.instant().toString(),null,"ESTIMATED");quota(store,"reset",99,clock.instant().toString(),"2026-10-15T11:59:00Z","CONFIRMED");
            assertThat(store.quotaBlock(target("claude-code",true),p)).isNull();
            quota(store,"manual",91,clock.instant().toString(),null,"MANUAL");assertThat(store.quotaBlock(target("claude-code",true),p)).contains("MANUAL");
        }
    }
    @Test void incompatibleToolsContextAndQualityPauseBeforeCalling() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);
            store.savePolicy("GLOBAL","*",new ExecutionPolicy(ExecutionPolicy.Mode.SINGLE,target("codex",true),List.of(),90,300,100,100,0));
            var restricted=new RunSpec(spec.runId(),spec.kind(),spec.cwd(),spec.prompt(),spec.systemPrompt(),null,null,"dontAsk",List.of("Read"),List.of(),List.of(),null,null,null,spec.timeout(),spec.agentName());
            assertThat(router(f,store,UNUSED,(s,e,c)->{throw new AssertionError();}).execute(restricted,e->{},new RunControl()).failureCode()).isEqualTo("execution_paused");
            var small=new ExecutionPolicy.Target("codex","local",null,true,true,1024,"standard");
            store.savePolicy("GLOBAL","*",new ExecutionPolicy(ExecutionPolicy.Mode.SINGLE,small,List.of(),90,300,100,100,0));
            assertThat(router(f,store,UNUSED,(s,e,c)->{throw new AssertionError();}).execute(spec,e->{},new RunControl()).failureCode()).isEqualTo("execution_paused");
        }
    }
    @Test void cancellationAndDeniedPermissionsPreventFallbackAndLateResponses() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);store.savePolicy("GLOBAL","*",policy(ExecutionPolicy.Mode.AUTOMATIC,true));
            var events=new ArrayList<AgentEvent>();var late=new AtomicReference<Consumer<AgentEvent>>();
            RunExecutor origin=(s,e,c)->{late.set(e);e.accept(new AgentEvent.Started("origin",null,s.cwd().toString(),"dontAsk",List.of(),null,false));e.accept(new AgentEvent.PermissionDenied("Bash",null,Map.of(),"negado",null));return RunOutcome.failure(1,FailureCodes.RATE_LIMITED,"limite",List.of());};
            router(f,store,origin,(s,e,c)->{throw new AssertionError();}).execute(spec,events::add,new RunControl());
            int size=events.size();late.get().accept(new AgentEvent.Message("resposta atrasada",null,null));assertThat(events).hasSize(size);
            var cancelled=new RunControl();cancelled.cancel();router(f,store,(s,e,c)->{throw new AssertionError();},UNUSED).execute(queued(f),e->{},cancelled);
        }
    }
    @Test void noTwoLiveGenerationsAndRestartKeepsUncertainReservations() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);
            String id=store.createAttempt(spec.runId(),1,target("claude-code",true),"anthropic");
            assertThatThrownBy(()->store.createAttempt(spec.runId(),2,target("codex",true),"openai")).isInstanceOf(RuntimeException.class);
            assertThat(store.owns(id)).isTrue();store.reconcile();assertThat(store.owns(id)).isFalse();
            assertThat(store.attempts(spec.runId()).getFirst().get("state")).isEqualTo("PAUSED");
        }
    }
    @Test void usageReplayCumulativeOutOfOrderAndCacheAreNotDoubleCounted() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var ledger=new UsageLedger(f.database,clock);
            String id=store.createAttempt(spec.runId(),1,target("codex",true),"openai");
            ledger.report(id,"total","codex",new AgentEvent.Usage(null,null,null,null,null,null,null));
            ledger.report(id,"total","codex",new AgentEvent.Usage(100L,30L,50L,null,0.1,null,20L));
            ledger.report(id,"total","codex",new AgentEvent.Usage(100L,30L,50L,null,0.1,null,20L));
            ledger.report(id,"total","codex",new AgentEvent.Usage(50L,15L,25L,null,0.05,null,10L));
            assertThat(ledger.entries(null,null,null)).singleElement().satisfies(u->{assertThat(u.get("input_tokens")).isEqualTo(100L);assertThat(u.get("output_tokens")).isEqualTo(30L);assertThat(u.get("estimated_micros")).isEqualTo(100000L);assertThat(u.get("reconciled_micros")).isNull();});
        }
    }
    @Test void concurrentAdmissionHonorsOneGlobalBudgetAcrossExecutors() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var a=queued(f);var b=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var ledger=new UsageLedger(f.database,clock);var p=policy(ExecutionPolicy.Mode.AUTOMATIC,true);
            ledger.saveBudget(new UsageLedger.Budget(null,"GLOBAL","*","2026-10-15T00:00:00Z","2026-10-16T00:00:00Z","America/Sao_Paulo",150L,null,"USD",true,"RESERVE"));
            String one=store.createAttempt(a.runId(),1,target("claude-code",true),"anthropic"),two=store.createAttempt(b.runId(),1,target("codex",true),"openai");
            var success=new AtomicInteger();var start=new CountDownLatch(1);
            var pool=Executors.newFixedThreadPool(2);
            try {
                var futures=List.of(pool.submit(()->admit(start,ledger,one,a.runId(),target("claude-code",true),p,success)),pool.submit(()->admit(start,ledger,two,b.runId(),target("codex",true),p,success)));
                start.countDown();for(var future:futures) future.get(5,TimeUnit.SECONDS);
            } finally {pool.shutdownNow();}
            assertThat(success.get()).isEqualTo(1);assertThat(ledger.budgets().getFirst().get("committed_tokens")).isEqualTo(100L);
            store.reconcile();assertThat(ledger.budgets().getFirst().get("committed_tokens")).isEqualTo(100L);
        }
    }
    private void admit(CountDownLatch latch,UsageLedger ledger,String id,String run,ExecutionPolicy.Target target,ExecutionPolicy p,AtomicInteger successes) {
        try {latch.await();ledger.reserve(id,run,target,p);successes.incrementAndGet();} catch(ApiException expected) {assertThat(expected.code()).isEqualTo("budget_blocked");} catch(InterruptedException e) {Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
    @Test void unknownCostsBlockOrRemainReservedAndFallbackDoesNotResetThem() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var ledger=new UsageLedger(f.database,clock);var p=policy(ExecutionPolicy.Mode.AUTOMATIC,true);
            ledger.saveBudget(new UsageLedger.Budget(null,"GLOBAL","*","2026-10-15T00:00:00Z","2026-10-16T00:00:00Z","UTC",null,1500000L,"USD",true,"RESERVE"));
            String id=store.createAttempt(spec.runId(),1,target("codex",true),"openai");ledger.reserve(id,spec.runId(),target("codex",true),p);
            ledger.report(id,"total","codex",new AgentEvent.Usage(10L,5L,null,null,null,null,null));ledger.settle(id,true,true);store.state(id,"COMPLETED",null,true);
            String next=store.createAttempt(spec.runId(),2,target("claude-code",true),"anthropic");
            assertThatThrownBy(()->ledger.reserve(next,spec.runId(),target("claude-code",true),p)).isInstanceOf(ApiException.class);
            assertThat(ledger.budgets().getFirst().get("committed_micros")).isEqualTo(1000000L);
        }
    }
    @Test void pricesUseEffectiveDatesAndOverlappingCacheIsExcluded() {
        try(var f=new Fixture(dir,UNUSED)) {
            var catalog=new PriceCatalog(f.database,clock);
            catalog.save(new PriceCatalog.Price("codex","m","EQUIVALENT","USD","2026-01-01T00:00:00Z","2026-10-01T00:00:00Z","1","2","0.1","fixture-old"));
            catalog.save(new PriceCatalog.Price("codex","m","EQUIVALENT","USD","2026-10-01T00:00:00Z",null,"2","4","0.2","fixture-new"));
            assertThat(PriceCatalog.estimateMicros("1","2","0.1",100,20,50,true)).isEqualTo(95);
            assertThat(catalog.list()).hasSize(2);
            assertThatThrownBy(()->catalog.save(new PriceCatalog.Price("codex","m","EQUIVALENT","USD","2026-09-01T00:00:00Z",null,"3","4","0.5","overlap"))).isInstanceOf(ApiException.class);
        }
    }
    @Test void localDailyBudgetRenewsInItsTimezoneWithoutDeletingPreviousWindow() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var ledger=new UsageLedger(f.database,clock);
            ledger.saveBudget(new UsageLedger.Budget(null,"GLOBAL","*",null,null,"America/Sao_Paulo",100L,null,"USD",true,"RESERVE","DAY"));
            var first=queued(f);String one=store.createAttempt(first.runId(),1,target("claude-code",true),"anthropic");ledger.reserve(one,first.runId(),target("claude-code",true),policy(ExecutionPolicy.Mode.SINGLE,false));
            var tomorrow=new UsageLedger(f.database,Clock.offset(clock,Duration.ofDays(1)));
            var second=queued(f);String two=store.createAttempt(second.runId(),1,target("codex",true),"openai");tomorrow.reserve(two,second.runId(),target("codex",true),policy(ExecutionPolicy.Mode.SINGLE,false));
            assertThat(tomorrow.budgets()).hasSize(2).allSatisfy(b->assertThat(b.get("committed_tokens")).isEqualTo(100L));
            assertThat(tomorrow.budgets()).extracting(b->b.get("starts_at")).contains("2026-10-15T03:00:00Z","2026-10-16T03:00:00Z");
        }
    }
    @Test void manualInvoiceReconcilesTheSameAttemptWithoutDuplicatingLaterUsage() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var ledger=new UsageLedger(f.database,clock);var spec=queued(f);
            ledger.saveBudget(new UsageLedger.Budget(null,"GLOBAL","*","2026-10-15T00:00:00Z","2026-10-16T00:00:00Z","UTC",null,2000000L,"USD",true,"RESERVE"));
            String id=store.createAttempt(spec.runId(),1,target("codex",true),"openai");ledger.reserve(id,spec.runId(),target("codex",true),policy(ExecutionPolicy.Mode.SINGLE,false));
            ledger.reconcileMoney(id,200000,"invoice:manual-test");ledger.report(id,"total","codex",new AgentEvent.Usage(10L,5L,null,null,0.1,null,null));
            assertThat(ledger.entries(null,null,null)).singleElement().satisfies(u->{assertThat(u.get("reconciled_micros")).isEqualTo(200000L);assertThat(u.get("cost_classification")).isEqualTo("MANUAL");});
            assertThat(ledger.budgets().getFirst().get("committed_micros")).isEqualTo(200000L);
        }
    }
    @Test void unavailableCodexCanUseAnExplicitlyRegisteredCompatibleSecondReserve() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var spec=queued(f);
            var third=new ExecutionPolicy.Target("fixture-third","local","capable-model",true,true,200000,"standard");
            store.savePolicy("GLOBAL","*",new ExecutionPolicy(ExecutionPolicy.Mode.AUTOMATIC,target("claude-code",true),List.of(target("codex",true),third),90,300,100,100,300));
            quota(store,"weekly",91,clock.instant().toString(),null,"CONFIRMED");
            var caps=new ExecutorCapabilities("fixture-third","fixture-provider",true,true,true,true,true,true,true,true,true,true,true,false,true,List.of());
            var router=new ExecutorRouter(Map.of("codex",new ExecutorRouter.Adapter(ExecutorCapabilities.codex(),(s,e,c)->RunOutcome.failure(null,FailureCodes.CLI_NOT_FOUND,"indisponível",List.of())),
                    "fixture-third",new ExecutorRouter.Adapter(caps,(s,e,c)->{assertThat(s.prompt()).contains("Objetivo e critérios originais");return RunOutcome.success(0,"segunda reserva",List.of());})),store,new UsageLedger(f.database,clock),new PortableContext(f.database,clock),TestJson.CODEC);
            assertThat(router.execute(spec,e->{},new RunControl()).resultText()).isEqualTo("segunda reserva");
            assertThat(store.attempts(spec.runId())).hasSize(2).allSatisfy(a->assertThat(a.get("ended_at")).isNotNull());
        }
    }
    @Test void userPauseAndUnconfirmedWriterNeverTriggerAnotherExecutor() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var store=new ExecutionStore(f.database,TestJson.CODEC,clock);store.savePolicy("GLOBAL","*",policy(ExecutionPolicy.Mode.AUTOMATIC,true));
            var paused=new RunControl();paused.pauseRouting();
            assertThat(router(f,store,(s,e,c)->{throw new AssertionError();},UNUSED).execute(queued(f),e->{},paused).failureCode()).isEqualTo("execution_paused");
            var outcome=router(f,store,(s,e,c)->RunOutcome.failure(null,"writer_unconfirmed","escritor ativo",List.of()),(s,e,c)->{throw new AssertionError();}).execute(queued(f),e->{},new RunControl());
            assertThat(outcome.failureCode()).isEqualTo("writer_unconfirmed");
        }
    }
    @Test void codexConversationUsesReadOnlySandboxForExecutorNativeAgents() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var queued=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);
            store.savePolicy("GLOBAL","*",new ExecutionPolicy(ExecutionPolicy.Mode.SINGLE,target("codex",true),List.of(),90,300,100,100,300));
            var chat=new RunSpec(queued.runId(),RunKind.CHAT,queued.cwd(),"analisar",queued.systemPrompt(),null,null,"dontAsk",List.of("Read","Glob","Grep"),List.of(),List.of(),null,null,null,queued.timeout(),queued.agentName());
            RunExecutor nativeExecutor=(s,e,c)->{assertThat(s.kind().access()).isEqualTo(RunAccess.READ_ONLY);assertThat(s.tools()).isNull();return RunOutcome.success(0,"conversa",List.of());};
            assertThat(router(f,store,UNUSED,nativeExecutor).execute(chat,e->{},new RunControl()).resultText()).isEqualTo("conversa");
        }
    }
    @Test void deletingConversationNeverRefundsAlreadyCommittedGlobalExpense() throws Exception {
        try(var f=new Fixture(dir,UNUSED)) {
            var spec=queued(f);var store=new ExecutionStore(f.database,TestJson.CODEC,clock);var ledger=new UsageLedger(f.database,clock);
            ledger.saveBudget(new UsageLedger.Budget(null,"GLOBAL","*","2026-10-15T00:00:00Z","2026-10-16T00:00:00Z","UTC",1000L,2000000L,"USD",true,"RESERVE"));
            String id=store.createAttempt(spec.runId(),1,target("codex",true),"openai");ledger.reserve(id,spec.runId(),target("codex",true),policy(ExecutionPolicy.Mode.SINGLE,false));
            ledger.report(id,"total","codex",new AgentEvent.Usage(100L,50L,null,null,0.25,null,null));ledger.settle(id,true,true);store.state(id,"COMPLETED",null,true);
            String session=f.runs.get(spec.runId()).sessionId();f.runs.cancel(spec.runId());f.sessions.delete(session);
            assertThat(ledger.budgets().getFirst().get("committed_micros")).isEqualTo(250000L);
            assertThat(ledger.budgets().getFirst().get("committed_tokens")).isEqualTo(150L);
        }
    }
}
