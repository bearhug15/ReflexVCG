package su.nsk.iae.reflex;

import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.CommandLineParser;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.HelpFormatter;
import org.apache.commons.cli.Option;
import org.apache.commons.cli.Options;
import org.apache.commons.cli.ParseException;
import su.nsk.iae.reflex.inv.Selection;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.smt.SmtSolver;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Command line entry point.
 *
 * <p>Reads a Reflex program, generates the verification conditions for it, and writes
 * them as Isabelle theories.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Options options = new Options();
        options.addOption("s", "source", true, "Path to the Reflex program (required).");
        options.addOption("o", "output", true, "Directory to write conditions into (default: the source's).");
        options.addOption("g", "graph", false, "Also export the program graph in Graphviz format.");
        options.addOption("a", "analysis", true,
                "Discard conditions for impossible paths: true/false (default true).");
        options.addOption("x", "extra", true,
                "Extra invariants derived from the program structure, by priority: high (the "
                        + "default - the states each process can be in, part of every "
                        + "condition), mid (adds variable values, process pairs, timer bounds, "
                        + "static-analysis claims, values unchanged since entry) or low (adds "
                        + "transition conditions and values copied on entry). Kinds can also be "
                        + "named, comma-separated, e.g. -x high,timer_bounds. none turns them off.");
        Option smt = new Option("p", "prove", true,
                "Try every condition with an SMT solver first, and issue for Isabelle only those it "
                        + "does not prove. The value is the solver (cvc5); give it as - to find one: "
                        + "CVC5 in the environment, cvc5 on the PATH, or Isabelle's own under ISABELLE_HOME.");
        smt.setOptionalArg(true);
        options.addOption(smt);
        options.addOption(null, "smt-timeout", true,
                "Time limit for one solver call - one part of a condition at one stage - in ms (default 10000).");
        options.addOption(null, "smt-vc-timeout", true,
                "Most time the solver may spend on one condition, every part and stage together, in ms "
                        + "(default: no limit beyond --smt-timeout per call).");
        options.addOption(null, "smt-threads", true, "How many conditions the solver works on at once.");
        options.addOption(null, "keep-proved", false, "Still write the conditions the solver proved.");
        options.addOption(null, "no-smt-queries", false, "Do not save SMT query files.");
        options.addOption("t", "temporal", true,
                "How temporal operators in annotations are written: quantified (the default) - out "
                        + "as quantifiers over states - or explicit, as applications of the operators "
                        + "ReflexTemporal.thy defines.");
        Option store = new Option(null, "store", true,
                "Generate incrementally against a store of earlier runs: answers the solver gave "
                        + "before are reused, and what changed is reported in IncrementalReport.txt. "
                        + "The value is where the store is (default: <output>/store).");
        store.setOptionalArg(true);
        options.addOption(store);
        options.addOption(null, "mode", true,
                "With a store: incremental (the default) reuses what it records; verify-incremental "
                        + "also asks the solver again about everything it reuses, and reports any disagreement.");
        options.addOption(null, "smt-cores", false,
                "Also find each proof's unsat core: the hypotheses it needed, listed in SmtCores.txt, with how often "
                        + "each extra invariant was among them in SmtReport.txt. With a store the cores are kept too, so "
                        + "that a proof using none of what an edit changed - a requirement added, say - is reused. "
                        + "Two more solver calls per proof.");
        options.addOption(null, "smt-slice", false,
                "With a store: ask each part first with every assignment outside its cone of influence generalised "
                        + "to a fresh value, so its proof is reused across edits to what those assignments write.");
        options.addOption(null, "retry-unknown", false,
                "Ask the solver again about queries it could not settle before in the same time.");
        options.addOption(null, "names", true,
                "How condition files are named: numbered (the default), Prog_VC7, or stable, "
                        + "Prog_VC_<hash of the condition's key>, which a condition keeps while the program changes.");
        options.addOption(null, "explain", true,
                "Say what changed in one condition between the runs a store remembers - give its name, "
                        + "its key hash, or part of its key - and stop.");
        Option check = new Option(null, "check", true,
                "End by deciding whether every condition is proved: by the solver in this run (-p), or by "
                        + "Isabelle from the proof in its file, part by part. Writes VerificationReport.txt and exits "
                        + "with 3 when something is open. The value is the most seconds one file may take (default 300).");
        check.setOptionalArg(true);
        options.addOption(check);
        Option recheck = new Option(null, "recheck", true,
                "Generate nothing: check the conditions already printed in the output directory after proving some "
                        + "by hand. Parts whose STATUS line says they are proved, and whose file has not changed since, "
                        + "stay proved; every other part holding a proof is built in Isabelle (ISABELLE_HOME, or "
                        + "-Disabelle=), and every STATUS line and VerificationStatus.txt are brought up to date. Refuses "
                        + "a folder that is not what the program generates. Exits with 3 when something is open. The "
                        + "value is the most seconds one file may take (default 300).");
        recheck.setOptionalArg(true);
        options.addOption(recheck);
        Option replay = new Option(null, "replay", true,
                "Try each STALE proof - one written for an earlier version of its condition - on the condition "
                        + "as it is now, in Isabelle (ISABELLE_HOME, or -Disabelle=), and put back those it accepts. "
                        + "The value is the most seconds one may take (default 120).");
        replay.setOptionalArg(true);
        options.addOption(replay);
        options.addOption(null, "import-proofs", true,
                "Write the proofs a proofs file records (<condition> TAB <proof> lines, as tools/check-with-isabelle.sh "
                        + "reads) into the files of the conditions they are for, where they are kept from then on.");
        options.addOption(null, "gc", true, "Make the store forget all but the last N runs, and stop.");
        options.addOption("h", "help", false, "Show this help.");

        CommandLineParser commandLineParser = new DefaultParser();
        CommandLine commandLine;
        try {
            commandLine = commandLineParser.parse(options, args);
        } catch (ParseException e) {
            System.err.println(e.getMessage());
            usage(options);
            System.exit(2);
            return;
        }

        if (commandLine.hasOption("explain") || commandLine.hasOption("gc")) {
            System.exit(storeCommand(commandLine));
            return;
        }

        if (commandLine.hasOption("h") || !commandLine.hasOption("s")) {
            usage(options);
            System.exit(commandLine.hasOption("h") ? 0 : 2);
            return;
        }

        Path source = Path.of(commandLine.getOptionValue("s"));
        if (!Files.isRegularFile(source)) {
            System.err.println("No such file: " + source);
            System.exit(2);
            return;
        }

        Path destination = commandLine.hasOption("o")
                ? Path.of(commandLine.getOptionValue("o"))
                : source.toAbsolutePath().getParent();
        Files.createDirectories(destination);

        try {
            System.out.println("Parsing " + source);
            ReflexVcg generator = ReflexVcg.load(source);

            if (!generator.getAnnotations().getDiagnostics().isEmpty()) {
                System.out.println("Annotation warnings:");
                generator.getAnnotations().getDiagnostics().forEach(d -> System.out.println("  " + d));
            }

            if (!generator.getWriteTargetWarnings().isEmpty()) {
                System.out.println("Warning: a write cannot reach the hardware:");
                generator.getWriteTargetWarnings().forEach(w -> System.out.println("  " + w));
            }

            if ("false".equalsIgnoreCase(commandLine.getOptionValue("a"))) {
                generator.setStaticAnalysis(false);
                System.out.println("Static analysis disabled; every path will be emitted.");
            }

            if (commandLine.hasOption("x")) {
                generator.setExtraInvariantSelection(Selection.parse(commandLine.getOptionValue("x")));
            }

            if (commandLine.hasOption("g")) {
                generator.exportGraph(destination);
                System.out.println("Wrote the program graph to " + destination);
            }

            if (commandLine.hasOption("t")) {
                String style = commandLine.getOptionValue("t");
                generator.setTemporalStyle(switch (style.toLowerCase()) {
                    case "quantified" -> su.nsk.iae.reflex.ann.AnnTranslator.TemporalStyle.QUANTIFIED;
                    case "explicit" -> su.nsk.iae.reflex.ann.AnnTranslator.TemporalStyle.EXPLICIT;
                    default -> throw new IllegalArgumentException("-t takes quantified or explicit, not " + style);
                });
            }

            if (commandLine.hasOption("names")) {
                generator.setNaming(switch (commandLine.getOptionValue("names").toLowerCase()) {
                    case "numbered" -> su.nsk.iae.reflex.vc.VcWriter.Naming.NUMBERED;
                    case "stable" -> su.nsk.iae.reflex.vc.VcWriter.Naming.STABLE;
                    default -> throw new IllegalArgumentException(
                            "--names takes numbered or stable, not " + commandLine.getOptionValue("names"));
                });
            }

            if (commandLine.hasOption("recheck")) {
                String seconds = commandLine.getOptionValue("recheck");
                su.nsk.iae.reflex.incremental.VerificationGate.Verdict verdict = generator.recheck(destination,
                        seconds == null || seconds.isBlank() ? 300 : Long.parseLong(seconds));
                System.out.println(generator.getRecheckNote());
                System.out.println();
                System.out.print(verdict.report().lines().limit(16).reduce("", (a, b) -> a + b + "\n"));
                System.out.println("(full report: VerificationReport.txt; every condition: "
                        + su.nsk.iae.reflex.incremental.Statuses.FILE + ")");
                System.exit(verdict.verified() ? 0 : 3);
                return;
            }

            if (commandLine.hasOption("check")) {
                String seconds = commandLine.getOptionValue("check");
                generator.setCheckSeconds(seconds == null || seconds.isBlank() ? 300 : Long.parseLong(seconds));
            }

            if (commandLine.hasOption("replay")) {
                String seconds = commandLine.getOptionValue("replay");
                generator.setReplaySeconds(seconds == null || seconds.isBlank() ? 120 : Long.parseLong(seconds));
            }

            if (commandLine.hasOption("import-proofs")) {
                generator.setImportedProofs(su.nsk.iae.reflex.incremental.ProofsFile.read(
                        Path.of(commandLine.getOptionValue("import-proofs"))));
            }

            generator.setKeepCores(commandLine.hasOption("smt-cores"));
            if (commandLine.hasOption("store")) {
                generator.setStore(storePath(commandLine, destination), modeOf(commandLine));
                generator.setRetryUnknown(commandLine.hasOption("retry-unknown"));
                generator.setSlice(commandLine.hasOption("smt-slice"));
            }

            if (commandLine.hasOption("p")) {
                String given = commandLine.getOptionValue("p");
                SmtSolver solver = SmtSolver.locate("-".equals(given) ? null : given).orElseThrow(
                        () -> new IllegalArgumentException("No cvc5 found; give its path to -p, or set CVC5"));
                generator.setSmtSolver(solver);
                if (commandLine.hasOption("smt-timeout")) {
                    generator.setSmtTimeoutMillis(Long.parseLong(commandLine.getOptionValue("smt-timeout")));
                }
                if (commandLine.hasOption("smt-vc-timeout")) {
                    generator.setSmtConditionBudgetMillis(Long.parseLong(commandLine.getOptionValue("smt-vc-timeout")));
                }
                if (commandLine.hasOption("smt-threads")) {
                    generator.setSmtThreads(Integer.parseInt(commandLine.getOptionValue("smt-threads")));
                }
                generator.setKeepProved(commandLine.hasOption("keep-proved"));
                generator.setWriteSmtQueries(!commandLine.hasOption("no-smt-queries"));
                System.out.println("Proving with " + solver.getExecutable());
            }

            int generated = generator.generate(destination);
            if (!generator.getExtraInvariantDiagnostics().isEmpty()) {
                System.out.println("Extra invariants:");
                generator.getExtraInvariantDiagnostics().forEach(d -> System.out.println("  " + d));
            }
            System.out.println("Wrote " + generated + " verification conditions to " + destination);
            reportProofs(generator);
            if (generator.getReplayNote() != null) {
                System.out.println(generator.getReplayNote());
            }
            if (generator.getVerdict() != null) {
                System.out.println();
                System.out.print(generator.getVerdict().report().lines().limit(12)
                        .reduce("", (a, b) -> a + b + "\n"));
                System.out.println("(full report: VerificationReport.txt)");
                if (!generator.getVerdict().verified()) {
                    System.exit(3);
                }
            }
            if (generator.getIncrementalReport() != null) {
                System.out.println("Incremental: see IncrementalReport.txt");
                generator.getIncrementalReport().lines().skip(2).takeWhile(l -> !l.startsWith("by process"))
                        .forEach(l -> System.out.println("  " + l));
            }
            if (!generator.getSmtOutcomes().isEmpty()) {
                java.util.Map<SmtDischarger.Status, Long> counts = new java.util.EnumMap<>(SmtDischarger.Status.class);
                generator.getSmtOutcomes().forEach(o -> counts.merge(o.status(), 1L, Long::sum));
                System.out.println("SMT: " + counts + " - see SmtReport.txt"
                        + (commandLine.hasOption("keep-proved") ? "" : "; proved conditions are not written"));
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    /** What became of the proofs written into the files of an earlier run. */
    private static void reportProofs(ReflexVcg generator) {
        java.util.Map<su.nsk.iae.reflex.incremental.ProofKeeper.Status, Long> counts =
                new java.util.EnumMap<>(su.nsk.iae.reflex.incremental.ProofKeeper.Status.class);
        generator.getWritten().forEach(w -> counts.merge(w.proof(), 1L, Long::sum));
        counts.remove(su.nsk.iae.reflex.incremental.ProofKeeper.Status.NEW);
        if (!counts.isEmpty()) {
            System.out.println("Proofs in the condition files: " + counts);
        }
        ReflexVcg.ProofKeeperSummary summary = generator.getProofSummary();
        if (!summary.archived().isEmpty()) {
            System.out.println("Archived " + summary.archived().size() + " file(s) holding a proof to "
                    + summary.archived().get(0).getParent());
        }
        if (counts.containsKey(su.nsk.iae.reflex.incremental.ProofKeeper.Status.STALE)) {
            System.out.println("A STALE proof was written for an earlier version of its condition: it is kept "
                    + "in a comment beside sorry, to be tried again.");
        }
    }

    private static Path storePath(CommandLine commandLine, Path destination) {
        String given = commandLine.getOptionValue("store");
        return given == null || given.isBlank() ? destination.resolve("store") : Path.of(given);
    }

    private static su.nsk.iae.reflex.incremental.IncrementalRun.Mode modeOf(CommandLine commandLine) {
        String mode = commandLine.getOptionValue("mode", "incremental").toLowerCase();
        return switch (mode) {
            case "incremental" -> su.nsk.iae.reflex.incremental.IncrementalRun.Mode.INCREMENTAL;
            case "verify-incremental", "verify" -> su.nsk.iae.reflex.incremental.IncrementalRun.Mode.VERIFY;
            default -> throw new IllegalArgumentException("--mode takes incremental or verify-incremental, not " + mode);
        };
    }

    /** {@code --explain} and {@code --gc}: questions to the store, with no generation. */
    private static int storeCommand(CommandLine commandLine) {
        Path destination = commandLine.hasOption("o") ? Path.of(commandLine.getOptionValue("o"))
                : commandLine.hasOption("s") ? Path.of(commandLine.getOptionValue("s")).toAbsolutePath().getParent()
                : Path.of(".");
        Path path = storePath(commandLine, destination);
        if (!Files.exists(Path.of(path + ".mv.db"))) {
            System.err.println("No store at " + path + " - give it with --store, or the output directory with -o");
            return 2;
        }
        try (su.nsk.iae.reflex.incremental.Store store = su.nsk.iae.reflex.incremental.Store.open(path)) {
            if (commandLine.hasOption("gc")) {
                int removed = store.collectGarbage(Integer.parseInt(commandLine.getOptionValue("gc")));
                System.out.println("Forgot " + removed + " run(s); the store now holds " + store.sizes());
            } else {
                System.out.print(su.nsk.iae.reflex.incremental.IncrementalRun.explain(
                        store, commandLine.getOptionValue("explain")));
            }
        }
        return 0;
    }

    private static void usage(Options options) {
        new HelpFormatter().printHelp(
                "ReflexVCG -s <program.rcs> [-o <dir>] [-g] [-a true|false] [-x high|mid|low|<kind>,...] [-p [cvc5]]",
                "Generates Isabelle/HOL verification conditions for a Reflex program.",
                options, "");
    }
}
