# Incremental verification

What the generator does when a program changes, so that a proof found before is not looked for
again and a proof written before is not lost. It implements `incremental-vcgen-spec.md` (the
specification, in Russian), adapted to the code where the specification, written without seeing
it, assumed something that is not so; section 6 lists every adaptation and why.

Code: `su.nsk.iae.reflex.incremental`, plus the hooks it needs in `cfg/CfgBuilder` (node ids),
`cfg/PathEnumerator` (keys), `vc/VcWriter` (file format, fingerprints), `smt/SmtDischarger`
(cache, cores, slicing) and `smt/SmtProgram` (named hypotheses, core and sliced scripts).

---

## 1. Using it

```
java -jar ReflexVCG.jar -s prog.rcs -o out                       # as before; proofs in out/ are kept
java -jar ReflexVCG.jar -s prog.rcs -o out -p - --store          # remember the solver's answers in out/store
java -jar ReflexVCG.jar -s prog.rcs -o out -p - --store --smt-cores --smt-slice
java -jar ReflexVCG.jar -s prog.rcs -o out --mode verify-incremental -p - --store
java -jar ReflexVCG.jar -o out --explain BottleFilling_VC17      # what changed in one condition
java -jar ReflexVCG.jar -o out --gc 5                            # forget all but the last 5 runs
java -jar ReflexVCG.jar -s prog.rcs -o out --import-proofs prog.proofs   # move a proofs file into the files
java -jar ReflexVCG.jar -s prog.rcs -o out --replay 180          # retry stale proofs in Isabelle
java -jar ReflexVCG.jar -s prog.rcs -o out -p - --store --check  # is every condition proved? exit 3 if not
java -jar ReflexVCG.jar -s prog.rcs -o out --recheck             # after proving by hand: which are proved now?
```

| Option | What it does |
|---|---|
| (none) | Every condition file carries its key, its fingerprint and a proof block. Generating again into the same folder keeps every proof written there (section 3). No store is needed for that. |
| `--store [path]` | Keeps the runs and the solver's answers in an H2 database, `out/store.mv.db` by default. A query answered before is not asked again; `IncrementalReport.txt` says what changed since the previous run. |
| `--mode verify-incremental` | With a store: everything the store settles is asked of the solver again, and any disagreement is reported. The differential check of spec 9.1. |
| `--smt-cores` | Each proof's unsat core is found and checked, and listed in `SmtCores.txt` with the extra invariants it needed (section 5). With a store it is also kept, so a proof that used none of what an edit changed is reused (spec 4.9). Two more solver calls per proof. |
| `--smt-slice` | With a store: each part is first asked with every assignment outside its cone of influence generalised (spec 4.5). |
| `--retry-unknown` | Ask again about queries the solver could not settle before in the same time. |
| `--names stable` | Name files `Prog_VC_<hash of the key>` instead of `Prog_VC7`, so a condition keeps its file while the program changes. |
| `--explain <name, key hash or part of a key>` | Which statements of a condition were added or removed between its last two versions, each with the construct and line it came from (spec 4.7.2). |
| `--import-proofs <file>` | Writes the proofs of a `.proofs` file into the files of the conditions it names, which hold them from then on. |
| `--replay [seconds]` | Tries each stale part proof on its part as it is now, in Isabelle, by a ladder of candidates (section 3.3), and puts back the first Isabelle accepts. Needs `ISABELLE_HOME` or `-Disabelle=`; without either, nothing is replayed. |
| `--check [seconds]` | Ends with the verdict: is every condition proved, part by part, by the solver in this run or by Isabelle from its file (section 3.4)? Writes `VerificationReport.txt`, exits with 3 if not. Without Isabelle only the solver counts. Takes nothing from earlier runs as given. |
| `--recheck [seconds]` | Generates nothing: checks the conditions already printed in `out` (section 3.5). Parts whose `STATUS` line says they are proved, in a file unchanged since, stay proved; every other part holding a proof is built in Isabelle; every `STATUS` line and `VerificationStatus.txt` are updated. Uses the options the folder was generated with, refuses a folder that is not what the program generates, exits with 3 if something is open. |
| `--gc N` | Forgets all but the last N runs. Solver answers are kept: they are true of their query whatever run asked it. |

