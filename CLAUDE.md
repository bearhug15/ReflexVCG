# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

ReflexVCG generates formal verification conditions (VCs) for programs written in **Reflex**, a small
C-like DSL for programming PLC-style reactive controllers (processes with states, transitions, timeouts).
Given a `.rcs` source file it parses the program, lowers it to an IR, rewrites that IR into a canonical
form, builds a control-flow graph, enumerates the paths through one execution cycle, and emits an
Isabelle/HOL lemma per path (one `.thy` file per VC) that a human later proves. `FinalVCGRules.pdf` holds
the formal rules; `Preprocessing.tex` specifies the preprocessing passes.

## Build / test / run

Maven project, Java 17. `NewReflex.g4` and `ReflexAL.g4` are compiled during `generate-sources`, so
always build through Maven — the generated parsers are not in `src/`.

```
mvn compile                                   # generate parsers + compile
mvn test                                      # run all tests
mvn test -Dtest=NewPipelineEndToEndTest       # a single test class
mvn package                                   # builds the jar-with-dependencies
```

```
java -jar target/ReflexVCG-1.0-jar-with-dependencies.jar -s program.rcs [-o outDir] [-g] [-a true|false]
```

- `-s` source `.rcs` path (required)
- `-o` output directory (defaults to the source's directory)
- `-g` also export the control-flow graph as Graphviz. `Cfg.toDot` writes it for a person to
  read: nodes are labelled and shaped by what they are — a process, a state, an `if`, a guard, an
  assignment — and a loop is drawn as one, its body a dashed cluster with `iterate` in and `repeat`
  back, though the graph itself holds no cycle. `GraphExportTest` pins this.
- `-a` discard conditions for impossible paths (default true)
- `-x` extra invariants derived from the program's structure, by priority: `high` (default), `mid`,
  `low`, kind names, or `none` — see **Extra invariants** below and `extra-invariants.md`
- `-p [cvc5]` try every condition with an SMT solver first and issue for Isabelle only those it does
  not prove; `-p -` finds cvc5 (`-Dcvc5=`, `CVC5`, the PATH, or Isabelle's own under `ISABELLE_HOME`).
  `--smt-timeout ms` (default 10000, one solver call: one part at one stage), `--smt-vc-timeout ms`
  (the most one condition may take, all its parts and stages; default no limit), `--smt-threads n`,
  `--keep-proved` (write proved conditions too, each with a comment naming the solver, stage and
  time, and keep each part's query as `smt/<name>.part<k>.smt2`) — see **SMT discharge** below
  and `smt-to-isabelle.md` on turning a solver's proof into an Isabelle one
- `--store [path]` generate incrementally: the solver's answers and each run's conditions are kept
  in an H2 store (`<out>/store.mv.db` by default) and a query answered before is not asked again;
  `--mode verify-incremental`, `--smt-cores`, `--smt-slice`, `--retry-unknown`, `--names stable`,
  `--explain <condition>`, `--gc N`, `--import-proofs <file>`, `--replay [s]`, `--check [s]` — see **Incremental
  verification** below and `incremental.md`
- `--recheck [s]` generate nothing: after proving by hand, check the conditions already printed in
  the output directory - only the parts whose status line does not say proved - and update every
  status line; refuses a folder that is not what the program generates
- `-t quantified|explicit` how temporal operators in annotations are written: out as quantifiers
  over states (default), or applied as the operators of `ReflexTemporal.thy` — see **Temporal
  operators as predicates** below

## Pipeline architecture

Each stage has one input and one output, and no stage knows about the others. Isabelle syntax exists in
exactly one place, at the very end.

```
.rcs ──1──▶ parse tree + comment tokens
      2──▶ Reflex IR, annotations bound to constructs
      3──▶ canonical IR   [mangle → cast → normalize]
      4──▶ control-flow graph
      5──▶ VerificationCondition objects (symbolic)
      6──▶ .thy files
      7──▶ SMT discharge: proved conditions taken back out   [only with -p]
```

1. **Parse** — `NewReflex.g4` produces the tree; `ReflexAL.g4` parses annotations. Both live in
   `src/main/java/su/nsk/iae/reflex/antlr/`. Comments are on the **hidden channel**, so they can
   appear anywhere. There is no `port` declaration: an `import` block names the addresses, and a
   binding says for itself where it reads and writes — `as (read = p, write = p)` for an output.
2. **Lower + bind** — `frontend/AstBuilder` translates the tree to IR (`ir/`) without changing meaning.
   `frontend/AnnotationBinder` pulls Reflex-AL annotations from comments and binds each to the construct
   whose first token it precedes, claiming each exactly once.
3. **Preprocess** (`preprocess/`, spec: `Preprocessing.tex`) — `Preprocessor.run` in dependency order:
   `NameManglingPass` (globally unique `node#process#state#variable` names — this is why there is no
   variable lookup table), then
   `CastInsertionPass` + `TypeEnvironment` (every expression typed, every conversion an explicit cast),
   then `NormalizationPass` (`set next state` resolved, switch fall-through expanded, `wait`/`slice`
   turned into ordinary states). The result is *canonical* IR.
4. **Graph** — `cfg/CfgBuilder` builds one execution cycle: every process runs once in declaration order,
   in whichever state it occupies, then the program yields to the environment. Branching is a node with
   several successors, each starting with a guard. `cfg/ExprLowering` evaluates an expression into the
   ways it can run (see **C expression semantics** below). Nodes carry IR, never rendered text.
5. **Enumerate** — `cfg/PathEnumerator` walks paths depth-first; each becomes a `VerificationCondition`
   of symbolic `VcStatement`s. `analysis/StaticAnalysis` (spec: `static-analysis.md`) discards a path
   at the node that makes it impossible, so the subtree below is never explored. A path may produce more
   than one condition: an annotation on it contributes the obligation discharging it, and a loop
   contributes its entry and preservation conditions. Inline C becomes an `Unsupported` node and
   stops generation.
6. **Render** — `vc/IsabelleRenderer` is the *only* class that knows Isabelle; `vc/VcWriter` writes the
   files. Values live in ReflexBase's `val` datatype: read with `getVarVal` then a projection
   (`theInt`/`theNat`/`theBool`/`theReal`), written through the matching constructor.

7. **Discharge** (`smt/`, only with `-p`) — every condition is also translated into SMT-LIB and given to
   cvc5; one it proves is removed from the output again, so numbering is the same with or without it.
   `smt/SmtRenderer` is the only class that knows SMT-LIB, as `IsabelleRenderer` is for Isabelle.

`ReflexVcg` wires it together; `Main` is the CLI.

## Key points

- **The static analysis is specified by `static-analysis.md`.** It is the IVMEM 2026 paper's
  analysis (Algorithms 1-6, rules 4.1-4.7) with its misprints corrected and the corrections agreed
  with its authors: a repaired group computation, a status rule per process over the set of
  statuses still possible, timer resets that zero only the process they belong to, loops as
  possible changes. Section 7 there lists every difference. Over-pruning silently drops proof
  obligations, so soundness is what is tested: `inv/simulation/StaticAnalysisSoundnessTest`
  replays every cycle of random runs of every test program through `StaticAnalysis.step` and fails
  on any it rejects. `StaticAnalysisRulesTest` has, per rule, a path it discards and a look-alike
  it keeps; `AttributeTest`, `ProcessFactsTest`, `PathStateTest` cover the parts;
  `StaticAnalysisMeasurementTest` prints the counts. The single-process programs match the old
  pipeline exactly, newBarrier and newThermopot now do too, and newSmartLighting and newTurnstile
  keep fewer than it did - the old grouping was the non-deterministic part.
- **Inputs are free.** A physical variable bound with no `write =` is read from hardware and never
  written by the program, so every cycle begins by giving it the value of a *free* Isabelle variable
  named after it — `st1 = setVarVal st0 ''inp_1'' [] (ValBool inp_1)`. A lemma leaves those universally
  quantified, so the condition holds for whatever the environment supplies; without them a condition
  would only hold for the value the input happened to carry. `IrProgram.inputVariables()` lists them,
  `CfgBuilder` puts a `CfgNode.InputChoice` per input at the head of the cycle, and `InitialCondition`
  does the same for the base case. A loop body is *not* a cycle, so `LOOPSTEP` has none: the hardware
  is read once per cycle, not once per iteration.
- **C expression semantics** (`cfg/ExprLowering`). Reflex takes them from C, so a write can sit
  anywhere inside an expression and a statement's expression need not be an assignment. An expression
  therefore lowers to a *sequence* of `CfgNode`s — the writes it performs, in order — plus a value.
  - **Floating reads.** A read carries no state until something needs its value, and is *fixed* at
    whatever state is current then; once fixed it never moves. That single rule gives `v++` the old
    value (fixed before its own write) and `++v` the new one (left floating past it).
  - **The incoming stage.** Evaluation is told how many writes are already behind it. Without this a
    cast or a negation wrapping an operand fixes it too early — the bug that made `v = v++ + v` read
    the pre-increment value on *both* sides. This is what the old `ExpressionVisitor2` got from taking
    the current state as a constructor argument, the right operand being visited by a visitor already
    positioned after the left.
  - **Several outcomes.** Short-circuiting yields one per way (`&&` either stops at a false left or
    goes on, and the right operand's writes belong only to the way that runs it); operands that each
    evaluate several ways multiply out. This is the old `ExprGenRes` list.
  - **`IrExpr.At`** is the pin: a read stated some number of states back. `ExprLowering` emits it as a
    distance, `PathEnumerator` resolves the distance to a state name — a graph node is shared by every
    path through it and the paths number their states differently, so resolving copies. Expressions
    that write nothing carry no pins at all, so nothing here costs anything for ordinary code.
- **`ReflexBase.thy` is the semantics** (`src/main/resources/ReflexTheory/`). One `val` datatype with an
  access path, rather than four typed getters. Reflex types map onto HOL as: signed ints → `int`,
  unsigned and `time` → `nat`, `bool` → `bool`, float/double → `real`. Changing codegen means keeping
  step with this file.
- **Annotations reach the output six ways** (spec: `reflex-al-vc-generation-spec.md`, language:
  `Reflex-AL.pdf`). `ann/AnnTranslator` turns a bound annotation into a `term/Term`; nothing else
  renders one.
  - `assume` — an obligation proving it (`ASSUME<n>.thy`), *and* an intermediate assumption in every
    main condition that passes it.
  - `assert` — the same obligation (`ASSERT<n>.thy`), and nothing else. Both kinds are stated where
    they are written, in front of the statement they annotate; the only difference is that assumption.
  - `invariant` on the program, a process or a state — conjoined into `inv` in `Requirements.thy`, so
    every condition carries it without restating it. The scope decides the guard: none for a program,
    "not stopped and not in error" for a process, "in that state" for a state.
  - `invariant` on a `for` — the loop is cut out of the path. It becomes `LOOPENTRY<n>` (holds on
    entry), `LOOPSTEP<n>` (one iteration preserves it), and an opaque state on the main path knowing
    only the invariant and the negated loop condition. The formula itself goes into
    `LoopInvariants.thy`, not into the conditions — see below.
  - `variant` on a `for` — a measure. `LOOPBOUND<n>` says it is at or above zero wherever an
    iteration may start (once per loop, reading nothing of the body), `LOOPDECREASE<n>` that an
    iteration leaves it strictly smaller (once per path through the body). With the entry and step
    conditions these are what a termination argument rests on (spec §5.4).

  - `within` where its scale ends — `within` is enforced only at boundaries of its scale, so a
    window still open when a loop ends, a process leaves a state, or a process stops would be
    silently dropped (TranslationModification.tex, kept in the main checkout). Each such point
    gets a condition that every window opened less than `T` ago has already been discharged:
    `LOOPEXIT<n>` past a loop cut, `EXIT<n>` before a `SetState` that leaves a state invariant's
    state or stops/fails the process of a process invariant. `AnnTranslator.translateExit` builds
    it, keeping what enables the check: an implication's antecedent, the other disjunct, a
    quantifier's range, the trigger of an enclosing `on`/`during` and `during`'s interrupt,
    `stable`'s young window, and the scope (process in the state / running). Conjuncts without a
    `within`, a negated `within`, and one read at another point (`previously`, `once`, ...) owe
    nothing. The exit point is the state just before the move — mid-cycle, not a boundary — and
    counts as a point where the condition (or the interrupt) may be seen, so "switch it off,
    then leave" discharges the window. `PathEnumerator` tracks which state each process is known
    to be in along a path and skips moves known to start outside the scale; a move another
    process makes before the moved one's turn is not known, and the condition carries the scope
    as its antecedent. Covered by `WithinExitsGenerationTest` against
    `programs-new/withinExits.rcs`, and by the exit tests in `AnnTranslatorTest`.

  Every path through a loop body is seeded with what the iteration may assume — that `st0` is a
  boundary of the run, the invariant up to it, and the loop condition — so a condition derived inside
  the body (an `assert`, or a loop nested in it) knows what the iteration knew. A nested loop's own
  body is enumerated in its own frame with its own seed, so the two never mix.

  Mangling and typing run over annotations along with the code, so an unqualified name resolves in the
  scope the annotation sits in. `AnnotatedGenerationTest` covers all of this against
  `programs-new/annotatedTank.rcs`, which carries one of every kind; `PalletStationGenerationTest`
  against `programs-new/palletStation.rcs`, which carries every kind *and* every operator across a
  state with no loop, one loop, two loops in a row, and a loop inside a loop.
- **Loop invariants live in `LoopInvariants.thy`, one per loop.** Every loop gets a name —
  `loopInv_<process>_<state>_<k>`, the k-th loop met in that state, so a loop added elsewhere renames
  none — and a condition states the invariant by
  that name (`shows "(loopInv_Summing_summing_0 st2 st2)"`) rather than carrying the formula, the same separation the
  global invariant gets in `Requirements.thy`. Every condition imports it. Two states, not one: the
  first is where the loop was entered, which tells one run of the loop from the next time the same
  loop runs and bounds how far back an operator inside the invariant may read — see **Scale** below.
  What the name means is settled once, in that file:
  - the loop was written with an `[invariant: ...]` → a `definition`, the annotation translated
    against the definition's own `t0` and `s`;
  - it was not → an uninterpreted `consts <name> :: "state ⇒ state ⇒ bool"`, so the loop is still generated
    and its conditions still say what an invariant there would have to satisfy. Deliberately not
    `= True`, which would make the entry and preservation conditions trivial while telling the main
    path nothing about the state the loop leaves behind — a weaker claim than it looks.

  `Cfg.getLoopInvariants()` carries them; `ReflexVcg.loopInvariants` renders the formulas.
- **Temporal operators compile to quantifiers over history — no ghost state.** `AnnTranslator` threads
  three things through the recursion, and every operator is a rule about them: `state` (the point the
  formula speaks about), `windowStart` (where `timer` measures from) and `floor` (how far back history
  reaches). The ones worth knowing:
  - **Window.** `timer(t)`, `within(t, φ)` and `stable(t, φ)` measure from a window, and only `during`
    and `on` open one. Written anywhere else they are rejected, rather than quietly measuring from
    wherever the formula happens to be stated. `within(ψ, t, φ)` and `stable(ψ, t, φ)` name their own
    trigger and so need no enclosing window; they desugar to `during` and to `cooldown` respectively.
    The condition is the last argument in every form.
  - **Adjacency.** `previously`/`next`/`scope(prev)` ask for the *nearest* boundary rather than
    applying a function that returns one, so at the start of a scale they have no witness instead of
    reaching back past it. `scope(prev)` and `scope(past)` need a state as a *term*, not a bound
    variable, so they use Hilbert choice (`SOME`) — where nothing satisfies the condition the value is
    unconstrained, rather than the formula around it being vacuously true.
  - **Scale.** An operator reading history is bounded below by `floor`: null for the program, whose
    history has no lower bound, and the loop entry state inside a loop invariant. That is what stops
    `once` inside a loop invariant from being satisfied by what happened before the loop, or by an
    iteration of an earlier run of the same loop. The boundaries of a run are its entry state and the
    end of each iteration (`AnnTranslator.boundaryOf`): an iteration ends in a `toEnv`, but the entry
    is mid-cycle and carries no marker, so it is named explicitly — see **Not done yet**.
- **Extra invariants** (`extra-invariants.md` describes every approach, its priority and why it is
  provable; code in `inv/`, wiring in `vc/ExtraInvariantGenerator`). Invariants beyond the engineer's,
  found by guessing candidates and keeping the inductive ones (`InvariantChecker`, Houdini over the
  cycle graph with an abstract state, `AbstractCycle`). Each is written in the annotation wrap
  (`AnnTranslator.invariantWrapper`, via `ExtraInvariant.wrapped`) at program or state scale, and
  keeps its per-boundary *claim* beside it. Because the wrap covers every boundary below `s`, loop
  iteration ends included, the checker checks candidates there too; and like annotation invariants,
  a wrapped goal cannot be proved on a path through a loop (the `toLoop` gap).
  - *Sources* (`CandidateSource`, pluggable): process states, process pairs, static-analysis claims,
    defined and stabilized values, values unchanged since entry, timer bounds - all guessed -
    and transitions and values copied on entry, collected from every state change on every path
    (`EntryCollector`). The first four kinds of mainOverview.tex are among them.
  - *Priorities*, the `-x` key (`Selection`): **high** - the annotation invariants and process states
    - is conjoined into `inv`, so every condition assumes and proves it and no file is added; `mid`
    and `low` go into `extraInv`, assumed where tagged with a state the path passes, proved by an
    `EXTRA<n>` per cycle and the base case, numbered on their own so nothing else is renamed.
    An `EXTRA<n>` assumes every member of `extraInv` as a hypothesis of its own, named after it,
    so an unsat core says which ones a proof needed (`--smt-cores` lists them in `SmtCores.txt`,
    and `SmtReport.txt` counts them per invariant).
    `-x none` reproduces the output from before extra invariants. High is settled first and alone,
    so it never rests on something outside `inv`.
  - *Container* (`ExtraInvariants`): every invariant, annotation ones included, tagged `kind`,
    `priority`, `process`, `state` (`P.q`), `variable`, `transition`, `loop`; `find`/`findAny` by a set.
  - `prevProcState` is in `ReflexBase.thy`, and a loop's frame now also keeps `prevProcState` for the
    processes it never moves.
  - *Proved*: `tools/check-with-isabelle.sh <dir> <Theory> @structural` - a structured proof per
    condition: `wrapped_step`/`wrapped_here` from `ReflexLemmas` carry each wrapped goal across the
    cycle, then `auto` computes the path. Results in extra-invariants.md, section 4.
  - *The static analysis's `group` attribute* did not mean "start, stop and fail together" as the
    IVMEM paper printed Algorithm 6: a process stopping or failing *itself* never split a group
    (`programs-extra/groupRule.rcs`, `groups.rcs`). The analysis now implements the repair - every
    change a process makes to itself, restarts included, filed with its predecessors - and
    `GroupRuleSimulationTest` checks each grouping on runs. Its claims are exported only where the
    check confirms them; rule 4.1.2 holds at a process's turn, not at the first boundary, so it is
    exported for the first process only. Details in extra-invariants.md, 3.10.
  - *Checked on runs*: `inv/simulation/SimulationTest` interprets every test program with random inputs
    and evaluates every derived invariant at every boundary, ~450k checks in `mvn test`.
    `StructuralInvariantsTest` pins each rule on `programs-extra/lamp.rcs` and `crew.rcs`.
- **An obligation is written once, not once per path.** It depends only on the path up to where it is
  stated, so every path continuing past it restates it word for word. `VcWriter` drops the repeats,
  comparing lemmas with their bound state names renumbered, since those come from a program-wide
  counter and differ between otherwise identical statements.
- **The IR is mutable on purpose.** The preprocessing passes rewrite the program in place, which is not
  expressible against an ANTLR tree. Use `IrCopier` when duplicating a subtree — sharing one would let a
  later rewrite of one place silently change another.
- **Regression gate.** `NewPipelineEndToEndTest` asserts path counts per program against the old
  pipeline's unpruned behaviour, and `StaticAnalysisMeasurementTest` against its pruned behaviour.
  Those numbers are recorded in the tests; the old pipeline that produced them has been removed, so
  they cannot be regenerated - see the history if the detail is ever needed.
- **SMT discharge** (mainOverview.tex, "SMT preparation" and "VCG modification"). Three parts:
  - *The theory* — `src/main/resources/ReflexTheory/ReflexBase.smt2` transcribes `ReflexBase.thy`:
    `state`, `val` and access paths are datatypes, names are strings, `nat` is `Int` with truncated
    subtraction and HOL's `div`/`mod` (`x div 0 = 0`), bit operations are uninterpreted. Structs and
    arrays go through an uninterpreted sort `Agg` with read-over-write axioms, since cvc5 refuses a
    datatype nested through arrays. Every recursive function is given by its `primrec` equations, one
    per constructor, each triggered only by the function applied to that constructor: with
    `define-fun-rec` cvc5 unfolds a function on a state it does not know the shape of, again and again,
    and even a ground base case timed out. The whole embedding agrees with Isabelle on everything
    Isabelle can build, so every Isabelle model of a condition is a model here and **unsat is a proof
    of the Isabelle lemma**; where SMT cannot say what Isabelle says, it says less.
  - *The program* — `smt/SmtProgram` translates `ltime`, `constants`, `inv`, the loop invariants and
    the extra invariants from the same `Term`s the Isabelle theories are printed from. Each conjunct of
    `inv` is a definition of its own, named as in Isabelle (`constants`, `req_0`, `req_Pump_idle_0`,
    `extra_states_Pump`), and `inv` at the start is asserted one conjunct at a time. The functions a
    definition introduces are named after it (`req_0_lambda0`) and bound states are renumbered within
    each command, so an edit to one requirement leaves the text of every query not reaching it as it
    was. `SOME` becomes a Skolem function of the
    bound variables it mentions, with the choice axiom; a choice inside a definition takes the
    definition's parameters. Sorts HOL would infer are read off the terms (`SmtRenderer.boundSort`), and
    a nat-sorted bound variable is ranged over `>= 0`, without which a hypothesis would claim something
    of the negative integers. A foreign-language annotation (`Term.Raw`) leaves its condition
    UNTRANSLATED rather than guessed at.
  - *The solving* — `smt/SmtDischarger` splits what a condition shows at its top-level conjunctions -
    for a cycle, at the conjuncts of `inv` - and asks about each part on its own, as `intro conjI`
    does: all at once the solver must refute an eleven-way disjunction of quantified negations and
    times out on what each part closes in a second. Each part goes through the lemma layers of the
    paper in turn: definitions only; plus the *base* lemmas (`ReflexLemmas.smt2`, each one proved in
    `ReflexLemmas.thy`, plus `ltime_mult`); plus enumerative instantiation. The *advanced* layer - the
    annotations and extra invariants - is what the condition already assumes. Unsat proves the part;
    sat refutes the condition (FAILS, model in the report); unknown everywhere leaves it OPEN, and its
    last query is kept as `smt/<name>.smt2`. `SmtReport.txt` lists every condition.
  - *What it cannot do yet* - find counterexamples. With quantified axioms cvc5 answers unknown
    rather than sat, `--mbqi` and `--finite-model-find` included, so a false condition comes out OPEN,
    not FAILS. `SmtDischargeTest` checks the other direction, which is the one that matters: a
    requirement broken at the start is never proved. Bit operations and shifts prove nothing.
- **Temporal operators as predicates** (`-t explicit`). `src/main/resources/ReflexTheory/
  ReflexTemporal.thy` defines every Reflex-AL operator once - `Previously`, `Next`, `Once`, `During`,
  `On`, `Cooldown`, `Within`, `WithinSince`, `PrevState`, `PastState`, and `Always` for the invariant
  wrap - each definition word for word the quantified rule `AnnTranslator` writes out otherwise, so
  the two styles state the same lemma. A `scale` argument (`Env`, or `Loop t0`) carries what the
  quantified form takes from the translator's context: which states are boundaries and where
  history begins; timed operators take the unit a boundary counts for (the clock, or 1 in a loop).
  A condition an operator reads is a `Term.Lambda` - of the state it is read at, and of the
  window's start too for what `during`/`on`/`within` read inside a window. The theory proves *step
  lemmas*: `Always_step`, `Previously_Env_step`, `PrevState_Env_step`, `Once_Env_step`,
  `Cooldown_Env_step`, `During_Env_step` - how an operator at the end of a cycle is made of the same
  operator where it began. Every output folder carries the theory and the program theory imports
  it, so both styles build in Isabelle.
  - In SMT (`ReflexTemporal.smt2`, `ReflexTemporalLemmas.smt2`) a lambda is first order: a value of
    `Pred1`/`Pred2`, made by a function of the bound variables it captures, applied through
    `holds1`/`holds2` and defined by an axiom. Each operator is declared and defined by an axiom
    triggered on the operator applied; the step lemmas join the base layer.
  - What it buys: the solver carries an invariant across a cycle by one rewrite instead of
    instantiating the quantifiers it stands for. On handDryer 1 of 6 conditions prove quantified,
    5 of 6 explicit; `SmtDischargeTest` pins this, and that breaking R1 is still not proved.
    `smt-temporal-comparison.md` has the measurement over every annotated program.
- **Generation must stay deterministic.** It was not: maps keyed by graph nodes without `hashCode`
  iterated in identity-hash order, so the same input produced different VC sets on different runs. Prefer
  insertion-ordered collections and explicit sorts anywhere output depends on order.
- **What a condition may assume, and why.** Every one of these was missing until the output was put
  through Isabelle (`D:\Isabelle2025-2`, Isabelle2025-2), and each is what some class of condition
  needed to be provable at all:
  - A cycle starts where the last one yielded, so `st0` is a boundary: `base_inv` comes with
    `st0_boundary: toEnvP st0`. Without it `inv(st0)` - a claim about boundaries at or below `st0` -
    says nothing about `st0` itself, and no state-local invariant survives a cycle (spec §5.1's
    `toBeforeP`).
  - Constants have values. `InitialCondition` writes them, the program theory defines
    `constants s` from their declarations, `inv` carries it, and every condition about a loop body
    assumes it. Before, a `const` was never written and read as `theInt Nil = 0`.
  - A loop leaves alone what its body never writes (`CfgNode.LoopCut.Frame`, stated as
    `st<n>_frame` past the cut). The opaque state past a loop would otherwise forget every variable
    the loop does not touch - constants included - and a nested loop's measure could not be seen to
    fall.
  - A condition derived inside a loop body does *not* assume `inv(st0)`. The boundaries below an
    iteration start are iteration ends, marked `toEnv` like cycle ends, and the global invariant was
    proved only at the latter. It assumes `constants st0` instead.
  - `Requirements.thy` and `LoopInvariants.thy` import the program theory, where `ltime` lives, and
    the conjunction defining `inv` is parenthesised - `=` binds tighter than `\<and>`.

  `tools/check-with-isabelle.sh` runs the check on a generated directory: a base session over `HOL`
  holding the three `Reflex*` theories, the program theory, `LoopInvariants` and `Requirements`, then
  one session per condition on top of it — a session each, so one hard goal cannot stall the rest,
  and `timeout` bounds it. By default (`@infile`) it checks every condition whose file holds a
  proof, with that proof; `sorry` type-checks them all. Two proofs close
  most conditions: `using assms by (simp add: setVarVal_def constants_def inv_def)` for the bounds,
  decreases and simple annotations, and the same with `auto`, `substate_refl` and the
  `loopInv_..._def`s for the entries and steps.

  `tools/palletStation.proofs` records which proof closes which of that program's conditions, and
  `--proofs <file>` replays them and fails on any that stopped working — a measurement turned into a
  gate. 36 of its 62 close: every entry, bound and decrease, and six of the seven steps. That file
  also records why each of the other 26 does not, one of which — `LOOPSTEP47` — is a generator defect
  and the rest properties `palletStation` does not implement. Condition names carry the number they
  were written under, which shifts whenever the program does, so regenerate that file rather than
  renumbering it. Proofs are now kept in the condition files themselves (see **Incremental
  verification**); `--import-proofs` moves a proofs file into them.

  `tools/export-case-study.sh` assembles a folder holding the program, everything generation writes
  for it, the proofs its condition files already hold or a proofs file supplies, and a `ROOT` that
  builds the lot as one session. It generates into the folder as it is, never emptying it first,
  since generation keeps the proofs there. `D:\Reflex-case-studies\palletStation`
  is that folder for this program; its README says the program is a fixture rather than a controller,
  which is why so many of its conditions are open.

  The generation tests write under `target/generated-vcs/<program>`, one directory each, which is
  where to look at what a change did to the output.

- **Incremental verification** (`incremental.md`; spec `incremental-vcgen-spec.md`, adapted where
  it assumed what the code does not do). Code in `incremental/`.
  - *Keys and node ids.* `CfgBuilder` gives every node an id from what the construct is
    (`P:Pump/S:idle/IF:3fa2b1=T/AS:out_0`) and every branch alternative a decision label
    (`S:Pump.idle`, `IF:3fa2b1=T`, `TO=F`, `~w1`); `PathEnumerator` keys each condition by its kind,
    what it belongs to and the decisions of its path. An assignment is no decision. The key is
    identity only: correctness never rests on it.
  - *Fingerprints.* The lemma's canonical text (comments out, `sa<n>` renumbered) and the definitions
    it reaches, transitively, which `VcWriter` registers in `Definitions` as it writes them, plus the
    fixed theories. A requirement edited changes the fingerprint of every condition stating `inv`
    though no lemma text changes.
  - *A condition file is split into parts.* Its hypotheses are stated once in a `context fixes ...
    assumes ...` (`inv` at the start as `base_constants`, `base_req_0`, ...; `lemmas assms` names
    them all, so `using assms` proofs still work), and each conjunct of what it shows - for a cycle,
    each conjunct of `inv` - is a lemma `part_<name>` with its own proof between
    `(* PROOF-BEGIN <part> *)` and `(* PROOF-END <part> *)`; a generated lemma `condition` puts them
    together. One with a single conjunct has just `condition`. The parts are split exactly as
    `SmtDischarger` splits its goals, in the same order. An `ML_val` check fails the build if an
    assumption holds an unfixed name (it would be bound inside that assumption alone, false, and
    prove anything). Requirements are `definition`s in `Requirements.thy`; `inv_defs` unfolds them all.
  - *Proofs live in the condition files*, under a `(* GENERATED key=... keyhash=... fp=... *)` header
    and a `(* DEFS name=hash ... *)` line (each definition reached, hashed with its own name blanked).
    `ProofKeeper` reads every condition file before writing and decides per part: KEPT (same
    fingerprint; or same key, and after `ProofRenaming` the same goal, old hypotheses a subset of the
    new, and every definition the proof names - `X_def`, `inv_defs` - unchanged), MIGRATED (a file
    from before keys holding the same lemma), STALE (the old proof in a comment beside `sorry`),
    IMPORTED, NEW. `ProofRenaming` follows states, labels and definitions an edit renumbered. A file
    holding a proof is never overwritten or removed without a copy in `archive/<run>/`; a file whose
    content would not change is not written, and every write is atomic (temp file, then move).
  - *Replay* (`--replay`, `ProofReplay` over `IsabelleRunner`) tries each STALE part by a ladder -
    as written, renamed, with the goal's definitions added to its simp sets, standard tactics -
    each candidate a copy of the file with every other part at `sorry`, accepted only as the gate
    accepts a part, below. The base session is built *without* `quick_and_dirty`: with it the
    datatype package skips its proofs and every fact carries an oracle.
  - *The gate* (`--check`, `VerificationGate`): every part proved by the solver this run or by
    Isabelle from its file, or the program is NOT VERIFIED and the CLI exits with 3. Kept, migrated
    and imported proofs count for nothing until built. Also cross-checks generated conditions,
    files and a case study's `ROOT`. Isabelle's findings are kept in the store (`kernel_result`)
    under a hash of the file and every theory beneath it.
  - *What Isabelle's answer is taken to mean.* A proof block can change how a later statement
    reads (`notation`) or leave the context and add an axiom, without any `sorry` - both were
    done in Isabelle 2025-2. So `IsabelleRunner` builds the file (`T`), the generator's own text
    with every block at `sorry` (`T_E`) and a check importing both (`T_C`): a part counts when its
    proposition is `aconv` to `T_E`'s, it has no oracle, `T` adds no axiom, and the session
    finished with the check's report under a nonce of the build. A block that runs ML is never
    built (`ProofBlockCheck`) - `T_C` inherits `T`'s ML - and a file edited outside its proof
    blocks is not believed (`VcFile.skeleton`). `IsabelleCheckTest` (opt-in) pins it.
  - *Status lines.* Every condition file carries `(* STATUS open fp=... file=... part=status ... *)`
    after `begin` - `solver`, `isabelle`, `failed`, `unchecked`, `open` - and
    `VerificationStatus.txt` lists every condition, solver-proved ones without a file included,
    with the generation options (`ConditionStatus`, `Statuses`). A `solver` holds while `fp` is
    the condition's, an `isabelle` while `file=` (the file without the line, and the theories
    beneath) is unchanged. `--check` ignores them; `--recheck` (`Recheck`) regenerates into a
    temporary folder with the recorded options, refuses (NOT CHECKED, writes nothing) a folder
    that differs from it, keeps what the lines still vouch for, builds the other parts holding a
    proof, and rewrites the lines. `RecheckTest` covers it with a stand-in prover.
  - *The store* (H2) keys solver answers by the exact query; UNKNOWN is kept with the time it had.
    `--smt-cores` finds a checked unsat core per proof - reported in `SmtCores.txt` even without a
    store - and with a store keeps it and reuses it where the hypotheses it lists are unchanged; a
    separate call, because asking cvc5 for cores in the proving query made it prove less. Cores are
    looked up by an index leaving out every hypothesis that states `inv`'s conjuncts or an extra
    invariant, so a change to those that a core did not name leaves it findable. `--smt-slice` generalises - never removes, which would be unsound for the history state -
    the values of assignments outside a part's cone. Generation is always complete (it is seconds),
    so the store loses no condition by construction.
  - `IncrementalMutationTest` runs the spec's twelve mutations on the ReflexVCG3 programs
    (`src/test/resources/programs-case`) and checks I5 and I7 on each; `FingerprintTest`,
    `ProofKeeperTest`, `IncrementalRunTest` the rest.

## Not done yet

- **The static analysis has no machine-checked proof.** Each rule has an argument in
  `static-analysis.md` and is checked on random runs, which shows it discards no cycle those runs
  reach - not that it never could. Section 9 there lists what it does not use.
- **What the extra-invariant analysis does not see.** Only scalar bool, integer and time variables
  have tracked values - not reals, arrays or structs - and only values that evaluate to constants;
  the abstract domain has no ranges. A process moved inside a loop body loses its `prevProcState`
  past the loop. Section 6 of `extra-invariants.md` lists what could come next. All of these lose
  invariants, never soundness.
- **Two gaps in `ReflexAL.g4`.** Its `variable` rule writes a qualified prefix with exactly two
  separators, so a program-scope variable has to be written `##x` to mean the mangled `#x`
  (`AnnMangling` normalises that away), and a state-scoped name — four parts,
  `node#process#state#x` — cannot be written at all. Unqualified names resolve by scope, which is
  what the test programs use.
- **No annotation output has been proved in Isabelle.** Every temporal operator translates and is
  covered by `AnnTranslatorTest` — they become quantifiers over substates, with `timer`, `within`,
  `stable` and `cooldown` counting boundaries through `toEnvNum` — but no generated lemma has been
  put to a prover, so the shapes are only as good as `reflex-al-vc-generation-spec.md` and
  `ReflexBase.thy`.
- **A loop has no boundary constructor of its own, and nested loops need one.** The specification
  gives each `for` a fresh `toLoop`/`toLoopP` pair, whose axiom makes the entry state a boundary of
  that scale. `ReflexBase.thy` has no such pair, so the loop scale is expressed with what is there:
  an iteration ends in a `toEnv`, and the entry state is named explicitly, `(s = t0 \<or> toEnvP s)`.

  For a single loop that is sound. For a loop inside a loop it is not, and `palletStation`'s
  `LOOPSTEP47` is the witness: the inner loop's exit state is opaque and declared `toEnvP`, which
  makes it a boundary of the *outer* loop's run as well, so the outer invariant is demanded there -
  half-way through an outer iteration, where `placed = r*COLS + COLS` and the invariant says
  `placed = r*COLS`. Proved against Isabelle: with the conclusion restricted to the iteration's end
  the step goes through automatically, and restricted to the inner loop's exit state it is not
  provable. One `toEnvP` cannot tell an inner loop's boundary from an outer one's. Adding the pair
  properly means a constructor on the `state` datatype and a case in every `primrec` over it.
- **An `assert` is stated before its statement; the specification (§5.3) states it after.** The
  pipeline puts both `assume` and `assert` in front of the statement they annotate and passes that
  state to `AnnTranslator.translateAt` as both the point and the pre-state, so `scope(pre)` reads
  the check's own state - consistent with §3.10, but it means `x > x.scope(pre)` on an `assert`
  can never hold. The translator keeps the two apart (`AnnTranslatorTest` exercises it); moving
  asserts after their statement is a `CfgBuilder.withChecks` change.
- **Spec §5's `Exits`/`Lemma-Exit` is not generated.** The path past a loop assumes the invariant and
  the negated condition of an opaque state; that such a state exists is what the variant conditions
  are for, but nothing yet states the lemma tying them together.
- Division domain conditions, which the old generator emitted as *assumptions*, are not reproduced.
  The old `ExprGenRes` carried a `domain` field alongside the value, accumulating `divisor ≠ 0` per
  `/` and `%`; `ExprLowering.Outcome` has the same shape to hang it on if it comes back, but as an
  obligation rather than an assumption.
- **A write to a read-only binding warns but is still generated.** `preprocess/WriteTargetCheck`
  reports it; `ReflexVcg.getWriteTargetWarnings()` carries the findings and `Main` prints them. The
  setter is emitted regardless, so the program is still checked — deciding whether that should become
  an error is open.
- **A loop condition that writes is still rejected.** The cut states the condition twice — negated
  past the loop, asserted inside it — which only means anything if evaluating it changes nothing.
