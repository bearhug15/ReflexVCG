package su.nsk.iae.reflex.smt;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * An SMT solver run as a process, cvc5 by default: a script goes in on standard input, and
 * the first line out says sat, unsat or unknown.
 */
public final class SmtSolver {
    /** Safety epoch shared with durable solver status lines, not a solver version number. */
    public static final String CACHE_EPOCH = "2";

    /** What the solver said about a condition's negation. */
    public enum Verdict {
        /** The negation cannot hold: the condition is proved. */
        UNSAT,
        /** The negation can hold: the condition fails, and the model says how. */
        SAT,
        /** The solver gave up or ran out of time. */
        UNKNOWN,
        /** The solver rejected the script - a translation fault, never an answer. */
        ERROR
    }

    public record Answer(Verdict verdict, String detail, long millis) {
    }

    private final Path executable;

    public SmtSolver(Path executable) {
        this.executable = executable;
    }

    public Path getExecutable() {
        return executable;
    }

    /** The solver and its version, for the human-readable record of a proof. */
    public synchronized String describe() {
        identify();
        return description;
    }

    private String description;
    private Optional<String> identity = Optional.empty();
    private boolean cvc5Banner;

    /** Pure parser: a successful cvc5 version banner, not an arbitrary number in output. */
    static Optional<String> parseVersion(String output, int exitCode) {
        if (exitCode != 0) return Optional.empty();
        var matcher = java.util.regex.Pattern.compile(
                "(?m)^[\\t ]*cvc5[\\t ]+(?:version[\\t ]+)?([0-9]+(?:\\.[0-9]+)+(?:[-+][A-Za-z0-9._-]+)?)(?=[\\t \\r\\n]|$)")
                .matcher(output);
        String version = null;
        while (matcher.find()) {
            if (version != null && !version.equals(matcher.group(1))) return Optional.empty();
            version = matcher.group(1);
        }
        return Optional.ofNullable(version);
    }

    /**
     * Snapshot once per instance. Executable, libraries and launcher dependencies must remain
     * unchanged for its lifetime. The hash distinguishes builds even with identical versions.
     * A failed probe has no persistent identity; it does not prevent fresh solving.
     */
    public synchronized Optional<String> cacheIdentity() {
        identify();
        return identity;
    }

