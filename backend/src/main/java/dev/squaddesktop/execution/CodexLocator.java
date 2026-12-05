package dev.squaddesktop.execution;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Resolve também o shim npm sem passar argumentos por cmd.exe. */
public final class CodexLocator {
    public List<String> locate(String configured) {
        if(configured!=null && !configured.isBlank()) return resolve(Path.of(configured));
        var dirs=new ArrayList<Path>();
        for(String dir:System.getenv().getOrDefault("PATH","").split(File.pathSeparator)) if(!dir.isBlank()) {
            try { dirs.add(Path.of(dir.replace("\"",""))); } catch(java.nio.file.InvalidPathException ignored) { }
        }
        dirs.add(Path.of(System.getProperty("user.home"),".local","bin"));
        String appdata=System.getenv("APPDATA");if(appdata!=null) dirs.add(Path.of(appdata,"npm"));
        for(Path dir:dirs) for(String name:List.of("codex.exe","codex.cmd","codex")) {
            List<String> command=resolve(dir.resolve(name));if(!command.isEmpty()) return command;
        }
        return List.of();
    }
    private List<String> resolve(Path path) {
        if(!Files.isRegularFile(path)) return List.of();
        String name=path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if(name.endsWith(".cmd") || name.endsWith(".bat") || name.endsWith(".ps1")) {
            Path script=path.resolveSibling("node_modules").resolve("@openai/codex/bin/codex.js");
            if(!Files.isRegularFile(script)) return List.of();
            for(String dir:System.getenv().getOrDefault("PATH","").split(File.pathSeparator)) {
                if(dir.isBlank()) continue;
                try { Path node=Path.of(dir.replace("\"",""),"node.exe");if(Files.isRegularFile(node)) return List.of(node.toString(),script.toString()); }
                catch(java.nio.file.InvalidPathException ignored) { }
            }
            return List.of();
        }
        return List.of(path.toString());
    }
}
