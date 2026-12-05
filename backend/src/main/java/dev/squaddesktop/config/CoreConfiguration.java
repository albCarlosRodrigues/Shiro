package dev.squaddesktop.config;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.logging.Logger;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import dev.squaddesktop.agents.AgentService;
import dev.squaddesktop.claude.ClaudeEnvironment;
import dev.squaddesktop.claude.ClaudeLocator;
import dev.squaddesktop.claude.ClaudeRunExecutor;
import dev.squaddesktop.claude.ProcessLauncher;
import dev.squaddesktop.demo.DemoRunExecutor;
import dev.squaddesktop.documents.DocumentService;
import dev.squaddesktop.execution.*;
import dev.squaddesktop.features.FeatureRunner;
import dev.squaddesktop.features.FeatureService;
import dev.squaddesktop.features.GitWorkspace;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.persistence.Migrator;
import dev.squaddesktop.planning.PlanningService;
import dev.squaddesktop.planning.ProposalService;
import dev.squaddesktop.plans.PlanService;
import dev.squaddesktop.projects.ProjectService;
import dev.squaddesktop.runs.EventBus;
import dev.squaddesktop.runs.EventStore;
import dev.squaddesktop.runs.ProjectSignals;
import dev.squaddesktop.runs.RunOrchestrator;
import dev.squaddesktop.sessions.SessionService;
import dev.squaddesktop.settings.SettingsService;
import dev.squaddesktop.shared.JsonCodec;
import dev.squaddesktop.squads.SquadMembers;
import dev.squaddesktop.squads.SquadService;
import dev.squaddesktop.system.SampleData;
import dev.squaddesktop.system.WorkspaceTransfer;
import dev.squaddesktop.workspace.UiStateStore;
import tools.jackson.databind.json.JsonMapper;

/**
 * Monta o núcleo. As classes de regra não dependem do Spring: são criadas aqui, o que mantém os testes
 * de regra rápidos e sem contexto de aplicação.
 */
@Configuration(proxyBeanMethods = false)
public class CoreConfiguration {

    private static final Logger LOG = Logger.getLogger(CoreConfiguration.class.getName());

    @Bean
    SquadSettings squadSettings(Environment env) {
        return SquadSettings.from(env);
    }

