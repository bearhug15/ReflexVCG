package su.nsk.iae.reflex.incremental;

import su.nsk.iae.reflex.vc.IsabelleRenderer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Keeps the proofs people wrote into condition files when the conditions are generated
 * again.
 *
 * <p>Before anything is written, every condition file already in the directory is read.
 * Each part of each new condition then takes the proof that fits it:
 *
 * <ol>
 *   <li>a file whose condition had the same fingerprint - the same text, stated against the
 *       same definitions - gives each part its proof unchanged ({@link Status#KEPT});</li>
 *   <li>the file of the same condition gives a part its proof unchanged if the part states
 *       the same goal, every hypothesis it had is still there (more may have come), and
 *       every definition the proof names is as it was ({@link Status#KEPT}). A proof
 *       naming no {@code req_3_def} sees {@code req_3} as an uninterpreted predicate and
 *       is not touched by a change to it ({@link ProofDependencies});</li>
 *   <li>a file in an earlier shape - one lemma, one proof - holding the same lemma gives its
 *       proof to a condition of one part ({@link Status#MIGRATED});</li>
 *   <li>otherwise a proof the same condition had, for the part or, in an earlier shape, for
 *       the whole, is kept as a comment beside {@code sorry} ({@link Status#STALE}): only
 *       Isabelle can say whether it still goes through;</li>
 *   <li>otherwise the part starts with {@code sorry} ({@link Status#NEW}).</li>
 * </ol>
 *
 * <p>No file holding a proof is ever overwritten or removed without a copy going to
 * {@code archive/<stamp>/} first, unless the new content carries every proof it held. A
 * file holding no proof is the generator's own output and is replaced, or removed once
 * nothing generates it, without a copy.
 *
 * <p>Which file a proof came from, and whether it is put back verbatim, is a matter of
 * convenience: whether it proves anything is decided by Isabelle.
 */
public final class ProofKeeper {

    /** What became of the proof of one part, or of a condition as a whole. */
    public enum Status {
        /** No proof was found for it. */
        NEW,
        /** The proof written for the same part, unchanged. */
        KEPT,
        /** The proof of a file in an earlier shape holding the same lemma. */
        MIGRATED,
        /** A proof written for an earlier version, kept beside {@code sorry}. */
        STALE,
        /** A stale proof Isabelle has since accepted for the new version. */
        REPLAYED,
        /** A proof taken from a proofs file, for a part whose file held none. */
        IMPORTED
    }

    /**
     * The proof block one part is written with.
     *
     * @param quoted the proof a stale block quotes, which the replay tries; null otherwise
     */
    public record PartDecision(String part, String proof, Status status, String quoted, VcFile source) {
    }

    /** The proof blocks of a condition, and what they come to as a whole. */
    public record Decision(List<PartDecision> parts, Status summary) {
        public Map<String, String> proofs() {
            Map<String, String> proofs = new LinkedHashMap<>();
            parts.forEach(part -> proofs.put(part.part(), part.proof()));
            return proofs;
        }
    }

    /**
     * A condition to decide for.
     *
     * @param legacyLemma the condition rendered in the earlier one-lemma shape, canonical,
     *                    which is what a file in that shape is matched by
     * @param defs        the hash of every definition the condition reaches, now
     */
    public record Request(String key, String fingerprint, IsabelleRenderer.Structured structured,
                          Map<String, String> defs, String legacyLemma) {
    }

    private final Path destination;
    private final String archiveStamp;
    private final Map<Path, VcFile> byPath = new LinkedHashMap<>();
    private final Map<String, VcFile> byKeyHash = new LinkedHashMap<>();
    private final Map<String, List<VcFile>> byFingerprint = new LinkedHashMap<>();
    //private final Map<String, VcFile> byFingerprint = new LinkedHashMap<>();
    private final Map<String, VcFile> legacyByText = new LinkedHashMap<>();
    private final Set<Path> written = new LinkedHashSet<>();
    private final List<Path> archived = new ArrayList<>();
    private final List<Path> removed = new ArrayList<>();
    private Set<String> definitionNames = Set.of();
    private Map<String, Set<String>> collections = Map.of();
    private Set<String> transparent = Set.of();

    /**
     * @param prefix       the name every condition file of the program starts with, so
     *                     nothing else in the directory is read
     * @param archiveStamp the folder under {@code archive/} this run copies into
     */
    public ProofKeeper(Path destination, String prefix, String archiveStamp) {
        this.destination = destination;
        this.archiveStamp = archiveStamp;
        try (Stream<Path> files = Files.list(destination)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith(prefix) || !name.endsWith(".thy") || !Files.isRegularFile(file)) {
                    continue;
                }
                VcFile read = VcFile.read(file);
                if (read == null) {
                    continue;
                }
                byPath.put(file, read);
                if (read.isKeyed()) {
                    byKeyHash.putIfAbsent(read.keyHash(), read);
                    if (read.version() == 2 && read.hasProof()) {
                        byFingerprint.computeIfAbsent(
                                read.fingerprint(), k -> new ArrayList<>()).add(read);
                    }
                }
                if (read.version() < 2 && read.hasProof()) {
                    legacyByText.putIfAbsent(read.canonicalLemma(), read);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list " + destination, e);
        }
    }

    /**
     * What a proof can depend on, for telling whether a definition change reaches it.
     *
     * @param definitionNames every definition the generator writes
     * @param collections     the fact collections it writes, with what each holds
     * @param transparent     what every proof depends on whether it names it or not
     */
    public void setDefinitions(Set<String> definitionNames, Map<String, Set<String>> collections,
                               Set<String> transparent) {
        this.definitionNames = Set.copyOf(definitionNames);
        this.collections = Map.copyOf(collections);
        this.transparent = Set.copyOf(transparent);
    }

    /** The proof each part of a condition is to be written with. */
    public Decision decide(Request request) {
        List<VcFile> exactFiles = byFingerprint.getOrDefault(
                request.fingerprint(), List.of());
        //VcFile exact = byFingerprint.get(request.fingerprint());
        VcFile same = byKeyHash.get(VcFile.keyHash(request.key()));
        VcFile legacy = legacyByText.get(request.legacyLemma());
        List<String> assumptions = assumptions(request.structured().context());
        boolean single = request.structured().parts().size() == 1;

        // How the names of the same condition's old file map to the names now.
        Map<String, String> moved = Map.of();
        Map<String, String> renaming = Map.of();
        Map<String, String> movedBack = new LinkedHashMap<>();
        if (same != null && same.version() == 2) {
            moved = definitionsMoved(same.defs(), request.defs());
            renaming = ProofRenaming.of(moved, assumptions(same.context()), assumptions);
            moved.forEach((old, now) -> movedBack.put(now, old));
        }

        List<PartDecision> parts = new ArrayList<>();
        for (IsabelleRenderer.Part part : request.structured().parts()) {
            String statement = VcFile.statement(part);
            VcFile exact = exactFiles.stream()
                    .filter(candidate -> {
                        VcFile.PartBlock block = candidate.part(part.name());
                        return block != null && block.hasProof();
                    })
                    .findFirst()
                    .orElse(null);
            VcFile.PartBlock identical =
                    exact == null ? null : exact.part(part.name());
            //String statement = VcFile.statement(part);
            //VcFile.PartBlock identical = exact == null ? null : exact.part(part.name());
            // The old part this one is: the one of the same name, unless a definition moved.
            String oldName = movedBack.containsKey(part.name()) ? movedBack.get(part.name())
                    : moved.containsKey(part.name()) ? null : part.name();
            VcFile.PartBlock old = same == null || same.version() != 2 || oldName == null ? null : same.part(oldName);
            if (identical != null && identical.hasProof()) {
                parts.add(new PartDecision(part.name(), identical.proof(), Status.KEPT, null, exact));
            } else if (old != null && old.hasProof()
                    && fits(old, same, statement, assumptions, request.defs(), moved, renaming)) {
                parts.add(new PartDecision(part.name(), ProofRenaming.apply(old.proof(), renaming), Status.KEPT,
                        null, same));
            } else if (single && legacy != null) {
                parts.add(new PartDecision(part.name(), legacy.proof(), Status.MIGRATED, null, legacy));
            } else if (old != null && old.hasProof()) {
                parts.add(stale(part.name(), old.proof(), same));
            } else if (same != null && same.version() < 2 && same.hasProof()) {
                parts.add(stale(part.name(), same.proof(), same));
            } else if (legacy != null) {
                parts.add(stale(part.name(), legacy.proof(), legacy));
            } else {
                parts.add(new PartDecision(part.name(), VcFile.NO_PROOF, Status.NEW, null, null));
            }
        }
        return new Decision(List.copyOf(parts), summary(parts));
    }

    /**
     * Whether a part's old proof still fits it, its names renamed to the new ones: the same
     * goal, every hypothesis it had still there, and every definition it names unchanged.
     * Renaming fixed names and fact names consistently keeps a proof, so a proof
     * that fits is one of the new part as well - Isabelle confirms it when it is built.
     */
    private boolean fits(VcFile.PartBlock old, VcFile file, String statement, List<String> assumptions,
                         Map<String, String> defs, Map<String, String> moved, Map<String, String> renaming) {
        if (!Canonical.of(ProofRenaming.apply(old.statement(), renaming)).equals(Canonical.of(statement))) {
            return false;
        }
        Set<String> now = new LinkedHashSet<>();
        assumptions.forEach(a -> now.add(Canonical.of(a)));
        for (String before : assumptions(file.context())) {
            if (!now.contains(Canonical.of(ProofRenaming.apply(before, renaming)))) {
                return false;
            }
        }
        Map<String, String> before = new LinkedHashMap<>();
        file.defs().forEach((name, hash) -> before.put(moved.getOrDefault(name, name), hash));
        Set<String> used = ProofDependencies.of(ProofRenaming.apply(old.proof(), renaming), definitionNames, collections);
        return ProofDependencies.unchanged(used, before, defs, transparent);
    }

    /** Definitions that moved to another name, the fixed entries aside. */
    private static Map<String, String> definitionsMoved(Map<String, String> before, Map<String, String> now) {
        Map<String, String> moved = new LinkedHashMap<>(ProofRenaming.definitions(before, now));
        moved.remove(Definitions.FIXED);
        moved.remove(Definitions.EVERYWHERE);
        return moved;
    }

    /** Statuses of the parts, as one: the one most in need of attention. */
    public static Status summaryOf(List<PartDecision> parts) {
        return summary(parts);
    }

    private static Status summary(List<PartDecision> parts) {
        for (Status status : List.of(Status.STALE, Status.MIGRATED, Status.IMPORTED, Status.REPLAYED, Status.KEPT)) {
            if (parts.stream().anyMatch(p -> p.status() == status)) {
                return status;
            }
        }
        return Status.NEW;
    }

    /** A part's decision with its proof replaced, a proof from a proofs file, say. */
    public static Decision with(Decision decision, String part, String proof, Status status) {
        List<PartDecision> parts = new ArrayList<>();
        for (PartDecision p : decision.parts()) {
            parts.add(p.part().equals(part) ? new PartDecision(part, proof, status, p.quoted(), p.source()) : p);
        }
        return new Decision(List.copyOf(parts), summary(parts));
    }

    /**
     * The assumption lines of a context: {@code label:"text"}, one per hypothesis, as they
     * stand between {@code assumes} and {@code begin}.
     */
    public static List<String> assumptions(String context) {
        List<String> lines = new ArrayList<>();
        if (context == null) {
            return lines;
        }
        for (String line : context.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.equals("begin")) {
                break;
            }
            if (trimmed.startsWith("assumes ")) {
                lines.add(trimmed.substring("assumes ".length()));
            } else if (trimmed.startsWith("and ")) {
                lines.add(trimmed.substring("and ".length()));
            }
        }
        return lines;
    }

    private PartDecision stale(String part, String proof, VcFile old) {
        return new PartDecision(part, staleBlock(proof, old), Status.STALE, proof, old);
    }

    /**
     * The proof block of a part whose proof no longer fits: the old proof in a comment,
     * then {@code sorry}. Comment markers inside it are broken up so the comment holds.
     */
    private String staleBlock(String proof, VcFile old) {
        String quoted = proof.replace("(*", "( *").replace("*)", "* )");
        return "(* STALE-PROOF fp=" + (old.fingerprint() == null ? "none" : old.fingerprint()) + "\n"
                + "   The condition changed since this proof was written for it; the file it was in\n"
                + "   is archived in archive/" + archiveStamp + "/" + old.path().getFileName() + ".\n"
                + "   It is kept here to be tried again, with comment markers spaced out:\n"
                + quoted + "\n*)\n  " + VcFile.NO_PROOF;
    }

    /** The proof a stale block quotes, as it was written, or null when the block quotes none. */
    public static String quotedProof(String block) {
        int start = block.indexOf(":\n", block.indexOf("STALE-PROOF"));
        int end = block.lastIndexOf("\n*)");
        if (!block.contains("STALE-PROOF") || start < 0 || end < start) {
            return null;
        }
        return block.substring(start + 2, end).replace("( *", "(*").replace("* )", "*)");
    }

    /**
     * Writes a condition file, keeping a copy of the file being replaced if it holds a proof
     * the new content does not carry. Leaves a file whose content would not change untouched,
     * so a build that keys on files rebuilds nothing.
     */
    public void write(Path file, String content, Decision decision) {
        VcFile old = byPath.get(file);
        if (old != null && old.hasProof() && !carries(decision, old)) {
            archive(file);
        }
        String before = null;
        if (Files.exists(file)) {
            try {
                before = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8).replace("\r\n", "\n");
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read " + file, e);
            }
        }
        // The status line is kept, so a condition that did not change is not rewritten for want
        // of it; generation replaces it with what it decides before it is done.
        writeIfChanged(file, ConditionStatus.carried(before, content));
        written.add(file);
    }

    /** Whether every proof a file holds is a proof of the new content. */
    private static boolean carries(Decision decision, VcFile old) {
        Set<String> now = new LinkedHashSet<>();
        decision.parts().forEach(p -> {
            if (VcFile.isProof(p.proof())) {
                now.add(p.proof().strip());
            }
        });
        if (old.version() < 2) {
            return now.contains(old.proof().strip());
        }
        for (VcFile.PartBlock part : old.parts()) {
            if (part.hasProof() && !now.contains(part.proof().strip())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Removes every condition file this run did not write: a copy of each holding a proof
     * goes to the archive first.
     */
    public void finish() {
        for (Map.Entry<Path, VcFile> entry : byPath.entrySet()) {
            Path file = entry.getKey();
            if (written.contains(file) || !Files.exists(file)) {
                continue;
            }
            if (entry.getValue().hasProof()) {
                archive(file);
            }
            try {
                Files.delete(file);
                removed.add(file);
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot remove " + file, e);
            }
        }
    }

    /** Whether a file written this run holds a proof somebody wrote. */
    public boolean carriesProof(Path file) {
        VcFile now = VcFile.read(file);
        return now != null && now.hasProof();
    }

    public List<Path> getArchived() {
        return archived;
    }

    public List<Path> getRemoved() {
        return removed;
    }

    public Path archiveDirectory() {
        return destination.resolve("archive").resolve(archiveStamp);
    }

    /** The file of a condition as it was before this run, by key, or null. */
    public VcFile previous(String key) {
        return byKeyHash.get(VcFile.keyHash(key));
    }

    private void archive(Path file) {
        try {
            Path folder = archiveDirectory();
            Files.createDirectories(folder);
            Path copy = folder.resolve(file.getFileName());
            for (int n = 2; Files.exists(copy); n++) {
                copy = folder.resolve(file.getFileName() + "." + n);
            }
            Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES);
            archived.add(copy);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot archive " + file, e);
        }
    }

    /** Writes a file unless it already holds exactly this. */
    public static void writeIfChanged(Path file, String content) {
        try {
            byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (Files.exists(file) && java.util.Arrays.equals(Files.readAllBytes(file), bytes)) {
                return;
            }
            writeAtomically(file, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
    }

    /**
     * Writes a file so that it holds either what it held or all of the new content, never
     * part of it: the content goes to a file beside it, which then replaces it in one rename.
     * A condition whose proof is kept is rewritten without an archived copy - its new content
     * carries the proof - so a write cut short in place would be the one way to lose it.
     */
    public static void writeAtomically(Path file, byte[] bytes) throws IOException {
        Path folder = file.toAbsolutePath().getParent();
        Path temporary = Files.createTempFile(folder, "." + file.getFileName(), ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
