package su.nsk.iae.reflex.incremental;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * What builds condition files and says which part lemmas they prove: Isabelle
 * ({@link IsabelleRunner}), or a stand-in in a test.
 */
public interface Kernel {

    /** Which prover this is, for recording what accepted a proof. */
    String describe();

    /**
     * Builds the jobs and reports on each, by theory name.
     *
     * @param generated where the program's theories are
     * @param program   the program's name, which its theory is named after
     * @param purpose   a name for this batch, so batches do not overwrite each other's copies
     * @param seconds   the most one job may take
     */
    Map<String, IsabelleRunner.Result> build(Path generated, String program, String purpose,
                                             List<IsabelleRunner.Job> jobs, long seconds);
}
