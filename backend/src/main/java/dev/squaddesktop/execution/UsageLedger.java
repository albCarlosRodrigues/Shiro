package dev.squaddesktop.execution;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.persistence.Tx;
import dev.squaddesktop.runs.AgentEvent;
import dev.squaddesktop.shared.ApiException;
import dev.squaddesktop.shared.Ids;

/** Admissão e conciliação com unidades inteiras; valores ausentes continuam desconhecidos. */
public final class UsageLedger {
    public record Budget(String id, String scope, String scopeId, String startsAt, String endsAt, String timezone,
            Long tokenLimit, Long moneyLimitMicros, String currency, boolean hard, String unknownCost, String period) {
        public Budget(String id,String scope,String scopeId,String startsAt,String endsAt,String timezone,Long tokenLimit,Long moneyLimitMicros,String currency,boolean hard,String unknownCost) {
            this(id,scope,scopeId,startsAt,endsAt,timezone,tokenLimit,moneyLimitMicros,currency,hard,unknownCost,null);
        }
    }
    private final Database db;
    private final Clock clock;
    public UsageLedger(Database db, Clock clock) { this.db=db; this.clock=clock; }
    public Budget saveBudget(Budget b) {
        if (b.scope() == null || !List.of("GLOBAL","PROJECT","ACCOUNT","TASK").contains(b.scope())
                || b.scopeId() == null || b.scopeId().length() > 100 || !"USD".equals(b.currency())
                || (b.tokenLimit() == null && b.moneyLimitMicros() == null)
                || (b.tokenLimit() != null && b.tokenLimit() < 0) || (b.moneyLimitMicros() != null && b.moneyLimitMicros() < 0)
                || !List.of("BLOCK","RESERVE").contains(b.unknownCost()))
            throw ApiException.invalid("invalid_budget","Orçamento inválido. Use USD e um intervalo explícito de renovação.");
        ZoneId.of(b.timezone());
        String id = b.id() == null ? Ids.newId() : b.id();
        if(b.period()!=null && !b.period().equals("MISSION")) {
            if(!List.of("DAY","WEEK","MONTH").contains(b.period())) throw ApiException.invalid("invalid_period","Escolha dia, semana, mês ou missão.");
            db.writeVoid(tx->{
                tx.update("INSERT INTO budget_schedule(id,scope,scope_id,period,timezone,token_limit,money_limit_micros,currency,hard,unknown_cost,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",id,b.scope(),b.scopeId(),b.period(),b.timezone(),b.tokenLimit(),b.moneyLimitMicros(),b.currency(),b.hard(),b.unknownCost(),clock.instant().toString());
                renew(tx);
            });
            return new Budget(id,b.scope(),b.scopeId(),null,null,b.timezone(),b.tokenLimit(),b.moneyLimitMicros(),b.currency(),b.hard(),b.unknownCost(),b.period());
        }
        if(b.startsAt()==null || b.endsAt()==null || !Instant.parse(b.startsAt()).isBefore(Instant.parse(b.endsAt()))) throw ApiException.invalid("invalid_window","Defina início e fim da missão.");
        // Uma janela já utilizada é imutável: criar outra preserva o histórico e as reservas.
        db.writeVoid(tx -> tx.update("INSERT INTO local_budget(id,scope,scope_id,starts_at,ends_at,timezone,token_limit,money_limit_micros,currency,hard,unknown_cost,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", id,b.scope(),b.scopeId(),b.startsAt(),b.endsAt(),b.timezone(),
                b.tokenLimit(),b.moneyLimitMicros(),b.currency(),b.hard(),b.unknownCost(),clock.instant().toString()));
        return new Budget(id,b.scope(),b.scopeId(),b.startsAt(),b.endsAt(),b.timezone(),b.tokenLimit(),b.moneyLimitMicros(),b.currency(),b.hard(),b.unknownCost());
    }
    public void reserve(String attempt, String run, ExecutionPolicy.Target target, ExecutionPolicy policy) {
        db.writeVoid(tx -> {
            renew(tx);
            String now = clock.instant().toString();
            var scopes=tx.queryOne("SELECT r.project_id,coalesce(s.feature_id,r.session_id) AS task_id FROM run r JOIN session s ON s.id=r.session_id WHERE r.id=?", r -> List.of(r.str("project_id"),r.str("task_id")), run).orElseThrow();
            var budgets = tx.query("SELECT * FROM local_budget WHERE julianday(starts_at)<=julianday(?) AND julianday(ends_at)>julianday(?) AND (scope='GLOBAL' OR (scope='PROJECT' AND scope_id=?) OR (scope='TASK' AND scope_id=?) OR (scope='ACCOUNT' AND scope_id=?))",
                    r -> ExecutionStore.map(r,"id","hard","token_limit","money_limit_micros","unknown_cost"),now,now,scopes.get(0),scopes.get(1),target.executor()+":"+target.account());
            for (var b:budgets) {
                String id=(String)b.get("id");
                var used=totals(tx,id);
                Long tokenLimit=(Long)b.get("token_limit"), moneyLimit=(Long)b.get("money_limit_micros");
                boolean exceeded=(tokenLimit!=null && (policy.reserveTokens()==0 || Math.addExact(used[0],policy.reserveTokens())>tokenLimit))
                        || (moneyLimit!=null && (policy.reserveMicros()==0 || "BLOCK".equals(b.get("unknown_cost")) || Math.addExact(used[1],policy.reserveMicros())>moneyLimit));
                if (((Number)b.get("hard")).intValue()!=0 && exceeded)
                    throw ApiException.conflict("budget_blocked","Teto rígido ou custo desconhecido bloqueou a chamada no orçamento " + id + ".");
                tx.update("INSERT INTO budget_reservation VALUES(?,?,?,?,?)",id,attempt,policy.reserveTokens(),policy.reserveMicros(),"RESERVED");
            }
        });
    }
    private void renew(Tx tx) {
        for(var schedule:tx.query("SELECT * FROM budget_schedule",r->ExecutionStore.map(r,"id","scope","scope_id","period","timezone","token_limit","money_limit_micros","currency","hard","unknown_cost"))) {
            var date=clock.instant().atZone(ZoneId.of((String)schedule.get("timezone"))).toLocalDate();
            String period=(String)schedule.get("period");
            if(period.equals("WEEK")) date=date.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
            if(period.equals("MONTH")) date=date.withDayOfMonth(1);
            var next=period.equals("MONTH")?date.plusMonths(1):period.equals("WEEK")?date.plusWeeks(1):date.plusDays(1);
            String start=date.atStartOfDay(ZoneId.of((String)schedule.get("timezone"))).toInstant().toString();
            String end=next.atStartOfDay(ZoneId.of((String)schedule.get("timezone"))).toInstant().toString();
            tx.update("INSERT OR IGNORE INTO local_budget VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",schedule.get("id")+":"+start,schedule.get("scope"),schedule.get("scope_id"),start,end,schedule.get("timezone"),schedule.get("token_limit"),schedule.get("money_limit_micros"),schedule.get("currency"),schedule.get("hard"),schedule.get("unknown_cost"),clock.instant().toString(),schedule.get("id"));
        }
    }
    private long[] totals(Tx tx, String budget) {
        var rows = tx.query("SELECT r.tokens,r.money_micros,r.state,a.executor,r.attempt_id FROM budget_reservation r JOIN execution_attempt a ON a.id=r.attempt_id WHERE r.budget_id=?",
                r -> ExecutionStore.map(r,"tokens","money_micros","state","executor","attempt_id"),budget);
        long tokens=tx.scalarLong("SELECT coalesce(sum(tokens),0) FROM budget_archived_charge WHERE budget_id=?",budget);
        long money=tx.scalarLong("SELECT coalesce(sum(money_micros),0) FROM budget_archived_charge WHERE budget_id=?",budget);
        for(var row:rows) {
            String attempt=(String)row.get("attempt_id");
            long measuredTokens=tx.scalarLong("SELECT coalesce(sum(coalesce(input_tokens,0)+coalesce(output_tokens,0)+CASE WHEN source='claude-code' THEN coalesce(cache_read_tokens,0)+coalesce(cache_creation_tokens,0) ELSE 0 END),0) FROM usage_entry WHERE attempt_id=?",attempt);
            long measuredMoney=tx.scalarLong("SELECT coalesce(sum(coalesce(reconciled_micros,estimated_micros,0)),0) FROM usage_entry WHERE attempt_id=?",attempt);
            boolean pending=!"RECONCILED".equals(row.get("state"));
            tokens=Math.addExact(tokens,pending?Math.max(measuredTokens,((Number)row.get("tokens")).longValue()):measuredTokens);
            money=Math.addExact(money,pending?Math.max(measuredMoney,((Number)row.get("money_micros")).longValue()):measuredMoney);
        }
        return new long[]{tokens,money};
    }
    /** Totais por fonte/tentativa: replay e relatórios acumulados não criam despesas adicionais. */
    public void report(String attempt, String eventId, String source, AgentEvent.Usage u) {
        Long micros = u.costUsd() == null ? null : BigDecimal.valueOf(u.costUsd()).movePointRight(6).setScale(0,RoundingMode.CEILING).longValueExact();
        if ((micros!=null && micros<0) || negative(u.inputTokens()) || negative(u.outputTokens()) || negative(u.cacheReadTokens()) || negative(u.cacheCreationTokens()))
            throw ApiException.invalid("invalid_usage","Consumo negativo recebido do executor.");
        db.writeVoid(tx -> {
            tx.update("INSERT INTO usage_entry(attempt_id,event_id,input_tokens,output_tokens,cache_read_tokens,cache_creation_tokens,estimated_micros,currency,source,classification,duration_ms,collected_at) VALUES(?,?,?,?,?,?,?,'USD',?,'CONFIRMED',?,?) ON CONFLICT(attempt_id,event_id) DO UPDATE SET input_tokens=coalesce(max(input_tokens,excluded.input_tokens),input_tokens,excluded.input_tokens),output_tokens=coalesce(max(output_tokens,excluded.output_tokens),output_tokens,excluded.output_tokens),cache_read_tokens=coalesce(max(cache_read_tokens,excluded.cache_read_tokens),cache_read_tokens,excluded.cache_read_tokens),cache_creation_tokens=coalesce(max(cache_creation_tokens,excluded.cache_creation_tokens),cache_creation_tokens,excluded.cache_creation_tokens),estimated_micros=coalesce(max(estimated_micros,excluded.estimated_micros),estimated_micros,excluded.estimated_micros),duration_ms=excluded.duration_ms,collected_at=excluded.collected_at",
                    attempt,eventId,u.inputTokens(),u.outputTokens(),u.cacheReadTokens(),u.cacheCreationTokens(),micros,source,u.durationMs(),clock.instant().toString());
            if(micros==null && u.inputTokens()!=null && u.outputTokens()!=null && (u.cacheCreationTokens()==null || u.cacheCreationTokens()==0)) {
                var price=tx.queryOne("SELECT p.* FROM model_price p JOIN execution_attempt a ON a.executor=p.executor AND a.model=p.model WHERE a.id=? AND julianday(p.valid_from)<=julianday(a.started_at) AND (p.valid_until IS NULL OR julianday(p.valid_until)>julianday(a.started_at)) AND p.modality='EQUIVALENT' ORDER BY julianday(p.valid_from) DESC LIMIT 1",
                        r->ExecutionStore.map(r,"id","input_per_million","output_per_million","cached_per_million"),attempt);
                if(price.isPresent()) {
                    var p=price.get();
                    if(u.cacheReadTokens()==null || u.cacheReadTokens()==0 || p.get("cached_per_million")!=null) {
                        long estimate=PriceCatalog.estimateMicros((String)p.get("input_per_million"),(String)p.get("output_per_million"),(String)p.get("cached_per_million"),u.inputTokens(),u.outputTokens(),u.cacheReadTokens()==null?0:u.cacheReadTokens(),"codex".equals(source));
                        tx.update("UPDATE usage_entry SET estimated_micros=coalesce(max(estimated_micros,?),?),price_id=coalesce(price_id,?) WHERE attempt_id=? AND event_id=?",estimate,estimate,p.get("id"),attempt,eventId);
                    }
                }
            }
            tx.update("UPDATE usage_entry SET cost_classification=CASE WHEN reconciled_micros IS NOT NULL THEN 'MANUAL' WHEN estimated_micros IS NOT NULL THEN 'ESTIMATED' ELSE 'UNAVAILABLE' END WHERE attempt_id=? AND event_id=?",attempt,eventId);
        });
    }
    private static boolean negative(Long n) { return n!=null && n<0; }
    public void settle(String attempt, boolean sent, boolean certain) {
        db.writeVoid(tx -> {
            if (!sent) tx.update("DELETE FROM budget_reservation WHERE attempt_id=?",attempt);
            else {
                long knownTokens = tx.scalarLong("SELECT count(*) FROM usage_entry WHERE attempt_id=? AND input_tokens IS NOT NULL AND output_tokens IS NOT NULL",attempt);
                long knownMoney = tx.scalarLong("SELECT count(*) FROM usage_entry WHERE attempt_id=? AND (estimated_micros IS NOT NULL OR reconciled_micros IS NOT NULL)",attempt);
                tx.update("UPDATE budget_reservation SET state=CASE WHEN ?=1 AND (?=1 OR budget_id IN (SELECT id FROM local_budget WHERE token_limit IS NULL)) AND (budget_id IN (SELECT id FROM local_budget WHERE money_limit_micros IS NULL) OR ?=1) THEN 'RECONCILED' ELSE 'UNCERTAIN' END WHERE attempt_id=?",certain,knownTokens>0,knownMoney>0,attempt);
            }
        });
    }
    public void reconcileMoney(String attempt,long micros,String source) {
        if(micros<0 || source==null || source.isBlank() || source.length()>2000) throw ApiException.invalid("invalid_reconciliation","Informe valor não negativo e referência da conciliação manual.");
        db.writeVoid(tx->{
            if(tx.scalarLong("SELECT count(*) FROM execution_attempt WHERE id=?",attempt)!=1) throw ApiException.notFound("Tentativa",attempt);
            tx.update("INSERT INTO usage_entry(attempt_id,event_id,reconciled_micros,currency,source,classification,cost_classification,billing_type,reconciliation_source,collected_at) VALUES(?,'total',?,'USD','manual','UNAVAILABLE','MANUAL','API',?,?) ON CONFLICT(attempt_id,event_id) DO UPDATE SET reconciled_micros=excluded.reconciled_micros,cost_classification='MANUAL',billing_type='API',reconciliation_source=excluded.reconciliation_source",attempt,micros,source,clock.instant().toString());
        });
        settle(attempt,true,true);
    }
    public List<Map<String,Object>> budgets() {
        db.writeVoid(this::renew);
        return db.read(tx -> tx.query("SELECT * FROM local_budget ORDER BY created_at DESC",r -> {
            var m=ExecutionStore.map(r,"id","scope","scope_id","starts_at","ends_at","timezone","token_limit","money_limit_micros","currency","hard","unknown_cost");
            long[] t=totals(tx,r.str("id"));m.put("committed_tokens",t[0]);m.put("committed_micros",t[1]);
            m.put("in_flight_micros",tx.scalarLong("SELECT coalesce(sum(money_micros),0) FROM budget_reservation WHERE budget_id=? AND state='RESERVED'",r.str("id")));
            m.put("uncertain_micros",tx.scalarLong("SELECT coalesce(sum(money_micros),0) FROM budget_reservation WHERE budget_id=? AND state='UNCERTAIN'",r.str("id"))
                    +tx.scalarLong("SELECT coalesce(sum(money_micros),0) FROM budget_archived_charge WHERE budget_id=? AND state<>'RECONCILED'",r.str("id")));return m;
        }));
    }
    public List<Map<String,Object>> entries(String project, String from, String to) {
        return db.read(tx -> tx.query("SELECT u.*,a.run_id,a.executor,a.provider,a.account,a.model,r.project_id,r.agent_id,r.session_id FROM usage_entry u JOIN execution_attempt a ON a.id=u.attempt_id JOIN run r ON r.id=a.run_id WHERE (? IS NULL OR r.project_id=?) AND (? IS NULL OR julianday(u.collected_at)>=julianday(?)) AND (? IS NULL OR julianday(u.collected_at)<julianday(?)) ORDER BY julianday(u.collected_at) DESC LIMIT 10000",
                r -> ExecutionStore.map(r,"attempt_id","event_id","run_id","session_id","project_id","agent_id","executor","provider","account","model","input_tokens","output_tokens","cache_read_tokens","cache_creation_tokens","estimated_micros","reconciled_micros","currency","source","classification","duration_ms","collected_at","price_id","cost_classification","billing_type","reconciliation_source"),project,project,from,from,to,to));
    }
}
