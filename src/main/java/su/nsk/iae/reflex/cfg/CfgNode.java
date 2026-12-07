package su.nsk.iae.reflex.cfg;

import su.nsk.iae.reflex.analysis.Attributes;
import su.nsk.iae.reflex.ir.Annotation;
import su.nsk.iae.reflex.ir.IrExpr;
import su.nsk.iae.reflex.ir.IrType;
import su.nsk.iae.reflex.ir.TimeRef;

import java.util.ArrayList;
import java.util.List;

/**
 * A node of the program control-flow graph.
 *
 * <p>Nodes carry IR, not rendered text. The previous graph stored Isabelle strings
 * produced during graph building, which is what fused code generation into the traversal
 * and left later stages nothing to inspect.
 *
 * <p>Branching is expressed by a node having several successors, each beginning with a
 * {@link Guard}; following a guard means assuming its condition. A path through the graph
 * is therefore a conjunction of the guards it passed and a sequence of the effects it
 * performed.
 */
public abstract class CfgNode {

    private final List<CfgNode> successors = new ArrayList<>();
    private Attributes attributes = Attributes.EMPTY;
    private String id;
    private String decision;
    private int line;

    /**
     * Where the node comes from in the program, as a path of names from the process down -
     * {@code P:Pump/S:idle/IF:3fa2b1=T/AS:out_0}. It names the construct by what it is, not
     * by where it sits in the text, so an edit elsewhere leaves it as it was. Null for the
     * joins and ends that carry nothing.
     */
    public String getId() {
        return id;
    }

    /**
     * What choosing this node says, where it is one of several successors - {@code S:idle},
     * {@code IF:3fa2b1=T}, {@code TO=F}. The labels a path chooses make up the key of the
     * conditions it produces; siblings never share one.
     */
    public String getDecision() {
        return decision;
    }

    /** The source line the node comes from, or 0. */
    public int getLine() {
        return line;
    }

    public void setOrigin(String id, String decision, int line) {
        this.id = id;
        this.decision = decision;
        this.line = line;
    }

    public List<CfgNode> getSuccessors() {
        return successors;
    }

    public void addSuccessor(CfgNode node) {
        successors.add(node);
    }

    /**
     * What passing through this node does to the processes, for static analysis.
     * Only the nodes that actually change something carry a non-empty value; the
     * summary attributes of a composite statement are not applied here, since a path
     * goes through one branch of it rather than all.
     */
    public Attributes getAttributes() {
        return attributes;
    }

    public void setAttributes(Attributes attributes) {
        this.attributes = attributes;
    }

    public boolean isTerminal() {
        return successors.isEmpty();
    }

    /** Short description used for graph export and debugging. */
    public abstract String describe();

    @Override
    public String toString() {
        return describe();
    }

    // ------------------------------------------------------------------ node kinds

    /** Start of the graph. */
    public static final class Entry extends CfgNode {
        @Override
        public String describe() {
            return "entry";
        }
    }

    /** End of a cycle: control returns to the environment. */
    public static final class ToEnv extends CfgNode {
        @Override
        public String describe() {
            return "toEnv";
        }
    }

    /** End of the graph, after the environment step. */
    public static final class Exit extends CfgNode {
        @Override
        public String describe() {
            return "exit";
        }
    }

    /**
     * Carries no effect: the start of a construct, or where its branches come back
     * together.
     *
     * <p>The label says which construct, so an exported graph reads as the program rather
     * than as a mesh of anonymous joins. It has no bearing on generation - every join is
     * skipped when a path is turned into a condition.
     */
    public static final class Join extends CfgNode {
        private final String label;

        public Join(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }

        @Override
        public String describe() {
            return label;
        }
    }

    /**
     * Assumes a process is in a particular state. Every path through a process passes
     * exactly one of these, one per state the process might be in.
     */
    public static final class InState extends CfgNode {
        private final String process;
        private final String state;

        public InState(String process, String state) {
            this.process = process;
            this.state = state;
        }

        public String getProcess() {
            return process;
        }

        public String getState() {
            return state;
        }

        @Override
        public String describe() {
            return process + " in " + state;
        }
    }

    /** A path condition. */
    public static final class Guard extends CfgNode {
        private final IrExpr condition;

        public Guard(IrExpr condition) {
            this.condition = condition;
        }

        public IrExpr getCondition() {
            return condition;
        }

        @Override
        public String describe() {
            return "guard " + condition;
        }
    }

    /** The two sides of a state's timeout clause. */
    public static final class TimeoutGuard extends CfgNode {
        private final String process;
        private final TimeRef duration;
        private final boolean exceeded;

        public TimeoutGuard(String process, TimeRef duration, boolean exceeded) {
            this.process = process;
            this.duration = duration;
            this.exceeded = exceeded;
        }

        public String getProcess() {
            return process;
        }

        public TimeRef getDuration() {
            return duration;
        }

        public boolean isExceeded() {
            return exceeded;
        }

        @Override
        public String describe() {
            return (exceeded ? "timeout reached " : "timeout not reached ") + duration;
        }
    }

    /** A variable assignment. */
    public static final class Assign extends CfgNode {
        private final IrExpr.VarRef target;
        private final IrExpr value;

        public Assign(IrExpr.VarRef target, IrExpr value) {
            this.target = target;
            this.value = value;
        }

        public IrExpr.VarRef getTarget() {
            return target;
        }

