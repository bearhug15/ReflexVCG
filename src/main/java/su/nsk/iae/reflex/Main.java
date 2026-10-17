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
        options.addOption("t", "temporal", true,
                "How temporal operators in annotations are written: quantified (the default) - out "
                        + "as quantifiers over states - or explicit, as applications of the operators "
                        + "ReflexTemporal.thy defines.");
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
                System.out.println("Proving with " + solver.getExecutable());
            }

            int generated = generator.generate(destination);
            if (!generator.getExtraInvariantDiagnostics().isEmpty()) {
                System.out.println("Extra invariants:");
                generator.getExtraInvariantDiagnostics().forEach(d -> System.out.println("  " + d));
            }
            System.out.println("Wrote " + generated + " verification conditions to " + destination);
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

    private static void usage(Options options) {
        new HelpFormatter().printHelp(
                "ReflexVCG -s <program.rcs> [-o <dir>] [-g] [-a true|false] [-x high|mid|low|<kind>,...] [-p [cvc5]]",
                "Generates Isabelle/HOL verification conditions for a Reflex program.",
                options, "");
    }
}
