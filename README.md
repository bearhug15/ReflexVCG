# Reflex verification conditions generator

## Quick Overview

Verification conditions generator for Reflex programs. Saves generated conditions as Isabelle/HOL
lemmas, one condition per theory, alongside the theories defining the state model, its lemmas and
reusable proof patterns.

Reflex-AL annotations carried in comments are parsed and bound to the constructs they precede.

Static analysis discards conditions for paths the program cannot take.

Optionally, every condition is first tried with the SMT solver cvc5, and only those it does not
prove are left for a person to prove in Isabelle. Proofs written into the condition files are kept
when the program changes and the conditions are generated again, and Isabelle can be asked whether
every condition is proved.

## Running

```
java -jar ReflexVCG.jar -s program.rcs [-o outDir] [key value ...]
```

The examples below assume the output folder `out`.

```
java -jar ReflexVCG.jar -s prog.rcs -o out                        # generate the conditions
java -jar ReflexVCG.jar -s prog.rcs -o out -p -                   # ... and let cvc5 prove what it can
java -jar ReflexVCG.jar -s prog.rcs -o out -p - --store           # ... remembering its answers between runs
java -jar ReflexVCG.jar -s prog.rcs -o out -p - --store --check   # ... then decide: is everything proved?
java -jar ReflexVCG.jar -s prog.rcs -o out --recheck              # after proving by hand: which are proved now?
```

Exit codes: `0` done, `1` the program could not be processed (a syntax error, an unsupported
construct, a bad option value), `2` a wrong command line, `3` not everything is proved (only with
`--check` or `--recheck`).

### Input and output

| key | value | meaning |
|---|---|---|
| `-s`, `--source` | path | The Reflex program, a `.rcs` file. Required, except for `--explain` and `--gc`. |
| `-o`, `--output` | path | The folder the conditions are written to. Default: the program's own folder. Generating again into the same folder keeps every proof written in it (see **Proofs in the files**). |
| `-g`, `--graph` | - | Also write the control-flow graph of one execution cycle as `<Program>_program_graph.gv` (Graphviz), labelled for reading. |
| `-h`, `--help` | - | Print the list of keys and stop. |

### What the conditions are

These keys change which conditions are generated, or how they are written. A folder generated
with one setting is not checked against another: `--recheck` reads the setting from the folder.

| key | value | meaning |
|---|---|---|
| `-a`, `--analysis` | `true` (default) or `false` | `true`: the static analysis discards paths through one cycle that the program cannot take, so no condition is generated for them. `false`: every path gets a condition. Soundness does not depend on it; `false` only gives more conditions to prove. |
| `-x`, `--extra` | `high` (default), `mid`, `low`, `none`, or kind names | Extra invariants derived from the program's structure, given to the conditions as facts. See below. |
| `-t`, `--temporal` | `quantified` (default) or `explicit` | How the temporal operators of annotations are written. `quantified`: written out as quantifiers over earlier and later states. `explicit`: as applications of the operators `ReflexTemporal.thy` defines (`Previously`, `Once`, `During`, ...). Both say the same thing; `explicit` is shorter to read, and the SMT solver proves more temporal requirements that way. |
| `--names` | `numbered` (default) or `stable` | How condition files are named. `numbered`: `Prog_VC7.thy`, numbered in the order generated, so adding a path renumbers the files after it (proofs still follow their conditions). `stable`: `Prog_VC_<hash>.thy`, from what the condition belongs to, so a condition keeps its file name while the program changes. |

**`-x`, the extra invariants, by priority.** Each priority includes the ones above it.

| value | what is added | where it goes |
|---|---|---|
| `none` | nothing; the output is as before extra invariants existed | - |
| `high` (default) | the states each process can be in | conjoined into `inv`: every condition assumes it and has to prove it again; no file is added |
| `mid` | also: states of two processes never found together, what the static analysis assumes, values variables hold in a state (at once, or once settled), variables unchanged since a state was entered, how long a process can stay in a state | into `extraInv`: assumed by the conditions that pass the state they speak of, and proved by conditions of their own, `Prog_EXTRA<n>.thy` |
| `low` | also: the ways a process can have come to be in a state, values copied on the way into a state | as for `mid` |

Kinds can be named instead, comma-separated; `high` is always included unless the value is
`none`: `process_states`, `process_pairs`, `static_analysis`, `defined_variables`,
`stabilized_variables`, `unchanged_since_entry`, `timer_bounds`, `transition`, `copied_on_entry`.
Example: `-x high,timer_bounds`. More facts make the conditions easier to prove and add `EXTRA`
conditions to prove; `extra-invariants.md` describes each kind.

