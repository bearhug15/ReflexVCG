# What `incremental-vcgen-paper.tex` should change

The paper was not edited. This lists where the implementation now differs from what it says,
with a suggested wording in Russian where a passage needs one. Section and label names refer to
the paper as it stands.

---

## 1. Unsat cores: the index and what cores are for (section "Части, обобщение и ядра", `sec:cores`)

**What changed.**

1. The core index leaves out more hypotheses. It used to omit only the conjuncts of the
   invariant at the start (`h_base_inv_*`). It now also omits every hypothesis that does nothing
   but apply one of the program's invariant predicates to a state. Those predicates are a conjunct
   of `inv`, a mid or low extra invariant, or `extraInv`.
2. Cores are also found without a store, and are then reported but not kept.
3. They are reported per part (`SmtCores.txt`) and summed up per extra invariant (`SmtReport.txt`).

**Why it matters for the paper.** The paragraph "Ядра" defines the index as "хеш цели,
объявлений и всех гипотез, кроме конъюнктов начального инварианта; правка требования его не
меняет". That is now too narrow. Lemma `lem:core` and the remark after it are unaffected: the
index is only a lookup key, and soundness rests on the hash of the core script, which is unchanged.

**Suggested replacement** for the sentence defining the index:

> Индекс $x$ — хеш цели, объявлений и всех гипотез, кроме тех, что лишь применяют к состоянию
> один из инвариантов программы: конъюнкты начального инварианта и предполагаемые рядом с ним
> дополнительные инварианты. Ни правка требования, ни изменение набора дополнительных
> инвариантов его не меняют, и ядро, не называющее изменённого, находится снова.

**Suggested addition** after the paragraph (optional, if the paper should mention the report):

> Ядро отвечает и на вопрос, какие дополнительные инварианты понадобились доказательству части:
> каждый из них — отдельная именованная гипотеза. Отчёт генератора перечисляет ядро каждой
> доказанной части и для каждого инварианта — во скольких доказательствах, где он предполагался,
> он вошёл в ядро. Ядро достаточно для найденного решателем доказательства, но не обязательно
> минимально и не единственно: инвариант, не вошедший ни в одно ядро, не нужен *этим*
> доказательствам, что не значит, что он бесполезен.

In algorithm `alg:select`, the line that adds a core record to $\mathcal C$ should say it does so
only with a store; without one the core is used for the report alone.

## 2. Extra invariants in the obligations proving them

**What changed.** An `EXTRA<n>` condition, which shows that the mid and low invariants are kept,
used to assume them as one hypothesis `extraInv st0`. It now assumes each member as a hypothesis
of its own, named after it, as `inv` is assumed one conjunct at a time.

**Why it matters for the paper.** Only if the paper describes these obligations' hypotheses. It
currently mentions extra invariants only as conjuncts of `Inv` (definition `def:parts`) and in the
related work, so no passage is wrong. If the parts definition is extended to them, it should say
"the hypotheses $\mathit{extraInv}(s_0)$ are split into their conjuncts, as $\Inv(s_0)$ is".

**Effect on reuse, worth a sentence in the evaluation.** The proofs written in `EXTRA` files
before this change go STALE once. The hypothesis `extra_inv` they could name is gone, so the
keeper no longer finds every old hypothesis among the new ones. The first replay rung usually
brings them back, since `using assms` still holds every member.

## 3. Evaluation (section `sec:eval`)

Optional new measurement, answering "which extra invariants do the solver's proofs need". On
handDryer at `-x low`, explicit temporal operators: 64 of 64 proved parts have a checked core. The
summary below appears in `SmtReport.txt`:

| invariant | in | needed / assumed |
|---|---|---|
| `extra_states_Dryer` | inv | 5 / 53 |
| `extra_vars_Dryer_Wait` | extraInv | 9 / 35 |
| `extra_vars_Dryer_Work` | extraInv | 10 / 43 |
| `extra_timer_Dryer_Work` | extraInv | 5 / 43 |
| `extra_trans_Dryer_Wait` | extraInv | 5 / 35 |
| `extra_trans_Dryer_Work` | extraInv | 5 / 43 |

The implementation paragraph's list of modes should say that cores can be asked for without a
store.

## 4. The gate's check of a kernel build (`alg:gate`, invariant (K), `thm:gate`)

**What was wrong.** The proof of `thm:gate` says "лемма-часть утверждает $g_k$ при гипотезах
контекста", but the gate checked only that the part's theorem had no oracle. A proof block is text
placed ahead of every later statement of its file, and in Isabelle 2025-2 a block could, without
leaving an oracle:

- change how a later statement reads: a `notation` made `"req_0 st_final"`, and `"inv st_final"`
  with it, read as `True`, so the part and the generated lemma joining the parts both built;