`tools/check-with-isabelle.sh <dir> <Theory>` now checks, by default, every condition whose file
holds a proof, with that proof (`@infile`); a proof given on the command line or with `--proofs`
still replaces the file's own for that run. `tools/export-case-study.sh` generates into the
folder as it is, never emptying it first, and takes `-` for "no proofs file".

## 2. Identity and content

Two different things, kept apart as the specification asks (its I1):

**The key** says *which* condition it is, across versions of the program. It is the condition's
kind, what it belongs to, and the decisions of the path to it:

```
VC|S:Initialization.begin/IF:03e780=T/S:MainLoop.begin/S:ForceSterilization.heatUp/IF:20c8c0=F/...
ASSERT@P:Pump/S:idle/AS:x/@assert:1a2b3c|S:Pump.idle
LOOPSTEP|IN:P:Palletiser/S:sorting/FOR:9c0d11|IF:5e6f70=T
EXTRA|VC|...        INIT|        LOOPBOUND|IN:...        EXIT@<move>/<process.state>:<hash>|...
```

A decision is a label on the successor a path took at a branch, given by `CfgBuilder` from what
the construct *is*: `S:<process>.<state>` for a process's state, `IF:<6 hex of the condition>=T`,
`SW:<hash>=case:<label>`, `TO=T` for a timeout, `~w<k>` for one of the ways a short-circuiting
expression evaluates. Look-alike siblings are told apart by `#k`. Nothing is numbered by position
in the text, so an edit renames nothing outside the statement it touches (spec 4.1). Every graph
node also has a full id (`P:Pump/S:idle/IF:3fa2b1=T/AS:out_0`) and its line, which
`--explain` names. An assignment is no decision: adding one changes no key.

**The fingerprint** says *what* the condition states: the SHA-256 of the lemma's canonical text -
comments removed, the states the annotation translator binds renumbered - and of the definitions
it reaches, transitively: `inv`, each requirement, `constants`, `ltime` and its clock, the loop
and extra invariants. The theories copied unchanged (ReflexBase and the rest) and a scheme
version (`VC2`) are part of every fingerprint. So editing a requirement changes the fingerprint
of every condition that states `inv`, though the text of none of them changes (spec C1.2), and a
comment changes nothing. `incremental/Definitions` holds the definitions; `VcWriter` registers
each as it writes it.

**The solver's answers** have a third, finer identity: the exact query. A query is everything
the solver is given for one part of one condition at one stage - theory, the definitions it
reaches, the hypotheses, the goal - so an answer is true of any query with the same text. The
store keys answers by the hash of the query and of the solver and options that answered it.

## 3. Proofs live in the condition files

```
theory HandDryer_VC2
	imports HandDryerTheory LoopInvariants Requirements
begin
(* GENERATED key=VC|S:Dryer.Wait/IF:7c1e2a=T keyhash=b5400fb4d6b73731 fp=7882d221... *)
(* DEFS constants=1f0c... req_0=9a2e... ltime=... fixed=... *)
context
  fixes st0 st1 st2 st_final inp_1
  assumes base_constants: "constants st0" and base_req_0: "req_0 st0" and ...
      and st1: "st1 = (setVarVal st0 ''inp_1'' [] (ValBool inp_1))" and ...
begin
lemmas assms = base_constants base_req_0 ... st1 ...
ML_val \<open> (* fails the build if an assumption has an unfixed name *) \<close>

(* PART constants sfp=0c4d... *)
lemma part_constants: "constants st_final"
(* PROOF-BEGIN constants *)
  sorry
(* PROOF-END constants *)

(* PART req_0 sfp=55e1... *)
lemma part_req_0: "req_0 st_final"
(* PROOF-BEGIN req_0 *)
  sorry
(* PROOF-END req_0 *)
...
lemma condition: "inv st_final"
  unfolding inv_def using part_constants part_req_0 ... by ((intro conjI; assumption) | blast)
end
end
```

