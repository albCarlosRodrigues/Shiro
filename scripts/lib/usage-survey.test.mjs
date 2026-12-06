// Testes do cálculo do levantamento de uso (issue #7). Rodar: node --test scripts/lib/
import assert from 'node:assert/strict';
import test from 'node:test';

import { DEFAULT_CRITERIA, isCandidate, percentile, predictsSimple, summarize } from './usage-survey.mjs';

const run = (over = {}) => ({
  kind: 'CHAT', access: 'READ_ONLY', status: 'COMPLETED', demo: 0, model: 'claude-opus', cost_usd: 0.1,
  input_tokens: 100, output_tokens: 200, cache_read_tokens: 0, cache_creation_tokens: 0, num_turns: 1,
  duration_ms: 1000, ...over,
});

test('percentil por interpolação linear', () => {
  assert.equal(percentile([], 0.5), null);
  assert.equal(percentile([5], 0.9), 5);
  assert.equal(percentile([1, 2, 3, 4], 0.5), 2.5);
  assert.equal(percentile([4, 1, 3, 2], 1), 4);
});

test('candidato: só leitura, concluída, curta e com saída pequena', () => {
  assert.equal(isCandidate(run()), true);
  assert.equal(isCandidate(run({ access: 'WRITE', kind: 'EXECUTION' })), false, 'execução com escrita nunca é candidata');
  assert.equal(isCandidate(run({ status: 'FAILED' })), false);
  assert.equal(isCandidate(run({ num_turns: DEFAULT_CRITERIA.maxTurns + 1 })), false);
  assert.equal(isCandidate(run({ output_tokens: DEFAULT_CRITERIA.maxOutputTokens + 1 })), false);
  assert.equal(isCandidate(run({ num_turns: null })), false, 'sem medição não conta como curta');
});

test('resumo ignora demonstrações e separa execuções sem uso registrado', () => {
  const r = summarize([run(), run({ demo: 1 }), run({ cost_usd: null, output_tokens: null, num_turns: null })]);
  assert.equal(r.total.runs, 1);
  assert.equal(r.excluded.demo, 1);
  assert.equal(r.excluded.withoutUsage, 1);
});

test('agrupa por tipo e modelo e calcula a fatia de custo dos candidatos', () => {
  const rows = [
    run({ cost_usd: 0.1 }),
    run({ cost_usd: 0.1, kind: 'PLANNING' }),
    run({ cost_usd: 0.8, kind: 'EXECUTION', access: 'WRITE', num_turns: 12, output_tokens: 9000 }),
  ];
  const r = summarize(rows);
  assert.equal(r.total.runs, 3);
  assert.ok(Math.abs(r.total.costUsd - 1.0) < 1e-9);
  assert.deepEqual(r.groups.map(g => `${g.kind}/${g.model}`), ['EXECUTION/claude-opus', 'CHAT/claude-opus', 'PLANNING/claude-opus']);
  const exec = r.groups[0];
  assert.equal(exec.runs, 1);
  assert.ok(Math.abs(exec.costShare - 0.8) < 1e-9);
  assert.equal(exec.p50.inputTokens, 100);
  assert.equal(r.candidates.runs, 2);
  assert.ok(Math.abs(r.candidates.costShare - 0.2) < 1e-9);
  assert.equal(r.candidates.savingsCeilingUsd, null, 'sem razão de preço não há estimativa');
});

test('teto de economia só com razão de preço informada', () => {
  const r = summarize([run({ cost_usd: 1 })], { priceRatio: 0.25 });
  assert.ok(Math.abs(r.candidates.savingsCeilingUsd - 0.75) < 1e-9);
});

test('entrada = tokens novos + lidos do cache + gravados no cache', () => {
  const r = summarize([run({ input_tokens: 10, cache_read_tokens: 1000, cache_creation_tokens: 90 })]);
  assert.equal(r.groups[0].p50.inputTokens, 1100);
});

test('preditor prévio usa só dados conhecidos antes da execução (acesso e tamanho do prompt)', () => {
  assert.equal(predictsSimple(run({ prompt_chars: 100 })), true);
  assert.equal(predictsSimple(run({ prompt_chars: DEFAULT_CRITERIA.maxPromptChars + 1 })), false);
  assert.equal(predictsSimple(run({ access: 'WRITE', kind: 'EXECUTION', prompt_chars: 10 })), false);
  assert.equal(predictsSimple(run({ prompt_chars: 100, status: 'FAILED', num_turns: 40 })), true, 'não olha o resultado');
});

test('mede quanto do custo das candidatas o preditor captura e quantos falsos positivos traz', () => {
  const rows = [
    run({ cost_usd: 0.3, prompt_chars: 50 }),                       // candidata, prevista
    run({ cost_usd: 0.1, prompt_chars: 99999 }),                    // candidata, não prevista
    run({ cost_usd: 0.6, prompt_chars: 50, num_turns: 9 }),         // prevista, mas não candidata (falso positivo)
  ];
  const p = summarize(rows).predictor;
  assert.equal(p.runs, 2);
  assert.ok(Math.abs(p.capturedCandidateCostShare - 0.75) < 1e-9);
  assert.ok(Math.abs(p.falsePositiveRate - 0.5) < 1e-9);
  assert.ok(Math.abs(p.capturedCostUsd - 0.3) < 1e-9);
});
