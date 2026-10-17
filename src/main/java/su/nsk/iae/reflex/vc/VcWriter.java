package su.nsk.iae.reflex.vc;

import su.nsk.iae.reflex.inv.ExtraInvariant;
import su.nsk.iae.reflex.inv.ExtraInvariants;
import su.nsk.iae.reflex.ir.IrDecl;
import su.nsk.iae.reflex.ir.IrProgram;
import su.nsk.iae.reflex.ir.TimeRef;
import su.nsk.iae.reflex.term.TermRenderer;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes generated verification conditions and their supporting theories to a directory.
 *
 * <p>One file per condition, plus the program's own theory (which fixes the clock and the
 * timing lemmas that depend on it), a Requirements theory holding the invariant to be
 * proved, and a copy of ReflexBase.
 */
public final class VcWriter {

    /** The theory holding one invariant per loop, which every condition imports. */
    public static final String LOOP_THEORY = "LoopInvariants";

    /**
     * The theory defining the derived invariants. {@code Requirements} imports it, so every
     * condition sees it through there.
     */
    public static final String EXTRA_THEORY = "ExtraInvariants";

    /** The names the annotation translator gives to the states it binds. */
    private static final Pattern BOUND_STATE = Pattern.compile("\\bsa\\d+\\b");

    private final Path destination;
    private final String programName;
    private final IsabelleRenderer renderer = new IsabelleRenderer();
    /** Lemmas already written, so a repeated obligation is not written twice. */
    private final Set<String> seen = new HashSet<>();
    private int written;
    /**
     * Extra-invariant obligations are numbered on their own, so asking for them leaves the
     * name of every other condition as it was - and a proof recorded against it valid.
     */
    private int extraWritten;

    public VcWriter(Path destination, String programName) {
        if (!Files.isDirectory(destination)) {
            throw new IllegalArgumentException("Not a directory: " + destination);
        }
        this.destination = destination;
        this.programName = programName;
    }

    /** Every condition written, extra-invariant obligations included. */
    public int getWritten() {
        return written + extraWritten;
    }

    /** The extra-invariant obligations among them. */
    public int getExtraWritten() {
        return extraWritten;
    }

    /** Copies ReflexBase and writes the program and requirements theories. */
    public void writeSupportingTheories(IrProgram program) {
        writeSupportingTheories(program, List.of(), List.of(), List.of());
    }

    public void writeSupportingTheories(IrProgram program, List<String> extraDefinitions) {
        writeSupportingTheories(program, extraDefinitions, List.of(), List.of());
    }

    public void writeSupportingTheories(IrProgram program, List<String> extraDefinitions,
                                        List<String> globalInvariants) {
        writeSupportingTheories(program, extraDefinitions, globalInvariants, List.of());
    }

    /**
     * @param extraDefinitions definitions contributed by the extra-invariant stage,
     *                         written into the requirements theory after the invariant
     * @param globalInvariants invariants written on the program, its processes or their
     *                         states, conjoined into the invariant itself
     * @param loopInvariants   one per loop, each rendered into {@value #LOOP_THEORY}
     */
    public void writeSupportingTheories(IrProgram program, List<String> extraDefinitions,
                                        List<String> globalInvariants,
                                        List<RenderedLoopInvariant> loopInvariants) {
        writeSupportingTheories(program, extraDefinitions, globalInvariants, loopInvariants, null);
    }