    @Bean
    SquadPaths squadPaths(SquadSettings settings) {
        SquadPaths paths = SquadPaths.resolve(settings.dataDir());
        paths.create();
        return paths;
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    JsonCodec jsonCodec(JsonMapper mapper) {
        return new JacksonJsonCodec(mapper);
    }

    /**
     * Trava exclusiva da pasta de dados. O banco depende dela: só abre depois de pegá-la e fecha antes de ela ser
     * solta. Se o serviço anterior ainda estiver encerrando, espera até {@code squad.data-lock-wait-ms} (15 s).
     */
    @Bean(destroyMethod = "close")
    DataDirLock dataDirLock(SquadPaths paths, Environment env) {
        long waitMs = env.getProperty("squad.data-lock-wait-ms", Long.class, 15_000L);
        return DataDirLock.acquire(paths.dataDir(), Duration.ofMillis(waitMs));
    }

    /** Abre o banco e aplica as migrações; antes de migrar um banco existente, guarda uma cópia em backups/. */
    @Bean(destroyMethod = "close")
    Database database(SquadPaths paths, DataDirLock dataDirLock, Clock clock) {
        boolean existed = java.nio.file.Files.exists(paths.database());
        Database database = new Database(paths.database());
        Migrator migrator = new Migrator(database, clock);
        int current = migrator.currentVersion();
        if (existed && current > 0 && current < migrator.latestVersion()) {
            java.nio.file.Path copy = paths.backups().resolve("antes-da-migracao-v" + current + "-" + clock.millis() + ".db");
            database.snapshotTo(copy);
            LOG.info("Cópia do banco antes da migração: " + copy);
        }
        List<Migrator.Applied> applied = migrator.migrate();
        if (!applied.isEmpty()) {
            LOG.info("Migrações aplicadas: " + applied);
        }
        return database;
    }

    @Bean
    SettingsService settingsService(Database database, Clock clock) {
        return new SettingsService(database, clock);
    }

    @Bean
    UiStateStore uiStateStore(Database database, JsonCodec json, Clock clock) {
        return new UiStateStore(database, json, clock);
    }

    @Bean
    DocumentService documentService(Database database, Clock clock) {
        return new DocumentService(database, clock);
    }

    @Bean
    ProjectService projectService(Database database, Clock clock, DocumentService documents, SquadPaths paths) {
        return new ProjectService(database, clock, documents, paths.dataDir());
    }

    @Bean
    AgentService agentService(Database database, JsonCodec json, Clock clock) {
        return new AgentService(database, json, clock);
    }

    @Bean
    SquadService squadService(Database database, AgentService agents, Clock clock) {
        return new SquadService(database, agents, clock);
    }

    @Bean
    SessionService sessionService(Database database, Clock clock) {
        return new SessionService(database, clock);
    }

    @Bean
    ClaudeEnvironment claudeEnvironment(SettingsService settings, JsonCodec json, Clock clock) {
        return new ClaudeEnvironment(new ClaudeLocator(), settings, json, clock);
    }

    @Bean
    EventStore eventStore(Database database) {
        return new EventStore(database);
    }

    @Bean
    EventBus eventBus() {
        return new EventBus();
    }

    @Bean(destroyMethod = "close")
    RunOrchestrator runOrchestrator(Database database, Clock clock, JsonCodec json, SettingsService settings,
            ProjectService projects, AgentService agents, SessionService sessions, DocumentService documents,
            ClaudeEnvironment claude, EventStore store, EventBus bus, SquadPaths paths, SquadSettings squad, ExecutorRouter router) {
        return new RunOrchestrator(database, clock, json, settings, projects, agents, sessions, documents,
                router,
                new DemoRunExecutor(Duration.ofMillis(squad.demoStepMillis())), store, bus, paths.scratch());
    }

    @Bean
    ExecutionStore executionStore(Database database, JsonCodec json, Clock clock) {
        return new ExecutionStore(database, json, clock);
    }

    @Bean
    UsageLedger usageLedger(Database database, Clock clock) { return new UsageLedger(database, clock); }

    @Bean
    PriceCatalog priceCatalog(Database database,Clock clock) {return new PriceCatalog(database,clock);}

    @Bean
    PortableContext portableContext(Database database, Clock clock) { return new PortableContext(database, clock); }

    @Bean
    ContextLibrary contextLibrary(Database db,JsonCodec json,Clock clock,AgentService agents) {
        ContextLibrary library=new ContextLibrary(db,json,clock,agents);library.seed();return library;
    }

    @Bean
    McpConfiguration mcpConfiguration(ProjectService projects,JsonCodec json,Clock clock) {return new McpConfiguration(projects,json,clock);}

    @Bean
    CodexRunExecutor codexExecutor(Database database, JsonCodec json, ExecutionStore store,SquadPaths paths) {
        var executor=new CodexRunExecutor(() -> new CodexLocator().locate(database.read(tx ->
                tx.scalarString("SELECT value FROM app_setting WHERE key='codexPath'"))), json, store, ProcessLauncher.SYSTEM);
        var support=new CodexProtocolSupport(paths.temp());executor.requireSandboxSupport(support::restrictedReads);return executor;
    }

    @Bean
    ExecutorRouter executorRouter(ClaudeEnvironment claude, JsonCodec json, SquadPaths paths,
            ExecutionStore store, UsageLedger ledger, PortableContext context, CodexRunExecutor codex, ContextLibrary library,McpConfiguration mcp,TaskWaits waits) {
        ExecutorRouter router=new ExecutorRouter(java.util.Map.of(
                "claude-code", new ExecutorRouter.Adapter(ExecutorCapabilities.claude(),new ClaudeRunExecutor(claude,json,ProcessLauncher.SYSTEM,paths.temp())),
                "codex",new ExecutorRouter.Adapter(ExecutorCapabilities.codex(),codex)),store,ledger,context,json);
        router.setLibrary(library);router.setMcp(mcp);router.setWaits(waits);return router;
    }

    @Bean(destroyMethod = "close")
    TaskWaits taskWaits(Database database, Clock clock) {
        TaskWaits waits = new TaskWaits(database, clock);
        waits.start(Duration.ofSeconds(30));
        return waits;
    }

    @Bean
    SampleData sampleData(Database database, AgentService agents, SquadService squads, ProjectService projects,
            DocumentService documents, SessionService sessions) {
        return new SampleData(database, agents, squads, projects, documents, sessions);
    }

    @Bean
    ProjectSignals projectSignals(EventBus bus, Clock clock, JsonCodec json) {
        return new ProjectSignals(bus, clock, json);
    }

    @Bean
    SquadMembers squadMembers(SquadService squads, AgentService agents) {
        return new SquadMembers(squads, agents);
    }

    @Bean
    GitWorkspace gitWorkspace() {
        return new GitWorkspace();
    }

    @Bean
    FeatureService featureService(Database database, Clock clock, JsonCodec json, AgentService agents, ProjectSignals signals) {
        return new FeatureService(database, clock, json, agents, signals);
    }

    @Bean
    PlanService planService(Database database, Clock clock, JsonCodec json, ProjectService projects, SquadMembers members,
            FeatureService features, ProjectSignals signals) {
        return new PlanService(database, clock, json, projects, members, features, signals);
    }

    @Bean
    ProposalService proposalService(Database database, Clock clock, DocumentService documents, ProjectSignals signals) {
        return new ProposalService(database, clock, documents, signals);
    }

    @Bean
    FeatureRunner featureRunner(Database database, Clock clock, JsonCodec json, FeatureService features, ProjectService projects,
            AgentService agents, SquadMembers members, SessionService sessions, RunOrchestrator runs, SettingsService settings,
            GitWorkspace git, ProjectSignals signals, SquadPaths paths) {
        return new FeatureRunner(database, clock, json, features, projects, agents, members, sessions, runs, settings, git, signals,
                paths.dataDir().resolve("worktrees"));
    }

    @Bean
    PlanningService planningService(Database database, Clock clock, JsonCodec json, ProjectService projects, AgentService agents,
            SquadMembers members, SessionService sessions, RunOrchestrator runs, SettingsService settings, ProposalService proposals,
            PlanService plans, ProjectSignals signals) {
        return new PlanningService(database, clock, json, projects, agents, members, sessions, runs, settings, proposals, plans, signals);
    }

    @Bean
    WorkspaceTransfer workspaceTransfer(Database database, Clock clock, SquadPaths paths, SquadSettings squad, RunOrchestrator runs) {
        return new WorkspaceTransfer(database, clock, paths.backups(), squad.appVersion(), runs);
    }
}
