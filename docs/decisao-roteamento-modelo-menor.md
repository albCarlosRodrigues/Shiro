# Decisão: roteamento para modelo menor em operações simples (issue #7)

**Situação: PENDENTE.** A regra abaixo foi fixada **antes** de olhar os números reais, para que o resultado não
escolha o critério. A decisão (fazer, descartar ou adiar) só é registrada quando houver os dados exigidos.

## Como medir

```
node scripts/levantamento-uso.mjs --razao-preco <custo do modelo menor ÷ custo do atual>
node scripts/levantamento-uso.mjs --json > levantamento.json   # para anexar à issue
```

O script só lê: copia o banco (com o WAL) para uma pasta temporária e abre a cópia, então pode rodar com o Shiro
aberto. Sem `--db` usa `SQUAD_DATA_DIR` ou a pasta padrão (`%APPDATA%\Squad Desktop\data\squad.db` no Windows).
Execuções de demonstração e sem uso registrado ficam fora da conta. O relatório traz, por tipo × modelo: quantidade,
custo e sua fatia do total, p50/p90 de custo, tokens de entrada (incluindo cache), saída, turnos e duração.

Duas medidas sustentam a decisão:

- **Candidatas** (conhecidas só *depois* da execução): somente leitura, concluídas, ≤ 3 turnos e saída ≤ 1.500
  tokens. Dão o **teto** do que um roteador perfeito economizaria.
- **Preditor prévio** (o que um roteador sabe *antes* de rodar): somente leitura e prompt ≤ 2.000 caracteres. Mede
  quanto do custo das candidatas ele captura e quantos falsos positivos traz. A economia que conta é a
  **capturável**, não o teto.

## Regra de decisão

**Regra 0: forma de cobrança.** O `cost_usd` gravado é o preço de tabela informado pelo Claude Code
(`costBasis: "list"`). Se o uso é por assinatura, ele não é dinheiro gasto: a métrica passa a ser a cota. Nesse caso,
**descartar**, a menos que o limite de uso esteja sendo atingido com frequência. A decisão registra qual é o caso.

**Padrão: DESCARTAR.** Só **FAZER** se todas as condições valerem:

1. **Amostra válida:** pelo menos 4 semanas e 100 execuções somente leitura concluídas, todas depois de a #6 estar
   no `main` (ou depois de confirmado que o reenvio de contexto da #6 não existe no `main`). Sem isso, **ADIAR**
   uma vez, com data marcada. Se, na nova data, a amostra ainda não existir, **descartar**: o uso baixo já responde.
   Não vale estender a janela para "fechar" a amostra.
2. **Economia capturável** (`--razao-preco` fixada no registro desta regra) ≥ **US$ 10/mês** **e** ≥ **15%** do
   custo total do período.
3. **Preditor:** captura ≥ **60%** do custo das candidatas, com ≤ **15%** de falsos positivos.
4. **Qualidade:** 20 execuções candidatas reais reexecutadas no modelo menor (são somente leitura, sem efeito nos
   arquivos), com os pares embaralhados e julgados sem saber qual modelo respondeu. Passa com ≥ 18 de 20
   equivalentes ou melhores e nenhum erro factual sobre o código. A comparação conta o custo **por tarefa
   resolvida**, incluindo turnos a mais e pedidos refeitos.

**O que "fazer" significa, em ordem:**

1. **Primeiro, sem código:** criar um agente "leve" com o modelo menor (o modelo já é escolhido por agente) e usá-lo
   por 2 semanas.
2. **Só depois, se o agente leve não bastar** (fica esquecido) e a economia capturável for ≥ US$ 30/mês: roteamento
   opt-in na forma de **sugestão visível**, com o modelo usado sempre mostrado na execução e a opção de refazer com o
   modelo maior. Nada de troca silenciosa. Se mais de 10% das execuções roteadas forem refeitas com o modelo maior,
   reverter.

## Ressalvas conhecidas

- **Mistura de modelos dentro de uma execução.** O Claude Code relata o custo por modelo (`modelUsage`), e parte já
  pode sair de um modelo menor usado internamente. O Shiro grava só o total, então o teto fica **superestimado**.
  Gravar o `modelUsage` por execução tornaria a conta exata (sugestão de issue separada).
- **Perda de cache de prompt.** Trocar de modelo descarta o cache do modelo anterior. O cálculo não modela isso, o que
  também favorece o "fazer".
- **Custo da avaliação.** As reexecuções e o julgamento às cegas custam tokens e tempo. Com economia perto do
  limiar, esse custo decide contra.

## Quando reabrir

Mudança na forma de cobrança (assinatura ↔ API), mudança relevante de preço ou lançamento de modelo menor com outra
relação custo/qualidade.

## Registro

| Data | Período medido | Execuções | Regra 0 | Economia capturável/mês | Preditor (captura / FP) | Qualidade | Decisão |
|---|---|---|---|---|---|---|---|
| — | — | — | — | — | — | — | pendente |

_Regra definida em 05/12/2026 a partir de revisão com cinco pontos de vista independentes e revisão cruzada anônima._
