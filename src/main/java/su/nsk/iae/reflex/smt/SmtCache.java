package su.nsk.iae.reflex.smt;

import java.util.List;
import java.util.Optional;

/**
 * What the solver answered before, so a query asked before is not asked again.
 *
 * <p>Keyed by the exact query and the solver that answered it: the query is everything the
 * solver is given - the theory, the definitions the condition reaches, its assumptions and
 * the part of its goal - so an answer is true of any query with the same text, from any
 * version of any program. A proof (unsat) or a counterexample (sat) is final. An answer that
 * is neither says only that so much time was not enough.
 */
public interface SmtCache {

    /** One recorded answer: the verdict, and the time the solver had for it. */
    record Cached(SmtSolver.Verdict verdict, long timeoutMillis, String detail) {
    }

    /** A stored value with the provenance used by discharge metrics. */
    record Stored<T>(T value, boolean currentRun) {
    }

    /**
     * @param solver which solver and options the answer must come from: its version, and
     *               the options the stage passes
     */
    Optional<Cached> lookup(String query, String solver);

    default Optional<Stored<Cached>> lookupWithOrigin(String query, String solver) {
        return lookup(query, solver).map(answer -> new Stored<>(answer, false));
    }

    void record(String query, String solver, SmtSolver.Answer answer, String stage, long timeoutMillis);

    /**
     * An unsat core recorded for a part: the names of the hypotheses it lists, and the hash
     * of the script made of those hypotheses alone, which the solver proved unsat.
     */
    record Core(List<String> names, String scriptHash) {
    }

    /** The cores recorded under an index - a part's goal and every hypothesis but the global invariant. */
    List<Core> cores(String index, String solver);

    default List<Stored<Core>> coresWithOrigin(String index, String solver) {
        return cores(index, solver).stream().map(core -> new Stored<>(core, false)).toList();
    }

    /** Records a core whose script the solver proved unsat. */
    void recordCore(String index, String solver, Core core);
}
