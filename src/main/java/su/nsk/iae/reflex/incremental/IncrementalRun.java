package su.nsk.iae.reflex.incremental;

import su.nsk.iae.reflex.smt.SmtCache;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.smt.SmtSolver;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * One generation against a store: what the earlier runs left, and what this one adds.
 *
 * <p>Generation itself is always complete - every path is enumerated, every condition
 * written, which costs seconds where proving costs hours - so the set of conditions is the
 * same with a store as without one, by construction. What the store saves is the proving:
 * a query the solver answered before is not asked again ({@link #cache()}), and a proof
 * written into a condition file follows the condition (that is the files' own doing, see
 * {@link ProofKeeper}). What it adds is the history: which conditions are new, which
 * changed and how ({@code --explain}), and which are gone.
 */
public final class IncrementalRun implements AutoCloseable {

    /** How the store is used. */
    public enum Mode {
        /** Answers recorded before are taken as they are. */
        INCREMENTAL,
        /**
         * Answers recorded before are taken, and every one of them asked afresh as well; where
         * the two disagree is reported. The check that the store never says more than the
         * solver would.
         */
        VERIFY
    }

    /** What a condition came to in this run. */
    public enum Status {
        /** Every part proved by answers an earlier run recorded; the solver was not asked. */
        REUSED,
        /**
         * Every part proved by what earlier runs recorded, some through an unsat core: the
         * hypotheses an earlier proof used are all still there, though others changed.
         */
        REUSED_CORE,
        /** Proved by the solver in this run, in part or in whole. */
        PROVED_SMT,
        /** The solver found a counterexample. */
        REFUTED,
        /** A proof written into its file for this very condition. */
        MANUAL_REUSED,
        /**
         * A proof carried over from an earlier way of keeping them: a file of an earlier
         * generator holding the same lemma, or a proofs file.
         */
        MANUAL_MIGRATED,
        /** A proof written for an earlier version of the condition, accepted again by Isabelle. */
        REPLAYED,
        /** A proof written for an earlier version of the condition, kept beside sorry. */
        STALE,
        /** No proof yet. */
        MANUAL_PENDING
    }

    /** How a condition relates to the run before. */
    public enum Change {
        /** The same key, the same fingerprint. */
        UNCHANGED,
        /** The same key, another fingerprint: the condition changed. */
        CHANGED,
        /** A key the run before did not have. */
        NEW
    }

    private final Store store;
    private final long run;
    private final String program;
    private final Mode mode;
    private final Map<String, Store.VcRecord> previous;
    private final Set<String> tasksKept = new LinkedHashSet<>();

    private IncrementalRun(Store store, long run, String program, Mode mode, Map<String, Store.VcRecord> previous) {
        this.store = store;
        this.run = run;
        this.program = program;
        this.mode = mode;
        this.previous = previous;
    }

    /**
     * Starts a run of {@code program} against the store at {@code path}.
     *
     * @param source the program's text, which the run records a hash of
     */
    public static IncrementalRun open(Path path, String program, String source, Mode mode) {
        Store store = Store.open(path);
        long run = store.newRun(program, Hashing.sha256(source), "ReflexVCG " + Definitions.SCHEME);
        Map<String, Store.VcRecord> previous = store.previousRun(run, program)
                .map(store::conditionsOf).orElse(Map.of());
        return new IncrementalRun(store, run, program, mode, previous);
    }

    public long getRun() {
        return run;
    }

    public Mode getMode() {
        return mode;
    }

    public Store getStore() {
        return store;
    }

    /** Keeps every condition's explained form, the first time its fingerprint is seen. */
    public VcWriter.Listener listener() {
        return (written, explained) -> {
            if (tasksKept.add(written.fingerprint()) && store.task(written.fingerprint()) == null) {
                store.putTask(written.fingerprint(), explained);
            }
        };
    }

    /** The solver's answers, kept in and read from the store. */
    public SmtCache cache() {
        return new SmtCache() {
            @Override
            public Optional<Cached> lookup(String query, String solver) {
                return lookupWithOrigin(query, solver).map(Stored::value);
            }

            @Override
            public Optional<Stored<Cached>> lookupWithOrigin(String query, String solver) {
                return store.answer(Hashing.sha256(query), Hashing.prefix(solver, 64))
                        .map(a -> new Stored<>(new Cached(SmtSolver.Verdict.valueOf(a.verdict()),
                                a.timeoutMillis(), a.core() == null ? "" : a.core()), a.run() == run));
            }

            @Override
            public void record(String query, String solver, SmtSolver.Answer answer, String stage,
                               long timeoutMillis) {
                // A model is kept as the detail of a counterexample, so a recorded one still
                // says how the condition fails.
                String detail = answer.verdict() == SmtSolver.Verdict.SAT ? answer.detail() : null;
                store.putAnswer(Hashing.sha256(query), Hashing.prefix(solver, 64),
                        new Store.SmtAnswer(answer.verdict().name(), stage, timeoutMillis, answer.millis(), detail),
                        run);
            }

            @Override
            public List<Core> cores(String index, String solver) {
                return coresWithOrigin(index, solver).stream().map(Stored::value).toList();
            }

            @Override
            public List<Stored<Core>> coresWithOrigin(String index, String solver) {
                return store.coresFor(index, Hashing.prefix(solver, 64)).stream()
                        .map(c -> new Stored<>(new Core(c.hypotheses().isEmpty() ? List.of() : List.of(c.hypotheses().split(" ")),
                                c.coreQuery()), c.run() == run))
                        .toList();
            }

            @Override
            public void recordCore(String index, String solver, Core core) {
                store.putCore(new Store.Core(index, core.scriptHash(), String.join(" ", core.names())),
                        Hashing.prefix(solver, 64), run);
            }
        };
    }

    /**
     * Which conditions to ask the solver about first, as Dafny's IDE does: changed ones,
     * then new ones, then the rest. Lower is sooner.
     */
    public int priority(String key, String fingerprint) {
        Store.VcRecord before = previous.get(VcFile.keyHash(key));
        if (before == null) {
            return 1;
        }
        return before.fingerprint().equals(fingerprint) ? 2 : 0;
    }

    public Change changeOf(VcWriter.Written written) {
        Store.VcRecord before = previous.get(VcFile.keyHash(written.key()));
        if (before == null) {
            return Change.NEW;
        }
        return before.fingerprint().equals(written.fingerprint()) ? Change.UNCHANGED : Change.CHANGED;
    }

    /** What a condition came to: the solver's verdict where it has one, its proof otherwise. */
    public static Status statusOf(VcWriter.Written written, SmtDischarger.Outcome outcome) {
        if (outcome != null && outcome.status() == SmtDischarger.Status.PROVED) {
            if (outcome.isReused()) {
                return outcome.reusedByCore() > 0 ? Status.REUSED_CORE : Status.REUSED;
            }
            return Status.PROVED_SMT;
        }
        if (outcome != null && outcome.status() == SmtDischarger.Status.FAILS) {
            return Status.REFUTED;
        }
        return switch (written.proof()) {
            case KEPT -> Status.MANUAL_REUSED;
            case MIGRATED, IMPORTED -> Status.MANUAL_MIGRATED;
            case REPLAYED -> Status.REPLAYED;
            case STALE -> Status.STALE;
            case NEW -> Status.MANUAL_PENDING;
        };
    }

    /** What went into a run, for its report. */
    public record Facts(List<VcWriter.Written> written, Map<String, SmtDischarger.Outcome> outcomes,
                        int solverCalls, int slicedProofs, List<String> discrepancies, long generationMillis,
                        long solvingMillis, int archived, int removed) {
    }

    /**
     * Records the run's conditions and writes {@code IncrementalReport.txt}.
     *
     * @return the report
     */
    public String finish(Facts facts, Path destination) {
        List<Store.VcRecord> records = new ArrayList<>();
        Map<Status, Integer> byStatus = new EnumMap<>(Status.class);
        Map<Change, Integer> byChange = new EnumMap<>(Change.class);
        Map<String, int[]> byState = new TreeMap<>();
        Set<String> fingerprints = new LinkedHashSet<>();
        Set<String> keys = new LinkedHashSet<>();
        List<String> changed = new ArrayList<>();
        for (VcWriter.Written written : facts.written()) {
            Status status = statusOf(written, facts.outcomes().get(written.name()));
            Change change = changeOf(written);
            byStatus.merge(status, 1, Integer::sum);
            byChange.merge(change, 1, Integer::sum);
            fingerprints.add(written.fingerprint());
            String keyHash = VcFile.keyHash(written.key());
            keys.add(keyHash);
            records.add(new Store.VcRecord(run, keyHash, written.key(), written.kind().name(),
                    written.name(), written.fingerprint(), status.name()));
            if (change == Change.CHANGED) {
                changed.add(written.name() + "  " + keyHash);
            }
            for (String decision : written.key().substring(written.key().indexOf('|') + 1).split("/")) {
                if (decision.startsWith("S:")) {
                    int[] counts = byState.computeIfAbsent(decision.substring(2), k -> new int[2]);
                    counts[0]++;
                    if (change != Change.UNCHANGED) {
                        counts[1]++;
                    }
                }
            }
        }
        store.recordConditions(records);
        List<String> obsolete = new ArrayList<>();
        previous.forEach((hash, record) -> {
            if (!keys.contains(hash)) {
                obsolete.add(record.name() + "  " + hash);
            }
        });

        StringBuilder report = new StringBuilder();
        report.append("Incremental generation of ").append(program).append(", run ").append(run)
                .append(mode == Mode.VERIFY ? " (verifying the store)" : "").append("\n\n");
        report.append(String.format("conditions        %d%n", facts.written().size()));
        report.append(String.format("fingerprints      %d distinct%n", fingerprints.size()));
        int parts = 0;
        int reusedParts = 0;
        int byCore = 0;
        for (SmtDischarger.Outcome outcome : facts.outcomes().values()) {
            parts += outcome.parts();
            reusedParts += outcome.reused();
            byCore += outcome.reusedByCore();
        }
        report.append(String.format("solver calls      %d%n", facts.solverCalls()));
        report.append(String.format("parts             %d asked about, %d settled by earlier runs (%d of them through a core)%n",
                parts, reusedParts, byCore));
        if (facts.slicedProofs() > 0) {
            report.append(String.format("sliced            %d parts proved in their sliced form this run%n", facts.slicedProofs()));
        }
        report.append(String.format("time              generation %d ms, solving %d ms%n",
                facts.generationMillis(), facts.solvingMillis()));
        report.append(String.format("files             %d archived, %d removed%n", facts.archived(), facts.removed()));
        report.append("store             ").append(store.sizes()).append("\n\n");
        report.append("against the previous run").append(previous.isEmpty() ? " (none)" : "").append('\n');
        for (Change change : Change.values()) {
            report.append(String.format("  %-16s %d%n", change, byChange.getOrDefault(change, 0)));
        }
        report.append(String.format("  %-16s %d%n%n", "OBSOLETE", obsolete.size()));
        report.append("status\n");
        for (Status status : Status.values()) {
            report.append(String.format("  %-16s %d%n", status, byStatus.getOrDefault(status, 0)));
        }
        if (mode == Mode.VERIFY) {
            report.append("\nverifying the store: ").append(facts.discrepancies().isEmpty()
                    ? "every recorded answer the solver was asked again agrees\n"
                    : facts.discrepancies().size() + " disagreement(s)\n");
            facts.discrepancies().forEach(d -> report.append("  ").append(d).append('\n'));
        }
        report.append("\nby process state: conditions passing it, of which new or changed\n");
        byState.forEach((state, counts) ->
                report.append(String.format("  %-40s %6d %6d%n", state, counts[0], counts[1])));
        if (!changed.isEmpty()) {
            report.append("\nchanged (see --explain <name or key hash>)\n");
            changed.forEach(c -> report.append("  ").append(c).append('\n'));
        }
        if (!obsolete.isEmpty()) {
            report.append("\nobsolete: the previous run had these, this one does not\n");
            obsolete.forEach(o -> report.append("  ").append(o).append('\n'));
        }
        try {
            Files.writeString(destination.resolve("IncrementalReport.txt"), report.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return report.toString();
    }

    @Override
    public void close() {
        store.close();
    }

    /**
     * What changed in one condition between the last two runs it had different fingerprints
     * in: the statements added and removed, each with the construct it came from.
     *
     * @param which a key hash, a whole key, a condition name, or part of a key
     */
    public static String explain(Store store, String which) {
        List<String> keys = store.findKeys(which);
        if (keys.isEmpty()) {
            return "No condition in the store matches " + which + ".";
        }
        if (keys.size() > 1) {
            StringBuilder many = new StringBuilder(which + " matches " + keys.size() + " conditions; name one:\n");
            for (String hash : keys.subList(0, Math.min(20, keys.size()))) {
                List<Store.VcRecord> history = store.historyOf(hash);
                Store.VcRecord last = history.get(history.size() - 1);
                many.append("  ").append(hash).append("  ").append(last.name()).append("  ").append(last.key()).append('\n');
            }
            return many.toString();
        }
        List<Store.VcRecord> history = store.historyOf(keys.get(0));
        Store.VcRecord last = history.get(history.size() - 1);
        StringBuilder text = new StringBuilder();
        text.append(last.name()).append("  key ").append(last.key()).append('\n');
        text.append("runs: ");
        history.forEach(r -> text.append(r.run()).append(':').append(r.fingerprint(), 0, 8).append(' '));
        text.append('\n');
        Store.VcRecord before = null;
        for (int i = history.size() - 2; i >= 0; i--) {
            if (!history.get(i).fingerprint().equals(last.fingerprint())) {
                before = history.get(i);
                break;
            }
        }
        if (before == null) {
            return text.append("It has had the same fingerprint in every run the store remembers.\n").toString();
        }
        String older = store.task(before.fingerprint());
        String newer = store.task(last.fingerprint());
        text.append("changed between run ").append(before.run()).append(" and run ").append(last.run()).append(":\n");
        if (older == null || newer == null) {
            return text.append("  (the text of one version is no longer in the store)\n").toString();
        }
        if (older.equals(newer)) {
            text.append("  the statements are the same: a definition it mentions changed - a requirement,\n")
                    .append("  a loop invariant, a constant's value, the clock - or the generator did\n");
        }
        for (String line : LineDiff.diff(older, newer)) {
            text.append("  ").append(line).append('\n');
        }
        return text.toString();
    }
}