    private void identify() {
        if (description != null) return;
        description = "cvc5 (identity unavailable)";
        Process process = null;
        try {
            process = new ProcessBuilder(executable.toString(), "--version").redirectErrorStream(true).start();
            Process running = process;
            var output = new java.util.concurrent.FutureTask<byte[]>(() -> running.getInputStream().readNBytes(65537));
            Thread reader = new Thread(output, "cvc5-version");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) return;
            byte[] bytes = output.get(1, TimeUnit.SECONDS);
            if (bytes.length > 65536) return;
            String banner = new String(bytes, StandardCharsets.UTF_8);
            cvc5Banner = banner.contains("cvc5");
            Optional<String> version = parseVersion(banner, process.exitValue());
            if (version.isEmpty()) return;
            description = "cvc5 " + version.get();
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(executable)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
            }
            String binaryHash = java.util.HexFormat.of().formatHex(digest.digest());
            String bannerHash = java.util.HexFormat.of().formatHex(digest.digest(banner.getBytes(StandardCharsets.UTF_8)));
            identity = Optional.of(description + ":sha256:" + binaryHash + ":banner:" + bannerHash);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | java.security.NoSuchAlgorithmException
                 | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            // No persistent reads or writes without a verified identity.
        } finally {
            if (process != null) {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
                try { process.getInputStream().close(); } catch (IOException ignored) { }
            }
        }
    }

    /** Versioned configuration shared by result and checked-core caches; timeout is separate. */
    String configuration(List<String> options) {
        StringBuilder key = new StringBuilder("reflex-smt-cache/" + CACHE_EPOCH + "\n")
                .append(cacheIdentity().orElse("unavailable-in-process-only")).append("\n--lang=smt2\n");
        // Epoch 2 also isolates pre-freshness-fix sliced UNSAT, even for unchanged query bytes.
        for (String option : options) key.append(option.length()).append(':').append(option);
        return key.toString();
    }

    /**
     * Finds cvc5: the path given, then the {@code cvc5} system property, then {@code CVC5} in
     * the environment, then {@code cvc5}
     * on the PATH, then the copy an Isabelle installation ships under
     * {@code $ISABELLE_HOME/contrib}.
     */
    public static Optional<SmtSolver> locate(String explicit) {
        List<Path> candidates = new ArrayList<>();
        if (explicit != null && !explicit.isBlank()) {
            candidates.add(Path.of(explicit));
        }
        String fromProperty = System.getProperty("cvc5");
        if (fromProperty != null && !fromProperty.isBlank()) {
            candidates.add(Path.of(fromProperty));
        }
        String fromEnvironment = System.getenv("CVC5");
        if (fromEnvironment != null && !fromEnvironment.isBlank()) {
            candidates.add(Path.of(fromEnvironment));
        }
        List<Path> configured = List.copyOf(candidates);
        String pathVariable = System.getenv("PATH");
        if (pathVariable != null) {
            for (String directory : pathVariable.split(java.io.File.pathSeparator)) {
                if (directory.isBlank()) {
                    continue;
                }
                candidates.add(Path.of(directory, "cvc5"));
                candidates.add(Path.of(directory, "cvc5.exe"));
            }
        }
        String isabelle = System.getenv("ISABELLE_HOME");
        if (isabelle != null && !isabelle.isBlank()) {
            candidates.addAll(isabelleCopies(Path.of(isabelle)));
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                SmtSolver solver = new SmtSolver(candidate);
                solver.describe();
                // An explicitly configured solver can still solve when --version is broken.
                if (configured.contains(candidate) || solver.cvc5Banner) return Optional.of(solver);
            }
        }
        return Optional.empty();
    }

    /**
     * Isabelle's cvc5: on Windows {@code cvc5.exe} there is a shell script, and the binary
     * beside it is {@code cvc5-bin.exe}.
     */
    static List<Path> isabelleCopies(Path isabelleHome) {
        List<Path> found = new ArrayList<>();
        Path contrib = isabelleHome.resolve("contrib");
        if (!Files.isDirectory(contrib)) {
            return found;
        }
        try (Stream<Path> entries = Files.list(contrib)) {
            for (Path component : entries.filter(p -> p.getFileName().toString().startsWith("cvc5")).toList()) {
                try (Stream<Path> platforms = Files.list(component)) {
                    for (Path platform : platforms.filter(Files::isDirectory).toList()) {
                        for (String binary : List.of("cvc5-bin.exe", "cvc5-bin", "cvc5")) {
                            Path candidate = platform.resolve(binary);
                            if (Files.isRegularFile(candidate)) {
                                found.add(candidate);
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            return found;
        }
        return found;
    }

    /**
     * Runs one script. The solver's own time limit is what normally ends a hard query; the
     * process is killed a little after it, in case the solver does not stop by itself.
     *
     * @param options further solver options, such as a quantifier strategy
     */
    public Answer solve(String script, long timeoutMillis, List<String> options) {
        List<String> command = new ArrayList<>();
        command.add(executable.toString());
        command.add("--lang=smt2");
        command.add("--tlimit=" + timeoutMillis);
        command.addAll(options);
        long started = System.nanoTime();
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException e) {
            return new Answer(Verdict.ERROR, "cannot start " + executable + ": " + e.getMessage(), 0);
        }
        try (OutputStream input = process.getOutputStream()) {
            input.write(script.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // The solver may stop reading early on a parse error; what it printed says why.
        }
        // Read while it runs: a model can be larger than the pipe holds.
        StringBuilder collected = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (InputStream stdout = process.getInputStream()) {
                collected.append(new String(stdout.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                collected.append(e.getMessage());
            }
        });
        reader.setDaemon(true);
        reader.start();
        String output;
        try {
            if (!process.waitFor(timeoutMillis + 10_000, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new Answer(Verdict.UNKNOWN, "killed after " + timeoutMillis + " ms", elapsed(started));
            }
            reader.join(10_000);
            output = collected.toString();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new Answer(Verdict.UNKNOWN, "interrupted", elapsed(started));
        }
        return read(output.strip(), elapsed(started));
    }

    private static Answer read(String output, long millis) {
        String first = output.lines().findFirst().orElse("").strip();
        if (first.contains("interrupted by timeout") || first.contains("resource limit")) {
            return new Answer(Verdict.UNKNOWN, first, millis);
        }
        String rest = output.lines().skip(1).reduce("", (a, b) -> a + b + "\n").strip();
        return switch (first) {
            // What follows an unsat is the core, when one was asked for.
            case "unsat" -> new Answer(Verdict.UNSAT, rest, millis);
            case "sat" -> new Answer(Verdict.SAT, rest, millis);
            case "unknown" -> new Answer(Verdict.UNKNOWN, rest, millis);
            default -> new Answer(Verdict.ERROR, output, millis);
        };
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