    /**
     * @param extraDefinitions definitions contributed by the extra-invariant stage,
     *                         written into the requirements theory after the invariant
     * @param globalInvariants invariants written on the program, its processes or their
     *                         states, conjoined into the invariant itself
     * @param loopInvariants   one per loop, each rendered into {@value #LOOP_THEORY}
     * @param extra            the derived invariants, or null when there are none: the high
     *                         ones join the global invariant, the rest make up their own
     */
    public void writeSupportingTheories(IrProgram program, List<String> extraDefinitions,
                                        List<String> globalInvariants,
                                        List<RenderedLoopInvariant> loopInvariants,
                                        ExtraTheory extra) {
        // ReflexBase defines the state and its values, ReflexLemmas the facts about them,
        // ReflexPatterns the reusable proof patterns built on those.
        copyResource("ReflexTheory/ReflexBase.thy", "ReflexBase.thy");
        copyResource("ReflexTheory/ReflexLemmas.thy", "ReflexLemmas.thy");
        copyResource("ReflexTheory/ReflexPatterns.thy", "ReflexPatterns.thy");
        // The temporal operators as predicates, which annotations translated with
        // -t explicit are written in.
        copyResource("ReflexTheory/ReflexTemporal.thy", "ReflexTemporal.thy");
        write(baseTheoryName() + ".thy", renderer.renderTheory(
                baseTheoryName(), List.of("ReflexTemporal"), programTheoryBody(program)));
        // Both build on the program's theory: an invariant may ask how long a process has
        // been in its state, and ltime is defined there, against the program's clock.
        write(LOOP_THEORY + ".thy", renderer.renderTheory(
                LOOP_THEORY, List.of(baseTheoryName()), loopInvariantBody(loopInvariants)));

        List<String> conjuncts = new ArrayList<>(globalInvariants);
        String requirementsImport = baseTheoryName();
        if (extra != null) {
            write(EXTRA_THEORY + ".thy", renderer.renderTheory(
                    EXTRA_THEORY, List.of(baseTheoryName()), extraInvariantBody(extra)));
            extra.inInvariant().forEach(invariant -> conjuncts.add("(" + invariant.name() + " s)"));
            requirementsImport = EXTRA_THEORY;
        }
        write("Requirements.thy", renderer.renderTheory(
                "Requirements", List.of(requirementsImport),
                requirementsBody(conjuncts) + String.join("\n", extraDefinitions)));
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
            body.append("(* ").append(invariant.description()).append("\n   ")
                    .append(extra.container().tagsOf(invariant)).append(" *)\n")
                    .append("definition ").append(invariant.name())
                    .append(" :: \"state \\<Rightarrow> bool\" where\n")
                    .append("\"").append(invariant.name()).append(" s =\n")
                    .append(terms.render(invariant.formula())).append("\"\n\n");
        }
        List<String> conjuncts = new ArrayList<>();
        extra.selected().forEach(invariant -> conjuncts.add("(" + invariant.name() + " s)"));
        body.append("(* The mid and low priority invariants asked for, which every cycle proves\n")
                .append("   in a condition of its own. The high ones are part of inv. *)\n")
                .append("definition ").append(extra.combined())
                .append(" :: \"state \\<Rightarrow> bool\" where\n")
                .append("\"").append(extra.combined()).append(" s =\n(")
                .append(conjuncts.isEmpty() ? "True" : String.join("\n\\<and> ", conjuncts))
                .append(")\"\n");
        return body.toString();
    }

    /**
     * A loop invariant ready to be written: its name, the loop it belongs to, and the
     * formula defining it - null when no {@code [invariant: ...]} was written for the loop.
     */
    public record RenderedLoopInvariant(String name, int line, String formula) {
    }

    /**
     * Writes one condition, numbered in the order they were generated. The name says what
     * the condition is for, so a failing proof points at the right thing: VC for a cycle,
     * ASSUME and ASSERT for the annotations that have to be discharged, LOOP for the two
     * halves of a loop invariant, EXIT and LOOPEXIT for what a {@code within} owes where its
     * scale ends.
     *
     * <p>A condition that has already been written is skipped. An obligation depends only
     * on the path up to where it is stated, so every path that continues past it would
     * otherwise repeat it word for word.
     *
     * @return the name the condition was written under, or null when it was a repeat
     */
    public String write(VerificationCondition condition) {
        String lemma = renderer.renderLemma(condition);
        if (!seen.add(withCanonicalBoundNames(lemma))) {
            return null;
        }
        boolean extra = condition.getKind() == VerificationCondition.Kind.EXTRA_INVARIANT;
        String name = programName + "_" + prefixOf(condition.getKind()) + (extra ? extraWritten : written);
        write(name + ".thy", renderer.renderTheory(
                name, List.of(baseTheoryName(), LOOP_THEORY, "Requirements"), lemma));
        if (extra) {
            extraWritten++;
        } else {
            written++;
        }
        return name;
    }

    /**
     * The lemma with its bound state names renumbered from one, used as the key deciding
     * whether it has been written before.
     *
     * <p>Bound names are drawn from a counter that runs across the whole program, so two
     * statements of the same obligation differ in nothing but those names. Renaming them
     * makes such a pair compare equal; the file itself keeps the names it was given.
     */
    private static String withCanonicalBoundNames(String lemma) {
        Map<String, String> renamed = new LinkedHashMap<>();
        Matcher matcher = BOUND_STATE.matcher(lemma);
        StringBuilder canonical = new StringBuilder();
        while (matcher.find()) {
            String name = renamed.computeIfAbsent(matcher.group(), n -> "sa" + (renamed.size() + 1));
            matcher.appendReplacement(canonical, name);
        }
        matcher.appendTail(canonical);
        return canonical.toString();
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
        return "fun ltime:: \"state \\<Rightarrow> process \\<Rightarrow> nat\" where\n"
                + "\"ltime emptyState _ = 0\"\n"
                + "| \"ltime (toEnv s) p = (ltime s p) + " + clock + "\"\n"
                // ReflexBase has a single setVar constructor, where the previous model
                // had one per scalar type.
                + "| \"ltime (setVar s _ _) p = ltime s p\"\n"
                + "| \"ltime (setPstate s p1 _) p = (if p=p1 then 0 else ltime s p)\"\n"
                + "| \"ltime (reset s p1) p = (if p=p1 then 0 else ltime s p)\"\n"
                + "\n"
                + "lemma ltime_mult:\n"
                + "\"ltime s p mod " + clock + " = 0\"\n"
                + "  by (induction s) (auto)\n"
                + "\n"
                + constantsDefinition(program);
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
        return "definition constants :: \"state \\<Rightarrow> bool\" where\n"
                + "\"constants s =\n" + body + "\"\n";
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
            if (invariant.formula() == null) {
                body.append("(* No [invariant: ...] was written for it, so this stands\n")
                        .append("   uninterpreted. Give it a definition saying what the loop\n")
                        .append("   preserves; until then the loop's conditions cannot be proved. *)\n")
                        .append("consts ").append(invariant.name())
                        .append(" :: \"state \\<Rightarrow> state \\<Rightarrow> bool\"\n\n");
            } else {
                body.append("definition ").append(invariant.name())
                        .append(" :: \"state \\<Rightarrow> state \\<Rightarrow> bool\" where\n")
                        .append("\"").append(invariant.name()).append(" t0 s =\n")
                        .append(invariant.formula()).append("\"\n\n");
            }
        }
        return body.toString();
    }

    /**
     * The invariant the conditions are stated against. Invariants written on the program,
     * a process or a state are conjoined into it, which is what makes them global: every
     * condition then carries them without restating them.
     */
    private String requirementsBody(List<String> invariants) {
        List<String> conjuncts = new ArrayList<>();
        conjuncts.add("(constants s)");
        conjuncts.addAll(invariants);
        // Parenthesised: = binds tighter than \<and>, so without them a conjunction would
        // read as (inv s = A) \<and> B and not be a definition at all.
        return "definition inv where\n\"inv s =\n(" + String.join("\n\\<and> ", conjuncts) + ")\n\"\n";
    }

    private static long clockTicks(TimeRef clock) {
        return clock.getKind() == TimeRef.Kind.TIME_LITERAL
                ? IsabelleRenderer.parseTimeMillis(clock.getText())
                : IsabelleRenderer.parseInteger(clock.getText());
    }

    private void write(String fileName, String content) {
        try {
            Files.writeString(destination.resolve(fileName), content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + fileName, e);
        }
    }

    private void copyResource(String resource, String fileName) {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing resource: " + resource);
            }
            Files.copy(input, destination.resolve(fileName), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot copy " + resource, e);
        }
    }
}
