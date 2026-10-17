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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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

    public record Outcome(String name, Status status, String stage, long millis, String detail,
                          Metrics metrics) {
        public Outcome(String name, Status status, String stage, long millis, String detail) {
            this(name, status, stage, millis, detail, Metrics.NONE);
        }

        Outcome with(Metrics measured) {
            return new Outcome(name, status, stage, millis, detail, measured);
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
    /** The most one condition may take, all its parts and stages together; 0 for no limit. */
    private long conditionBudgetMillis;
    /** Whether the query of each proved part is kept too, beside those of the open ones. */
    private boolean keepProvedQueries;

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
    }

    public SmtSolver getSolver() {
        return solver;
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

    /** A condition to try, under the name its theory file has. */
    public void submit(String name, VerificationCondition condition) {
        submitted.put(name, condition);
    }

    /** Tries every condition submitted, several at once, and says what became of each. */
    public List<Outcome> run() {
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
            List<Future<Outcome>> pending = new ArrayList<>();
            submitted.forEach((name, condition) -> pending.add(pool.submit(() -> logged(attempt(name, condition)))));
            List<Outcome> outcomes = new ArrayList<>();
            for (Future<Outcome> future : pending) {
                outcomes.add(future.get());
            }
            return outcomes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while proving", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("proving failed: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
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
        // Each part goes through the stages on its own; one proved early is not asked again.
        List<Integer> open = new ArrayList<>();
        for (int goal = 0; goal < prepared.goalCount(); goal++) {
            open.add(goal);
        }
        long total = 0;
        String hardest = "";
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
                SmtSolver.Answer answer = solver.solve(query, Math.min(timeoutMillis, remaining), stage.options());
                total += answer.millis();
                switch (answer.verdict()) {
                    case UNSAT:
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
}
