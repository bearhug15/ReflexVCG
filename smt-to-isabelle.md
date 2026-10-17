# From an SMT proof to an Isabelle one

A condition `-p` proves is proved by cvc5 against `ReflexBase.smt2`, the SMT-LIB transcription
of the theory - not by Isabelle. The transcription is built so that any Isabelle model of a
condition is a model of its query, which makes unsat a proof of the Isabelle lemma; but the
proof itself stays outside Isabelle. This note records what was tried, on 2026-10-16 with
Isabelle2025-2 and its own cvc5 1.2.0 and Z3 4.4.0pre, to bring it in.

## Calling the solver from inside Isabelle

Isabelle's `smt` method does exactly this: it translates the goal and the facts it is given into
SMT-LIB itself, calls a solver, and replays the solver's proof in the kernel. Isabelle2025-2
replays cvc5 (`cvc5_replay.ML`, through the Alethe format), Z3 and veriT; on this machine cvc5 and
Z3 are configured, veriT is not.

- **cvc5 fails to start** from Isabelle on this installation - an I/O error from
  `isabelle_system.ML` on every call. `CVC5_SOLVER` points at the `cvc5` shell wrapper of the
  component rather than at `cvc5-bin.exe`, and setting it in the environment does not override
  the component's setting. Fixing it means editing the Isabelle installation's settings, which
  was not done.
- **Z3 works** - `smt (z3)` proves a `substate` fact about a short chain of states - but times
  out, at 300 s, on reading a variable past one write to a different name, and on the
  simplest base-case conjunct of trainBarrier. Isabelle translates the theory its own way:
  variable, process and state names are `string`, a list of characters, so telling `''a''` from
  `''b''` is datatype reasoning over characters, where our encoding has native SMT strings; and
  every `primrec` has to be passed as facts. Given the structural steps and `simp` first, with
  only the remainder left to `smt (z3)`, trainBarrier's VC4 and VC7 still time out at 600 s.
- **Sledgehammer** (E, Vampire, Zipperposition, Z3 are installed) would find `metis` or `smt`
  proofs with its own fact selection, but its findings are not kept by a batch build, and the
  ad-hoc `process_theories` tool would not load theories outside a session tree - not pursued
  further.

So calling the solver from inside Isabelle is possible in principle and fails in practice here,
for a reason that is about the theory rather than the solver: Isabelle's translation of
`ReflexBase.thy` is far heavier than the one written for it.

## Replaying cvc5's own proof

cvc5 can print its proof (Alethe, among other formats), and Isabelle can replay Alethe - but only
for a problem Isabelle itself translated, since replay maps the proof's symbols back to the HOL
terms it generated them from. Our queries come from a different translation: aggregates through
`aget`/`aset`, `natMinus` and `isaDiv`, recursive functions as triggered equations, temporal
conditions as `Pred1`/`Pred2` values. Replaying them would need every axiom of the
transcription stated and proved as an Isabelle theorem (each is - the `primrec` equations, the
definitions, the lemmas of `ReflexLemmas.thy` and `ReflexTemporal.thy` - but not in the form the
replay expects), a map from SMT symbols to HOL terms, and a driver feeding an external proof to
Isabelle's replay. Feasible; a project of its own.

## What the solver's run can tell Isabelle

cvc5 reports which assumptions a proof used (`(get-unsat-core)`) and which terms it instantiated
the quantifiers with (`--dump-instantiations`). For trainBarrier's VC7 the core is the goal,
`base_inv`, the boundary fact and the path's state equations; the hypothesis is instantiated
with the goal's own bound variable and with `st0` - written `(toEnvPrev st0)`, since cvc5 rewrites
`\<forall>s. toEnvP s \<longrightarrow> ...` into a quantifier over the state before a `toEnv`.
That is precisely what the structural proof (`wrapped_step`, `wrapped_here`) already does, so on
these conditions the instantiations are not what Isabelle lacks; the reasoning after them is.
Reading them back is possible but has to undo cvc5's preprocessing - renamed bound variables,
testers replaced by selectors, skolems for the goal's variables.

## What does reach Isabelle

The step lemmas of `ReflexTemporal.thy`. With the annotations written explicitly (`-t
explicit`), one line -

    using assms unfolding inv_def constants_def <extra invariant defs>
    by (auto simp add: Always_step Always_emptyState Previously_Env_step PrevState_Env_step
                       Once_Env_step Cooldown_Env_step setVarVal_def)

- proves every condition of trainBarrier in Isabelle (11 of 11, 54 s), the two the structural
  proof of the quantified style cannot among them. It is the same reasoning cvc5 does - carry
  each invariant across the cycle, compute what the path did - written as rewrite rules Isabelle
  can apply. It does not yet cover `During` and `WithinSince`, whose step lemma is an
  introduction rule.

## Recommendation

1. For now, keep the solver's verdict as a recorded result: `--keep-proved` writes every proved
   condition with a comment naming the solver, the stage and the time, and keeps the query of
   each part (`smt/<name>.part<k>.smt2`), so the proof can be checked again by anyone with cvc5.
2. For an Isabelle-checked proof of what cvc5 proved, the shortest road is the explicit style:
   emit the step-lemma proof above for every condition cvc5 proves, and give `During` and
   `WithinSince` rewrite-rule step lemmas so it covers them too. That is generator work, no
   change to Isabelle.
3. Only if a kernel replay of the solver's own proof is wanted: either fix Isabelle's cvc5 setup
   and give `ReflexBase.thy` names Isabelle's SMT translation handles cheaply - an enumeration
   per program of its variables, processes and states instead of strings - so `smt (cvc5)` can do
   the whole job; or write the Alethe replay for our transcription described above.