**One lemma per part.** A cycle condition shows `inv`, which is the conjunction of `constants`,
every requirement and the high extra invariants; each conjunct is its own lemma, `part_<name>`,
with its own proof block, and the condition is put together from them by a lemma the generator
writes and proves. A condition that shows an annotation is split the same way at its top-level
conjunctions (`part_c0`, ...); one with a single conjunct has the one lemma `condition`. The
hypotheses are stated once, in the `context`, `inv` at the start split the same way
(`base_req_0`, ...). `lemmas assms` names them all, so a proof written `using assms` - every
recorded one - works unchanged. The parts are those the solver asks about one by one, in the
same order (section 3.4).

Every name the hypotheses mention is fixed. One that was not would be bound inside its own
assumption alone, where it says something false, and then everything follows; the `ML_val`
check fails the build if any assumption still holds a bound name.

**Requirements are `definition`s** in `Requirements.thy`, and `inv_defs` names `inv_def` and
every `req_<n>_def`. A proof that unfolds `req_0_def` and nothing else depends on `req_0` and
nothing else - which is what lets the other parts' proofs survive an edit to `req_0`.

### 3.1 What a proof depends on

The `DEFS` line records a hash of each definition the condition reaches. The hash is of the
definition's text with its own name blanked, so `req_2` renumbered `req_3` keeps its hash.
A part proof depends on the facts it names: `X_def` for each definition `X`, every definition
in a collection it names (`inv_defs`), and always `ltime`, `ltime_mult`, the fixed theories and
whatever every condition reaches. A proof that evaluates - `eval`, `code_simp`, `normalization`,
`nbe` - depends on everything. A part proof is **KEPT** when

1. its goal is the same, after renaming (section 3.2);
2. every hypothesis of the old context is one of the new, after renaming - new hypotheses do not
   matter: a proof that held without them still holds;
3. every definition it depends on has the same hash.

Each is checked syntactically and none is trusted: the kernel still checks the proof whenever
the file is built, and the gate (3.4) counts nothing Isabelle has not built.

### 3.2 Renaming

An edit renumbers. A statement put early in a path shifts every `st<n>` after it, a requirement
added before others shifts their `req_<n>`, a hypothesis label (`st5_condition_0`) moves with its
state. `ProofRenaming` finds the renaming: definitions moved by their hash, then states and
labels by aligning the old hypotheses with the new (a longest common subsequence of the lines
with their numbers blanked); a pairing the alignment contradicts anywhere is dropped. It is
applied to whole identifiers, all at once, to the old goal and hypotheses before comparing them
and to the proof written back.

### 3.3 Decisions, and the replay ladder

On every generation `ProofKeeper` first reads every condition file in the folder, then gives
each part of each new condition:

1. the proof of the same part where the whole condition had the same fingerprint - **KEPT**;
2. the proof of the same part of the file with the same key, renamed, where 3.1 holds - **KEPT**;
3. the proof of a file from before keys, holding the same lemma text - **MIGRATED**; this is how
   the ReflexVCG3 case studies carry over, their proofs having been written after `shows`;
4. the proof of the same part, or of the whole condition of a file from before parts, inside a
   `STALE-PROOF` comment, beside `sorry` - **STALE**;
5. a proof from `--import-proofs`, if the part had none - **IMPORTED**;
6. otherwise `sorry` - **NEW**.

`--replay` puts STALE parts to Isabelle (`ProofReplay`), each candidate a copy of its file with
every other part at `sorry`, accepted only if its own part lemma is proved with no `sorry`
beneath it (`Thm_Deps.all_oracles` is empty). The candidates, a rung at a time, each rung only
for the parts the earlier ones did not bring back:

