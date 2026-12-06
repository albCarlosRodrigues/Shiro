#!/usr/bin/env node
// Levantamento de uso por tipo de execução (issue #7): quantas execuções, quanto custam e quais são curtas e de
// baixo risco o bastante para, talvez, rodar num modelo menor. Só lê; o banco é copiado para uma pasta temporária
// antes de abrir, então pode rodar com o Shiro aberto e nunca altera os dados.
//   node scripts/levantamento-uso.mjs [--db <squad.db>] [--razao-preco <0..1>] [--max-turnos N] [--max-saida N] [--max-prompt N] [--json]
// Sem --db usa SQUAD_DATA_DIR ou a pasta padrão do aplicativo (%APPDATA%\Squad Desktop\data no Windows).
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { parseArgs } from 'node:util';

import { DEFAULT_CRITERIA, summarize } from './lib/usage-survey.mjs';

const { values: opts } = parseArgs({
  options: {
    db: { type: 'string' },
    'razao-preco': { type: 'string' },
    'max-turnos': { type: 'string' },
    'max-saida': { type: 'string' },
    'max-prompt': { type: 'string' },
    json: { type: 'boolean', default: false },
  },
});

function defaultDatabase() {
  if (process.env.SQUAD_DATA_DIR) return path.join(process.env.SQUAD_DATA_DIR, 'squad.db');
  const home = os.homedir();
  if (process.platform === 'win32') {
    return path.join(process.env.APPDATA ?? path.join(home, 'AppData', 'Roaming'), 'Squad Desktop', 'data', 'squad.db');
  }
  if (process.platform === 'darwin') return path.join(home, 'Library', 'Application Support', 'Squad Desktop', 'data', 'squad.db');
  return path.join(process.env.XDG_DATA_HOME ?? path.join(home, '.local', 'share'), 'squad-desktop', 'squad.db');
}

function number(name, value, { min, max } = {}) {
  if (value == null) return null;
  const n = Number(value);
  if (!Number.isFinite(n) || (min != null && n < min) || (max != null && n > max)) {
    console.error(`Valor inválido para --${name}: ${value}`);
    process.exit(2);
  }
  return n;
}

const source = path.resolve(opts.db ?? defaultDatabase());
if (!fs.existsSync(source)) {
  console.error(`Banco não encontrado: ${source}\nInforme o caminho com --db.`);
  process.exit(1);
}

// Cópia com o WAL: o que o Shiro ainda não consolidou no arquivo principal também entra na leitura.
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'shiro-levantamento-'));
const copy = path.join(tmp, 'squad.db');
let rows;
try {
  for (const suffix of ['', '-wal']) {
    if (fs.existsSync(source + suffix)) fs.copyFileSync(source + suffix, copy + suffix);
  }
  const { DatabaseSync } = await import('node:sqlite');
  const db = new DatabaseSync(copy);
  rows = db.prepare(`SELECT kind, access, status, demo, model, cost_usd, input_tokens, output_tokens, cache_read_tokens,
                            cache_creation_tokens, num_turns, duration_ms, queued_at,
                            length(prompt) AS prompt_chars
                       FROM run`).all();
  db.close();
} finally {
  fs.rmSync(tmp, { recursive: true, force: true });
}

const criteria = {
  maxTurns: number('max-turnos', opts['max-turnos'], { min: 1 }) ?? DEFAULT_CRITERIA.maxTurns,
  maxOutputTokens: number('max-saida', opts['max-saida'], { min: 1 }) ?? DEFAULT_CRITERIA.maxOutputTokens,
  maxPromptChars: number('max-prompt', opts['max-prompt'], { min: 1 }) ?? DEFAULT_CRITERIA.maxPromptChars,
};
const report = summarize(rows, { criteria, priceRatio: number('razao-preco', opts['razao-preco'], { min: 0, max: 1 }) });

if (opts.json) {
  console.log(JSON.stringify(report, null, 2));
  process.exit(0);
}

const usd = v => (v == null ? '—' : `$${v.toFixed(4)}`);
const int = v => (v == null ? '—' : Math.round(v).toLocaleString('pt-BR'));
const pct = v => `${(v * 100).toFixed(1)}%`;
const secs = v => (v == null ? '—' : `${(v / 1000).toFixed(1)} s`);

console.log(`Banco: ${source}`);
console.log(`Período: ${report.period.from ?? '—'} a ${report.period.to ?? '—'}`);
console.log(`Execuções medidas: ${report.total.runs} · custo total ${usd(report.total.costUsd)}`);
console.log(`Fora da conta: ${report.excluded.demo} de demonstração, ${report.excluded.withoutUsage} sem uso registrado\n`);

console.log('Tipo       | Modelo                     | Exec. | Custo      | % custo | Custo p50/p90         | Entrada p50/p90      | Saída p50/p90   | Turnos p50/p90 | Duração p50');
for (const g of report.groups) {
  console.log([
    g.kind.padEnd(10), g.model.slice(0, 26).padEnd(26), String(g.runs).padStart(5), usd(g.costUsd).padStart(10),
    pct(g.costShare).padStart(7), `${usd(g.p50.costUsd)} / ${usd(g.p90.costUsd)}`.padEnd(21),
    `${int(g.p50.inputTokens)} / ${int(g.p90.inputTokens)}`.padEnd(20), `${int(g.p50.outputTokens)} / ${int(g.p90.outputTokens)}`.padEnd(15),
    `${int(g.p50.turns)} / ${int(g.p90.turns)}`.padEnd(14), secs(g.p50.durationMs),
  ].join(' | '));
}

const c = report.candidates;
console.log(`\nCandidatas (só leitura, concluídas, ≤ ${criteria.maxTurns} turnos, saída ≤ ${criteria.maxOutputTokens} tokens):`);
console.log(`  ${c.runs} execuções (${pct(c.runShare)} das medidas) · custo ${usd(c.costUsd)} (${pct(c.costShare)} do total)`);
if (c.savingsCeilingUsd != null) {
  console.log(`  Teto de economia com razão de preço ${report.priceRatio}: ${usd(c.savingsCeilingUsd)}`
    + ` (supõe o mesmo número de tokens e a mesma qualidade; é limite superior, não previsão)`);
}

const p = report.predictor;
console.log(`\nPreditor prévio (só leitura e prompt ≤ ${criteria.maxPromptChars} caracteres — o que um roteador sabe antes de rodar):`);
console.log(`  ${p.runs} execuções previstas · captura ${pct(p.capturedCandidateCostShare)} do custo das candidatas`
  + ` · falsos positivos ${pct(p.falsePositiveRate)}`);
if (p.savingsUsd != null) console.log(`  Economia capturável com razão ${report.priceRatio}: ${usd(p.savingsUsd)} (ainda sem descontar retrabalho nem perda de cache)`);
