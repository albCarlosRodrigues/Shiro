package dev.squaddesktop.execution;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import dev.squaddesktop.claude.ProcessLauncher;
import dev.squaddesktop.claude.ProcessTrees;

/** Não presume que uma CLI antiga rejeite campos de sandbox desconhecidos: verifica o esquema que ela publica. */
public final class CodexProtocolSupport {
    private final Path temp;
    private final Map<List<String>,Boolean> cache=new java.util.concurrent.ConcurrentHashMap<>();
    public CodexProtocolSupport(Path temp) {this.temp=temp;}
    public boolean restrictedReads(List<String> launcher) {
        if(launcher.isEmpty()) return false;
        List<String> key=new ArrayList<>(launcher);
        for(String item:launcher) try {Path p=Path.of(item);if(Files.isRegularFile(p)) key.add(Files.getLastModifiedTime(p).toString());} catch(java.io.IOException|InvalidPathException ignored) { }
        return cache.computeIfAbsent(List.copyOf(key),ignored->inspect(launcher));
    }
    private boolean inspect(List<String> launcher) {
        Path folder=null;
        try {
            Files.createDirectories(temp);folder=Files.createTempDirectory(temp,"codex-schema-");
            var command=new ArrayList<>(launcher);command.addAll(List.of("app-server","generate-json-schema","--out",folder.toString()));
            Process process=new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if(!process.waitFor(20,TimeUnit.SECONDS)) {ProcessTrees.kill(process);return false;}
            if(process.exitValue()!=0) return false;
            Path schema=folder.resolve("v2").resolve("TurnStartParams.json");
            return Files.isRegularFile(schema) && Files.readString(schema).contains("\"readOnlyAccess\"") && Files.readString(schema).contains("\"readableRoots\"");
        } catch(java.io.IOException e) {return false;}
        catch(InterruptedException e) {Thread.currentThread().interrupt();return false;}
        finally {
            if(folder!=null) try(var files=Files.walk(folder)) {
                // Exclusivamente a pasta temporária recém-criada, validada dentro de temp; nunca segue links.
                if(folder.toAbsolutePath().normalize().startsWith(temp.toAbsolutePath().normalize()))
                    for(Path path:files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            } catch(java.io.IOException ignored) { }
        }
    }
}
