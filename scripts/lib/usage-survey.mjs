// Cálculo do levantamento de uso por tipo de execução (issue #7). Funções puras: recebem linhas da tabela `run`
// e devolvem o resumo. A leitura do banco fica em scripts/levantamento-uso.mjs.

/**
 * Critério de "execução curta e de baixo risco", fixado antes de olhar os números.
 * Só leitura (CHAT e PLANNING), concluída, com poucos turnos e saída pequena. Execução com escrita nunca entra.
 */
export const DEFAULT_CRITERIA = Object.freeze({ maxTurns: 3, maxOutputTokens: 1500, maxPromptChars: 2000 });

/** Percentil por interpolação linear; null para lista vazia. */
export function percentile(values, p) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const pos = (sorted.length - 1) * p;
  const lo = Math.floor(pos);
  const hi = Math.ceil(pos);
  return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
}

const inputTokens = r => (r.input_tokens ?? 0) + (r.cache_read_tokens ?? 0) + (r.cache_creation_tokens ?? 0);
const hasUsage = r => r.cost_usd != null && r.output_tokens != null && r.num_turns != null;

export function isCandidate(r, criteria = DEFAULT_CRITERIA) {
  return r.access === 'READ_ONLY'
    && r.status === 'COMPLETED'
    && r.num_turns != null && r.num_turns <= criteria.maxTurns
    && r.output_tokens != null && r.output_tokens <= criteria.maxOutputTokens;
}

/**
 * Preditor prévio: o que um roteador saberia ANTES de rodar (acesso e tamanho do prompt). As candidatas só são
 * conhecidas depois; o preditor mede quanto delas uma regra real conseguiria acertar.
 */
export function predictsSimple(r, criteria = DEFAULT_CRITERIA) {
  return r.access === 'READ_ONLY' && r.prompt_chars != null && r.prompt_chars <= criteria.maxPromptChars;
}

function stats(rows, field) {
  const values = rows.map(field).filter(v => v != null);
  return { p50: percentile(values, 0.5), p90: percentile(values, 0.9) };
}

function describe(rows, totalCost) {
  const cost = rows.reduce((s, r) => s + r.cost_usd, 0);
  const metrics = {
    costUsd: stats(rows, r => r.cost_usd),
    inputTokens: stats(rows, inputTokens),
    outputTokens: stats(rows, r => r.output_tokens),
    turns: stats(rows, r => r.num_turns),
    durationMs: stats(rows, r => r.duration_ms),
  };
  const pick = key => Object.fromEntries(Object.entries(metrics).map(([k, v]) => [k, v[key]]));
  return { runs: rows.length, costUsd: cost, costShare: totalCost > 0 ? cost / totalCost : 0, p50: pick('p50'), p90: pick('p90') };
}

/**
 * @param rows linhas da tabela `run`
 * @param options.criteria critério de candidata (padrão DEFAULT_CRITERIA)
 * @param options.priceRatio custo do modelo menor dividido pelo do atual (0..1); sem ele não há estimativa de economia
 */
export function summarize(rows, { criteria = DEFAULT_CRITERIA, priceRatio = null } = {}) {
  const real = rows.filter(r => !r.demo);
  const measured = real.filter(hasUsage);
  const totalCost = measured.reduce((s, r) => s + r.cost_usd, 0);

  const byKey = new Map();
  for (const r of measured) {
    const key = `${r.kind}\u0000${r.model ?? '(padrão)'}`;
    if (!byKey.has(key)) byKey.set(key, []);
    byKey.get(key).push(r);
  }
  const groups = [...byKey.entries()]
    .map(([key, list]) => {
      const [kind, model] = key.split('\u0000');
      return { kind, model, ...describe(list, totalCost) };
    })
    .sort((a, b) => b.costUsd - a.costUsd || a.kind.localeCompare(b.kind));

  const candidateRows = measured.filter(r => isCandidate(r, criteria));
  const candidates = describe(candidateRows, totalCost);
  candidates.runShare = measured.length ? candidateRows.length / measured.length : 0;
  candidates.savingsCeilingUsd = priceRatio == null ? null : candidates.costUsd * (1 - priceRatio);

  const predicted = measured.filter(r => predictsSimple(r, criteria));
  const captured = predicted.filter(r => isCandidate(r, criteria));
  const capturedCostUsd = captured.reduce((t, r) => t + r.cost_usd, 0);
  const predictor = {
    runs: predicted.length,
    capturedCostUsd,
    capturedCandidateCostShare: candidates.costUsd > 0 ? capturedCostUsd / candidates.costUsd : 0,
    falsePositiveRate: predicted.length ? (predicted.length - captured.length) / predicted.length : 0,
    savingsUsd: priceRatio == null ? null : capturedCostUsd * (1 - priceRatio),
  };

  const firstLast = measured.map(r => r.queued_at).filter(Boolean).sort();
  return {
    criteria,
    priceRatio,
    period: { from: firstLast[0] ?? null, to: firstLast.at(-1) ?? null },
    excluded: { demo: rows.length - real.length, withoutUsage: real.length - measured.length },
    total: { runs: measured.length, costUsd: totalCost },
    groups,
    candidates,
    predictor,
  };
}