### Proving with the SMT solver

| key | value | meaning |
|---|---|---|
| `-p`, `--prove` | path to cvc5, or `-` | Try every condition with cvc5 before it is left for Isabelle. `-` finds cvc5 itself: the `cvc5` system property (`-Dcvc5=`), the `CVC5` environment variable, `cvc5` on the PATH, or the one Isabelle ships under `ISABELLE_HOME`. Without `-p` no solver is used. |
| `--smt-timeout` | milliseconds, default `10000` | The most one solver call may take. A call is one part of one condition at one stage, so a condition may take many calls. |
| `--smt-vc-timeout` | milliseconds, default no limit | The most one condition may take, every part and stage together. |
| `--smt-threads` | number, default half the processors | How many conditions the solver works on at once. |
| `--keep-proved` | - | Still write the files of conditions the solver proved, each with a comment naming the solver, the stage that closed it and the time, and keep each part's query as `smt/<name>.part<k>.smt2`. Without it those files are not written. |
| `--smt-cores` | - | Also find each proof's unsat core: the hypotheses it needed. Listed in `SmtCores.txt`; `SmtReport.txt` counts how often each extra invariant was needed. With `--store` the cores are also kept, so a proof that used none of what an edit changed is reused. Two more solver calls per proof. |

What the solver's answer does to a condition:

- **proved** - its file is not written (unless `--keep-proved`, or the file already holds a proof
  someone wrote). The numbering is the same as without `-p`. `SmtReport.txt` and
  `VerificationStatus.txt` record it as proved by the solver.
- **some parts proved** - the file is written; its `STATUS` line marks those parts `solver`, and
  only the others need a proof.
- **not proved** - the file is written as usual. `SmtReport.txt` says OPEN (unknown or timed out;
  the last query is kept as `smt/<name>.smt2`), FAILS (a counterexample, with the model), or
  UNTRANSLATED (an annotation the solver cannot read). A false condition usually shows as OPEN,
  not FAILS: with quantified axioms cvc5 rarely finds a counterexample.

`ReflexBase.smt2` and the rest of the SMT theory transcribe the Isabelle theories, so a solver
proof is a proof of the Isabelle lemma; turning it into an Isabelle proof is described in
`smt-to-isabelle.md`.

### Generating incrementally

Proofs in the condition files are kept with or without these keys. A store only saves solver
time between runs and remembers the runs.

| key | value | meaning |
|---|---|---|
| `--store` | path, default `<output>/store` | Keep the runs and the solver's answers in an H2 database (`store.mv.db`). A query answered before is not asked again, and `IncrementalReport.txt` says what changed since the previous run. Without it every run asks the solver everything anew. |
| `--mode` | `incremental` (default) or `verify-incremental` | With `--store`. `incremental` reuses what the store holds. `verify-incremental` also asks the solver again about everything it reuses and reports any disagreement; slower, for testing the store. |
| `--smt-slice` | - | With `--store`. Ask each part first with every assignment that cannot affect it generalised to an arbitrary value, so its answer still applies after edits to those assignments. A part this form cannot prove is asked twice, so the first run takes longer. |
| `--retry-unknown` | - | With `--store`. Ask again about queries the solver could not settle before in the same time. Without it they are not asked again until the time limit grows. |
| `--explain` | a condition's name, key hash, or part of its key | Say which statements of a condition were added or removed between the last two runs the store remembers, each with the line of the program it came from, and stop. The store is found as for `--store`: its path, or `store` in `-o`, or in the program's folder; `-s` is not needed. |
| `--gc` | N | Make the store forget all but the last N runs, and stop. Solver answers are kept. |

### Proofs in the files

| key | value | meaning |
|---|---|---|
| `--import-proofs` | path to a proofs file | Write the proofs a proofs file records (`<condition> TAB <proof>` lines) into the files of the conditions they name, where they stay from then on. A file already holding a proof keeps its own. |
| `--replay` | seconds, default `120` | After generating, try each STALE proof - one written for an earlier version of its condition - on the condition as it is now, in Isabelle: as written, with renamed states and labels, with the goal's definitions added, then standard proofs. The first Isabelle accepts is put back. The value is the most one try may take. Needs Isabelle; without it nothing is replayed. |
| `--check` | seconds, default `300` | After generating, decide whether every condition is proved: by the solver in this run, or by Isabelle from the proof in its file. Writes `VerificationReport.txt` and exits with 3 if anything is open. The value is the most Isabelle may take over one file. Nothing from earlier runs is taken as given. Without Isabelle only the solver's proofs count. |
| `--recheck` | seconds, default `300` | Generate nothing: check the conditions already in the output folder after proving some by hand. See below. |