        public IrExpr getValue() {
            return value;
        }

        @Override
        public String describe() {
            return target + " := " + value;
        }
    }

    /**
     * An input is sampled: it takes whatever value the environment supplies.
     *
     * <p>Every cycle begins with one of these per input, before any process runs, because
     * that is when a Reflex controller reads its hardware. Nothing in the program decides
     * the value, so the condition leaves it free.
     */
    public static final class InputChoice extends CfgNode {
        private final String variable;
        private final IrType type;

        public InputChoice(String variable, IrType type) {
            this.variable = variable;
            this.type = type;
        }

        public String getVariable() {
            return variable;
        }

        public IrType getType() {
            return type;
        }

        @Override
        public String describe() {
            return variable + " := input";
        }
    }

    /** A process moves to a state, including the stop and error states. */
    public static final class SetState extends CfgNode {
        private final String process;
        private final String state;

        public SetState(String process, String state) {
            this.process = process;
            this.state = state;
        }

        public String getProcess() {
            return process;
        }

        public String getState() {
            return state;
        }

        @Override
        public String describe() {
            return process + " := " + state;
        }
    }

    /** The process timer is reset. */
    public static final class ResetTimer extends CfgNode {
        private final String process;

        public ResetTimer(String process) {
            this.process = process;
        }

        public String getProcess() {
            return process;
        }

        @Override
        public String describe() {
            return "reset " + process;
        }
    }

    /** Saves a statement's incoming state for its assertions' scope(pre) reads. */
    public static final class StatementEntry extends CfgNode {
        @Override
        public String describe() {
            return "assertion pre-state";
        }
    }

    /** An assume before a statement or an assert after it. */
    public static final class Check extends CfgNode {
        private final Annotation annotation;
        private final StatementEntry entry;

        public Check(Annotation annotation) {
            this(annotation, null);
        }

        public Check(Annotation annotation, StatementEntry entry) {
            this.annotation = annotation;
            this.entry = entry;
        }

        public StatementEntry getEntry() {
            return entry;
        }

        public Annotation getAnnotation() {
            return annotation;
        }

        @Override
        public String describe() {
            return annotation.getKind().name().toLowerCase() + " " + annotation.getText();
        }
    }

    /**
     * A loop whose invariant lets the path continue past it without unrolling: the
     * body is proved separately, and here the invariant is all that is known.
     */
    public static final class LoopCut extends CfgNode {

        /**
         * What the loop leaves as it found it: the variables its body never writes and
         * the processes it never moves.
         *
         * <p>The path past a loop continues from a state it knows only through the
         * invariant. That is deliberate - how many iterations ran is not known - but it
         * would also forget every variable the loop does not touch, and a condition after
         * the loop could not read a constant, nor a nested loop's measure be seen to fall.
         * The frame is what the invariant need not say because the body cannot change it.
         */
        public record Frame(List<String> variables, List<String> processes) {
            public Frame {
                variables = List.copyOf(variables);
                processes = List.copyOf(processes);
            }

            public static final Frame NONE = new Frame(List.of(), List.of());
        }

        private final Annotation invariant;
        private final Annotation variant;
        private final String invariantName;
        private final IrExpr condition;
        private final CfgNode bodyEntry;
        private final Frame frame;

        /**
         * @param invariant     the {@code [invariant: ...]} written on the loop, or null
         * @param variant       the {@code [variant: ...]} written on the loop, or null
         * @param invariantName the name the conditions state the invariant under, unique to
         *                      this loop. The theory holding it either defines it from
         *                      {@code invariant} or leaves it uninterpreted.
         * @param frame         what the loop cannot change
         */
        public LoopCut(Annotation invariant, Annotation variant, String invariantName,
                       IrExpr condition, CfgNode bodyEntry, Frame frame) {
            this.invariant = invariant;
            this.variant = variant;
            this.invariantName = invariantName;
            this.condition = condition;
            this.bodyEntry = bodyEntry;
            this.frame = frame;
        }

        public Frame getFrame() {
            return frame;
        }

        /** The invariant written on the loop, or null when none was. */
        public Annotation getInvariant() {
            return invariant;
        }

        /**
         * The measure written on the loop, or null when none was. It is what an argument
         * that the loop terminates would rest on: the conditions say it stays at or above
         * zero and drops with every iteration.
         */
        public Annotation getVariant() {
            return variant;
        }

        /** The name this loop's invariant is stated under. */
        public String getInvariantName() {
            return invariantName;
        }

        /** The loop's condition: true while the body runs, false once it stops. */
        public IrExpr getCondition() {
            return condition;
        }

        /** Entry to the body's own graph, enumerated to prove the invariant kept. */
        public CfgNode getBodyEntry() {
            return bodyEntry;
        }

        @Override
        public String describe() {
            return "loop with " + invariantName;
        }
    }

    /**
     * A construct VC generation does not support. Reaching one during traversal is
     * reported rather than silently producing a condition that omits its effect.
     */
    public static final class Unsupported extends CfgNode {
        private final String construct;
        private final String detail;

        public Unsupported(String construct, String detail) {
            this.construct = construct;
            this.detail = detail;
        }

        public String getConstruct() {
            return construct;
        }

        public String getDetail() {
            return detail;
        }

        @Override
        public String describe() {
            return "unsupported: " + construct;
        }
    }
}
