package su.nsk.iae.reflex.incremental;

import su.nsk.iae.reflex.vc.IsabelleRenderer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One generated condition file as it lies on disk, read back: which condition it holds,
 * what the condition said when it was written, and the proofs in it.
 *
 * <p>A condition file says all of that itself, so the proofs in a directory survive being
 * regenerated without any store beside them:
 *
 * <pre>
 * theory Prog_VC7
 *   imports ...
 * begin
 * (* GENERATED key=VC|S:P.idle/IF:3fa2b1=T keyhash=9f3c... fp=7ab1... *)
 * (* DEFS fixed=... constants=... inv=... req_0=... *)
 * context
 * fixes st0 st1 ...
 * assumes base_constants:"constants st0"
 *   and base_req_0:"req_0 st0" ...
 * begin
 * ...
 * (* PART req_0 sfp=... *)
 * lemma part_req_0: "req_0 st_final"
 * (* PROOF-BEGIN req_0 *)
 *   sorry
 * (* PROOF-END req_0 *)
 * ...
 * lemma condition: "inv(st_final)" ...      (from the parts, proved by the generator)
 * end
 * end
 * </pre>
 *
 * <p>Whatever lies between a part's two markers is that part's proof, and the person
 * proving the condition writes it there. A proof is anything there but {@code sorry}.
 * {@code DEFS} records a hash of every definition the condition reaches as it was when the
 * file was written, which is what tells later whether a proof's definitions changed.
 *
 * <p>Two earlier shapes are read too: a single lemma with one proof block under the same
 * header ({@link #version} 1), and a file from before keys, the lemma then the proof
 * ({@link #version} 0), whose proof can only be matched by the lemma's text.
 */
public record VcFile(Path path, int version, String key, String keyHash, String fingerprint,
                     Map<String, String> defs, String context, List<PartBlock> parts,
                     String lemma, String proof) {

    /** One part of a condition as its file holds it. */
    public record PartBlock(String name, String statementFingerprint, String statement, String proof) {
        public boolean hasProof() {
            return isProof(proof);
        }
    }

    public static final String NO_PROOF = "sorry";
    /** The markers of the single proof block of a {@link #version} 1 file. */
    public static final String PROOF_BEGIN = "(* PROOF-BEGIN *)";
    public static final String PROOF_END = "(* PROOF-END *)";

    private static final Pattern HEADER = Pattern.compile(
            "\\(\\* GENERATED key=(.*?) keyhash=([0-9a-f]+) fp=([0-9a-f]+) \\*\\)");
    private static final Pattern DEFS = Pattern.compile("\\(\\* DEFS ([^\\n]*?) \\*\\)");
    private static final Pattern PART = Pattern.compile(
            "(?s)\\(\\* PART (\\S+) sfp=([0-9a-f]+) \\*\\)\\n(lemma [^\\n]*)\\n"
                    + "\\(\\* PROOF-BEGIN \\1 \\*\\)\\n(.*?)\\(\\* PROOF-END \\1 \\*\\)");
    private static final Pattern THEORY_START = Pattern.compile("(?s)^\\s*theory\\s+\\S+.*?\\nbegin\\n");

    public static String proofBegin(String part) {
        return "(* PROOF-BEGIN " + part + " *)";
    }

    public static String proofEnd(String part) {
        return "(* PROOF-END " + part + " *)";
    }

    /** Whether the file carries a proof somebody wrote, in any part, rather than placeholders. */
    public boolean hasProof() {
        if (version == 2) {
            return parts.stream().anyMatch(PartBlock::hasProof);
        }
        return isProof(proof);
    }

    /** The part of the given name, or null. */
    public PartBlock part(String name) {
        for (PartBlock part : parts) {
            if (part.name().equals(name)) {
                return part;
            }
        }
        return null;
    }

    /** Whether a proof block holds a proof: anything but {@code sorry}, comments aside. */
    public static boolean isProof(String proof) {
        if (proof == null) {
            return false;
        }
        String meaning = Canonical.withoutComments(proof).strip();
        return !meaning.isEmpty() && !meaning.equals(NO_PROOF);
    }

    /** Whether the file was written with a key, rather than by an earlier generator. */
    public boolean isKeyed() {
        return keyHash != null;
    }

    /** The lemma reduced to what it says, for telling whether two files state the same thing. */
    public String canonicalLemma() {
        return lemma == null ? null : Canonical.of(lemma);
    }

    public static String keyHash(String key) {
        return Hashing.prefix(key, 16);
    }

    /**
     * What a part says, for its statement fingerprint: the context's assumptions and the
     * part's own goal, the names of definitions as names. Whether the definitions a proof
     * unfolds are still the same is a question apart, answered by {@code DEFS}.
     */
    public static String statementFingerprint(String context, String partStatement) {
        return Hashing.prefix("P1\n" + Canonical.of(context) + "\n" + Canonical.of(partStatement), 16);
    }

    /** The lemma line of a part: {@code lemma part_req_0: "req_0 st_final"}. */
    public static String statement(IsabelleRenderer.Part part) {
        return "lemma " + part.lemma() + ": \"" + part.goal() + "\"";
    }

    /**
     * The text between {@code begin} and {@code end}: header, definition hashes, note,
     * context, parts with their proofs, and the lemma joining them.
     *
     * @param proofs the proof block of each part, by part name
     */
    public static String body(String key, String fingerprint, Map<String, String> defs,
                              IsabelleRenderer.Structured structured, Map<String, String> proofs) {
        StringBuilder body = new StringBuilder();
        body.append("(* GENERATED key=").append(escape(key)).append(" keyhash=").append(keyHash(key))
                .append(" fp=").append(fingerprint).append(" *)\n");
        StringBuilder defsLine = new StringBuilder();
        defs.forEach((name, hash) -> defsLine.append(defsLine.length() == 0 ? "" : " ").append(name).append('=').append(hash));
        body.append("(* DEFS ").append(defsLine).append(" *)\n");
        if (structured.note() != null) {
            body.append("(* ").append(escape(structured.note())).append(" *)\n");
        }
        body.append(structured.context()).append("\n\n");
        for (IsabelleRenderer.Part part : structured.parts()) {
            String statement = statement(part);
            body.append("(* PART ").append(part.name()).append(" sfp=")
                    .append(statementFingerprint(structured.context(), statement)).append(" *)\n")
                    .append(statement).append('\n')
                    .append(proofBegin(part.name())).append('\n')
                    .append(indent(proofs.getOrDefault(part.name(), NO_PROOF))).append('\n')
                    .append(proofEnd(part.name())).append("\n\n");
        }
        if (structured.combination() != null) {
            body.append(structured.combination()).append("\n\n");
        }
        body.append("end");
        return body.toString();
    }

    /** A key can name a case label, and nothing in it may close the comment it sits in. */
    private static String escape(String text) {
        return text.replace("*)", "* )").replace("(*", "( *").replace('\n', ' ');
    }

    private static String indent(String proof) {
        String stripped = proof.strip();
        if (stripped.equals(NO_PROOF)) {
            return "  " + NO_PROOF;
        }
        // A proof is kept as it was written, indentation and all.
        return proof.replaceAll("^\\n+|\\n+$", "");
    }

    /** Reads a file, or returns null for one that holds no generated condition. */
    public static VcFile read(Path path) {
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + path, e);
        }
        return parse(path, text);
    }

    /**
     * A condition file's text as the generator wrote it, whatever proofs it holds: its status
     * line and the comments before its header gone, every proof block at {@code sorry}. Two
     * files with the same skeleton state the same thing in the same words; one edited
     * anywhere but inside its proof blocks has a skeleton of its own.
     */
    public static String skeleton(String text) {
        String content = ConditionStatus.content(text.replace("\r\n", "\n"));
        VcFile file = parse(null, content);
        if (file == null || file.version() != 2) {
            return content;
        }
        String result = content;
        for (PartBlock block : file.parts()) {
            result = ProofReplay.replaceBlock(result, block.name(), "  " + NO_PROOF);
        }
        return result;
    }

    /** A file's text read as a condition, or null for one that holds no generated condition. */
    public static VcFile parse(Path path, String text) {
        Matcher start = THEORY_START.matcher(text);
        int lemmaAt = text.indexOf("\nlemma");
        int end = text.lastIndexOf("\nend");
        if (!start.find() || lemmaAt < 0 || end < lemmaAt) {
            return null;
        }
        Matcher header = HEADER.matcher(text);
        if (header.find()) {
            Matcher defsLine = DEFS.matcher(text);
            if (defsLine.find(header.end())) {
                return readStructured(path, text, header, defsLine);
            }
            int begin = text.indexOf(PROOF_BEGIN);
            int close = text.indexOf(PROOF_END);
            if (begin < 0 || close < begin) {
                return null;
            }
            String lemma = text.substring(header.end() + 1, begin).replaceAll("\\n+$", "");
            String proof = text.substring(begin + PROOF_BEGIN.length(), close).replaceAll("^\\n|\\n$", "");
            return new VcFile(path, 1, header.group(1), header.group(2), header.group(3), Map.of(), null,
                    List.of(), lemma, proof);
        }
        // Written before the markers: the lemma ends where its shows line does.
        int shows = text.indexOf("\nshows ", lemmaAt);
        if (shows < 0) {
            return null;
        }
        int showsEnd = text.indexOf('\n', shows + 1);
        if (showsEnd < 0 || showsEnd > end) {
            showsEnd = end;
        }
        String lemma = text.substring(start.end(), showsEnd);
        String proof = text.substring(showsEnd, end).strip();
        return new VcFile(path, 0, null, null, null, Map.of(), null, List.of(), lemma, proof);
    }

    private static VcFile readStructured(Path path, String text, Matcher header, Matcher defsLine) {
        Map<String, String> defs = new LinkedHashMap<>();
        for (String entry : defsLine.group(1).trim().split(" ")) {
            int equals = entry.indexOf('=');
            if (equals > 0) {
                defs.put(entry.substring(0, equals), entry.substring(equals + 1));
            }
        }
        int contextAt = text.indexOf("\ncontext\n", defsLine.end());
        int firstPart = text.indexOf("(* PART ", defsLine.end());
        if (contextAt < 0 || firstPart < contextAt) {
            return null;
        }
        String context = text.substring(contextAt + 1, firstPart).replaceAll("\\n+$", "");
        List<PartBlock> parts = new ArrayList<>();
        Matcher part = PART.matcher(text);
        int from = firstPart;
        while (part.find(from)) {
            parts.add(new PartBlock(part.group(1), part.group(2), part.group(3),
                    part.group(4).replaceAll("\\n$", "")));
            from = part.end();
        }
        StringBuilder lemma = new StringBuilder(context);
        parts.forEach(p -> lemma.append('\n').append(p.statement()));
        return new VcFile(path, 2, header.group(1), header.group(2), header.group(3), defs, context,
                List.copyOf(parts), lemma.toString(), null);
    }
}
