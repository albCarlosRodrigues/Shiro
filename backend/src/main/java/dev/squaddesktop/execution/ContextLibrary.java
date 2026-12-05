package dev.squaddesktop.execution;

import java.time.Clock;
import java.util.*;
import dev.squaddesktop.agents.*;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.shared.*;

/** Importar deixa definições inativas. Ativar é uma operação distinta, validada por escopo/executor. */
public final class ContextLibrary {
    public record Asset(String id,String name,String kind,String content,List<String> executors,String origin,String version) { }
    public record AgentDefinition(String name,String role,String instructions) { }
    public record Package(String format,String version,String origin,List<Asset> assets,List<AgentDefinition> agents) { }
    public record Binding(String assetId,String scope,String scopeId,String stage) { }
    public record McpSelection(boolean managed,List<String> servers) { }
    private final Database db;
    private final JsonCodec json;
    private final Clock clock;
    private final AgentService agents;
    public ContextLibrary(Database db,JsonCodec json,Clock clock,AgentService agents) {this.db=db;this.json=json;this.clock=clock;this.agents=agents;}
    public void seed() {
        for(var entry:Map.of("architecture","Prefira módulos coesos e dependências explícitas; registre decisões e alternativas.",
                "style","Siga o estilo existente e nomes que expressem a intenção; evite mudanças alheias à tarefa.",
                "tests","Verifique comportamentos observáveis e limites; diferencie testes declarados de evidências executadas.",
                "review","Revise critérios, diff, segurança e regressões; apresente fundamentos e evidências.",
                "delivery","Registre entregas, arquivos, decisões, verificações e pendências com referências recuperáveis.").entrySet()) {
            db.writeVoid(tx->tx.update("INSERT OR IGNORE INTO context_asset VALUES(?,?,?,?,?,?,?,?,?,?)","builtin-"+entry.getKey(),entry.getKey(),"CONVENTION",entry.getValue(),"[\"claude-code\",\"codex\"]","shiro","1",true,null,clock.instant().toString()));
        }
    }
    public List<Map<String,Object>> list() {
        return db.read(tx->tx.query("SELECT * FROM context_asset ORDER BY name",r->{var m=ExecutionStore.map(r,"id","name","kind","content","origin","version","validated","package_id");m.put("executors",json.parse(r.str("executors")));return m;}));
    }
    public Object preview(Package p) {
        validate(p);var conflicts=new ArrayList<String>();
        for(Asset a:p.assets()) if(db.read(tx->tx.scalarLong("SELECT count(*) FROM context_asset WHERE id=? OR name=?",a.id(),a.name()))>0) conflicts.add(a.name());
        return Map.of("conflicts",conflicts,"assets",p.assets(),"agents",p.agents(),"permissions",List.of("Definições serão importadas inativas.","Skills são instruções; scripts não são executados.","Referências MCP não concedem acesso a ferramentas.","Agentes serão criados arquivados, com ferramentas desabilitadas."));
    }
    public String importPackage(Package p) {
        validate(p);String id=Ids.newId();
        db.writeVoid(tx->{
            var inserted=new ArrayList<String>();
            for(Asset a:p.assets()) {
                if(tx.scalarLong("SELECT count(*) FROM context_asset WHERE id=?",a.id())>0) throw ApiException.conflict("package_conflict","Identificador já existe: "+a.id());
                tx.update("INSERT INTO context_asset VALUES(?,?,?,?,?,?,?,?,?,?)",a.id(),a.name(),a.kind(),a.content(),json.write(a.executors()),a.origin(),a.version(),false,id,clock.instant().toString());
            }
            for(AgentDefinition a:p.agents()) {
                Agent agent=agents.create(new AgentDraft(a.name(),AgentRole.valueOf(a.role()),"","agent","#8fa2ff","","",a.instructions(),"",null,null,"dontAsk",List.of(),List.of(),List.of(),null));
                tx.update("UPDATE agent SET archived_at=? WHERE id=?",clock.instant().toString(),agent.id());inserted.add(agent.id());
            }
            tx.update("INSERT INTO imported_package VALUES(?,?,?,?,NULL)",id,json.write(p),json.write(Map.of("agentIds",inserted)),clock.instant().toString());
        });return id;
    }
    private void validate(Package p) {
        if(!"shiro-context-package".equals(p.format()) || p.version()==null || !p.version().matches("[0-9]+\\.[0-9]+\\.[0-9]+") || p.origin()==null || p.origin().length()>2000
                || p.assets()==null || p.agents()==null || p.assets().size()>100 || p.agents().size()>50 || json.write(p).length()>1000000)
            throw ApiException.invalid("invalid_package","Manifesto, versão, origem ou tamanho do pacote inválido.");
        Set<String> ids=new HashSet<>();
        for(Asset a:p.assets()) {
            if(a.id()==null || !a.id().matches("[a-zA-Z0-9_-]{1,100}") || !ids.add(a.id()) || a.name()==null || a.name().isBlank()
                    || !List.of("CONVENTION","SKILL","MCP").contains(a.kind()) || a.content()==null || a.content().length()>100000
                    || a.executors()==null || a.executors().isEmpty() || !Set.of("claude-code","codex").containsAll(a.executors()) || a.origin()==null || a.version()==null)
                throw ApiException.invalid("invalid_asset","Definição ou compatibilidade inválida.");
            if(!SecretRedactor.text(a.content()).equals(a.content())) throw ApiException.invalid("package_secret","Use referências a credenciais, sem valores.");
            if(a.kind().equals("MCP")) {
                Object config=json.parse(a.content());
                if(JsonValues.str(config,"credentialRef")==null || JsonValues.str(config,"server")==null || !(config instanceof Map<?,?> m) || !Set.of("server","credentialRef","description").containsAll(m.keySet()))
                    throw ApiException.invalid("invalid_mcp_reference","Pacote MCP aceita somente servidor, descrição e referência da credencial.");
            }
        }
        for(AgentDefinition a:p.agents()) {
            try {AgentRole.valueOf(a.role());} catch(RuntimeException e){throw ApiException.invalid("invalid_agent","Papel de agente inválido.");}
            if(a.name()==null || a.name().isBlank() || a.instructions()==null || a.instructions().length()>50000) throw ApiException.invalid("invalid_agent","Definição de agente inválida.");
        }
    }
    public void undo(String id) {
        db.writeVoid(tx->{
            String state=tx.scalarString("SELECT before_state FROM imported_package WHERE id=? AND undone_at IS NULL",id);
            if(state==null) throw ApiException.notFound("Importação",id);
            for(String agent:JsonValues.strings(json.parse(state),"agentIds")) {
                if(tx.scalarLong("SELECT count(*) FROM session WHERE agent_id=?",agent)>0) throw ApiException.conflict("package_used","Agente importado já tem histórico; não é seguro desfazer esta importação.");
                agents.delete(agent);
            }
            tx.update("DELETE FROM context_asset WHERE package_id=?",id);
            tx.update("UPDATE imported_package SET undone_at=? WHERE id=?",clock.instant().toString(),id);
        });
    }
    public void validateAsset(String id) {
        db.writeVoid(tx->{if(tx.update("UPDATE context_asset SET validated=1 WHERE id=?",id)!=1) throw ApiException.notFound("Definição",id);});
    }
    public void bind(Binding b) {
        if(!List.of("PROJECT","AGENT").contains(b.scope()) || b.scopeId()==null || b.stage()==null || !List.of("*","IMPLEMENT","FIX","REVIEW","VERIFY","HUMAN").contains(b.stage()))
            throw ApiException.invalid("invalid_binding","Escopo ou etapa inválido.");
        db.writeVoid(tx->{
            if(tx.scalarLong("SELECT count(*) FROM context_asset WHERE id=? AND validated=1",b.assetId())!=1) throw ApiException.conflict("asset_unvalidated","Valide a definição antes de habilitar.");
            tx.update("INSERT OR IGNORE INTO context_binding VALUES(?,?,?,?)",b.assetId(),b.scope(),b.scopeId(),b.stage());
            if("MCP".equals(tx.scalarString("SELECT kind FROM context_asset WHERE id=?",b.assetId()))) tx.update("INSERT OR IGNORE INTO mcp_managed_scope VALUES(?,?)",b.scope(),b.scopeId());
        });
    }
    public void unbind(Binding b) {db.writeVoid(tx->tx.update("DELETE FROM context_binding WHERE asset_id=? AND scope=? AND scope_id=? AND stage=?",b.assetId(),b.scope(),b.scopeId(),b.stage()));}
    public String compose(String project,String agent,String stage,String executor) {
        return db.read(tx->{
            var out=new StringBuilder();
            for(var a:tx.query("SELECT DISTINCT a.* FROM context_asset a JOIN context_binding b ON b.asset_id=a.id WHERE a.validated=1 AND a.kind<>'MCP' AND ((b.scope='PROJECT' AND b.scope_id=?) OR (b.scope='AGENT' AND b.scope_id=?)) AND (b.stage='*' OR b.stage=?) ORDER BY a.kind,a.name",
                    r->ExecutionStore.map(r,"id","name","kind","content","executors","origin","version"),project,agent,stage)) {
                if(!JsonValues.strings(Map.of("v",json.parse((String)a.get("executors"))),"v").contains(executor)) continue;
                out.append("\n## ").append(a.get("kind")).append(": ").append(a.get("name")).append(" @").append(a.get("version")).append("; fonte: ").append(a.get("origin")).append('\n').append(a.get("content")).append('\n');
            }return out.toString();
        });
    }
    public McpSelection mcp(String project,String agent,String stage,String executor) {
        return db.read(tx->{
            boolean managed=tx.scalarLong("SELECT count(*) FROM mcp_managed_scope WHERE (scope='PROJECT' AND scope_id=?) OR (scope='AGENT' AND scope_id=?)",project,agent)>0;
            var names=new ArrayList<String>();
            for(var asset:tx.query("SELECT DISTINCT a.content,a.executors FROM context_asset a JOIN context_binding b ON a.id=b.asset_id WHERE a.kind='MCP' AND a.validated=1 AND ((b.scope='PROJECT' AND b.scope_id=?) OR (b.scope='AGENT' AND b.scope_id=?)) AND (b.stage='*' OR b.stage=?)",
                    r->ExecutionStore.map(r,"content","executors"),project,agent,stage)) {
                if(!JsonValues.strings(Map.of("v",json.parse((String)asset.get("executors"))),"v").contains(executor))
                    throw ApiException.conflict("mcp_incompatible","Servidor MCP obrigatório nesta etapa é incompatível com "+executor+".");
                names.add(JsonValues.str(json.parse((String)asset.get("content")),"server"));
            }
            if(managed && !executor.equals("claude-code")) throw ApiException.conflict("mcp_incompatible","MCP por agente e etapa requer Claude Code neste adaptador. O destino não receberá ferramentas adicionais.");
            return new McpSelection(managed,List.copyOf(names));
        });
    }
    public Object export() {return SecretRedactor.redact(Map.of("format","shiro-context-package","version","1.0.0","origin","shiro-export","assets",list().stream().map(a->{
        var m=new LinkedHashMap<>(a);m.remove("validated");m.remove("package_id");return m;
    }).toList(),"agents",List.of()));}
}
