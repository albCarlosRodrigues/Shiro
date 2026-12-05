package dev.squaddesktop.execution;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import dev.squaddesktop.persistence.Database;
import dev.squaddesktop.shared.*;

/** Preços informados com vigência imutável. Nunca consulta preço atual para recalcular despesas históricas. */
public final class PriceCatalog {
    public record Price(String executor,String model,String modality,String currency,String validFrom,String validUntil,
            String inputPerMillion,String outputPerMillion,String cachedPerMillion,String source) { }
    private final Database db;
    private final Clock clock;
    public PriceCatalog(Database db,Clock clock) {this.db=db;this.clock=clock;}
    public String save(Price p) {
        if(!List.of("claude-code","codex").contains(p.executor()) || p.model()==null || p.model().isBlank() || !"USD".equals(p.currency())
                || !List.of("API","EQUIVALENT").contains(p.modality()) || p.source()==null || p.source().isBlank()) throw ApiException.invalid("price_invalid","Preço precisa de executor, modelo, modalidade, fonte e moeda USD.");
        Instant from=Instant.parse(p.validFrom());if(p.validUntil()!=null && !Instant.parse(p.validUntil()).isAfter(from)) throw ApiException.invalid("price_window","Vigência inválida.");
        for(String amount:List.of(p.inputPerMillion(),p.outputPerMillion())) if(new BigDecimal(amount).signum()<0) throw ApiException.invalid("price_negative","Preço não pode ser negativo.");
        if(p.cachedPerMillion()!=null && new BigDecimal(p.cachedPerMillion()).signum()<0) throw ApiException.invalid("price_negative","Preço não pode ser negativo.");
        String id=Ids.newId();
        db.writeVoid(tx->{
            if(tx.scalarLong("SELECT count(*) FROM model_price WHERE executor=? AND model=? AND modality=? AND currency=? AND (? IS NULL OR julianday(valid_from)<julianday(?)) AND (valid_until IS NULL OR julianday(valid_until)>julianday(?))",
                    p.executor(),p.model(),p.modality(),p.currency(),p.validUntil(),p.validUntil(),p.validFrom())>0) throw ApiException.conflict("price_overlap","Vigências de preços não podem se sobrepor.");
            tx.update("INSERT INTO model_price VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",id,p.executor(),p.model(),p.modality(),p.currency(),p.validFrom(),p.validUntil(),p.inputPerMillion(),p.outputPerMillion(),p.cachedPerMillion(),p.source(),clock.instant().toString());
        });return id;
    }
    public List<Map<String,Object>> list() {return db.read(tx->tx.query("SELECT * FROM model_price ORDER BY valid_from DESC",r->ExecutionStore.map(r,"id","executor","model","modality","currency","valid_from","valid_until","input_per_million","output_per_million","cached_per_million","source")));}
    public static long estimateMicros(String input,String output,String cached,long inputTokens,long outputTokens,long cachedTokens,boolean cacheIncluded) {
        long uncached=cacheIncluded?Math.subtractExact(inputTokens,cachedTokens):inputTokens;
        if(uncached<0 || inputTokens<0 || outputTokens<0 || cachedTokens<0) throw ApiException.invalid("invalid_tokens","Categorias de tokens inconsistentes.");
        if(cachedTokens>0 && cached==null) throw ApiException.invalid("cache_price_unknown","Preço do cache indisponível.");
        // USD por milhão * tokens = micros de USD; arredondamento somente no total final.
        return new BigDecimal(input).multiply(BigDecimal.valueOf(uncached)).add(new BigDecimal(output).multiply(BigDecimal.valueOf(outputTokens)))
                .add(new BigDecimal(cached==null?"0":cached).multiply(BigDecimal.valueOf(cachedTokens))).setScale(0,RoundingMode.CEILING).longValueExact();
    }
}
