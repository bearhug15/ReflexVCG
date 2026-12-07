package su.nsk.iae.reflex.smt;

import su.nsk.iae.reflex.vc.VerificationCondition;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Tries each condition with an SMT solver before it is issued for Isabelle - the proving
 * step of mainOverview.tex.
 *
 * <p>A condition goes through the stages in order, each a larger proof context, until one
 * settles it: first the theory and the program's definitions alone, then with the base
 * lemmas, then each of the two again with enumerative instantiation for the quantifiers
 * E-matching did not instantiate. Unsat proves it; sat refutes it, and the model is the counterexample;
 * unknown at the last stage leaves it for Isabelle. Each open condition's last query is kept,
 * so it can be run again by hand.
 */
public final class SmtDischarger {

    private static final String PROVED_NOW = "now";
    private static final String EXACT_CACHE = "recorded";
    private static final String GEN_CACHE = "recorded generalized";
    private static final String CORE_CACHE = "recorded core";

    private enum Role {
        FULL_SOLVE, GEN_SOLVE, CORE_EXTRACT, CORE_RECHECK
    }

    private static final class Calls {
        final LongAdder count = new LongAdder();
        final LongAdder millis = new LongAdder();
    }

    /** What became of a condition. */
    public enum Status {
        /** The solver proved it. */
        PROVED,
        /** The solver found a state in which it fails. */
        FAILS,
        /** Every stage ran out of time or gave up. */
        OPEN,
        /** It uses something with no SMT reading, so it was not tried. */
        UNTRANSLATED,
        /** The solver rejected the query: a fault in the translation. */
        ERROR
    }

    /**
     * @param parts  how many parts the condition was asked about in
     * @param reused how many of them an earlier run had already settled
     * @param proved which parts were proved, in the order the condition's parts come in -
     *               the conjuncts of inv, or of what it shows - empty where it was not tried
     * @param cores  what each part rests on, in the same order; empty where it was not tried
     */
    public record Outcome(String name, Status status, String stage, long millis, String detail,
                          Metrics metrics, int parts, int reused, int reusedByCore, List<Boolean> proved,
                          List<PartCore> cores) {
        public Outcome(String name, Status status, String stage, long millis, String detail) {
            this(name, status, stage, millis, detail, Metrics.NONE, 0, 0, 0, List.of(), List.of());
        }

        public Outcome(String name, Status status, String stage, long millis, String detail,
                       Metrics metrics, int parts, int reused, int reusedByCore, List<Boolean> proved) {
            this(name, status, stage, millis, detail, metrics, parts, reused, reusedByCore, proved, List.of());
        }

        Outcome with(Metrics measured) {
            return new Outcome(name, status, stage, millis, detail, measured, parts, reused, reusedByCore, proved, cores);
        }

        Outcome counting(int parts, int reused, int reusedByCore, List<Boolean> proved, List<PartCore> cores) {
            return new Outcome(name, status, stage, millis, detail, metrics, parts, reused, reusedByCore, proved, cores);
        }

        /** Whether part {@code index} was proved. */
        public boolean provedPart(int index) {
            return status == Status.PROVED || (index < proved.size() && proved.get(index));
        }

        /** Whether every part was settled by an earlier run, the solver not asked at all. */
        public boolean isReused() {
            return parts > 0 && reused == parts;
        }
    }

    /**
     * What one part of a condition rests on.
     *
     * @param label      the part, as the report names it
     * @param proved     whether the solver proved it
     * @param how        how it was proved: {@code "now"} by the solver in this run, {@code "recorded"}
     *                   by an answer an earlier run recorded for the same query, {@code "recorded core"}
     *                   by a core an earlier run kept; null where it was not proved
     * @param hypotheses the hypotheses of its checked unsat core, by their SMT names; null
     *                   where no core is known - it was not proved, cores were not asked for,
     *                   it was proved in its sliced form, or an earlier run kept no core
     * @param extras     the extra invariants those hypotheses state; null where no core is known
     * @param assumed    the extra invariants the condition assumes, whether the proof used them or not
     * @param goal       the extra invariants the part's goal states: the one it proves, for a conjunct of inv
     */
    public record PartCore(String label, boolean proved, String how, List<String> hypotheses, List<String> extras,
                           List<String> assumed, List<String> goal) {
        public boolean coreKnown() {
            return hypotheses != null;
        }
    }

    /**
     * How much a condition asks of the solver, read off its own formulas - assumptions and
     * goals, not the theory every condition shares: their size, how many quantifiers they
     * hold, and how deeply those nest.
     */
    public record Metrics(int characters, int quantifiers, int depth) {
        static final Metrics NONE = new Metrics(0, 0, 0);

