package su.nsk.iae.reflex.vc;

import su.nsk.iae.reflex.incremental.Canonical;
import su.nsk.iae.reflex.incremental.Definitions;
import su.nsk.iae.reflex.incremental.Hashing;
import su.nsk.iae.reflex.incremental.ProofKeeper;
import su.nsk.iae.reflex.incremental.VcFile;
import su.nsk.iae.reflex.inv.ExtraInvariant;
import su.nsk.iae.reflex.inv.ExtraInvariants;
import su.nsk.iae.reflex.ir.IrDecl;
import su.nsk.iae.reflex.ir.IrProgram;
import su.nsk.iae.reflex.ir.TimeRef;
import su.nsk.iae.reflex.term.TermRenderer;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes generated verification conditions and their supporting theories to a directory.
 *
 * <p>One file per condition, plus the program's own theory (which fixes the clock and the
 * timing lemmas that depend on it), a Requirements theory holding the invariant to be
 * proved, and a copy of ReflexBase.
 *
 * <p>A condition file says which condition it holds - its key - and what that condition
 * was when written - its fingerprint - and ends in a proof block, where whoever proves it
 * writes the proof. Generating again keeps those proofs: {@link ProofKeeper} carries each
 * to the condition it was written for, and archives what it cannot carry. A file whose
 * content would not change is not written at all.
 */
public final class VcWriter {

    /** The theory holding one invariant per loop, which every condition imports. */
    public static final String LOOP_THEORY = "LoopInvariants";

    /**
     * The theory defining the derived invariants. {@code Requirements} imports it, so every
     * condition sees it through there.
     */
    public static final String EXTRA_THEORY = "ExtraInvariants";

    /** The theories copied into every output unchanged. */
    public static final List<String> RESOURCE_THEORIES = List.of(
            "ReflexTheory/ReflexBase.thy", "ReflexTheory/ReflexLemmas.thy",
            "ReflexTheory/ReflexPatterns.thy", "ReflexTheory/ReflexTemporal.thy");

    /** How condition files are named. */
    public enum Naming {
        /**
         * By kind and the order they were generated in - {@code Prog_VC7}. Short, but an edit
         * that adds or removes a condition renumbers every one after it.
         */
        NUMBERED,
        /**
         * By kind and a hash of the key - {@code Prog_VC_9f3c1a2b7d4e}. A condition keeps its
         * file for as long as it keeps its key.
         */
        STABLE
    }

    /**
     * One condition written, and what became of its proofs: {@code proof} for the condition
     * as a whole, the one most in need of attention, and {@code parts} part by part.
     */
    public record Written(String name, String key, String fingerprint,
                          VerificationCondition.Kind kind, ProofKeeper.Status proof,
                          List<ProofKeeper.PartDecision> parts) {
        public Written(String name, String key, String fingerprint, VerificationCondition.Kind kind,
                       ProofKeeper.Status proof) {
            this(name, key, fingerprint, kind, proof, List.of());
        }
    }

    /** Told of every condition as it is written, with its explained form. */
    public interface Listener {
        /**
         * @param explained the condition one statement per line, each with the program
         *                  construct it came from - what {@code --explain} compares
         */
        void written(Written written, String explained);
    }

    private final Path destination;
    private final String programName;
    private final IsabelleRenderer renderer = new IsabelleRenderer();
    private final Definitions definitions = new Definitions(RESOURCE_THEORIES);
    private final ProofKeeper proofs;
    /** Lemmas already written, by their canonical text, so a repeated obligation is not written twice. */
    private final Map<String, String> seen = new HashMap<>();
    /** How many conditions have been written under each key, to tell apart two that share one. */
    private final Map<String, Integer> keys = new HashMap<>();
    private final List<Written> log = new ArrayList<>();
    /** Each condition's file as written with every proof at sorry, by name: what a proof is checked against. */
    private final Map<String, String> expected = new LinkedHashMap<>();
    private Naming naming = Naming.NUMBERED;
    private Listener listener;
    /** The conjuncts of {@code inv}, by name, in order, which a cycle's hypotheses and parts follow. */
    private List<String> invariantParts = List.of("constants");
    /** Proofs to give conditions whose files hold none, by the short name a proofs file uses. */
    private Map<String, String> imported = Map.of();
    private int written;
    /**
     * Extra-invariant obligations are numbered on their own, so asking for them leaves the
     * name of every other condition as it was - and a proof recorded against it valid.
     */
    private int extraWritten;

