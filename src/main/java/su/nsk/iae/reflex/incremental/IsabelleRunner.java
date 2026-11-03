package su.nsk.iae.reflex.incremental;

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
import java.util.concurrent.TimeUnit;

/**
 * Puts condition files through Isabelle and says, part by part, which are proved.
 *
 * <p>Each file is built as a session of its own, so one hard goal stalls nothing else, on top
 * of a base session holding the program's theories. The base is built <em>without</em>
 * {@code quick_and_dirty}: with it, the datatype and function packages skip their own
 * proofs, and every fact about the state would carry the oracle that marks a skipped proof.
 * The conditions are built with it, so a part still at {@code sorry} does not stop the
 * others.
 *
 * <p>A proof block is text placed ahead of every later statement of its file, so the file
 * itself cannot be the judge of what it proved: a {@code notation} in one block changes how
 * the next part's statement reads, and a block that closes the context can add an axiom and
 * open another. Each session therefore holds three theories: the file as it is ({@code T});
 * the same file as the generator wrote it, every block at {@code sorry} ({@code T_E}); and a
 * check importing both ({@code T_C}). The check accepts a part lemma when
 * <ul>
 *   <li>its proposition is the one {@code T_E} states, up to the names of bound variables,
 *       with no hypotheses left over;</li>
 *   <li>it depends on no oracle - no {@code sorry} anywhere beneath it;</li>
 *   <li>{@code T} adds no axiom that {@code T_E} does not have.</li>
 * </ul>
 * It writes its findings under a number chosen for this build, and they count only if the
 * session is reported finished. What it cannot see - a block redefining the ML the check is
 * written in - {@link ProofBlockCheck} refuses before anything is built.
 *
 * <p>Nothing in the output folder is touched: the copies, their sessions and the build log
 * go under {@code isabelle-work/}. The generator needs no Isabelle; without one, this is
 * simply not used.
 */
public final class IsabelleRunner implements Kernel {

    /**
     * One file to build.
     *
     * @param theory   the theory's name, which {@code text} must declare
     * @param text     the file as it is to be built
     * @param expected the file as the generator wrote it, with every proof at {@code sorry}:
     *                 what each part lemma is checked against
     * @param lemmas   the part lemmas to report on
     */
    public record Job(String theory, String text, String expected, List<String> lemmas) {
    }

    /**
     * What one job came to.
     *
     * @param built  whether the session finished and the check reported
     * @param proved for every part lemma, whether the check accepted it
     * @param why    for a part lemma not accepted, why: {@code sorry}, {@code statement} (it
     *               proves something other than the generated statement), {@code axiom ...},
     *               {@code missing}
     * @param errors what Isabelle said went wrong, when it was not built
     */
    public record Result(boolean built, Map<String, Boolean> proved, Map<String, String> why, String errors) {
    }

    private final Path home;

    private IsabelleRunner(Path home) {
        this.home = home;
    }

    /** Finds Isabelle: the {@code isabelle} system property, then {@code ISABELLE_HOME}. */
    public static Optional<IsabelleRunner> locate() {
        for (String given : new String[]{System.getProperty("isabelle"), System.getenv("ISABELLE_HOME")}) {
            if (given != null && !given.isBlank() && Files.isRegularFile(Path.of(given, "bin", "isabelle"))) {
                return Optional.of(new IsabelleRunner(Path.of(given)));
            }
        }
        return Optional.empty();
    }

    @Override
    public String describe() {
        return home.getFileName().toString();
    }