        static Metrics of(String text) {
            int quantifiers = 0;
            int deepest = 0;
            // The paren depth at which each enclosing quantifier was opened.
            java.util.ArrayDeque<Integer> open = new java.util.ArrayDeque<>();
            int parens = 0;
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch == '(') {
                    parens++;
                    if (text.startsWith("(forall ", i) || text.startsWith("(exists ", i)) {
                        quantifiers++;
                        open.push(parens);
                        deepest = Math.max(deepest, open.size());
                    }
                } else if (ch == ')') {
                    while (!open.isEmpty() && open.peek() == parens) {
                        open.pop();
                    }
                    parens--;
                }
            }
            return new Metrics(text.length(), quantifiers, deepest);
        }
    }

    /** One attempt: a proof context, and how the solver is asked to work on it. */
    private record Stage(String label, SmtProgram.Layer layer, List<String> options) {
    }

    private static final List<Stage> STAGES = List.of(
            new Stage("definitions", SmtProgram.Layer.DEFINITIONS, List.of()),
            new Stage("base lemmas", SmtProgram.Layer.BASE, List.of()),
            // Enumerative instantiation tries every ground term in every quantifier, the
            // lemmas' included: with them it can drown in instances where without them it
            // closes at once - so it is tried on the smaller context first.
            new Stage("definitions, enumerative instantiation", SmtProgram.Layer.DEFINITIONS,
                    List.of("--enum-inst")),
            new Stage("base lemmas, enumerative instantiation", SmtProgram.Layer.BASE,
                    List.of("--enum-inst")));

    private final SmtProgram program;
    private final SmtSolver solver;
    private final long timeoutMillis;
    private final int threads;
    private final Path queries;
    private final Map<String, VerificationCondition> submitted = new LinkedHashMap<>();
    /** When each condition is to be tried, lower first; the order submitted among equals. */
    private final Map<String, Integer> priorities = new LinkedHashMap<>();
    /** The most one condition may take, all its parts and stages together; 0 for no limit. */
    private long conditionBudgetMillis;
    /** Whether the query of each proved part is kept too, beside those of the open ones. */
    private boolean keepProvedQueries;
    /** What earlier runs answered; null to ask the solver everything. */
    private SmtCache cache;
    /** Whether a query an earlier run could not settle in the same time is asked again. */
    private boolean retryUnknown;
    /** Whether what the cache settles is also asked afresh, to check the cache. */
    private boolean verifyCache;
    /** Whether a proof's unsat core is asked for and kept, for reuse after a requirement changes. */
    private boolean keepCores;
    /** Whether each part is first asked with what lies outside its cone generalised. */
    private boolean slice;
    private final AtomicInteger slicedProofs = new AtomicInteger();
    /** Final answers of this run, so a query two conditions share is asked once. */
    private final Map<String, SmtSolver.Answer> thisRun = new ConcurrentHashMap<>();
    private final Map<Role, Calls> solverCalls = new java.util.EnumMap<>(Role.class);
    private final LongAdder unknownReused = new LongAdder();
    private long runNanos;
    private final List<String> discrepancies = java.util.Collections.synchronizedList(new ArrayList<>());
    /** The checked core of each query proved in this run, so a query two conditions share is cored once. */
    private final Map<String, List<String>> coresThisRun = new ConcurrentHashMap<>();

    /**
     * @param queries where the query of each condition left open is written, or null for
     *                nowhere
     */
    public SmtDischarger(SmtProgram program, SmtSolver solver, long timeoutMillis, int threads,
                         Path queries) {
        this.program = program;
        this.solver = solver;
        this.timeoutMillis = timeoutMillis;
        this.threads = Math.max(1, threads);
        this.queries = queries;
        for (Role role : Role.values()) {
            solverCalls.put(role, new Calls());
        }
    }

    public SmtSolver getSolver() {
        return solver;
    }

    public SmtProgram getProgram() {
        return program;
    }

    /** Whether proofs' unsat cores are being asked for. */
    public boolean isKeepingCores() {
        return keepCores;
    }

    public long getTimeoutMillis() {
        return timeoutMillis;
    }

    /**
     * The most the solver may spend on one condition, every part and stage of it together.
     * A condition that reaches it is left open where it stands; no single call is given more
     * than what remains of it. 0, the default, sets no limit beyond the time per call.
     */
    public void setConditionBudgetMillis(long millis) {
        this.conditionBudgetMillis = Math.max(0, millis);
    }

    public long getConditionBudgetMillis() {
        return conditionBudgetMillis;
    }

    /**
     * Keeps the query that proved each part, as {@code <name>.part<k>.smt2}, so a proved
     * condition can be checked again - or its proof replayed - from what the solver was given.
     */
    public void setKeepProvedQueries(boolean keep) {
        this.keepProvedQueries = keep;
    }

    /**
     * Answers recorded by earlier runs, and where this run's go. A query whose answer is
     * recorded as a proof or a counterexample is not asked again; one recorded as unknown is
     * not asked again with no more time than it had then, unless {@link #setRetryUnknown}.
     */
    public void setCache(SmtCache cache) {
        this.cache = cache != null && solver.cacheIdentity().isPresent() ? cache : null;
        if (cache != null && this.cache == null) {
            System.err.println("SMT persistent cache disabled: solver identity unavailable; using fresh checks.");
        }
    }

    public void setRetryUnknown(boolean retry) {
        this.retryUnknown = retry;
    }

    /**
     * Asks the solver afresh about every part the cache settles too, and records where the
     * two disagree - the differential check of incremental generation. A recorded proof the
     * solver now refutes would mean the cache is wrong; one it now merely fails to repeat in
     * time is reported, and is not.
     */
    public void setVerifyCache(boolean verify) {
        this.verifyCache = verify;
    }

    /**
     * Whether each proof's unsat core is also found - and, with a cache, kept. It says which
     * hypotheses the proof rested on, extra invariants among them, which the report lists;
     * and a later run reuses a proof whose hypotheses are all still there although others
     * changed - which is what a requirement added or edited leaves of most proofs. It costs
     * two solver calls per proof found: one asking for the core, one checking the script
     * made of it. The query that proves the part is asked exactly as without, since asking
     * cvc5 to track cores makes it prove less.
     */
    public void setKeepCores(boolean keep) {
        this.keepCores = keep;
    }

    /**
     * Whether each part is first asked in its sliced form - every assignment outside its cone
     * of influence generalised to a fresh value - and only on failure as it is. A proof of
     * the sliced form proves the part; the sliced form reads the same after an edit to any
     * value it generalises, so its answer is reused across such edits.
     */
    public void setSlice(boolean slice) {
        this.slice = slice;
    }

    /** How many parts were proved in their sliced form. */
    public int getSlicedProofs() {
        return slicedProofs.get();
    }

    /** How many times the solver was actually run. */
    public int getSolverCalls() {
        return solverCalls.values().stream().mapToInt(c -> c.count.intValue()).sum();
    }

    /** Stable machine-readable totals. Proof and open counts refer to SMT parts. */
    public String runMetrics(List<Outcome> outcomes) {
        long parts = outcomes.stream().mapToLong(Outcome::parts).sum();
        long errors = outcomes.stream().filter(o -> o.status() == Status.ERROR).count();
        long untranslated = outcomes.stream().filter(o -> o.status() == Status.UNTRANSLATED).count();
        long refuted = outcomes.stream().filter(o -> o.status() == Status.FAILS).count();
        Map<String, Long> closures = new LinkedHashMap<>();
        for (Outcome outcome : outcomes) {
            for (PartCore part : outcome.cores()) {
                if (part.proved()) {
                    closures.merge(part.how(), 1L, Long::sum);
                }
            }
        }
        long proved = closures.values().stream().mapToLong(Long::longValue).sum();
        StringBuilder metrics = new StringBuilder(String.format(java.util.Locale.ROOT,
                "SMT_METRICS vcs=%d parts=%d proved=%d open=%d errors=%d refuted=%d untranslated=%d"
                        + " closed_exact_cache=%d closed_gen_cache=%d closed_core_cache=%d closed_proved_this_run=%d"
                        + " unknown_reused=%d smt_wall_s=%.6f",
                outcomes.size(), parts, proved, parts - proved - errors - refuted, errors, refuted, untranslated,
                closures.getOrDefault(EXACT_CACHE, 0L), closures.getOrDefault(GEN_CACHE, 0L),
                closures.getOrDefault(CORE_CACHE, 0L), closures.getOrDefault(PROVED_NOW, 0L),
                unknownReused.sum(), runNanos / 1e9));
        solverCalls.forEach((role, calls) -> {
            String label = role.name().toLowerCase(java.util.Locale.ROOT);
            metrics.append(' ').append(label).append("_calls=").append(calls.count.sum());
            metrics.append(' ').append(label).append("_sum_ms=").append(calls.millis.sum());
        });
        return metrics.toString();
    }

    /** Where a fresh answer disagreed with a recorded one, when the cache is being verified. */
    public List<String> getDiscrepancies() {
        return List.copyOf(discrepancies);
    }

    /** A condition to try, under the name its theory file has. */
    public void submit(String name, VerificationCondition condition) {
        submitted.put(name, condition);
    }

    /** A condition to try, tried before those of a higher priority whatever order they came in. */
    public void submit(String name, VerificationCondition condition, int priority) {
        submitted.put(name, condition);
        priorities.put(name, priority);
    }

    /** Tries every condition submitted, several at once, and says what became of each. */
    public List<Outcome> run() {
        long startedAt = System.nanoTime();
        if (queries != null) {
            try {
                Files.createDirectories(queries);
                Files.deleteIfExists(queries.resolve("SmtProgress.txt"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<String> order = new ArrayList<>(submitted.keySet());
            order.sort(java.util.Comparator.comparingInt(name -> priorities.getOrDefault(name, 0)));
            Map<String, Future<Outcome>> started = new LinkedHashMap<>();
            for (String name : order) {
                VerificationCondition condition = submitted.get(name);
                started.put(name, pool.submit(() -> logged(attempt(name, condition))));
            }
            // Reported in the order submitted, whatever order they were tried in.
            List<Outcome> outcomes = new ArrayList<>();
            for (String name : submitted.keySet()) {
                outcomes.add(started.get(name).get());
            }
            return outcomes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while proving", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("proving failed: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
            runNanos = System.nanoTime() - startedAt;
        }
    }

    /** One condition, through the stages until one settles it. */
    public Outcome attempt(String name, VerificationCondition condition) {
        SmtProgram.Prepared prepared;
        try {
            prepared = program.prepare(condition);
        } catch (SmtRenderer.Untranslatable e) {
            return new Outcome(name, Status.UNTRANSLATED, "", 0, e.getMessage());
        }
        return solve(name, prepared).with(Metrics.of(prepared.conditionText()));
    }

    private Outcome solve(String name, SmtProgram.Prepared prepared) {
        int[] reused = new int[2];
        boolean[] proved = new boolean[prepared.goalCount()];
        List<List<String>> cores = new ArrayList<>(java.util.Collections.nCopies(prepared.goalCount(), null));
        String[] how = new String[prepared.goalCount()];
        Outcome outcome = solveParts(name, prepared, reused, proved, cores, how);
        List<Boolean> parts = new ArrayList<>();
        List<PartCore> rests = new ArrayList<>();
        List<String> assumed = prepared.extrasAssumed();
        for (int goal = 0; goal < proved.length; goal++) {
            parts.add(proved[goal]);
            List<String> core = proved[goal] ? cores.get(goal) : null;
            rests.add(new PartCore(prepared.label(goal), proved[goal], proved[goal] ? how[goal] : null,
                    core == null ? null : List.copyOf(core),
                    core == null ? null : prepared.extrasIn(core), assumed, prepared.extrasInGoal(goal)));
        }
        return outcome.counting(prepared.goalCount(), reused[0], reused[1], List.copyOf(parts), List.copyOf(rests));
    }

    /**
     * @param reused counts the parts an earlier run settled: in all, and through a core
     * @param proved marks each part proved, by the solver or by what earlier runs recorded
     * @param cores  gets the hypotheses of each proved part's core, where one is known
     * @param how    gets how each proved part was proved, as {@link PartCore#how}
     */
    private Outcome solveParts(String name, SmtProgram.Prepared prepared, int[] reused, boolean[] proved,
                               List<List<String>> cores, String[] how) {
        // Each part goes through the stages on its own; one proved early is not asked again.
        List<Integer> open = new ArrayList<>();
        for (int goal = 0; goal < prepared.goalCount(); goal++) {
            open.add(goal);
        }
        long total = 0;
        String hardest = "";
        // What an earlier run settled, at whichever stage it was settled at.
        if (cache != null) {
            List<Integer> unsettled = new ArrayList<>();
            for (int goal : open) {
                Settled settled = recorded(prepared, goal);
                if (settled == null) {
                    CoreHit core = byCore(prepared, goal);
                    if (core == null) {
                        unsettled.add(goal);
                    } else {
                        reused[0]++;
                        reused[1]++;
                        proved[goal] = true;
                        how[goal] = core.cached().currentRun() ? PROVED_NOW : CORE_CACHE;
                        cores.set(goal, core.cached().value().names());
                        hardest = "recorded core: " + core.stage().label();
                        if (verifyCache) {
                            verify(name, prepared, goal, core.stage());
                        }
                    }
                } else if (settled.answer().verdict() == SmtSolver.Verdict.UNSAT) {
                    reused[0]++;
                    proved[goal] = true;
                    how[goal] = settled.how();
                    if (keepCores) {
                        var core = fittingCore(settled.query(), settled.stage());
                        cores.set(goal, core == null ? null : core.value().names());
                    }
                    hardest = "recorded: " + settled.stage().label();
                    if (verifyCache) {
                        verify(name, prepared, goal, settled.stage());
                    }
                } else {
                    reused[0]++;
                    return new Outcome(name, Status.FAILS, "recorded: " + settled.stage().label(), 0,
                            prepared.label(goal) + " fails (as recorded):\n" + settled.answer().detail());
                }
            }
            open = unsettled;
            if (open.isEmpty()) {
                return new Outcome(name, Status.PROVED, hardest, 0, "");
            }
        }
        long deadline = conditionBudgetMillis == 0 ? Long.MAX_VALUE
                : System.currentTimeMillis() + conditionBudgetMillis;
        boolean spent = false;
        for (Stage stage : STAGES) {
            List<Integer> still = new ArrayList<>();
            for (int goal : open) {
                long remaining = deadline - System.currentTimeMillis();
                if (spent || remaining < 100) {
                    // Out of time for this condition: what is left stays open.
                    spent = true;
                    still.add(goal);
                    continue;
                }
                String query = prepared.script(stage.layer(), goal);
                SmtSolver.Answer answer = ask(prepared, goal, stage, Math.min(timeoutMillis, remaining), cores);
                total += answer.millis();
                switch (answer.verdict()) {
                    case UNSAT:
                        proved[goal] = true;
                        how[goal] = PROVED_NOW;
                        hardest = stage.label();
                        if (keepProvedQueries) {
                            keep(name + ".part" + goal, query);
                        }
                        break;
                    case SAT:
                        keep(name, query);
                        return new Outcome(name, Status.FAILS, stage.label(), total,
                                prepared.label(goal) + " fails:\n" + answer.detail());
                    case ERROR:
                        keep(name, query);
                        return new Outcome(name, Status.ERROR, stage.label(), total,
                                prepared.label(goal) + ": " + answer.detail());
                    default:
                        still.add(goal);
                }
            }
            open = still;
            if (open.isEmpty()) {
                return new Outcome(name, Status.PROVED, hardest, total, "");
            }
            if (spent) {
                break;
            }
        }
        Stage last = STAGES.get(STAGES.size() - 1);
        keep(name, prepared.script(last.layer(), open.get(0)));
        List<String> labels = open.stream().map(prepared::label).toList();
        return new Outcome(name, Status.OPEN, spent ? "time budget spent" : last.label(), total,
                (prepared.goalCount() - open.size()) + " of " + prepared.goalCount()
                        + " parts proved; open: " + String.join(", ", labels)
                        + (spent ? " (the " + conditionBudgetMillis + " ms budget ran out)" : ""));
    }

    /** A part an earlier run settled: the answer it recorded, and the stage the query was asked at. */
    private record Settled(SmtSolver.Answer answer, Stage stage, SmtProgram.Query query, String how) {
    }

    /** The proof or counterexample an earlier run recorded for a part, at any stage. */
    private Settled recorded(SmtProgram.Prepared prepared, int goal) {
        for (Stage stage : STAGES) {
            if (slice) {
                SmtProgram.Query sliced = prepared.slicedQuery(stage.layer(), goal);
                if (sliced != null) {
                    var cached = cache.lookupWithOrigin(sliced.script(), solverId(stage));
                    if (cached.isPresent() && cached.get().value().verdict() == SmtSolver.Verdict.UNSAT) {
                        return new Settled(new SmtSolver.Answer(SmtSolver.Verdict.UNSAT, "", 0), stage, sliced,
                                cached.get().currentRun() ? PROVED_NOW : GEN_CACHE);
                    }
                }
            }
            SmtProgram.Query full = prepared.fullQuery(stage.layer(), goal);
            var cached = cache.lookupWithOrigin(full.script(), solverId(stage));
            if (cached.isPresent()) {
                SmtCache.Cached answer = cached.get().value();
                if (answer.verdict() == SmtSolver.Verdict.UNSAT || answer.verdict() == SmtSolver.Verdict.SAT) {
                    return new Settled(new SmtSolver.Answer(answer.verdict(), answer.detail(), 0), stage, full,
                            cached.get().currentRun() ? PROVED_NOW : EXACT_CACHE);
                }
            }
        }
        return null;
    }

    /** A recorded core that fits a part: the stage it was proved at, and the hypotheses it lists. */
    private record CoreHit(Stage stage, SmtCache.Stored<SmtCache.Core> cached) {
    }

    /**
     * A stage at which an earlier run proved a part through its unsat core: the hypotheses
     * the proof used, all of them here unchanged, and the script made of them alone proved
     * unsat. Every assertion of that script is one of this part's, so this part is unsat too.
     * Null when no recorded core fits.
     */
    private CoreHit byCore(SmtProgram.Prepared prepared, int goal) {
        for (Stage stage : STAGES) {
            if (slice && keepCores) {
                SmtProgram.Query sliced = prepared.slicedQuery(stage.layer(), goal);
                if (sliced != null) {
                    // A proof of the generalized query also proves the full query.
                    var core = fittingCore(sliced, stage);
                    if (core != null) {
                        return new CoreHit(stage, core);
                    }
                }
            }
            var core = fittingCore(prepared.fullQuery(stage.layer(), goal), stage);
            if (core != null) {
                return new CoreHit(stage, core);
            }
        }
        return null;
    }

    /** The hypotheses of a recorded core whose script is, byte for byte, this part's at a stage; or null. */
    private SmtCache.Stored<SmtCache.Core> fittingCore(SmtProgram.Query query, Stage stage) {
        String index = su.nsk.iae.reflex.incremental.Hashing.sha256(query.coreIndex());
        for (var core : cache.coresWithOrigin(index, solverId(stage))) {
            String script = query.coreScript(core.value().names());
            if (script != null && su.nsk.iae.reflex.incremental.Hashing.sha256(script).equals(core.value().scriptHash())) {
                return core;
            }
        }
        return null;
    }

    /**
     * Asks about one part at one stage, unless this run already has the answer, or an
     * earlier run found it out of reach in no less time than it would have now. Asking for
     * cores, a proof also yields its unsat core, which is checked, put in {@code cores} and,
     * with a cache, kept.
     */
    private SmtSolver.Answer ask(SmtProgram.Prepared prepared, int goal, Stage stage, long timeout,
                                 List<List<String>> cores) {
        if (slice) {
            SmtProgram.Query sliced = prepared.slicedQuery(stage.layer(), goal);
            if (sliced != null) {
                SmtSolver.Answer answer = ask(sliced, stage, timeout, Role.GEN_SOLVE);
                if (answer.verdict() == SmtSolver.Verdict.UNSAT) {
                    slicedProofs.incrementAndGet();
                    cores.set(goal, coreOfProof(sliced, stage, timeout));
                    return answer;
                }
                // A counterexample to the sliced form may rest on a value it generalised: it
                // says nothing of the part, which is asked as it is.
            }
        }
        SmtProgram.Query query = prepared.fullQuery(stage.layer(), goal);
        SmtSolver.Answer answer = ask(query, stage, timeout, Role.FULL_SOLVE);
        if (answer.verdict() == SmtSolver.Verdict.UNSAT) {
            cores.set(goal, coreOfProof(query, stage, timeout));
        }
        return answer;
    }

    private SmtSolver.Answer ask(SmtProgram.Query query, Stage stage, long timeout, Role role) {
        return ask(query.script(), stage, timeout, role);
    }

    private List<String> coreOfProof(SmtProgram.Query query, Stage stage, long timeout) {
        if (!keepCores) {
            return null;
        }
        String memo = solverId(stage) + "\n" + su.nsk.iae.reflex.incremental.Hashing.sha256(query.script());
        return coresThisRun.computeIfAbsent(memo, key -> keepCore(query, stage, timeout));
    }

    /**
     * Keeps the core of a proof: the script of the hypotheses it lists, once the solver has
     * proved that script unsat too. The core cvc5 gives is relative to every unnamed
     * assertion of the query, some of which the smaller script leaves out, so it is not
     * taken on trust.
     *
     * @return the hypotheses of the core once checked, or null where none could be had
     */
    private List<String> keepCore(SmtProgram.Query query, Stage stage, long timeout) {
        SmtSolver.Answer answer = solve(query.scriptWithCore(), stage, timeout, Role.CORE_EXTRACT);
        if (answer.verdict() != SmtSolver.Verdict.UNSAT) {
            return null;
        }
        List<String> names = SmtProgram.coreNames(answer.detail());
        if (names == null) {
            return null;
        }
        String script = query.coreScript(names);
        if (script == null) {
            return null;
        }
        SmtSolver.Answer checked = ask(script, stage, timeout, Role.CORE_RECHECK);
        if (checked.verdict() != SmtSolver.Verdict.UNSAT) {
            return null;
        }
        if (cache != null) {
            cache.recordCore(su.nsk.iae.reflex.incremental.Hashing.sha256(query.coreIndex()),
                    solverId(stage), new SmtCache.Core(names, su.nsk.iae.reflex.incremental.Hashing.sha256(script)));
        }
        return names;
    }

    /**
     * Asks one query unless its answer is already known.
     */
    private SmtSolver.Answer ask(String query, Stage stage, long timeout, Role role) {
        String id = solverId(stage);
        String memo = id + "\n" + su.nsk.iae.reflex.incremental.Hashing.sha256(query);
        SmtSolver.Answer known = thisRun.get(memo);
        if (known != null) {
            return new SmtSolver.Answer(known.verdict(), known.detail(), 0);
        }
        if (cache != null && !retryUnknown) {
            Optional<SmtCache.Cached> cached = cache.lookup(query, id);
            if (cached.isPresent() && cached.get().verdict() == SmtSolver.Verdict.UNKNOWN
                    && cached.get().timeoutMillis() >= timeout) {
                unknownReused.increment();
                return new SmtSolver.Answer(SmtSolver.Verdict.UNKNOWN,
                        "not settled before in " + cached.get().timeoutMillis() + " ms", 0);
            }
        }
        SmtSolver.Answer answer = solve(query, stage, timeout, role);
        if (answer.verdict() == SmtSolver.Verdict.UNSAT || answer.verdict() == SmtSolver.Verdict.SAT) {
            thisRun.put(memo, answer);
        }
        if (cache != null && answer.verdict() != SmtSolver.Verdict.ERROR) {
            cache.record(query, id, answer, stage.label(), timeout);
        }
        return answer;
    }

    private SmtSolver.Answer solve(String query, Stage stage, long timeout, Role role) {
        Calls calls = solverCalls.get(role);
        calls.count.increment();
        SmtSolver.Answer answer = solver.solve(query, timeout, stage.options());
        calls.millis.add(answer.millis());
        return answer;
    }

    /** The cache's proof of a part, checked by asking the solver again. */
    private void verify(String name, SmtProgram.Prepared prepared, int goal, Stage stage) {
        SmtSolver.Answer fresh = solve(prepared.script(stage.layer(), goal), stage, timeoutMillis, Role.FULL_SOLVE);
        if (fresh.verdict() == SmtSolver.Verdict.SAT) {
            discrepancies.add(name + " " + prepared.label(goal) + ": recorded as proved, now refuted - the cache is wrong");
        } else if (fresh.verdict() != SmtSolver.Verdict.UNSAT) {
            discrepancies.add(name + " " + prepared.label(goal) + ": recorded as proved, not proved again in "
                    + timeoutMillis + " ms (" + fresh.verdict() + ")");
        }
    }

    /** The solver and the options a stage gives it: what an answer is an answer of. */
    private String solverId(Stage stage) {
        return solver.configuration(stage.options());
    }

    /**
     * Each outcome as it comes, in {@code SmtProgress.txt} beside the queries: a long run
     * that is stopped part-way still says what it found.
     */
    private Outcome logged(Outcome outcome) {
        if (queries != null) {
            String line = String.format("%-28s %-13s %7d ms  %s%n", outcome.name(), outcome.status(),
                    outcome.millis(), outcome.status() == Status.PROVED ? "" : firstLine(outcome.detail()));
            synchronized (this) {
                try {
                    Files.writeString(queries.resolve("SmtProgress.txt"), line, StandardCharsets.UTF_8,
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        return outcome;
    }

    private static String firstLine(String text) {
        return text.lines().findFirst().orElse("");
    }

    private void keep(String name, String query) {
        if (queries == null || query == null) {
            return;
        }
        try {
            Files.writeString(queries.resolve(name + ".smt2"), query, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The comment a proved condition's theory carries when it is still written: which solver
     * proved it, at what stage, and where the queries are.
     */
    public String provedComment(Outcome outcome) {
        StringBuilder comment = new StringBuilder();
        comment.append("(* Proved by ").append(solver.describe()).append(" in ").append(outcome.millis())
                .append(" ms, every part by the stage \"").append(outcome.stage()).append("\".\n");
        if (keepProvedQueries) {
            comment.append("   The query of each part is smt/").append(outcome.name()).append(".part<k>.smt2.\n");
        }
        comment.append("   The proof is the solver's, against the SMT-LIB transcription of the theory, not\n")
                .append("   Isabelle's: no proof is given here. *)\n");
        return comment.toString();
    }

    /** {@code SmtReport.txt}: every condition tried, what became of it, and the totals. */
    public static String report(List<Outcome> outcomes, SmtSolver solver, long timeoutMillis,
                                long budgetMillis) {
        return report(outcomes, solver, timeoutMillis, budgetMillis, null);
    }

    /**
     * {@code SmtReport.txt}, and after the totals how often each extra invariant was among the
     * hypotheses a proof's unsat core listed.
     *
     * @param program the program's theories, for its extra invariants; null for no such section
     */
    public static String report(List<Outcome> outcomes, SmtSolver solver, long timeoutMillis,
                                long budgetMillis, SmtProgram program) {
        Map<Status, Integer> counts = new LinkedHashMap<>();
        for (Status status : Status.values()) {
            counts.put(status, 0);
        }
        outcomes.forEach(o -> counts.merge(o.status(), 1, Integer::sum));

        StringBuilder report = new StringBuilder();
        report.append("SMT discharge of the verification conditions\n");
        report.append("solver: ").append(solver.getExecutable()).append('\n');
        report.append("time limit per stage: ").append(timeoutMillis).append(" ms\n");
        if (budgetMillis > 0) {
            report.append("time limit per condition: ").append(budgetMillis).append(" ms\n");
        }
        report.append("stages: ");
        report.append(String.join("; ", STAGES.stream().map(Stage::label).toList())).append("\n\n");
        counts.forEach((status, count) -> report.append(String.format("%-13s %d%n", status, count)));
        report.append('\n');
        if (program != null && !program.allExtraNames().isEmpty()) {
            report.append(extraInvariantUse(outcomes, program)).append('\n');
        }
        for (Outcome outcome : outcomes) {
            Metrics m = outcome.metrics();
            report.append(String.format("%-28s %-13s %-40s %7d ms  %7d chars %4d quantifiers depth %d%n",
                    outcome.name(), outcome.status(), outcome.stage(), outcome.millis(),
                    m.characters(), m.quantifiers(), m.depth()));
            if (outcome.status() != Status.PROVED) {
                String detail = outcome.detail();
                if (detail.length() > 4000) {
                    detail = detail.substring(0, 4000) + "\n...";
                }
                detail.lines().forEach(line -> report.append("    ").append(line).append('\n'));
            }
        }
        return report.toString();
    }

    /**
     * For each extra invariant: how many proofs whose core is known needed it, of those that
     * assumed it; how many conditions those proofs belong to; and how many parts prove it.
     */
    static String extraInvariantUse(List<Outcome> outcomes, SmtProgram program) {
        List<String> extras = program.allExtraNames();
        Map<String, int[]> use = new LinkedHashMap<>();
        Map<String, java.util.Set<String>> conditions = new LinkedHashMap<>();
        extras.forEach(extra -> {
            // needed, assumed (among proofs with a core), proved as a goal, asked as a goal
            use.put(extra, new int[4]);
            conditions.put(extra, new java.util.LinkedHashSet<>());
        });
        int proved = 0;
        int withCore = 0;
        for (Outcome outcome : outcomes) {
            for (PartCore part : outcome.cores()) {
                for (String extra : part.goal()) {
                    if (use.containsKey(extra)) {
                        use.get(extra)[3]++;
                        if (part.proved()) {
                            use.get(extra)[2]++;
                        }
                    }
                }
                if (!part.proved()) {
                    continue;
                }
                proved++;
                if (!part.coreKnown()) {
                    continue;
                }
                withCore++;
                for (String extra : part.assumed()) {
                    if (use.containsKey(extra)) {
                        use.get(extra)[1]++;
                    }
                }
                for (String extra : part.extras()) {
                    if (use.containsKey(extra)) {
                        use.get(extra)[0]++;
                        conditions.get(extra).add(outcome.name());
                    }
                }
            }
        }
        StringBuilder text = new StringBuilder("Extra invariants in the proofs' unsat cores\n");
        if (withCore == 0) {
            text.append("  No proof has a known core").append(proved == 0 ? "" : " - run with --smt-cores")
                    .append(".\n");
            return text.toString();
        }
        text.append("  A core lists hypotheses the proof cvc5 found needed: enough for that proof, not\n")
                .append("  necessarily minimal, and not the only proof - another might need others. Proved\n")
                .append("  parts with a known core: ").append(withCore).append(" of ").append(proved)
                .append(" (see SmtCores.txt).\n\n");
        text.append(String.format("  %-36s %-9s %-17s %-10s %s%n", "invariant", "in", "needed / assumed",
                "conditions", "proved as goal"));
        List<String> never = new ArrayList<>();
        for (String extra : extras) {
            int[] counts = use.get(extra);
            text.append(String.format("  %-36s %-9s %7d / %-7d %10d %8d of %d%n", extra,
                    program.isInInv(extra) ? "inv" : "extraInv", counts[0], counts[1],
                    conditions.get(extra).size(), counts[2], counts[3]));
            if (counts[0] == 0 && counts[1] > 0) {
                never.add(extra);
            }
        }
        if (!never.isEmpty()) {
            text.append("\n  Assumed but in no known core: ").append(String.join(", ", never)).append('\n');
        }
        return text.toString();
    }

    /** {@code SmtCores.txt}: for every proved part, the hypotheses of its core and the extra invariants among them. */
    public static String coreReport(List<Outcome> outcomes) {
        StringBuilder text = new StringBuilder("Unsat cores of the parts the solver proved\n")
                .append("Each core is checked: the hypotheses it lists, with the definitions they reach, were\n")
                .append("proved unsat again on their own.\n");
        for (Outcome outcome : outcomes) {
            if (outcome.cores().isEmpty()) {
                continue;
            }
            text.append('\n').append(outcome.name()).append("  ").append(outcome.status()).append('\n');
            for (PartCore part : outcome.cores()) {
                text.append("  ").append(part.label()).append(": ");
                if (!part.proved()) {
                    text.append("not proved\n");
                } else if (!part.coreKnown()) {
                    text.append("proved (").append(part.how()).append("), core not known\n");
                } else {
                    text.append("proved (").append(part.how()).append("), core ")
                            .append(part.hypotheses().isEmpty() ? "(no hypothesis)"
                            : String.join(" ", part.hypotheses())).append('\n');
                    text.append("      extra invariants: ")
                            .append(part.extras().isEmpty() ? "none" : String.join(", ", part.extras())).append('\n');
                }
            }
        }
        return text.toString();
    }
}
