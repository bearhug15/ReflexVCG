# Temporal operators: quantified or explicit

Reflex-AL annotations can be translated two ways (`-t`):

- **quantified** (the default) - every temporal operator written out as the quantifiers over
  states it stands for (`reflex-al-vc-generation-spec.md`, section 3);
- **explicit** - every operator applied as the predicate `ReflexTemporal.thy` defines for it:
  `Previously`, `Next`, `Once`, `During`, `On`, `Cooldown`, `Within`, `WithinSince`,
  `PrevState`, `PastState`, and `Always` for the invariant wrap.

Each definition in `ReflexTemporal.thy` is exactly the quantified rule, so the two styles state
the same lemma. What the explicit style adds is a name per operator - something to state
lemmas about, and something a solver unfolds only where it meets it. The theory proves six
step lemmas (`Always_step`, `Previously_Env_step`, `PrevState_Env_step`, `Once_Env_step`,
`Cooldown_Env_step`, `During_Env_step`) and two base facts (`Always_here`,
`Always_emptyState`), all checked in Isabelle2025-2.

In SMT-LIB (`ReflexTemporal.smt2`, `ReflexTemporalLemmas.smt2`) a condition handed to an operator
is first order: a value of `Pred1` or `Pred2` applied through `holds1`/`holds2`, made by a function
of the bound variables it captures and defined by an axiom. Each operator is declared and
defined by an axiom triggered on the operator applied. The step lemmas are part of the base
lemma layer.

## Measurement

Measured 2026-10-13: cvc5 1.2.0, `--smt-timeout 3000` (one call), 6 threads, and for
bottleFilling `--smt-vc-timeout 10000` (per condition). Both styles had the same four stages:
definitions; base lemmas; definitions + enumerative instantiation; base lemmas + enumerative
instantiation. "Quantifiers", "depth" and "chars" are means per condition over the formulas
particular to it - the program's definitions it reaches and its own assumptions and goals, not
the theory every program shares; "Isabelle quantifiers" counts `\<forall>`/`\<exists>` in the
program's `Requirements.thy` and `LoopInvariants.thy`.

| program | conditions | proved Q | proved E | only E | only Q | time Q (s) | time E (s) | quantifiers Q/E | depth Q/E | chars Q/E | Isabelle quantifiers Q/E |
|---|---|---|---|---|---|---|---|---|---|---|---|
| annotatedTank | 12 | 5 | 5 | 0 | 0 | 115 | 157 | 6 / 10 | 1.9 / 1.0 | 2945 / 3790 | 5 / 0 |
| baggageCarousel | 12 | 6 | **11** | 5 | 0 | 121 | 65 | 12 / 16 | 4.0 / 1.0 | 4474 / 5662 | 11 / 0 |
| barrier | 33 | 32 | 32 | 0 | 0 | 154 | 172 | 13 / 21 | 3.0 / 1.0 | 4894 / 6774 | 11 / 0 |
| bottleFilling | 705 | **124** | 110 | 5 | 19 | 6684 | 7993 | 18 / 31 | 2.0 / 1.0 | 7452 / 10331 | 14 / 0 |
| handDryer | 6 | 1 | **5** | 4 | 0 | 109 | 40 | 25 / 27 | 4.0 / 1.0 | 5528 / 7016 | 24 / 0 |
| loopSum | 6 | 5 | 5 | 0 | 0 | 7 | 7 | 1 / 1 | 1.0 / 1.0 | 1155 / 1155 | 0 / 0 |
| palletStation | 62 | **39** | 38 | 0 | 1 | 1471 | 1784 | 20 / 31 | 2.3 / 1.0 | 6911 / 9572 | 28 / 1 |
| trafficLights | 12 | 1 | 1 | 0 | 0 | 339 | 276 | 31 / 33 | 4.0 / 1.0 | 6877 / 8702 | 30 / 0 |
| trainBarrier | 11 | 11 | 11 | 0 | 0 | 31 | 32 | 14 / 21 | 3.0 / 1.0 | 4632 / 6426 | 13 / 0 |
| withinExits | 39 | 39 | 39 | 0 | 0 | 29 | 23 | 14 / 15 | 3.0 / 1.3 | 4325 / 5054 | 11 / 0 |
| **total** | 898 | 263 | 257 | 14 | 20 | 9058 | 10550 | | | | |