| rung | candidate |
|---|---|
| as written | the old proof |
| renamed | the old proof renamed (3.2), `inv_def` read as `inv_defs`; and, for a proof that lists its facts (`using st1 st2 ...`), with the labels of the hypotheses the edit inserted added to the list |
| with definitions | the renamed proof with the `_def` of every definition its goal names added to each `simp add:` |
| standard | `using assms by (simp add: setVarVal_def constants_def inv_defs <goal defs>)`, then the same with `auto` and `substate_refl` |

An accepted proof is written back with a comment naming its rung - **REPLAYED**. A Sledgehammer
rung is not there: Isabelle 2025 has no batch output to read what it found from.

### 3.4 The verification gate

`--check` (`VerificationGate`) gives the one verdict that matters: is every condition of this
version of the program proved? A part is proved when the solver proved it in this run - or a
run before it, through the store - or when Isabelle built it from the proof in its file and the
check below accepted it. KEPT, MIGRATED and IMPORTED count for nothing by themselves.

**What Isabelle is asked.** A proof block is text placed ahead of every later statement of its
file, so a file cannot be its own judge: in Isabelle 2025-2 a `notation` in one block made the
next part's `"req_0 st_final"` read as `True`, and a block that closed the context, added an
`axiomatization` and opened the same context again proved every later part from `False` - with no
`sorry` either time. So `IsabelleRunner` builds three theories per session: the file as it is
(`T`), the same file as the generator wrote it with every block at `sorry` (`T_E`, from the
generator's own text, not from the file), and a check importing both (`T_C`). A part counts when

- its theorem's proposition is the one `T_E` states (`aconv`, so up to bound names), with no
  hypotheses left over - every assumption of the context is among its premises;
- it depends on no oracle (`Thm_Deps.all_oracles`), so on no `sorry` anywhere beneath it;
- `T` adds no axiom `T_E` does not have (`Theory.all_axioms_of`); one added fails every part of
  the file;
- the session is reported finished and the check's report carries a number chosen for that
  build.

A block that runs ML - an `ML` command, `setup`/`local_setup`/`declaration`, a `tactic` method,
an ML antiquotation, `code_reflect` - is not built at all (`ProofBlockCheck`), since `T_C`
inherits `T`'s ML environment and such a block could redefine what the check is written in. And
the file outside its proof blocks must be what the generator wrote (`VcFile.skeleton`): a file
edited there is reported, and its proofs are not believed. A result recorded by the earlier,
oracle-only check is not reused (the key carries `check=2`).

`IsabelleCheckTest` (opt-in) puts an honest proof, the `notation` trick, the axiom trick and an
ML block into one folder and checks that only the honest proof counts. Isabelle builds each file whose parts the
solver left open, as it is; a file that does not build is built again part by part, so one
broken proof hides none beside it. The solver's parts are credited one by one only when it
split the condition into as many parts as the file has; otherwise only a condition it proved
whole counts.

Three cross-checks, so a condition cannot be lost between generating and proving: every
condition generated has a file or was proved by the solver; no other condition file of the
program lies in the folder; a `ROOT` that builds conditions (a case study's) builds every one.

With a store, what Isabelle found is kept in `kernel_result` under a hash of the file and of
every theory beneath it, so a file is built again only when it or one of them changes.

No file holding a proof is overwritten or removed without a copy in `archive/<run>/` first; a
file holding none is the generator's own and is replaced or removed freely. A file whose content
would not change is not written at all (spec I8), the supporting theories included. A condition
file whose condition is no longer generated is removed, archived first if it held a proof: the
old generator left such files behind.

The SMT step no longer deletes a proved condition's file if it holds a proof somebody wrote.

### 3.5 Status lines and `--recheck`

Every condition file says of itself, right after `begin`, how far it is proved:

```
(* STATUS open fp=7882d221c4e0a1b3 file=5be0c1d2e3f40516 constants=solver req_0=isabelle req_1=unchecked req_2=open *)
```

| status | meaning |
|---|---|
| `solver` | cvc5 proved the part, for the condition `fp` names |
| `isabelle` | Isabelle built the proof in the file and the check (3.4) accepted it |
| `failed` | the file holds a proof the check did not accept; `VerificationReport.txt` says why |
| `unchecked` | the file holds a proof no Isabelle has built |
| `open` | `sorry` |

`VerificationStatus.txt` lists every condition the same way - those the solver proved whole,
whose files are not written, as `nofile all=solver` - and the options the folder was generated
with (`options x=... t=... a=... names=...`).

Every run writes them. `--check` writes what it decided. A plain generation writes `solver` for
what the solver proved now, and keeps from the old line what still holds: a `solver` written for
the same fingerprint, an `isabelle` if `file=` - a hash of the file without its status line and of
every theory beneath it - is unchanged. A proof written into a file since makes its part
`unchecked`. The line is carried into a regenerated file, so an unchanged condition is still not
rewritten; a line carried into a changed one names the old fingerprint and is not believed.

`--recheck` is for after proving some conditions by hand (`Recheck`):

1. It reads the options from `VerificationStatus.txt` and generates the conditions again into a
   temporary folder, only to know what the printed ones must say.
2. If the folder is not what the program generates - a theory beneath the conditions differs, a
   condition file differs outside its proof blocks, one is missing and not recorded as proved by
   the solver, one is not generated any more (the program changed) - it writes nothing and says
   NOT CHECKED, listing the differences. Generating again keeps every proof.
3. Otherwise each part whose status still holds stays proved; every other part holding a proof,
   `failed` and `unchecked` alike, is built and judged as in 3.4, with the other parts of its file
   at `sorry`; every status line, `VerificationStatus.txt` and `VerificationReport.txt` are
   updated, and it exits with 3 unless every condition is proved.

The status line is a record, not a proof: `--recheck` believes what it says, under the
fingerprint and hash, which a person editing the line could defeat. `--check` believes none of it
and builds every proof again (or finds the result in the store under the same hashes).

## 4. The store

H2, embedded, one file. `incremental/Store`:

| Table | What |
|---|---|
| `run` | one row per generation against the store: program, hash of its text, generator scheme |
| `vc` | per run, each condition: key, key hash, kind, file name, fingerprint, status |
| `task` | per fingerprint, the condition in the form `--explain` compares (gzip) |
| `smt_result` | per query hash and solver: verdict, stage, time allowed, time taken |
| `smt_core` | per core index and solver: the hypothesis names of an unsat core and the hash of the script made of them |
| `kernel_result` | per hash of a condition file and the theories beneath it, and Isabelle version: the part lemmas Isabelle proved |

Answers are final for UNSAT and SAT. UNKNOWN is kept with the time it was given and skips the
query next time unless more time is given (`--smt-timeout`) or `--retry-unknown` (spec C4.2).

Statuses (`IncrementalReport.txt`): REUSED, REUSED_CORE, PROVED_SMT, REFUTED, MANUAL_REUSED,
MANUAL_MIGRATED, REPLAYED, STALE, MANUAL_PENDING; and against the previous run UNCHANGED,
CHANGED, NEW, OBSOLETE. Conditions changed since the previous run are tried first, then new
ones, then the rest (spec 4.7.1).

## 5. Unsat cores and slicing

**Cores** (`--smt-cores`). `inv` at the start of a cycle is given to the solver as one named
assertion per requirement (`h_base_inv_req_0`, ...) rather than as `(inv st0)` - the same claim,
as `elim conjE` has it. After a part is proved, it is asked again for its unsat core; the script
of the core's hypotheses alone is then solved too, and only if that is unsat is the core kept.
cvc5's core is relative to every unnamed assertion of the query, some of which the smaller
script leaves out, so it is not taken on trust. A later part whose own core script - built from
its hypotheses of the same names - is byte for byte the kept one is proved: every assertion of
that script is one of the part's. Cores are looked up by an index of the part's goal and every
hypothesis but those stating one of the program's invariants of a state - the conjuncts of `inv`
at the start, and the mid and low extra invariants assumed beside them - which is what an edited
requirement, or a change to which extra invariants there are, leaves alone. The index only finds
candidates; reuse still needs the core script to match byte for byte.

**What a proof needed.** The core is also the answer to "which extra invariants did this proof
use": every hypothesis is a named assertion, and each extra invariant is assumed by a hypothesis
of its own - in a cycle condition one per relevant invariant, and in an `EXTRA<n>` condition one
per member of `extraInv` (not `extraInv` whole, which would only say that some of them were used).
With `--smt-cores`, with or without a store, `SmtCores.txt` lists each proved part's core and the
extra invariants in it, and `SmtReport.txt` sums it up per invariant: how many proofs needed it,
of those that assumed it; in how many conditions; how many parts prove it. Without a store the
cores are found and reported but not kept. A core is enough for the proof cvc5 found, not
necessarily minimal, and another proof might need other invariants: "in no core" means "not
needed by these proofs", not "useless". On handDryer at `-x low -t explicit` every one of 64
proved parts has a core, and each extra invariant is needed by 5 to 10 of the 35 to 53 proofs that
assume it.

The core is a separate call because asking cvc5 to track cores in the proving query itself made
it prove less: on handDryer, 5 of 6 conditions in 80 s, against 6 of 6 in 30 s without.

**Slicing** (`--smt-slice`), as decided: generalise, never remove. For each part, every
assignment to a variable outside the part's cone of influence keeps its place in the chain but
writes a fresh constant instead of its value. The original condition is the generalised one
with each constant taken to be the value written, so a proof of the generalised one is a proof
of the original, whatever the cone. Removing the assignment instead would not be sound here:
ReflexBase's state is a history, and `substate`, `toEnvNum`, `ltime` and `prevProcState` read it,
so a write that changes no value read still changes the state it makes. The cone is the
variables the goal reads, those any hypothesis past the start reads, and, to a fixpoint, those
read by assignments to them. The sliced query is tried first; on failure the full one.

Slicing is SMT-only. The Isabelle file holds the full condition: a generalised lemma can be
false where the condition is true, and a person proving it needs the real values.

## 6. Where this differs from the specification

| Spec | Here | Why |
|---|---|---|
| 4.10, Phase 5: memoised generation | not done | C5.0: generation is seconds (bottleFilling, 1410 conditions, 2.5 s) and proving is hours. Generation is always complete, so I5 (no condition lost) holds by construction. |
| 4.4: parse Isabelle theories for the closure | closure from the definitions the generator writes | `Requirements.thy` and the rest are generated from the program, not written by hand; there is no `Inv.thy`. The fixed theories are hashed whole. |
| 3.5: one fingerprint per task | two: the lemma's (for proofs) and the query's (for solver answers) | A query hash is exact - it is what the solver read - and finer: a query reaches only the definitions it names. |
| 4.4: requirement = `definition`, `inv` = conjunction | as specified, with `inv_defs` | A recorded proof saying `inv_def` would no longer unfold the requirements; the replay ladder reads it as `inv_defs`. |
| 4.5: slicing removes steps | generalises their values | Removal is unsound for the history state model, see section 5. |
| 4.8: `VC_<keyHash12>.thy`, `imports Inv`, named lemma | numbered names by default, `--names stable` for key names; imports as before; lemma unnamed | Numbered names keep every tool, test and proofs file working; proofs follow their condition by key whatever the file is called. |
| 4.8: hypothesis names from step ids (risk 7) | `st<n>` as before, renamed when they shift (3.2) | Recorded proofs use `using assms`, which `lemmas assms` keeps; renaming follows the names that moved instead of changing every name. |
| 4.9: `:produce-unsat-cores` on the solver | a separate call per proof, opt-in, its script re-checked | Measured cost to proving power, section 5. |
| 3.7: trust levels, `--min-trust` | every stored answer is the solver's (L1); a manual proof is checked by Isabelle when the folder is built; replay is the kernel's (L3) | No reconstruction (L2) is done, so a single level is all there is. |
| solver z3 | cvc5, its four stages unchanged | That is the solver the SMT translation was built and measured with. |
| 5.1 layout, `vc-metadata.jsonl`, `--legacy-metadata` | flat folder as before; header in each file and the store | The scripts expect the flat folder; the current pipeline writes no metadata to be compatible with. |
| `vcgen gen/explain/gc` subcommands | flags of the one command | One CLI, as before. |
| 4.11, Phase 6: certify | not done | MAY. |

Two generated names used to be counted across the whole program and are now local, so an edit
elsewhere renames neither: loop invariants are `loopInv_<process>_<state>_<k>` (was `loopInv<n>`),
and the light states split out of a `wait` or `slice` are numbered within their own state.
In SMT, the functions a definition introduces are named after it (`req_0_lambda0`) and the bound
states are renumbered within each command, for the same reason.

## 7. Measured

**Determinism (C0).** Two runs on each ReflexVCG3 program are byte-identical.

**Mutations (section 7 of the spec), without the solver** - `IncrementalMutationTest`, written to
`target/incremental-mutations.txt`. For every mutation: the incremental run produces exactly the
(key, fingerprint) pairs a fresh one does (I5); a proof is kept exactly where its condition's
fingerprint is unchanged, stale where the key survives with another fingerprint; and every proof
written is still in a condition file or in the archive (I7).

| | mutation | program | conditions | keys kept | fingerprints kept |
|---|---|---|---|---|---|
| M1 | a time constant changed | trafficLights | 12 → 12 | 100 % | 0 % |
| M2 | `TURNED_ON` → `TURNED_OFF` in heatUp | bottleFilling | 705 → 705 | 100 % | 54 % |
| M3 | MainLoop.begin also starts ForceSterilization | bottleFilling | 705 → 679 | 95.7 % | 92.3 %, 4 new |
| M4 | a state `pause` added | bottleFilling | 705 → 835 | 100 % | 0 % |
| M5 | an assignment added to heatUp | bottleFilling | 705 → 705 | 100 % | 54 % |
| M6 | a requirement added | bottleFilling | 705 → 705 | 100 % | 0 % |
| M7 | a requirement strengthened | bottleFilling | 705 → 705 | 100 % | 0 % |
| M8 | a variable renamed | trafficLights | 12 → 12 | 75 % | 0 % |
| M9 | two processes swapped | bottleFilling | 705 → 705 | 0.1 % | 0 % |
| M10 | `A \|\| B` → `B \|\| A` | trafficLights | 12 → 12 | 75 % | 75 % |
| M11 | an else branch added | bottleFilling | 705 → 705 | 100 % | 77 % |
| M12 | a case added | switchTest2 | 5 → 6 | 100 % | 60 % |

Local edits (M2, M5, M10, M11) change nothing that does not pass the place edited, which the test
asserts. M1, M4, M6, M7, M8 change every fingerprint, correctly: each changes a definition every
cycle condition states - `constants`, the derived state invariant in `inv`, a requirement - and
that is what cores are for. M3 is not the specification's (removing a `stop`): no `stop` in the
fixtures changes what the static analysis can see, so it adds a `start` instead, which makes 4
conditions possible that were not and 30 impossible that were.

**With cvc5** (handDryer, 6 conditions, 60 parts, `-t explicit`): a first run against an empty
store proves what a run without one does, and writes the same files (I4); a second asks the
solver nothing and takes 1 s instead of 30 (C1.1). With `--smt-cores`, after a requirement is
added, 55 of the 60 unchanged parts are proved through their cores, in 32 solver calls instead of
179 (C4.1).

**Proofs in files, in Isabelle.** palletStation's 36 recorded proofs, imported into its condition
files, are all accepted by `check-with-isabelle.sh` reading them from the files. With an unused
constant then added - every one of those conditions changes fingerprint, since they all assume
`constants` - all 36 go stale (68 parts, each proof naming `constants_def`), and `--replay`
puts all 68 back on the first rung, as written: Isabelle accepts each for the part as it is now.
`--check` in the same run then finds the same 36 conditions proved by Isabelle and the other 26
open, and exits with 3; the whole run, replay and check, takes 201 s. On handDryer with an input
added at the head of the cycle - every state shifts by one - a proof listing its facts by state
comes back on the second rung, renamed, and a wrong proof is neither put back nor counted
(`IsabelleLadderTest`, run with `-Disabelle.tests=true`).

**Slicing, with cvc5** (barrier, 33 conditions, 396 parts; the edit rewrites `up = true` as
`up = !opened` inside `if (!opened)` - the same value, written differently):

| | first run | after the edit |
|---|---|---|
| store | 32 proved, 1 open; 402 solver calls; 49 s | 358 of 396 parts reused; 36 calls; 7 s |
| store, `--smt-slice` | 32 proved, 1 open; 410 calls, 198 parts proved sliced; 93 s | 385 of 396 parts reused; 9 calls; 2 s |

Slicing proves what the full queries prove here, and keeps the answers of the parts that never
read `up` through the edit. It doubles the first run, a part its sliced form cannot prove being
asked twice, which is why it is opt-in (spec C3.3: measure before making it the default).

## 8. Tests

`RecheckTest` (with a stand-in for Isabelle: only the files holding proofs are built, a part
accepted before and unchanged is not built again, a mended proof is, statuses are kept by a plain
generation and ignored by `--check`; a folder edited outside its proof blocks, a requirement
edited, a program changed are NOT CHECKED and left as they are; the recorded options are used; a
condition the solver proved whole stays proved; a proof running ML is not built),
`ConditionStatusTest` (the status line, the file hash, the skeleton, the ML check),
`IsabelleCheckTest` (opt-in: section 3.4), `CoreUseTest` (with cvc5: cores name the extra invariants a proof needed, without a store too;
after an edit, a proof is reused through its core only where nothing its core names changed, and a
core is still found after extra invariants are dropped), `ProofRenamingTest` (a requirement inserted, an input inserted at the head, contradicted
pairings dropped), `VerificationGateTest` (without Isabelle only the solver counts; a condition
without its file, a stray file and a case-study ROOT missing a condition are reported; a part the
solver proved needs no proof), `incremental/IncrementalMutationTest` (the twelve mutations, section 7), `FingerprintTest` (spec 9.2:
a requirement, a constant, the clock, the extra invariants, a step, a guard, a loop invariant, the
fixed theories each change the fingerprints that depend on them; a comment changes none),
`ProofKeeperTest` (an unchanged regeneration touches no file; a proof follows its condition when
the numbering shifts; stable names; migration of a file from before keys; a condition gone is
archived; stale blocks), `IncrementalRunTest` (`--explain` names the added statement and its line;
with cvc5: I4, C1.1, C4.1 and the verify mode; garbage collection). The fixtures are the
ReflexVCG3 case studies, copied to `src/test/resources/programs-case`.

## 9. Not done

- Phase 5 (memoised generation) and Phase 6 (certification through Isabelle's `smt`): see section 6.
- GasSeparator.rcs is in the old syntax and was not ported; the mutations run on the ReflexVCG3
  programs instead.
- The specification's ideal for M1 and M5 - only the conditions through the changed timeout or
  assignment change - holds for keys and for the conditions not passing it, not for those
  stating `inv`: `constants` and the derived invariants are part of `inv`. Cores recover the
  proofs of the parts that did not use them; nothing recovers the Isabelle fingerprint.
- Replay and the gate build in one Isabelle build per rung, a session per candidate, four at a
  time. A file that does not build as a whole is rebuilt part by part, so a proof that times
  out is waited for twice; reporting each part as it is proved would save the second wait.
- No Sledgehammer rung (3.3).