    /**
     * Builds the jobs and reports on each. {@code purpose} is a folder name under
     * {@code isabelle-work/}, so the gate and the replay do not overwrite each other's copies.
     */
    @Override
    public Map<String, Result> build(Path generated, String program, String purpose, List<Job> jobs, long seconds) {
        Map<String, Result> results = new LinkedHashMap<>();
        if (jobs.isEmpty()) {
            return results;
        }
        try {
            Path work = generated.toAbsolutePath().resolve("isabelle-work").resolve(purpose);
            deleteRecursively(work);
            Files.createDirectories(work);
            String theory = program + "Theory";
            // Named after the folder, so programs built side by side keep their own heaps.
            String base = "IncBase_" + program + "_" + Hashing.prefix(generated.toAbsolutePath().toString(), 8);
            boolean extra = Files.exists(generated.resolve("ExtraInvariants.thy"));
            StringBuilder root = new StringBuilder("session " + base + " in \"../..\" = HOL +\n"
                    + "  options [document = false]\n  theories\n"
                    + "    ReflexBase ReflexLemmas ReflexPatterns ReflexTemporal\n"
                    + "    " + theory + " LoopInvariants Requirements" + (extra ? " ExtraInvariants" : "") + "\n\n");
            Map<String, Job> sessions = new LinkedHashMap<>();
            // Chosen for this build: a report not carrying it was not written by this build's check.
            String nonce = Long.toHexString(new java.security.SecureRandom().nextLong());
            String imports = "imports " + theory + " LoopInvariants Requirements";
            String qualified = "imports \"" + base + "." + theory + "\" \"" + base + ".LoopInvariants\" \""
                    + base + ".Requirements\"";
            for (int i = 0; i < jobs.size(); i++) {
                Job job = jobs.get(i);
                String session = base + "_J" + i;
                Path folder = work.resolve(session);
                Files.createDirectories(folder);
                String expected = job.expected().replaceFirst("theory\\s+\\S+", "theory " + job.theory() + "_E");
                Files.writeString(folder.resolve(job.theory() + ".thy"), job.text().replace(imports, qualified),
                        StandardCharsets.UTF_8);
                Files.writeString(folder.resolve(job.theory() + "_E.thy"), expected.replace(imports, qualified),
                        StandardCharsets.UTF_8);
                Files.writeString(folder.resolve(job.theory() + "_C.thy"), checkTheory(job, nonce), StandardCharsets.UTF_8);
                root.append("session ").append(session).append(" in \"").append(session).append("\" = ")
                        .append(base).append(" +\n  options [document = false, quick_and_dirty, timeout = ")
                        .append(seconds).append("]\n  theories ").append(job.theory()).append("_C\n\n");
                sessions.put(session, job);
            }
            Files.writeString(work.resolve("ROOT"), root.toString(), StandardCharsets.UTF_8);
            String output = run(work, new ArrayList<>(sessions.keySet()), seconds);
            Files.writeString(work.resolve("build.out"), output, StandardCharsets.UTF_8);
            sessions.forEach((session, job) ->
                    results.put(job.theory(), read(work.resolve(session), job, session, output, nonce)));
            return results;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The theory that judges a job: for each part lemma of {@code T}, whether it states what
     * the same lemma of {@code T_E} states, depends on no oracle, and comes from a theory that
     * added no axiom. The nonce also makes every build's sources new, so Isabelle never skips
     * the session as built before.
     */
    static String checkTheory(Job job, String nonce) {
        String t = job.theory();
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < job.lemmas().size(); i++) {
            names.append(i == 0 ? "" : ", ").append('"').append(job.lemmas().get(i)).append('"');
        }
        return "theory " + t + "_C\n  imports " + t + " " + t + "_E\nbegin\n"
                + "ML \\<open>\n"
                + "  val thy = \\<^theory>\\<open>" + t + "\\<close>;\n"
                + "  val expected = \\<^theory>\\<open>" + t + "_E\\<close>;\n"
                + "  val added = subtract (op =) (map #1 (Theory.all_axioms_of expected))\n"
                + "    (map #1 (Theory.all_axioms_of thy));\n"
                + "  fun get t n = SOME (Global_Theory.get_thm t n) handle ERROR _ => NONE;\n"
                + "  fun verdict name =\n"
                + "    (case (get thy (\"" + t + ".\" ^ name), get expected (\"" + t + "_E.\" ^ name)) of\n"
                + "      (SOME th, SOME ex) =>\n"
                + "        if not (Thm.full_prop_of th aconv Thm.full_prop_of ex andalso null (Thm.hyps_of th))\n"
                + "        then \"statement\"\n"
                + "        else if not (null (Thm_Deps.all_oracles [th])) then \"sorry\"\n"
                + "        else \"proved\"\n"
                + "    | _ => \"missing\");\n"
                + "  val _ = File.write (Path.append (Resources.master_directory \\<^theory>) (Path.basic \"parts\"))\n"
                + "    (\"nonce " + nonce + "\\naxioms \" ^ space_implode \" \" added ^ \"\\n\" ^\n"
                + "     implode (map (fn n => n ^ \" \" ^ verdict n ^ \"\\n\") [" + names + "]));\n"
                + "\\<close>\nend\n";
    }

    private static Result read(Path folder, Job job, String session, String output, String nonce) {
        Map<String, Boolean> proved = new LinkedHashMap<>();
        Map<String, String> why = new LinkedHashMap<>();
        job.lemmas().forEach(lemma -> {
            proved.put(lemma, false);
            why.put(lemma, "not built");
        });
        Path report = folder.resolve("parts");
        boolean finished = output.lines().anyMatch(line -> line.startsWith("Finished " + session + " ("));
        List<String> lines = List.of();
        if (Files.exists(report)) {
            try {
                lines = Files.readAllLines(report, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        boolean built = finished && !lines.isEmpty() && lines.get(0).equals("nonce " + nonce);
        if (!built) {
            return new Result(false, proved, why, finished ? "the check wrote no report" : errorsOf(session, output));
        }
        String axioms = lines.size() > 1 && lines.get(1).startsWith("axioms") ? lines.get(1).substring(6).trim() : "";
        for (String line : lines.subList(Math.min(2, lines.size()), lines.size())) {
            String[] words = line.trim().split(" ");
            if (words.length != 2 || !proved.containsKey(words[0])) {
                continue;
            }
            if (!axioms.isEmpty()) {
                why.put(words[0], "axiom " + axioms);
            } else if (words[1].equals("proved")) {
                proved.put(words[0], true);
                why.remove(words[0]);
            } else {
                why.put(words[0], words[1]);
            }
        }
        return new Result(true, proved, why, "");
    }

    /** The lines Isabelle printed about a session that failed. */
    private static String errorsOf(String session, String output) {
        StringBuilder errors = new StringBuilder();
        boolean in = false;
        for (String line : output.split("\n")) {
            if (line.startsWith(session + " FAILED")) {
                in = true;
            } else if (in && !line.startsWith("***")) {
                in = false;
            }
            if (in) {
                errors.append(line).append('\n');
            }
        }
        return errors.length() == 0 ? "not built (see isabelle-work/*/build.out)" : errors.toString();
    }

    private String run(Path work, List<String> sessions, long seconds) throws IOException {
        List<String> command = new ArrayList<>();
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String arguments = "build -j 4 -o threads=2 -d " + quote(path(work, windows)) + " " + String.join(" ", sessions);
        if (windows) {
            // Isabelle on Windows runs under the Cygwin it ships.
            command.add(home.resolve("contrib/cygwin/bin/bash.exe").toString());
            command.add("-l");
            command.add("-c");
            command.add("export LANG=C.UTF-8; cd " + quote(path(home, true)) + " && ./bin/isabelle " + arguments);
        } else {
            command.add(home.resolve("bin/isabelle").toString());
            command.addAll(List.of(arguments.split(" ")));
        }
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try {
                output.append(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                output.append(e.getMessage());
            }
        });
        reader.start();
        try {
            if (!process.waitFor(seconds * Math.max(1, sessions.size()) + 900, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
            reader.join(10_000);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        return output.toString();
    }

    /** A path as the shell running Isabelle reads it. */
    private static String path(Path path, boolean cygwin) {
        String absolute = path.toAbsolutePath().toString();
        if (!cygwin) {
            return absolute;
        }
        return "/cygdrive/" + Character.toLowerCase(absolute.charAt(0)) + absolute.substring(2).replace('\\', '/');
    }

    private static String quote(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (var walk = Files.walk(path)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
