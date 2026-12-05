package dev.squaddesktop.execution;

import dev.squaddesktop.runs.AgentEvent;
import dev.squaddesktop.shared.JsonValues;

/** Total da thread não é total da chamada. Em retomadas exige baseline observado antes do novo turno. */
public final class CodexUsageTracker {
    private Object baseline;
    private boolean zeroBaseline;
    private boolean active;
    public CodexUsageTracker(boolean freshThread) {zeroBaseline=freshThread;}
    public synchronized void startTurn() {active=true;}
    public synchronized AgentEvent.Usage accept(Object tokenUsage) {
        Object total=JsonValues.at(tokenUsage,"total");if(total==null) return null;
        if(!active) {baseline=total;zeroBaseline=false;return null;}
        if(baseline==null && !zeroBaseline) return null;
        Long input=delta(total,"inputTokens"),output=delta(total,"outputTokens"),cache=delta(total,"cachedInputTokens"),write=delta(total,"cacheWriteInputTokens");
        if(input==null || output==null) return null;
        return new AgentEvent.Usage(input,output,cache,write,null,null,null);
    }
    private Long delta(Object total,String key) {
        Long current=JsonValues.longValue(total,key),previous=zeroBaseline?Long.valueOf(0):JsonValues.longValue(baseline,key);
        if(current==null || previous==null || current<previous) return null;
        return current-previous;
    }
}