**`--check` and `--recheck`.** Both judge a proof the same way: Isabelle builds the file, and a
part counts only if the lemma it proved is exactly the generated statement, with no `sorry`
beneath it and no axiom the file added. A proof that runs ML is not accepted. The difference is
what they take as given:

| | `--check` | `--recheck` |
|---|---|---|
| generates the conditions | yes, into the folder | no; only into a temporary folder, to know what the files must say |
| runs the solver | if `-p` is given | no |
| a part marked proved by an earlier run | built again (or found in the store) | kept, if its file has not changed since |
| a folder edited outside the proof blocks, or a changed program | reported, the proofs in those files not counted | refused: NOT CHECKED, nothing written; generate again first |
| the options `-x`, `-t`, `-a`, `--names` | as given | as recorded in `VerificationStatus.txt` |
| use it for | the final verdict | after proving some conditions, to see where you are |

Isabelle is found through `ISABELLE_HOME` or `-Disabelle=<its home>`. The generator itself works
without it; then `--replay` does nothing, and `--check` and `--recheck` count only the solver's
proofs.

### Environment

| name | meaning |
|---|---|
| `ISABELLE_HOME`, `-Disabelle=` | Isabelle, for `--replay`, `--check`, `--recheck`; also where `-p -` looks for cvc5 |
| `CVC5`, `-Dcvc5=` | cvc5, for `-p -` |

## Output

One theory per verification condition, plus:

| file | contents |
|---|---|
| `ReflexBase.thy` | the state datatype, its values and the operations on them |
| `ReflexLemmas.thy` | lemmas about those |
| `ReflexPatterns.thy` | reusable proof patterns |
| `ReflexTemporal.thy` | the Reflex-AL temporal operators, used with `-t explicit` |
| `<Program>Theory.thy` | the program's clock, its constants and the timing function built on it |
| `Requirements.thy` | the invariant to be proved, `inv`, one definition per requirement |
| `LoopInvariants.thy` | one invariant per loop |
| `ExtraInvariants.thy` | the derived invariants (`-x`) |
| `VerificationStatus.txt` | every condition and how far it is proved, and the options the folder was generated with |
| `SmtReport.txt`, `SmtCores.txt`, `smt/` | what the solver made of each condition (`-p`, `--smt-cores`) |
| `VerificationReport.txt` | the verdict (`--check`, `--recheck`) |
| `IncrementalReport.txt`, `store.mv.db` | what changed since the last run, and the store (`--store`) |
| `archive/<run>/` | copies of files holding a proof, taken before such a file is replaced or removed |

`<Program>_VC0.thy` is the base case of the induction: it starts from `emptyState`, applies the
declared initialisers, starts the first process and assumes no invariant. Every other `VC` is an
inductive step over one execution cycle, assuming the invariant and showing it is preserved.
`ASSUME`, `ASSERT`, `LOOPENTRY`, `LOOPSTEP`, `LOOPBOUND`, `LOOPDECREASE`, `EXIT`, `LOOPEXIT` and
`EXTRA` conditions come from annotations, loops and extra invariants.

### Proofs in the files

A condition is split into parts, one per conjunct of what it shows, and each part has its own proof
block. Write the proof there, in place of `sorry`:

```
lemma part_req_0: "req_0 st_final"
(* PROOF-BEGIN req_0 *)
  using assms by (simp add: req_0_def)
(* PROOF-END req_0 *)
```

Generating again keeps every proof whose part did not change. A proof whose part changed is kept
in a comment beside `sorry` (STALE), and `--replay` tries to bring it back. A file holding a proof
is never overwritten or removed without a copy in `archive/` first.

Each file says right after `begin` how far it is proved:

```
(* STATUS open fp=... file=... constants=solver req_0=isabelle req_1=unchecked req_2=open *)
```

`solver` and `isabelle` are proved; `failed` means Isabelle did not accept the proof written there
(`VerificationReport.txt` says why), `unchecked` that no Isabelle has built it yet, `open` that the
part is still `sorry`.

More: `incremental.md` (incremental generation, the gate, the store), `extra-invariants.md`,
`smt-to-isabelle.md`, `static-analysis.md`.

## Building

Maven, Java 17. The parsers are generated from the grammars during the build, so build through Maven:

```
mvn package
```