- leave the context with `end`, add an `axiomatization`, derive anything from it and open a
  context again: every later part, and the joining lemma, built by `blast`;
- add an axiom from ML (`local_setup` with `Thm.add_axiom_global`).

Also, "built" meant only that a report file existed, which a block could write itself.

**What the gate does now.** Each kernel build holds three theories: the file as it is ($T$), the
generator's own text of it with every block at `sorry` ($T_E$, taken from the generator, not from
the file), and a check importing both ($T_C$). A part lemma counts when its proposition is
alpha-equivalent to the one in $T_E$ with no hypotheses left over, it depends on no oracle, $T$
adds no axiom $T_E$ lacks, and the session is reported finished with the check's report carrying
a number chosen for that build. A block that runs ML is not built at all, since $T_C$ inherits
$T$'s ML environment. A file whose text outside the proof blocks differs from the generator's is
reported, and its proofs are not believed. All three tricks above are then caught
(`IsabelleCheckTest`, against Isabelle).

**Suggested changes.**

Invariant (K), replacing "и каждая лемма из $\Pi$ доказана в этой сборке без оракулов (в
частности, без \texttt{sorry})":

> и каждая лемма из $\Pi$ принята в этой сборке проверкой, импортирующей и собранные теории, и
> текст условия, каким его породил генератор, со всеми блоками на \texttt{sorry}: утверждение
> леммы альфа-эквивалентно утверждению той же леммы в порождённом тексте, лемма не зависит от
> оракулов (в частности, от \texttt{sorry}), теория условия не добавляет аксиом, а сборка
> завершилась.

In `alg:gate`, the line "$\Pi_t\gets$ леммы, доказанные без оракулов" becomes

> $\Pi_t\gets$ леммы, принятые проверкой (утверждение совпадает с порождённым, нет оракулов,
> нет новых аксиом, сборка завершена)

and two lines go before the line computing $O_t$:

> **if** текст файла вне блоков доказательств отличается от порождённого **then** сообщить; части
> файла не засчитываются **end if**
>
> исключить из $O_t$ части, блок которых исполняет ML

In the proof of `thm:gate`, the sentence "Лемма-часть утверждает $g_k$ при гипотезах контекста;"
becomes

> Лемма-часть утверждает $g_k$ при гипотезах контекста: по (K) её утверждение совпадает с
> утверждением порождённого текста, где блоков доказательств нет и прочесть утверждение иначе
> нечему, а теория не добавляет аксиом, так что лемма выводима в теориях под условием;

and one assumption should be stated where the others are, since the check runs in Isabelle's ML:

> Блок доказательства не исполняет ML (это проверяется по тексту блока): иначе он мог бы
> переопределить функции, которыми написана сама проверка.

## 5. Status lines and `--recheck` (new; section `sec:gate` or the implementation section)

**What was added.** Every condition file now records, after `begin`, the standing of each part:
`solver`, `isabelle`, `failed`, `unchecked` or `open`, with the fingerprint of the condition the
line was written for and a hash of the file and the theories beneath it. A file
`VerificationStatus.txt` lists every condition, including those the solver proved whole and whose
files are not written, and the generation options. A new mode, `--recheck`, is for after a person
has proved some conditions by hand: it generates nothing in the folder, regenerates into a
temporary one only to know what the printed conditions must say, refuses a folder that differs
from it, keeps every part whose line still holds (a `solver` written for the same fingerprint, an
`isabelle` for an unchanged file), builds every other part holding a proof as the gate does, and
updates the lines.

**Why it matters for the paper.** The gate (`alg:gate`) takes nothing from earlier runs except
through $\mathcal K$, and `thm:gate` is about it alone; nothing there changes. If the paper
describes the recheck mode, it should say that its verdict rests on the status lines as well as
on (K), so it is a convenience for the person proving, and the gate stays the verdict to trust.

**Suggested paragraph** at the end of section `sec:gate`:

> Каждый файл условия хранит после \texttt{begin} строку состояния: для каждой части — доказана ли
> она решателем, принята ли ядром, отвергнута, не проверена или открыта, вместе с отпечатком
> условия, для которого строка записана, и хешем файла и теорий под ним. Режим повторной проверки
> предназначен для того, кто доказывает условия вручную: он ничего не порождает в каталоге,
> порождает УК заново во временный каталог лишь затем, чтобы знать, что должны утверждать
> напечатанные, отказывается работать с каталогом, который с ним расходится, сохраняет за частью
> состояние «доказана», если строка записана для того же отпечатка (решатель) или для того же
> файла (ядро), собирает остальные части с доказательствами так же, как алгоритм~\ref{alg:gate},
> и обновляет строки. Его вердикт опирается и на строки состояния, поэтому окончательный вердикт —
> по-прежнему алгоритм~\ref{alg:gate}, который строкам не верит.
