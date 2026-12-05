package dev.squaddesktop.execution;

import java.io.IOException;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import dev.squaddesktop.projects.ProjectService;
import dev.squaddesktop.shared.*;

/** Configuração de servidores por projeto. Mescla somente o servidor solicitado e preserva chaves desconhecidas. */
public final class McpConfiguration {
    public record Server(String name,String command,List<String> args,Map<String,String> credentialRefs) { }
    private final ProjectService projects;
    private final JsonCodec json;
    private final Clock clock;
    public McpConfiguration(ProjectService projects,JsonCodec json,Clock clock) {this.projects=projects;this.json=json;this.clock=clock;}
    private Path file(String project) throws IOException {
        var p=projects.get(project);
        if(p.folderPath()==null) throw ApiException.invalid("folder_required","Projeto precisa de pasta para configurar MCP.");
        Path root=Path.of(p.folderPath()).toRealPath();Path file=root.resolve(".mcp.json");
        if(Files.isSymbolicLink(file) || (Files.exists(file) && !file.toRealPath().getParent().equals(root)))
            throw ApiException.invalid("mcp_path","Configuração MCP fora da pasta autorizada.");
        return file;
    }
    public synchronized Object inspect(String project) {
        try {
            Path path=file(project);Object config=Files.exists(path)?json.parse(Files.readString(path)):Map.of("mcpServers",Map.of());
            return Map.of("path",path.toString(),"configuration",SecretRedactor.redact(config),"diagnostic","Configuração lida e validada como JSON. Servidores não foram iniciados.","executor","claude-code",
                    "limitations",List.of("O arquivo de projeto não habilita ferramentas proibidas nas regras do agente.","MCP do Codex permanece na configuração nativa da CLI; não é editado por este gerenciador."));
        } catch(IOException e) {throw ApiException.unavailable("mcp_read","Não foi possível ler a configuração MCP.");}
    }
    public synchronized Object save(String project,Server server) {
        if(server.name()==null || !server.name().matches("[a-zA-Z0-9_-]{1,80}") || server.command()==null || server.command().isBlank()
                || server.command().length()>2000 || server.args()==null || server.credentialRefs()==null || server.args().size()>100
                || server.args().stream().anyMatch(s->s==null || s.length()>2000 || !SecretRedactor.text(s).equals(s)))
            throw ApiException.invalid("mcp_invalid","Servidor MCP inválido ou contém credenciais em argumentos.");
        for(var e:server.credentialRefs().entrySet()) if(!e.getKey().matches("[A-Z_][A-Z0-9_]*") || !e.getValue().matches("[A-Z_][A-Z0-9_]*"))
            throw ApiException.invalid("mcp_credential","Informe somente nomes de variáveis de ambiente, sem valores de credenciais.");
        try {
            Path path=file(project);var original=new LinkedHashMap<String,Object>();
            if(Files.exists(path)) {
                Object parsed=json.parse(Files.readString(path));
                if(!(parsed instanceof Map<?,?> map)) throw ApiException.invalid("mcp_invalid","A configuração existente não é um objeto JSON.");
                map.forEach((k,v)->original.put(String.valueOf(k),v));
            }
            var servers=new LinkedHashMap<String,Object>();Object prior=original.get("mcpServers");
            if(prior!=null && !(prior instanceof Map<?,?>)) throw ApiException.invalid("mcp_invalid","mcpServers existente é inválido; arquivo preservado.");
            if(prior instanceof Map<?,?> map) map.forEach((k,v)->servers.put(String.valueOf(k),v));
            var values=new LinkedHashMap<String,Object>();Object current=servers.get(server.name());
            if(current instanceof Map<?,?> map) map.forEach((k,v)->values.put(String.valueOf(k),v));
            values.put("command",server.command());values.put("args",server.args());
            var env=new LinkedHashMap<String,Object>();if(values.get("env") instanceof Map<?,?> map) map.forEach((k,v)->env.put(String.valueOf(k),v));
            server.credentialRefs().forEach((k,v)->env.put(k,"${"+v+"}"));values.put("env",env);
            servers.put(server.name(),values);original.put("mcpServers",servers);
            Path tmp=Files.createTempFile(path.getParent(),".shiro-mcp-",".tmp");
            try {
                Files.writeString(tmp,json.write(original));
                if(Files.exists(path)) Files.copy(path,path.resolveSibling(".mcp.json.shiro-backup-"+clock.millis()),StandardCopyOption.COPY_ATTRIBUTES);
                // Sem fallback para escrita parcial se o sistema de arquivos não oferecer substituição atômica.
                replace(tmp,path);
            } finally {Files.deleteIfExists(tmp);}
            return inspect(project);
        } catch(IOException e) {throw ApiException.unavailable("mcp_write","Não foi possível gravar atomicamente o MCP. Configuração e backup foram preservados. " + e.getClass().getSimpleName() + ": " + e.getMessage());}
    }
    public synchronized String effective(String project,List<String> names) {
        try {
            Path path=file(project);
            Object config=Files.exists(path)?json.parse(Files.readString(path)):Map.of();
            Map<String,Object> available=JsonValues.map(config,"mcpServers");
            var selected=new LinkedHashMap<String,Object>();
            for(String name:names) {
                if(available==null || !available.containsKey(name)) throw ApiException.conflict("mcp_missing","Servidor MCP habilitado não está configurado no projeto: "+name);
                selected.put(name,available.get(name));
            }
            return json.write(Map.of("mcpServers",selected));
        } catch(IOException e) {throw ApiException.unavailable("mcp_read","Não foi possível reconstruir a configuração MCP habilitada.");}
    }
    private static void replace(Path source,Path target) throws IOException {
        if(!source.toAbsolutePath().normalize().getParent().equals(target.toAbsolutePath().normalize().getParent())) throw new IOException("Substituição fora da pasta autorizada.");
        if(Files.exists(target) && System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
            // ATOMIC_MOVE do Java no Windows não substitui arquivos existentes. File.Replace usa ReplaceFileW.
            var builder=new ProcessBuilder("powershell.exe","-NoLogo","-NoProfile","-NonInteractive","-Command",
                    "[System.IO.File]::Replace($env:SHIRO_MCP_SOURCE, $env:SHIRO_MCP_TARGET, [System.Management.Automation.Language.NullString]::Value)");
            builder.environment().put("SHIRO_MCP_SOURCE",source.toAbsolutePath().toString());
            builder.environment().put("SHIRO_MCP_TARGET",target.toAbsolutePath().toString());
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process=builder.start();
            try {if(!process.waitFor(10,java.util.concurrent.TimeUnit.SECONDS) || process.exitValue()!=0) {process.destroyForcibly();throw new IOException("ReplaceFileW não confirmou a substituição.");}}
            catch(InterruptedException e) {Thread.currentThread().interrupt();process.destroyForcibly();throw new IOException("Substituição interrompida.",e);}
        } else Files.move(source,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }
}