Over the conditions both styles prove, the mean time per condition is 4-44% higher explicit,
except on withinExits (19% lower) and loopSum (equal).

## What the numbers say

**Where the requirements are temporal, the explicit style proves far more.** handDryer
(`previously`, `within`, `during`) goes from 1 of 6 to 5 of 6, baggageCarousel (`previously`,
`cooldown`) from 6 to 11 of 12, and both finish in less time, because what they prove they prove
early instead of spending every stage failing. Almost all of these proofs come at the first
stage, with the definitions alone - not from the step lemmas. What helps is the shape: an
operator is a function of its own, unfolded by a trigger only where it is applied, so its
quantifiers sit one deep instead of four, and E-matching finds the instances it needs. The step
lemmas decided two of the gains (baggageCarousel VC3 and VC7).

**Where they are not, the explicit style costs a little.** Every invariant is wrapped in
`Always`, every condition in a lambda with its own defining axiom, so a query holds more
quantifiers - one level deep, but more of them (bottleFilling 18 to 31) - and a call takes
longer: 5% on bottleFilling, more where the queries grow most. Two things follow:

- bottleFilling's differences, both ways, are its time budget and nothing else: every one of
  its 124 and 110 proofs comes at the first stage, its 19 losses were proved quantified in
  9.0-10.1 s - right under the 10 s per condition - and its 5 gains are conditions quantified
  ran out of budget on. Its requirements are state formulas (`oFillTank ==> !oSteam`), so the
  explicit style has nothing to win there, and a slightly slower call loses at the margin.
- palletStation's `ASSERT18` is proved quantified only by enumerative instantiation, which
  enumerates every quantified axiom of the query; the explicit query's operator and lambda
  definitions make that time out.

**Complexity.** The explicit form flattens the nesting - mean quantifier depth 1.0 to 1.3
against 1.9 to 4.0 - and removes the quantifiers from the Isabelle text almost entirely
(30 to 0 for trafficLights' `Requirements.thy`). The SMT query is 20-45% larger and holds more,
shallower, quantifiers.

**Isabelle.** With the step lemmas as rewrite rules, one line -
`using assms unfolding inv_def constants_def <extra defs> by (auto simp add: Always_step
Always_emptyState Previously_Env_step PrevState_Env_step Once_Env_step Cooldown_Env_step
setVarVal_def)` - proves every trainBarrier condition (11 of 11, 54 s), where the structural
proof of the quantified style proved 9 and timed out on two at 150 s. On handDryer it proves
none: `During` and `WithinSince` have no rewrite rule (`During_Env_step` is an introduction
rule), so a proof of those needs it applied by hand.

## Two things found on the way

- **Matching loops.** A step lemma rewriting an operator at `s` into the same operator at
  `predEnv s`, triggered by any application, fires again on what it produced, down a history
  nothing bounds - it cost conditions that proved without the lemmas at all. The lemmas are
  triggered only on an operator applied to a `toEnv` term - the end of the cycle a condition
  describes - and the boundary the cycle started from is reached through the non-recursive
  `Always_here`.
- **Enumeration drowns in lemmas.** Enumerative instantiation with the base lemmas present timed
  out where without them it closed in a second, so it is now tried on the definitions first
  (stage 3) before the lemmas (stage 4) - in both styles. Queries also carry only the program
  definitions a condition reaches, and the temporal theory only when something reached uses it.

## Recommendation

Keep both, and choose by what the annotations say: explicit for requirements in `previously`,
`within`, `during`, `cooldown`; quantified for state invariants, where it is slightly faster.
The default stays quantified. A per-annotation choice - explicit only for invariants holding a
temporal operator, plain quantifiers for the rest - would take the gains without the costs and
is the natural next step.
