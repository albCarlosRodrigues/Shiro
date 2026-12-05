package dev.squaddesktop.execution;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.runs.RunSpec;
import dev.squaddesktop.shared.ApiException;
import dev.squaddesktop.shared.Ids;

/** Recuperação textual local, com fontes versionadas e omissões explícitas. */
public final class PortableContext {
    public record Memory(String id, String projectId, String profile, String kind, String content, String source,
            boolean approved, String validUntil, boolean removed) { }
    public record Packet(int version, String objective, String instructions, String nextAction, String workspace,
            List<Map<String,Object>> sources, List<String> omitted, List<Map<String,Object>> messages) { }
    private final Database db;
    private final Clock clock;
    public PortableContext(Database db, Clock clock) { this.db=db; this.clock=clock; }
    public String save(Memory m) {
        if (!List.of("FACT","DECISION","SUGGESTION").contains(m.kind()) || m.content()==null || m.content().length()>100000
                || m.profile()==null || m.profile().length()>100 || m.source()==null || m.source().isBlank() || m.source().length()>2000)
            throw ApiException.invalid("invalid_memory","Memória precisa de tipo, perfil, conteúdo e fonte recuperável.");
        if(m.validUntil()!=null) java.time.Instant.parse(m.validUntil());
        String id=m.id()==null?Ids.newId():m.id();
        db.writeVoid(tx -> {
            String project=tx.scalarString("SELECT project_id FROM project_memory WHERE id=? LIMIT 1",id);
            if(project!=null && !project.equals(m.projectId())) throw ApiException.invalid("memory_project","Memória pertence a outro projeto.");
            int version=(int)tx.scalarLong("SELECT coalesce(max(version),0)+1 FROM project_memory WHERE id=?",id);
            tx.update("INSERT INTO project_memory VALUES(?,?,?,?,?,?,?,?,?,?,?)",id,version,m.projectId(),m.profile(),m.kind(),m.content(),m.source(),m.approved(),m.validUntil(),m.removed(),clock.instant().toString());
        });
        return id;
    }
    public List<Map<String,Object>> memories(String project) {
        return db.read(tx -> tx.query("SELECT m.* FROM project_memory m WHERE project_id=? AND version=(SELECT max(version) FROM project_memory WHERE id=m.id) ORDER BY created_at DESC",
                r->ExecutionStore.map(r,"id","version","project_id","profile","kind","content","source","approved","valid_until","removed","created_at"),project));
    }
    record Turn(Packet packet, Map<String,String> context) { }

    public Packet build(String runId, RunSpec spec, ExecutionPolicy.Target target) {
        var scope=db.read(tx->tx.queryOne("SELECT project_id,session_id FROM run WHERE id=?",r->List.of(r.str("project_id"),r.str("session_id")),runId).orElseThrow());
        return preview(scope.get(0),scope.get(1),spec,target);
    }
    public Packet preview(String project,String session,RunSpec spec,ExecutionPolicy.Target target) {
        return turn(project,session,spec,target,null).packet();
    }

