package su.nsk.iae.reflex.incremental;

import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The mutation operators of the incremental specification (incremental-vcgen-spec.md,
 * section 7), each an edit of one test program's text.
 *
 * <p>The specification writes them against GasSeparator.rcs; that program predates the
 * current syntax, so each is applied here to a case-study program that has the construct
 * it edits. Every edit is checked to apply exactly once, so a fixture that drifts fails
 * loudly instead of silently testing nothing.
 */
final class Mutations {

    static final Path CASES = Path.of("src/test/resources/programs-case");
    static final Path PROGRAMS = Path.of("src/test/resources/programs-new");

    /** One edit: what it is, the program it applies to, and how. */
    record Mutation(String id, String description, Path program, UnaryOperator<String> edit) {
        @Override
        public String toString() {
            return id + " " + description;
        }
    }

    private Mutations() {
    }

    /** {@code text} with {@code from} replaced by {@code to}, which must occur exactly once. */
    static String once(String text, String from, String to) {
        int at = text.indexOf(from);
        if (at < 0 || text.indexOf(from, at + 1) >= 0) {
            throw new IllegalStateException("expected exactly one occurrence of: " + from);
        }
        return text.substring(0, at) + to + text.substring(at + from.length());
    }

    static final Path BOTTLE = CASES.resolve("bottleFilling.rcs");
    static final Path LIGHTS = CASES.resolve("trafficLights.rcs");
    static final Path SWITCH = PROGRAMS.resolve("switchTest2.rcs");

    static List<Mutation> all() {
        return List.of(
                new Mutation("M1", "change a time constant", LIGHTS,
                        t -> once(t, "const time red_to_green = 0t5s;", "const time red_to_green = 0t6s;")),
                new Mutation("M2", "TURNED_ON to TURNED_OFF in an assignment in heatUp", BOTTLE,
                        t -> once(t, "state heatUp {\n\t\t\toSteam = TURNED_ON;",
                                "state heatUp {\n\t\t\toSteam = TURNED_OFF;")),
                // The specification's M3 removes a stop, so that a process runs where the
                // static analysis ruled it out. Removing a stop here changes nothing the analysis
                // can see - each process stopping itself - so this changes process control the
                // other way: a process started where it was not, which makes some combinations
                // of states possible that were not, and others impossible.
                new Mutation("M3", "MainLoop.begin also starts ForceSterilization", BOTTLE,
                        t -> once(t, "\t\t\tstart NextBottle;\n",
                                "\t\t\tstart NextBottle;\n\t\t\tstart ForceSterilization;\n")),
                new Mutation("M4", "add a state pause to NextBottle, entered by set next state", BOTTLE,
                        t -> once(t, "\t\t//[invariant: !oFillBottle]\n\t\tstate waitBottlePosition {",
                                "\t\tstate pause {\n\t\t\tset next state;\n\t\t}\n\n"
                                        + "\t\t//[invariant: !oFillBottle]\n\t\tstate waitBottlePosition {")),
                new Mutation("M5", "add an assignment to heatUp", BOTTLE,
                        t -> once(t, "state heatUp {\n", "state heatUp {\n\t\t\toFillTank = TURNED_OFF;\n")),
                new Mutation("M6", "add a requirement", BOTTLE,
                        t -> once(t, "//[invariant: !(oFillBottle && oConveyor)]\n",
                                "//[invariant: !(oFillBottle && oConveyor)]\n//[invariant: !(oFillTank && oFillBottle)]\n")),
                new Mutation("M7", "strengthen a requirement", BOTTLE,
                        t -> once(t, "//[invariant: !(oFillBottle && oConveyor)]",
                                "//[invariant: !(oFillBottle && oConveyor) && !(oFillTank && oFillBottle)]")),
                new Mutation("M8", "rename a variable", LIGHTS,
                        t -> t.replaceAll("\\bbpressed\\b", "buttonLatch")),
                new Mutation("M9", "reorder two processes", BOTTLE, Mutations::swapProcesses),
                new Mutation("M10", "swap the operands of ||", LIGHTS,
                        t -> once(t, "if (bpressed || button)", "if (button || bpressed)")),
                new Mutation("M11", "add an else branch", BOTTLE,
                        t -> once(t, "\t\t\tif (iHighTemp) {\n\t\t\t\tset next state;\n\t\t\t}",
                                "\t\t\tif (iHighTemp) {\n\t\t\t\tset next state;\n\t\t\t} else {\n"
                                        + "\t\t\t\toFillTank = TURNED_OFF;\n\t\t\t}")),
                new Mutation("M12", "add a case copying another", SWITCH,
                        t -> once(t, "\t\t\t\tdefault :{var2 = true;}",
                                "\t\t\t\tcase 3 :{var1 = 2;}\n\t\t\t\tdefault :{var2 = true;}")));
    }

    /** NextBottle moved in front of ForceSterilization. */
    private static String swapProcesses(String text) {
        int force = text.indexOf("\tprocess ForceSterilization");
        int next = text.indexOf("\tprocess NextBottle");
        int end = text.lastIndexOf("\n}");
        if (force < 0 || next < force) {
            throw new IllegalStateException("bottleFilling no longer has the two processes in order");
        }
        String forceText = text.substring(force, next);
        String nextText = text.substring(next, end);
        return text.substring(0, force) + nextText.stripTrailing() + "\n\n" + forceText.stripTrailing()
                + "\n" + text.substring(end);
    }
}