    public VcWriter(Path destination, String programName) {
        this(destination, programName,
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
    }

    /** @param archiveStamp the folder under {@code archive/} this run keeps its copies in */
    public VcWriter(Path destination, String programName, String archiveStamp) {
        if (!Files.isDirectory(destination)) {
            throw new IllegalArgumentException("Not a directory: " + destination);
        }
        this.destination = destination;
        this.programName = programName;
        this.proofs = new ProofKeeper(destination, programName + "_", archiveStamp);
    }

    public void setNaming(Naming naming) {
        this.naming = naming;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /**
     * Proofs from a proofs file, by condition - {@code VC7}, {@code LOOPSTEP16} - each written
     * into the file of the condition of that name unless the file already holds a proof.
     */
    public void setImportedProofs(Map<String, String> proofs) {
        this.imported = Map.copyOf(proofs);
    }

    /** Every condition written, extra-invariant obligations included. */
    public int getWritten() {
        return written + extraWritten;
    }

    /** The extra-invariant obligations among them. */
    public int getExtraWritten() {
        return extraWritten;
    }

    /** Every condition written, in order, with its key, fingerprint and proof. */
    public List<Written> getLog() {
        return log;
    }

    /**
     * Each condition's file as this run wrote it but with every proof at {@code sorry}, by
     * name: the statements a proof in the file is checked against.
     */
    public Map<String, String> getExpected() {
        return expected;
    }

    /** Records what became of one part's proof after it was written - replayed, say. */
    public void setPartStatus(String name, String part, ProofKeeper.Status status) {
        for (int i = 0; i < log.size(); i++) {
            Written w = log.get(i);
            if (!w.name().equals(name)) {
                continue;
            }
            List<ProofKeeper.PartDecision> parts = new ArrayList<>();
            for (ProofKeeper.PartDecision p : w.parts()) {
                parts.add(p.part().equals(part)
                        ? new ProofKeeper.PartDecision(p.part(), p.proof(), status, p.quoted(), p.source()) : p);
            }
            ProofKeeper.Status summary = ProofKeeper.summaryOf(parts);
            log.set(i, new Written(w.name(), w.key(), w.fingerprint(), w.kind(), summary, List.copyOf(parts)));
        }
    }

    /**
     * The definitions that have an unfolding fact, {@code req_0_def}: those written as
     * {@code definition}, not the functions, whose equations are simplification rules, nor
     * the loop invariants left uninterpreted.
     */
    public Set<String> unfoldableDefinitions() {
        Set<String> names = new java.util.TreeSet<>();
        for (String name : definitions.names()) {
            String body = definitions.bodyOf(name);
            if (body != null && body.startsWith("definition " + name + " ") && !name.endsWith("_defs")) {
                names.add(name);
            }
        }
        return names;
    }

    public ProofKeeper getProofs() {
        return proofs;
    }

    /** What the conditions' constants mean, for fingerprinting. */
    public Definitions getDefinitions() {
        return definitions;
    }

    /**
     * An invariant written on the program, a process or a state: the name it is defined
     * under in the requirements theory, and its formula over {@code s}.
     */
    public record Requirement(String name, String formula) {
    }

    /** Copies ReflexBase and writes the program and requirements theories. */
    public void writeSupportingTheories(IrProgram program) {
        writeSupportingTheories(program, List.of(), List.of(), List.of(), null);
    }

    /**
     * @param extraDefinitions definitions contributed by the extra-invariant stage,
     *                         written into the requirements theory after the invariant
     * @param requirements     invariants written on the program, its processes or their
     *                         states, each defined on its own and conjoined into the invariant
     * @param loopInvariants   one per loop, each rendered into {@value #LOOP_THEORY}
     * @param extra            the derived invariants, or null when there are none: the high
     *                         ones join the global invariant, the rest make up their own
     */
    public void writeSupportingTheories(IrProgram program, List<String> extraDefinitions,
                                        List<Requirement> requirements,
                                        List<RenderedLoopInvariant> loopInvariants,
                                        ExtraTheory extra) {
        // ReflexBase defines the state and its values, ReflexLemmas the facts about them,
        // ReflexPatterns the reusable proof patterns built on those. ReflexTemporal holds the
        // temporal operators as predicates, which annotations translated with -t explicit
        // are written in.
        for (String resource : RESOURCE_THEORIES) {
            copyResource(resource, resource.substring(resource.lastIndexOf('/') + 1));
        }
        write(baseTheoryName() + ".thy", renderer.renderTheory(
                baseTheoryName(), List.of("ReflexTemporal"), programTheoryBody(program)));
        // Both build on the program's theory: an invariant may ask how long a process has
        // been in its state, and ltime is defined there, against the program's clock.
        write(LOOP_THEORY + ".thy", renderer.renderTheory(
                LOOP_THEORY, List.of(baseTheoryName()), loopInvariantBody(loopInvariants)));

        List<String> conjuncts = new ArrayList<>();
        List<String> parts = new ArrayList<>(List.of("constants"));
        requirements.forEach(requirement -> {
            conjuncts.add("(" + requirement.name() + " s)");
            parts.add(requirement.name());
        });
        String requirementsImport = baseTheoryName();
        if (extra != null) {
            write(EXTRA_THEORY + ".thy", renderer.renderTheory(
                    EXTRA_THEORY, List.of(baseTheoryName()), extraInvariantBody(extra)));
            extra.inInvariant().forEach(invariant -> {
                conjuncts.add("(" + invariant.name() + " s)");
                parts.add(invariant.name());
            });
            requirementsImport = EXTRA_THEORY;
        }
        invariantParts = List.copyOf(parts);
        String extraText = String.join("\n", extraDefinitions);
        if (!extraText.isEmpty()) {
            // Not taken apart: whatever they define, every condition is taken to rest on it.
            definitions.defineEverywhere(extraText);
        }
        write("Requirements.thy", renderer.renderTheory(
                "Requirements", List.of(requirementsImport),
                requirementsBody(requirements, conjuncts) + extraText));

        // What a proof can see the inside of without naming it: ltime's equations, which
        // are simplification rules, and the theories copied unchanged.
        Set<String> requirementNames = new java.util.TreeSet<>();
        requirements.forEach(requirement -> requirementNames.add(requirement.name()));
        requirementNames.add("inv");
        proofs.setDefinitions(definitions.names(), Map.of("inv_defs", requirementNames),
                Set.of("ltime", "ltime_mult", Definitions.FIXED, Definitions.EVERYWHERE));
    }

    /**
     * The derived invariants, for {@value #EXTRA_THEORY}.
     *
     * @param container   where they are held, for their tags
     * @param inInvariant the high ones, conjoined into {@code inv}
     * @param selected    the mid and low ones asked for, conjoined into {@code combined}
     */
    public record ExtraTheory(ExtraInvariants container, List<ExtraInvariant> inInvariant,
                              List<ExtraInvariant> selected, String combined) {
    }

    /**
     * One definition per derived invariant, with a comment saying what it claims and how
     * it is tagged, then {@code combined}, the conjunction of the selected ones. Each speaks
     * about the state it is given, and holds at every cycle boundary.
     */
    private String extraInvariantBody(ExtraTheory extra) {
        TermRenderer terms = new TermRenderer();
        StringBuilder body = new StringBuilder();
        List<ExtraInvariant> all = new ArrayList<>(extra.inInvariant());
        all.addAll(extra.selected());
        for (ExtraInvariant invariant : all) {
            String definition = "definition " + invariant.name()
                    + " :: \"state \\<Rightarrow> bool\" where\n"
                    + "\"" + invariant.name() + " s =\n"
                    + terms.render(invariant.formula()) + "\"\n";
            definitions.define(invariant.name(), definition);
            body.append("(* ").append(invariant.description()).append("\n   ")
                    .append(extra.container().tagsOf(invariant)).append(" *)\n")
                    .append(definition).append('\n');
        }
        List<String> conjuncts = new ArrayList<>();
        extra.selected().forEach(invariant -> conjuncts.add("(" + invariant.name() + " s)"));
        String combined = "definition " + extra.combined()
                + " :: \"state \\<Rightarrow> bool\" where\n"
                + "\"" + extra.combined() + " s =\n("
                + (conjuncts.isEmpty() ? "True" : String.join("\n\\<and> ", conjuncts))
                + ")\"\n";
        definitions.define(extra.combined(), combined);
        body.append("(* The mid and low priority invariants asked for, which every cycle proves\n")
                .append("   in a condition of its own. The high ones are part of inv. *)\n")
                .append(combined);
        return body.toString();
    }

    /**
     * A loop invariant ready to be written: its name, the loop it belongs to, and the
     * formula defining it - null when no {@code [invariant: ...]} was written for the loop.
     */
    public record RenderedLoopInvariant(String name, int line, String formula) {
    }

    /**
     * Writes one condition. The name says what the condition is for, so a failing proof
     * points at the right thing: VC for a cycle, ASSUME and ASSERT for the annotations that
     * have to be discharged, LOOP for the two halves of a loop invariant, EXIT and LOOPEXIT
     * for what a {@code within} owes where its scale ends.
     *
     * <p>A condition that has already been written is skipped. An obligation depends only
     * on the path up to where it is stated, so every path that continues past it would
     * otherwise repeat it word for word.
     *
     * @return the name the condition was written under, or null when it was a repeat
     */
    public String write(VerificationCondition condition) {
        IsabelleRenderer.Structured structured = renderer.renderStructured(condition, invariantParts);
        StringBuilder statement = new StringBuilder(structured.context());
        structured.parts().forEach(part -> statement.append('\n').append(VcFile.statement(part)));
        if (structured.combination() != null) {
            statement.append('\n').append(structured.combination());
        }
        String canonicalStatement = Canonical.of(statement.toString());
        String repeat = Canonical.withCanonicalBoundNames(
                (structured.note() == null ? "" : structured.note() + "\n") + statement);
        if (seen.containsKey(repeat)) {
            return null;
        }
        String key = uniqueKey(condition);
        String fingerprint = fingerprint(canonicalStatement);
        boolean extra = condition.getKind() == VerificationCondition.Kind.EXTRA_INVARIANT;
        String name = naming == Naming.STABLE
                ? programName + "_" + prefixOf(condition.getKind()) + "_" + Hashing.prefix(key, 12)
                : programName + "_" + prefixOf(condition.getKind()) + (extra ? extraWritten : written);
        seen.put(repeat, name);

        Map<String, String> defs = definitionHashes(canonicalStatement);
        ProofKeeper.Decision decision = proofs.decide(new ProofKeeper.Request(key, fingerprint, structured, defs,
                Canonical.of(renderer.renderLemma(condition))));
        String shortName = name.substring(programName.length() + 1);
        if (imported.containsKey(shortName)) {
            // A proofs file names a condition, not a part: its proof is tried for each part.
            for (ProofKeeper.PartDecision part : decision.parts()) {
                if (part.status() == ProofKeeper.Status.NEW || part.status() == ProofKeeper.Status.STALE) {
                    decision = ProofKeeper.with(decision, part.part(), "  " + imported.get(shortName),
                            ProofKeeper.Status.IMPORTED);
                }
            }
        }
        String body = VcFile.body(key, fingerprint, defs, structured, decision.proofs());
        List<String> imports = List.of(baseTheoryName(), LOOP_THEORY, "Requirements");
        proofs.write(destination.resolve(name + ".thy"), renderer.renderTheory(name, imports, body), decision);
        expected.put(name, renderer.renderTheory(name, imports,
                VcFile.body(key, fingerprint, defs, structured, Map.of())));
        Written entry = new Written(name, key, fingerprint, condition.getKind(), decision.summary(),
                decision.parts());
        log.add(entry);
        if (listener != null) {
            listener.written(entry, explained(condition));
        }
        if (extra) {
            extraWritten++;
        } else {
            written++;
        }
        return name;
    }

    /**
     * A condition as {@code --explain} compares it: one statement per line, its state names
     * written without its state names and labels, and after it the construct it came from.
     * Inserting a statement then shows as one line added rather than every line after it
     * changed.
     */
    private String explained(VerificationCondition condition) {
        StringBuilder text = new StringBuilder();
        text.append("shows ").append(condition.getConclusion() == null
                ? "inv" : new TermRenderer().render(condition.getConclusion())
                .replaceAll("\\bst\\d+\\b", "st_")).append('\n');
        for (int i = 0; i < condition.getStatements().size(); i++) {
            String statement = renderer.renderStatement(condition.getStatements().get(i))
                    .replaceAll("\\bst\\d+\\b", "st_")
                    .replaceAll("_(condition|timeout)_\\d+", "_$1")
                    .replace("\n", " ");
            String origin = condition.getOrigins().get(i);
            text.append(Canonical.withCanonicalBoundNames(statement));
            if (origin != null) {
                text.append("    <- ").append(origin);
            }
            text.append('\n');
        }
        return text.toString();
    }

    /**
     * Removes the condition files of an earlier run that this one did not write, archiving
     * the ones that hold a proof. Called once every condition has been written.
     */
    public void finish() {
        proofs.finish();
    }

    /**
     * The hash of every definition a condition's text reaches, and of the theories copied
     * unchanged: what its file records, so that a later run can tell whether the
     * definitions a proof in it names have changed.
     */
    public Map<String, String> definitionHashes(String canonicalStatement) {
        Map<String, String> defs = new LinkedHashMap<>();
        defs.put(Definitions.FIXED, definitions.fixedHash());
        defs.put(Definitions.EVERYWHERE, definitions.everywhereHash());
        for (String name : definitions.reached(canonicalStatement)) {
            defs.put(name, definitions.hashOf(name));
        }
        return defs;
    }

    /**
     * The fingerprint of a lemma: its canonical text and the definitions it reaches. Two
     * lemmas with the same fingerprint state the same thing about the same constants.
     */
    public String fingerprint(String canonicalLemma) {
        return Hashing.sha256(Definitions.SCHEME + "\n" + canonicalLemma + "\n"
                + definitions.closureOf(canonicalLemma));
    }

    /**
     * The condition's key. A condition built without one - by a caller other than the path
     * enumerator - is keyed by its text. Two conditions sharing a key, which the enumerator
     * should never produce, are told apart by the order they came in.
     */
    private String uniqueKey(VerificationCondition condition) {
        String key = condition.getKey() != null
                ? condition.getKey()
                : prefixOf(condition.getKind()) + "|text:" + Hashing.prefix(
                        Canonical.of(renderer.renderLemma(condition)), 16);
        int before = keys.merge(key, 1, Integer::sum) - 1;
        return before == 0 ? key : key + "#" + before;
    }

    private static String prefixOf(VerificationCondition.Kind kind) {
        switch (kind) {
            case ASSUME:
                return "ASSUME";
            case ASSERT:
                return "ASSERT";
            case LOOP_ENTRY:
                return "LOOPENTRY";
            case LOOP_PRESERVED:
                return "LOOPSTEP";
            case LOOP_VARIANT_BOUND:
                return "LOOPBOUND";
            case LOOP_VARIANT_DECREASE:
                return "LOOPDECREASE";
            case LOOP_EXIT:
                return "LOOPEXIT";
            case SCALE_EXIT:
                return "EXIT";
            case EXTRA_INVARIANT:
                return "EXTRA";
            default:
                return "VC";
        }
    }

    private String baseTheoryName() {
        return programName + "Theory";
    }

    /**
     * The program's clock, and the timing function built on it. ltime counts how long a
     * process has been in its current state, which is what a timeout is compared against.
     */
    private String programTheoryBody(IrProgram program) {
        String clock = Long.toString(clockTicks(program.getClock()));
        String ltime = "fun ltime:: \"state \\<Rightarrow> process \\<Rightarrow> nat\" where\n"
                + "\"ltime emptyState _ = 0\"\n"
                + "| \"ltime (toEnv s) p = (ltime s p) + " + clock + "\"\n"
                // ReflexBase has a single setVar constructor, where the previous model
                // had one per scalar type.
                + "| \"ltime (setVar s _ _) p = ltime s p\"\n"
                + "| \"ltime (toLoop s _) p = ltime s p\"\n"
                + "| \"ltime (setPstate s p1 _) p = (if p=p1 then 0 else ltime s p)\"\n"
                + "| \"ltime (reset s p1) p = (if p=p1 then 0 else ltime s p)\"\n"
                + "\n"
                + "lemma ltime_mult:\n"
                + "\"ltime s p mod " + clock + " = 0\"\n"
                + "  by (induction s) (auto)\n";
        definitions.define("ltime", ltime);
        definitions.define("ltime_mult", ltime);
        return ltime + "\n" + constantsDefinition(program);
    }

    /**
     * {@code constants s}: every constant the program declares has its declared value in
     * {@code s}.
     *
     * <p>A constant is a variable that is written once, at the start, and never again, so
     * this holds at every reachable state - but a condition that starts from an arbitrary
     * state has to be told. The global invariant carries it, and so does every condition
     * about a loop body.
     */
    private String constantsDefinition(IrProgram program) {
        List<String> facts = new ArrayList<>();
        List<IrDecl.Constant> constants = new ArrayList<>(program.getConstants());
        program.getNodes().forEach(node -> constants.addAll(node.getConstants()));
        for (IrDecl.Constant constant : constants) {
            facts.add("((getVarVal s " + IsabelleRenderer.quote(constant.getName()) + " []) = "
                    + renderer.renderValue(constant.getValue(), constant.getType(), "s") + ")");
        }
        String body = facts.isEmpty() ? "True" : "(" + String.join("\n\\<and> ", facts) + ")";
        String definition = "definition constants :: \"state \\<Rightarrow> bool\" where\n"
                + "\"constants s =\n" + body + "\"\n";
        definitions.define("constants", definition);
        return definition;
    }

    /**
     * Declares an invariant for each loop that was written without one.
     *
     * <p>Two states, not one: the first is where the loop was entered, which is what tells
     * one run of the loop from the next time the same loop runs, and how far back the
     * operators reading history may look.
     *
     * <p>Left uninterpreted on purpose. The loop's conditions say what such an invariant
     * would have to satisfy - it holds on entry, an iteration keeps it, and it is all the
     * path past the loop may assume - and giving it a definition here is what makes them
     * provable. Defining it as True would make the first two trivial and say nothing about
     * the state the loop leaves behind, which is a weaker claim than it looks.
     */
    private String loopInvariantBody(List<RenderedLoopInvariant> loopInvariants) {
        if (loopInvariants.isEmpty()) {
            return "(* The program has no loops. *)\n";
        }
        StringBuilder body = new StringBuilder();
        for (RenderedLoopInvariant invariant : loopInvariants) {
            body.append("(* the loop at line ").append(invariant.line()).append(" *)\n");
            String definition;
            if (invariant.formula() == null) {
                body.append("(* No [invariant: ...] was written for it, so this stands\n")
                        .append("   uninterpreted. Give it a definition saying what the loop\n")
                        .append("   preserves; until then the loop's conditions cannot be proved. *)\n");
                definition = "consts " + invariant.name()
                        + " :: \"state \\<Rightarrow> state \\<Rightarrow> bool\"\n";
            } else {
                definition = "definition " + invariant.name()
                        + " :: \"state \\<Rightarrow> state \\<Rightarrow> bool\" where\n"
                        + "\"" + invariant.name() + " t0 s =\n"
                        + invariant.formula() + "\"\n";
            }
            definitions.define(invariant.name(), definition);
            body.append(definition).append('\n');
        }
        return body.toString();
    }

    /**
     * The invariant the conditions are stated against, and the requirements it is made of.
     * Each invariant written on the program, a process or a state has a name of its own,
     * and {@code inv} is their conjunction: every condition then carries them without
     * restating them, and a change to one requirement changes only what that name stands
     * for.
     *
     * <p>The names are definitions, not abbreviations: a proof that never unfolds
     * {@code req_3_def} treats the requirement as an uninterpreted predicate and is not
     * touched when it changes. {@code inv_defs} unfolds {@code inv} and every requirement at
     * once, which is what {@code inv_def} did when the requirements were written into it.
     */
    private String requirementsBody(List<Requirement> requirements, List<String> invariants) {
        StringBuilder body = new StringBuilder();
        List<String> unfold = new ArrayList<>(List.of("inv_def"));
        for (Requirement requirement : requirements) {
            String definition = "definition " + requirement.name()
                    + " :: \"state \\<Rightarrow> bool\" where\n"
                    + "\"" + requirement.name() + " s =\n" + requirement.formula() + "\"\n";
            definitions.define(requirement.name(), definition);
            body.append(definition).append('\n');
            unfold.add(requirement.name() + "_def");
        }
        List<String> conjuncts = new ArrayList<>();
        conjuncts.add("(constants s)");
        conjuncts.addAll(invariants);
        // Parenthesised: = binds tighter than \<and>, so without them a conjunction would
        // read as (inv s = A) \<and> B and not be a definition at all.
        String inv = "definition inv where\n\"inv s =\n(" + String.join("\n\\<and> ", conjuncts) + ")\n\"\n";
        definitions.define("inv", inv);
        body.append(inv).append('\n').append("lemmas inv_defs = ").append(String.join(" ", unfold)).append('\n');
        return body.toString();
    }

    private static long clockTicks(TimeRef clock) {
        return clock.getKind() == TimeRef.Kind.TIME_LITERAL
                ? IsabelleRenderer.parseTimeMillis(clock.getText())
                : IsabelleRenderer.parseInteger(clock.getText());
    }

    private void write(String fileName, String content) {
        ProofKeeper.writeIfChanged(destination.resolve(fileName), content);
    }

    private void copyResource(String resource, String fileName) {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing resource: " + resource);
            }
            ProofKeeper.writeIfChanged(destination.resolve(fileName),
                    new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot copy " + resource, e);
        }
    }
}