    Turn turn(String project, String session, RunSpec spec, ExecutionPolicy.Target target, Map<String,Object> previous) {
        return db.read(tx -> {
            var candidates=new ArrayList<Map<String,Object>>();
            String task=session==null?null:tx.scalarString("SELECT feature_id FROM session WHERE id=?",session);
            if(task!=null) {
                var state=tx.queryOne("SELECT id,title,description,acceptance_criteria,tasks,status,workdir,branch,base_commit FROM feature WHERE id=?",
                        r->ExecutionStore.map(r,"id","title","description","acceptance_criteria","tasks","status","workdir","branch","base_commit"),task);
                state.ifPresent(value->{var source=new LinkedHashMap<String,Object>();source.put("kind","TASK_STATE");source.put("source","feature:"+task);source.put("content",value.toString());candidates.add(source);});
            }
            candidates.addAll(tx.query("SELECT id,title,content,version,kind FROM document WHERE project_id=?",r->{
                var m=ExecutionStore.map(r,"id","title","content","version","kind"); m.put("source","document:"+r.str("id")+"@"+r.integer("version")); return m;
            },project));
            var omitted=new ArrayList<String>();
            for(var m:memories(project)) {
                if(!target.memoryProfile().equals(m.get("profile"))) continue;
                String ref="memory:"+m.get("id")+"@"+m.get("version");
                if(((Number)m.get("removed")).intValue()!=0 || ((Number)m.get("approved")).intValue()==0
                        || (m.get("valid_until")!=null && !java.time.Instant.parse((String)m.get("valid_until")).isAfter(clock.instant()))) {
                    if (previous == null) omitted.add(ref+" (removida, não aprovada ou vencida)");
                    continue;
                }
                var entry=new LinkedHashMap<String,Object>(m);entry.put("source",ref+"; "+m.get("source"));candidates.add(entry);
            }
            // O manifesto guarda só as versões entregues. Fontes omitidas continuam elegíveis.
            var context = new LinkedHashMap<String,String>();
            var removed = new java.util.LinkedHashSet<String>();
            if (previous != null) {
                removed.addAll(previous.keySet());
                candidates.removeIf(source -> {
                    String key = key(source);
                    removed.remove(key);
                    String version = version(source);
                    if (!version.equals(previous.get(key))) return false;
                    context.put(key,version);
                    return true;
                });
                removed.forEach(key -> omitted.add(key+" (removida ou indisponível; desconsidere a versão anterior)"));
            }
            Set<String> words=new java.util.HashSet<>(List.of(spec.prompt().toLowerCase(Locale.ROOT).split("\\W+")));
            candidates.sort(Comparator.<Map<String,Object>>comparingInt(m->score(m,words)).reversed());
            // Conservador: um token pode representar um único byte. Não usa 4 caracteres/token como garantia.
            long capacity=target.contextTokens()-4096L;
            String instructions=spec.systemPrompt()==null?"":spec.systemPrompt();
            long used=bytes(spec.prompt())+bytes(instructions);
            if(used>capacity) throw ApiException.conflict("context_capacity","Objetivo e instruções obrigatórias excedem o contexto do destino; recupere por etapas.");
            var selected=new ArrayList<Map<String,Object>>();
            for(var candidate:candidates) {
                long size=bytes(String.valueOf(candidate.get("content")))+bytes(String.valueOf(candidate.get("source")))+256;
                boolean decision="DECISION".equals(candidate.get("kind")) || "ADR".equals(candidate.get("kind")) || "TASK_STATE".equals(candidate.get("kind"));
                if(used+size<=capacity) { selected.add(candidate);context.put(key(candidate),version(candidate));used+=size; }
                else if(decision) throw ApiException.conflict("context_decisions","Decisões obrigatórias não cabem no destino. Nenhuma foi descartada.");
                else omitted.add(candidate.get("source")+" (recuperável; fora do orçamento de contexto)");
            }
            var messages = previous == null ? tx.query("""
                    SELECT id,role,content,created_at FROM message
                    WHERE session_id=? AND NOT (run_id IS NOT NULL AND run_id IS ? AND role='USER') ORDER BY seq
                    """,r->ExecutionStore.map(r,"id","role","content","created_at"),session,spec.runId())
                    : List.<Map<String,Object>>of();
            var included=new ArrayList<Map<String,Object>>();
            // Histórico completo permanece no SQLite; trechos selecionados mantêm o identificador original.
            for(int i=messages.size()-1;i>=0;i--) {
                var m=messages.get(i);long size=bytes((String)m.get("content"))+256;
                if(used+size<=capacity) { included.add(0,m);used+=size; }
                else omitted.add("message:"+m.get("id")+" (recupere no histórico)");
            }
            // Não excede contexto só com a lista de referências omitidas.
            if(used+bytes(omitted.toString())>capacity) throw ApiException.conflict("context_manifest","Manifesto de omissões não cabe no destino; solicite recuperação por etapas.");
            return new Turn(new Packet(1,spec.prompt(),instructions,"Executar a instrução autorizada integral em run:"+spec.runId()+"/prompt; conferir evidências antes de repetir qualquer ação externa.",
                    spec.cwd().toString(),List.copyOf(selected),List.copyOf(omitted),List.copyOf(included)),context);
        });
    }
    private static String key(Map<String,Object> source) {
        String ref = (String) source.get("source");
        return ref.split("@",2)[0];
    }

    private static String version(Map<String,Object> source) {
        if (!"TASK_STATE".equals(source.get("kind"))) return source.get("version").toString();
        // O estado da tarefa não tem coluna de versão.
        try {
            byte[] state = source.get("content").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(state));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int score(Map<String,Object> source,Set<String> words) {
        int score="DECISION".equals(source.get("kind")) || "ADR".equals(source.get("kind")) || "TASK_STATE".equals(source.get("kind"))?100000:0;
        String text=(source.get("title")+" "+source.get("content")).toLowerCase(Locale.ROOT);
        for(String word:words) if(word.length()>2 && text.contains(word)) score++;
        return score;
    }
    private static long bytes(String s) { return s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length; }
}
