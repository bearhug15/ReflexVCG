package su.nsk.iae.reflex.smt;

import su.nsk.iae.reflex.ir.IrExpr;
import su.nsk.iae.reflex.ir.IrType;
import su.nsk.iae.reflex.ir.TimeRef;
import su.nsk.iae.reflex.term.Term;
import su.nsk.iae.reflex.vc.IsabelleRenderer;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/**
 * Renders terms and program expressions as SMT-LIB, against ReflexBase.smt2.
 *
 * <p>The SMT counterpart of {@link IsabelleRenderer}, and the only class that knows SMT-LIB
 * syntax. It reads the same symbolic forms the Isabelle side is printed from, so a condition
 * means the same thing in both - which is what makes an unsat answer a proof of the Isabelle
 * lemma.
 *
 * <p>Isabelle infers types; SMT-LIB wants them written. Two places need them: a bound
 * variable has to be declared with a sort, and an operator Isabelle overloads has to be
 * chosen - subtraction on nat stops at zero, division on reals is not division on integers.
 * Both are read off the terms: a function's result sort is known, and a bound variable's is
 * the sort of the positions it is used in.
 */
final class SmtRenderer {

    /** The sorts a term can have here. NUMBER is a numeral whose sort the context decides. */
    enum Sort { BOOL, INT, NAT, REAL, STATE, STRING, VAL, ACCESS, PATH, SCALE, PRED1, PRED2, NUMBER, UNKNOWN }

    /** A term or expression with no SMT reading here, which leaves its condition untried. */
    static final class Untranslatable extends RuntimeException {
        Untranslatable(String message) {
            super(message);
        }
    }

    private static final Pattern NUMERAL = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern SIMPLE_SYMBOL = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");

    /** Functions whose result sort is fixed, and which are written in SMT under the same name. */
    private static final Map<String, Sort> FUNCTIONS = new HashMap<>();
    /** For each function taking states, which argument positions are states. */
    private static final Map<String, int[]> STATE_ARGUMENTS = new HashMap<>();

    static {
        for (String f : List.of("theBool", "toLoopP", "toEnvP", "substate", "constants", "inv", "extraInv")) {
            FUNCTIONS.put(f, Sort.BOOL);
        }
        FUNCTIONS.put("theInt", Sort.INT);
        FUNCTIONS.put("theNat", Sort.NAT);
        FUNCTIONS.put("theReal", Sort.REAL);
        FUNCTIONS.put("toEnvNum", Sort.NAT);
        FUNCTIONS.put("toLoopNum", Sort.NAT);
        FUNCTIONS.put("toLoop", Sort.STATE);
        STATE_ARGUMENTS.put("toLoop", new int[]{0});
        STATE_ARGUMENTS.put("toLoopP", new int[]{1});
        STATE_ARGUMENTS.put("toLoopNum", new int[]{1, 2});
        FUNCTIONS.put("ltime", Sort.NAT);
        FUNCTIONS.put("getPstate", Sort.STRING);
        for (String f : List.of("getVarVal", "ValBool", "ValInt", "ValNat", "ValReal")) {
            FUNCTIONS.put(f, Sort.VAL);
        }
        for (String f : List.of("setVarVal", "toEnv", "setPstate", "reset", "predEnv",
                "prevProcState", "emptyState")) {
            FUNCTIONS.put(f, Sort.STATE);
        }
        FUNCTIONS.put("AccessField", Sort.ACCESS);
        FUNCTIONS.put("AccessIndex", Sort.ACCESS);
        // The operators of ReflexTemporal.thy.
        for (String f : List.of("Previously", "Next", "Once", "During", "On", "Cooldown", "Within",
                "WithinSince", "Always")) {
            FUNCTIONS.put(f, Sort.BOOL);
        }
        FUNCTIONS.put("PrevState", Sort.STATE);
        FUNCTIONS.put("PastState", Sort.STATE);
        FUNCTIONS.put("Loop", Sort.SCALE);
        STATE_ARGUMENTS.put("Previously", new int[]{2});
        STATE_ARGUMENTS.put("Next", new int[]{2});
        STATE_ARGUMENTS.put("Once", new int[]{2});
        STATE_ARGUMENTS.put("During", new int[]{1, 5});
        STATE_ARGUMENTS.put("On", new int[]{1, 4});
        STATE_ARGUMENTS.put("Cooldown", new int[]{2, 5});
        STATE_ARGUMENTS.put("Within", new int[]{2, 5});
        STATE_ARGUMENTS.put("WithinSince", new int[]{2, 6});
        STATE_ARGUMENTS.put("PrevState", new int[]{1});
        STATE_ARGUMENTS.put("PastState", new int[]{2});
        STATE_ARGUMENTS.put("Always", new int[]{2});
        STATE_ARGUMENTS.put("Loop", new int[]{0});

        for (String f : List.of("getVarVal", "getPstate", "ltime", "toEnvP", "toEnv", "predEnv",
                "prevProcState", "setVarVal", "setPstate", "reset", "constants", "inv", "extraInv")) {
            STATE_ARGUMENTS.put(f, new int[]{0});
        }
        STATE_ARGUMENTS.put("substate", new int[]{0, 1});
        STATE_ARGUMENTS.put("toEnvNum", new int[]{0, 1});
    }

    /** Definitions the program brings: loop invariants take two states, the rest one. */
    private final Map<String, Integer> definedPredicates;
    /** Uninterpreted program functions met, with their signatures. */
    private final Map<String, String> functionDeclarations = new LinkedHashMap<>();
    /** One Skolem function per choice term, with the axiom saying what it picks. */
    private final Map<String, String> choiceNames = new LinkedHashMap<>();
    private final List<String> choiceDeclarations = new ArrayList<>();
    private final List<String> choiceAxioms = new ArrayList<>();
    private int choiceCounter;
    /** One function per lambda handed to an operator, with the axiom saying what it holds of. */
    private final Map<String, String> lambdaNames = new LinkedHashMap<>();
    /** Which function each axiom defines, so a query can leave out what it never reaches. */
    private final Map<String, String> axiomOwners = new HashMap<>();
    /** Sorts of the free names a condition uses: its states, its inputs, a loop's entry. */
    private final Map<String, Sort> free = new LinkedHashMap<>();
    /** Free names met that nothing declared, which the caller must declare. */
    private final Set<String> undeclared = new LinkedHashSet<>();

    /**
     * @param definedPredicates the program's own definitions taking states, by arity:
     *                          loop invariants, extra invariants
     * @param firstChoice       where to start numbering choice functions, so that two
     *                          renderers writing into the same script do not collide
     */
    SmtRenderer(Map<String, Integer> definedPredicates, int firstChoice) {
        this(definedPredicates, firstChoice, "");
    }

    /**
     * @param prefix what the names of the functions this rendering introduces begin with:
     *               the definition they belong to, so they are numbered within it and keep
     *               their names when another definition gains or loses one
     */
    SmtRenderer(Map<String, Integer> definedPredicates, int firstChoice, String prefix) {
        this.definedPredicates = definedPredicates;
        this.choiceCounter = firstChoice;
        this.prefix = prefix;
    }

    private final String prefix;

    int nextChoice() {
        return choiceCounter;
    }

    void declareFree(String name, Sort sort) {
        free.put(name, sort);
    }

    Set<String> undeclaredNames() {
        return undeclared;
    }

    /** Declarations this rendering needs before the formulas using them. */
    List<String> declarations() {
        List<String> all = new ArrayList<>(functionDeclarations.values());
        all.addAll(choiceDeclarations);
        return all;
    }

    /** Axioms this rendering needs: what each choice function picks. */
    List<String> axioms() {
        return choiceAxioms;
    }

    /** The function an axiom defines. */
    Map<String, String> axiomOwners() {
        return axiomOwners;
    }

    // ------------------------------------------------------------------ terms

    String formula(Term term) {
        return term(term, new HashMap<>(), Sort.BOOL);
    }

    /**
     * A formula over states that are parameters of a definition, not constants of the
     * script: a choice inside it is then a function of them too.
     */
    String formulaOver(Term term, String... states) {
        Map<String, Sort> env = new HashMap<>();
        for (String state : states) {
            env.put(state, Sort.STATE);
        }
        return term(term, env, Sort.BOOL);
    }

    private String term(Term term, Map<String, Sort> env, Sort expected) {
        if (term instanceof Term.Var var) {
            return variable(var.name(), env, expected);
        }
        if (term instanceof Term.Quoted quoted) {
            return string(quoted.text());
        }
        if (term instanceof Term.App app) {
            return application(app, env);
        }
        if (term instanceof Term.ListTerm list) {
            return path(list.elements(), env);
        }
        if (term instanceof Term.Infix infix) {
            return infix(infix, env);
        }
        if (term instanceof Term.Prefix prefix) {
            return prefix(prefix, env, expected);
        }
        if (term instanceof Term.Forall forall) {
            return quantifier("forall", forall.variables(), forall.body(), env);
        }
        if (term instanceof Term.Exists exists) {
            return quantifier("exists", exists.variables(), exists.body(), env);
        }
        if (term instanceof Term.Choice choice) {
            return choice(choice, env);
        }
        if (term instanceof Term.Lambda lambda) {
            return lambda(lambda, env);
        }
        if (term instanceof Term.Let let) {
            Sort sort = sortOf(let.value(), env);
            Map<String, Sort> inner = new HashMap<>(env);
            inner.put(let.variable(), sort);
            return "(let ((" + symbol(let.variable()) + " " + term(let.value(), env, sort) + ")) "
                    + term(let.body(), inner, expected) + ")";
        }
        if (term instanceof Term.Expr expr) {
            return expression(expr.expression(), symbol(expr.state()));
        }
        if (term instanceof Term.Raw raw) {
            throw new Untranslatable("written in another language: " + raw.text());
        }
        throw new Untranslatable("no SMT reading for " + term.getClass().getSimpleName());
    }

    private String variable(String name, Map<String, Sort> env, Sort expected) {
        if (env.containsKey(name)) {
            return symbol(name);
        }
        switch (name) {
            case "True":
                return "true";
            case "False":
                return "false";
            case "emptyState":
                return "emptyState";
            case "Env":
                return "Env";
            default:
                break;
        }
        if (NUMERAL.matcher(name).matches()) {
            return numeral(name, expected);
        }
        if (!free.containsKey(name)) {
            undeclared.add(name);
        }
        return symbol(name);
    }

    private String application(Term.App app, Map<String, Sort> env) {
        String f = app.function();
        List<Term> args = app.arguments();
        switch (f) {
            case "if": {
                // Isabelle's if-then-else, carried as if c then a else b.
                Sort sort = join(sortOf(args.get(2), env), sortOf(args.get(4), env));
                return "(ite " + term(args.get(0), env, Sort.BOOL) + " " + term(args.get(2), env, sort)
                        + " " + term(args.get(4), env, sort) + ")";
            }
            case "int":
                return term(args.get(0), env, Sort.INT);
            case "nat":
                return "(isaNat " + term(args.get(0), env, Sort.INT) + ")";
            case "floor":
                return "(to_int " + term(args.get(0), env, Sort.REAL) + ")";
            case "real":
            case "real_of_int":
                return "(to_real " + term(args.get(0), env, Sort.INT) + ")";
            default:
                break;
        }
        if (!FUNCTIONS.containsKey(f) && !definedPredicates.containsKey(f)) {
            throw new Untranslatable("no SMT definition of " + f);
        }
        if (args.isEmpty()) {
            return symbol(f);
        }
        StringJoiner rendered = new StringJoiner(" ", "(" + symbol(f) + " ", ")");
        for (int i = 0; i < args.size(); i++) {
            rendered.add(term(args.get(i), env, argumentSort(f, i)));
        }
        return rendered.toString();
    }

    private static Sort argumentSort(String function, int index) {
        return switch (function) {
            case "ValInt" -> Sort.INT;
            case "ValNat", "AccessIndex" -> Sort.NAT;
            case "ValReal" -> Sort.REAL;
            case "ValBool" -> Sort.BOOL;
            // The unit and the threshold of the operators measuring time are nats.
            case "Cooldown", "Within" -> index == 1 || index == 4 ? Sort.NAT : Sort.UNKNOWN;
            case "WithinSince" -> index == 1 || index == 4 ? Sort.NAT : Sort.UNKNOWN;
            default -> Sort.UNKNOWN;
        };
    }

    /**
     * A condition handed to an operator: a value of Pred1 or Pred2, made by a function of the
     * bound variables it captures, and defined by the axiom that holds1 (or holds2) of it is
     * the body. The same lambda written twice is one function.
     */
    private String lambda(Term.Lambda lambda, Map<String, Sort> env) {
        int arity = lambda.variables().size();
        if (arity < 1 || arity > 2) {
            throw new Untranslatable("a condition of " + arity + " states");
        }
        Map<String, Sort> inner = new HashMap<>(env);
        lambda.variables().forEach(v -> inner.put(v, Sort.STATE));
        List<String> captured = new ArrayList<>();
        for (String name : env.keySet()) {
            if (!lambda.variables().contains(name) && mentions(lambda.body(), name)) {
                captured.add(name);
            }
        }
        captured.sort(String::compareTo);
        String body = formula(lambda.body(), inner);
        String key = lambda.variables() + "|" + captured + "|" + body;
        String name = lambdaNames.get(key);
        String pred = arity == 1 ? "Pred1" : "Pred2";
        String holds = arity == 1 ? "holds1" : "holds2";
        List<String> capturedSymbols = captured.stream().map(SmtRenderer::symbol).toList();
        String applied;
        if (name == null) {
            name = prefix + "lambda" + choiceCounter++;
            lambdaNames.put(key, name);
            List<String> sorts = new ArrayList<>();
            List<String> bindings = new ArrayList<>();
            for (String c : captured) {
                sorts.add(smtSort(env.get(c)));
                bindings.add("(" + symbol(c) + " " + smtSort(env.get(c)) + ")");
            }
            choiceDeclarations.add("(declare-fun " + name + " (" + String.join(" ", sorts) + ") " + pred + ")");
            applied = captured.isEmpty() ? name : "(" + name + " " + String.join(" ", capturedSymbols) + ")";
            for (String v : lambda.variables()) {
                bindings.add("(" + symbol(v) + " State)");
            }
            String held = "(" + holds + " " + applied + " "
                    + String.join(" ", lambda.variables().stream().map(SmtRenderer::symbol).toList()) + ")";
            String axiom = "(assert (forall (" + String.join(" ", bindings) + ") (! (= " + held + " "
                    + body + ") :pattern (" + held + "))))";
            choiceAxioms.add(axiom);
            axiomOwners.put(axiom, name);
        }
        return captured.isEmpty() ? name : "(" + name + " " + String.join(" ", capturedSymbols) + ")";
    }

    private String path(List<Term> elements, Map<String, Sort> env) {
        String rendered = "pnil";
        for (int i = elements.size() - 1; i >= 0; i--) {
            rendered = "(pcons " + term(elements.get(i), env, Sort.ACCESS) + " " + rendered + ")";
        }
        return rendered;
    }

    private String infix(Term.Infix infix, Map<String, Sort> env) {
        String op = infix.operator();
        switch (op) {
            case "\\<and>":
                return "(and " + formula(infix.left(), env) + " " + formula(infix.right(), env) + ")";
            case "\\<or>":
                return "(or " + formula(infix.left(), env) + " " + formula(infix.right(), env) + ")";
            case "\\<longrightarrow>":
                return "(=> " + formula(infix.left(), env) + " " + formula(infix.right(), env) + ")";
            default:
                break;
        }
        Sort sort = join(sortOf(infix.left(), env), sortOf(infix.right(), env));
        String left = term(infix.left(), env, sort);
        String right = term(infix.right(), env, sort);
        return switch (op) {
            case "=" -> "(= " + left + " " + right + ")";
            case "\\<noteq>" -> "(not (= " + left + " " + right + "))";
            case "<" -> "(< " + left + " " + right + ")";
            case "\\<le>" -> "(<= " + left + " " + right + ")";
            case ">" -> "(> " + left + " " + right + ")";
            case "\\<ge>" -> "(>= " + left + " " + right + ")";
            case "+" -> "(+ " + left + " " + right + ")";
            case "*" -> "(* " + left + " " + right + ")";
            case "-" -> sort == Sort.NAT ? "(natMinus " + left + " " + right + ")"
                    : "(- " + left + " " + right + ")";
            case "div" -> sort == Sort.REAL ? "(isaRealDiv " + left + " " + right + ")"
                    : "(isaDiv " + left + " " + right + ")";
            case "/" -> "(isaRealDiv " + left + " " + right + ")";
            case "mod" -> "(isaMod " + left + " " + right + ")";
            case "AND" -> "(bitAnd " + left + " " + right + ")";
            case "OR" -> "(bitOr " + left + " " + right + ")";
            case "XOR" -> "(bitXor " + left + " " + right + ")";
            case "<<" -> "(shiftLeft " + left + " " + right + ")";
            case ">>" -> "(shiftRight " + left + " " + right + ")";
            default -> throw new Untranslatable("no SMT reading of the operator " + op);
        };
    }

    private String formula(Term term, Map<String, Sort> env) {
        return term(term, env, Sort.BOOL);
    }

    private String prefix(Term.Prefix prefix, Map<String, Sort> env, Sort expected) {
        return switch (prefix.operator()) {
            case "\\<not>" -> "(not " + formula(prefix.operand(), env) + ")";
            case "-" -> {
                Sort sort = join(sortOf(prefix.operand(), env), expected);
                yield "(- " + term(prefix.operand(), env, sort == Sort.REAL ? Sort.REAL : Sort.INT) + ")";
            }
            // NOT on an int is -x - 1.
            case "NOT" -> "(- (- " + term(prefix.operand(), env, Sort.INT) + ") 1)";
            default -> throw new Untranslatable("no SMT reading of the operator " + prefix.operator());
        };
    }

    /**
     * A quantifier over states or numbers. A nat ranges over the non-negative integers, so
     * its range is stated: without it a hypothesis quantified over nats would claim
     * something of the negative ones too.
     */
    private String quantifier(String kind, List<String> variables, Term body, Map<String, Sort> env) {
        Map<String, Sort> inner = new HashMap<>(env);
        List<String> bindings = new ArrayList<>();
        List<String> ranges = new ArrayList<>();
        for (String variable : variables) {
            Sort sort = boundSort(variable, body, env);
            inner.put(variable, sort);
            bindings.add("(" + symbol(variable) + " " + smtSort(sort) + ")");
            if (sort == Sort.NAT) {
                ranges.add("(>= " + symbol(variable) + " 0)");
            }
        }
        String rendered = formula(body, inner);
        if (!ranges.isEmpty()) {
            String range = ranges.size() == 1 ? ranges.get(0) : "(and " + String.join(" ", ranges) + ")";
            rendered = kind.equals("forall") ? "(=> " + range + " " + rendered + ")"
                    : "(and " + range + " " + rendered + ")";
        }
        return "(" + kind + " (" + String.join(" ", bindings) + ") " + rendered + ")";
    }

    /**
     * {@code SOME v. P v}: a Skolem function of whatever bound variables P mentions, with
     * the axiom that it picks a witness whenever there is one. Where there is none the value
     * is unconstrained - which is what SOME gives in Isabelle too. The same choice written
     * twice is one function, as two equal SOME terms are one value.
     */
    private String choice(Term.Choice choice, Map<String, Sort> env) {
        Sort sort = boundSort(choice.variable(), choice.body(), env);
        Map<String, Sort> inner = new HashMap<>(env);
        inner.put(choice.variable(), sort);

        List<String> parameters = new ArrayList<>();
        for (String name : env.keySet()) {
            if (!name.equals(choice.variable()) && mentions(choice.body(), name)) {
                parameters.add(name);
            }
        }
        parameters.sort(String::compareTo);
        String body = formula(choice.body(), inner);
        String key = choice.variable() + "|" + parameters + "|" + body;
        String name = choiceNames.get(key);
        if (name == null) {
            name = prefix + "choice" + choiceCounter++;
            choiceNames.put(key, name);
            List<String> sorts = new ArrayList<>();
            List<String> bindings = new ArrayList<>();
            for (String parameter : parameters) {
                sorts.add(smtSort(env.get(parameter)));
                bindings.add("(" + symbol(parameter) + " " + smtSort(env.get(parameter)) + ")");
            }
            choiceDeclarations.add("(declare-fun " + name + " (" + String.join(" ", sorts) + ") "
                    + smtSort(sort) + ")");
            String applied = parameters.isEmpty() ? name
                    : "(" + name + " " + String.join(" ", parameters.stream().map(SmtRenderer::symbol).toList()) + ")";
            String variable = symbol(choice.variable());
            String axiom = "(=> (exists ((" + variable + " " + smtSort(sort) + ")) " + body + ") "
                    + "(let ((" + variable + " " + applied + ")) " + body + "))";
            String asserted = "(assert " + (bindings.isEmpty() ? axiom
                    : "(forall (" + String.join(" ", bindings) + ") " + axiom + ")") + ")";
            choiceAxioms.add(asserted);
            axiomOwners.put(asserted, name);
        }
        if (parameters.isEmpty()) {
            return name;
        }
        return "(" + name + " " + String.join(" ", parameters.stream().map(SmtRenderer::symbol).toList()) + ")";
    }

    // ------------------------------------------------------------------ sorts

    Sort sortOf(Term term, Map<String, Sort> env) {
        if (term instanceof Term.Var var) {
            String name = var.name();
            if (env.containsKey(name)) {
                return env.get(name);
            }
            if (name.equals("True") || name.equals("False")) {
                return Sort.BOOL;
            }
            if (name.equals("emptyState")) {
                return Sort.STATE;
            }
            if (name.equals("Env")) {
                return Sort.SCALE;
            }
            if (NUMERAL.matcher(name).matches()) {
                return name.contains(".") ? Sort.REAL : Sort.NUMBER;
            }
            return free.getOrDefault(name, Sort.UNKNOWN);
        }
        if (term instanceof Term.Quoted) {
            return Sort.STRING;
        }
        if (term instanceof Term.ListTerm) {
            return Sort.PATH;
        }
        if (term instanceof Term.App app) {
            return switch (app.function()) {
                case "if" -> join(sortOf(app.arguments().get(2), env), sortOf(app.arguments().get(4), env));
                case "int", "floor" -> Sort.INT;
                case "nat" -> Sort.NAT;
                case "real", "real_of_int" -> Sort.REAL;
                default -> FUNCTIONS.getOrDefault(app.function(),
                        definedPredicates.containsKey(app.function()) ? Sort.BOOL : Sort.UNKNOWN);
            };
        }
        if (term instanceof Term.Infix infix) {
            return switch (infix.operator()) {
                case "+", "-", "*", "div", "mod", "/", "AND", "OR", "XOR", "<<", ">>" ->
                        join(sortOf(infix.left(), env), sortOf(infix.right(), env));
                default -> Sort.BOOL;
            };
        }
        if (term instanceof Term.Prefix prefix) {
            return switch (prefix.operator()) {
                case "\\<not>" -> Sort.BOOL;
                case "-" -> sortOf(prefix.operand(), env) == Sort.REAL ? Sort.REAL : Sort.INT;
                default -> Sort.INT;
            };
        }
        if (term instanceof Term.Forall || term instanceof Term.Exists) {
            return Sort.BOOL;
        }
        if (term instanceof Term.Choice choice) {
            return boundSort(choice.variable(), choice.body(), env);
        }
        if (term instanceof Term.Lambda lambda) {
            return lambda.variables().size() == 1 ? Sort.PRED1 : Sort.PRED2;
        }
        if (term instanceof Term.Let let) {
            Map<String, Sort> inner = new HashMap<>(env);
            inner.put(let.variable(), sortOf(let.value(), env));
            return sortOf(let.body(), inner);
        }
        if (term instanceof Term.Expr expr) {
            return sortOf(expr.expression().getResultType());
        }
        return Sort.UNKNOWN;
    }

    /** Sorts meet where an operator takes two operands: a numeral takes the other side's. */
    static Sort join(Sort a, Sort b) {
        if (a == b) {
            return a;
        }
        if (a == Sort.NUMBER || a == Sort.UNKNOWN) {
            return b == Sort.UNKNOWN ? a : b;
        }
        if (b == Sort.NUMBER || b == Sort.UNKNOWN) {
            return a;
        }
        if (a == Sort.REAL || b == Sort.REAL) {
            return Sort.REAL;
        }
        if ((a == Sort.INT && b == Sort.NAT) || (a == Sort.NAT && b == Sort.INT)) {
            return Sort.INT;
        }
        return a;
    }

    /**
     * The sort of a bound variable, from where it is used: a state where a function takes a
     * state or it is compared with one, otherwise the sort of what it is compared or
     * computed with. Integer when nothing says.
     */
    Sort boundSort(String variable, Term body, Map<String, Sort> env) {
        Map<String, Sort> inner = new HashMap<>(env);
        inner.remove(variable);
        Sort found = usage(variable, body, inner);
        if (found == null || found == Sort.NUMBER || found == Sort.UNKNOWN) {
            return Sort.INT;
        }
        return found;
    }

    private Sort usage(String variable, Term term, Map<String, Sort> env) {
        if (term instanceof Term.App app) {
            int[] states = STATE_ARGUMENTS.get(app.function());
            if (definedPredicates.containsKey(app.function())) {
                states = new int[definedPredicates.get(app.function())];
                for (int i = 0; i < states.length; i++) {
                    states[i] = i;
                }
            }
            if (states != null) {
                for (int index : states) {
                    if (index < app.arguments().size() && isVariable(app.arguments().get(index), variable)) {
                        return Sort.STATE;
                    }
                }
            }
            if (app.function().equals("AccessIndex") && isVariable(app.arguments().get(0), variable)) {
                return Sort.NAT;
            }
            Sort found = null;
            for (Term argument : app.arguments()) {
                found = better(found, usage(variable, argument, env));
            }
            return found;
        }
        if (term instanceof Term.Infix infix) {
            Sort found = null;
            if (isVariable(infix.left(), variable)) {
                found = sortOf(infix.right(), env);
            } else if (isVariable(infix.right(), variable)) {
                found = sortOf(infix.left(), env);
            }
            found = better(found, usage(variable, infix.left(), env));
            return better(found, usage(variable, infix.right(), env));
        }
        if (term instanceof Term.Prefix prefix) {
            return usage(variable, prefix.operand(), env);
        }
        if (term instanceof Term.Forall forall) {
            return forall.variables().contains(variable) ? null : usage(variable, forall.body(), env);
        }
        if (term instanceof Term.Exists exists) {
            return exists.variables().contains(variable) ? null : usage(variable, exists.body(), env);
        }
        if (term instanceof Term.Choice choice) {
            return choice.variable().equals(variable) ? null : usage(variable, choice.body(), env);
        }
        if (term instanceof Term.Lambda lambda) {
            return lambda.variables().contains(variable) ? null : usage(variable, lambda.body(), env);
        }
        if (term instanceof Term.Let let) {
            Sort found = isVariable(let.value(), variable) ? Sort.STATE : usage(variable, let.value(), env);
            return let.variable().equals(variable) ? found : better(found, usage(variable, let.body(), env));
        }
        if (term instanceof Term.ListTerm list) {
            Sort found = null;
            for (Term element : list.elements()) {
                found = better(found, usage(variable, element, env));
            }
            return found;
        }
        if (term instanceof Term.Expr expr && expr.state().equals(variable)) {
            return Sort.STATE;
        }
        return null;
    }

    /** A state is the strongest evidence, then any definite sort over a numeral. */
    private static Sort better(Sort current, Sort found) {
        if (found == null || found == Sort.UNKNOWN) {
            return current;
        }
        if (current == null || current == Sort.UNKNOWN || current == Sort.NUMBER) {
            return found;
        }
        if (found == Sort.STATE) {
            return Sort.STATE;
        }
        return current;
    }

    private static boolean isVariable(Term term, String name) {
        return term instanceof Term.Var var && var.name().equals(name);
    }

    private static boolean mentions(Term term, String name) {
        if (term instanceof Term.Var var) {
            return var.name().equals(name);
        }
        if (term instanceof Term.App app) {
            return app.arguments().stream().anyMatch(a -> mentions(a, name));
        }
        if (term instanceof Term.Infix infix) {
            return mentions(infix.left(), name) || mentions(infix.right(), name);
        }
        if (term instanceof Term.Prefix prefix) {
            return mentions(prefix.operand(), name);
        }
        if (term instanceof Term.Forall forall) {
            return !forall.variables().contains(name) && mentions(forall.body(), name);
        }
        if (term instanceof Term.Exists exists) {
            return !exists.variables().contains(name) && mentions(exists.body(), name);
        }
        if (term instanceof Term.Choice choice) {
            return !choice.variable().equals(name) && mentions(choice.body(), name);
        }
        if (term instanceof Term.Lambda lambda) {
            return !lambda.variables().contains(name) && mentions(lambda.body(), name);
        }
        if (term instanceof Term.Let let) {
            return mentions(let.value(), name) || (!let.variable().equals(name) && mentions(let.body(), name));
        }
        if (term instanceof Term.ListTerm list) {
            return list.elements().stream().anyMatch(e -> mentions(e, name));
        }
        if (term instanceof Term.Expr expr) {
            return expr.state().equals(name) || expressionMentions(expr.expression(), name);
        }
        return false;
    }

    private static boolean expressionMentions(IrExpr expr, String name) {
        if (expr instanceof IrExpr.At at) {
            return name.equals(at.getState()) || expressionMentions(at.getOperand(), name);
        }
        if (expr instanceof IrExpr.Binary binary) {
            return expressionMentions(binary.getLeft(), name) || expressionMentions(binary.getRight(), name);
        }
        if (expr instanceof IrExpr.Unary unary) {
            return expressionMentions(unary.getOperand(), name);
        }
        if (expr instanceof IrExpr.Cast cast) {
            return expressionMentions(cast.getOperand(), name);
        }
        return false;
    }

    static String smtSort(Sort sort) {
        return switch (sort) {
            case BOOL -> "Bool";
            case REAL -> "Real";
            case STATE -> "State";
            case STRING -> "String";
            case VAL -> "Val";
            case ACCESS -> "Access";
            case PATH -> "Path";
            case SCALE -> "Scale";
            case PRED1 -> "Pred1";
            case PRED2 -> "Pred2";
            default -> "Int";
        };
    }

    static Sort sortOf(IrType type) {
        if (type == null) {
            return Sort.INT;
        }
        if (type.isBool()) {
            return Sort.BOOL;
        }
        if (type.isFloating() || type == IrType.UNDEFINED_FLOAT) {
            return Sort.REAL;
        }
        if (type instanceof IrType.Builtin builtin) {
            return switch (builtin.kind()) {
                case UINT8, UINT16, UINT32, UINT64, TIME -> Sort.NAT;
                default -> Sort.INT;
            };
        }
        return Sort.INT;
    }

    // ------------------------------------------------------------------ program expressions

    /** A program expression evaluated in {@code state}, as IsabelleRenderer reads it. */
    String expression(IrExpr expr, String state) {
        if (expr instanceof IrExpr.Literal literal) {
            return literal(literal);
        }
        if (expr instanceof IrExpr.VarRef ref) {
            return "(" + projection(ref.getResultType()) + " (getVarVal " + state + " "
                    + string(ref.getName()) + " " + accessPath(ref, state) + "))";
        }
        if (expr instanceof IrExpr.At at) {
            if (at.getState() == null) {
                throw new IllegalStateException("unresolved pinned read: " + at);
            }
            return expression(at.getOperand(), symbol(at.getState()));
        }
        if (expr instanceof IrExpr.CheckState check) {
            String current = "(getPstate " + state + " " + string(check.getProcess()) + ")";
            String stop = "(= " + current + " \"stop\")";
            String error = "(= " + current + " \"error\")";
            return switch (check.getStatus()) {
                case STOP -> stop;
                case ERROR -> error;
                case INACTIVE -> "(or " + stop + " " + error + ")";
                case ACTIVE -> "(and (not " + stop + ") (not " + error + "))";
            };
        }
        if (expr instanceof IrExpr.Cast cast) {
            return cast(cast, state);
        }
        if (expr instanceof IrExpr.Unary unary) {
            String operand = expression(unary.getOperand(), state);
            Sort sort = sortOf(unary.getOperand().getResultType());
            return switch (unary.getOp()) {
                case NOT -> "(not " + operand + ")";
                case PLUS -> operand;
                case NEG -> "(- " + operand + ")";
                case BIT_NOT -> sort == Sort.NAT
                        ? "(natMinus " + complementBase(unary.getOperand().getResultType()) + " " + operand + ")"
                        : "(- (- 1) " + operand + ")";
            };
        }
        if (expr instanceof IrExpr.Binary binary) {
            return binary(binary, state);
        }
        if (expr instanceof IrExpr.Assign assign) {
            return expression(assign.getValue(), state);
        }
        if (expr instanceof IrExpr.IncDec incDec) {
            String target = expression(incDec.getTarget(), state);
            Sort sort = sortOf(incDec.getTarget().getResultType());
            String one = sort == Sort.REAL ? "1.0" : "1";
            if (incDec.getOp() == IrExpr.IncDecOp.INCREMENT) {
                return "(+ " + target + " " + one + ")";
            }
            return sort == Sort.NAT ? "(natMinus " + target + " 1)" : "(- " + target + " " + one + ")";
        }
        if (expr instanceof IrExpr.Call call) {
            return call(call, state);
        }
        throw new Untranslatable("no SMT reading of " + expr.getClass().getSimpleName());
    }

    /** An expression's value as a {@code Val}, in the constructor its type maps onto. */
    String value(IrExpr expr, IrType type, String state) {
        String rendered = expression(expr, state);
        Sort actual = sortOf(expr.getResultType());
        if (sortOf(type) == Sort.REAL && (actual == Sort.INT || actual == Sort.NAT)) {
            // Integer literals can take their type from the declaration, but ValReal needs a Real argument.
            rendered = "(to_real " + rendered + ")";
        }
        return "(" + constructor(type) + " " + rendered + ")";
    }

    private String binary(IrExpr.Binary binary, String state) {
        String left = expression(binary.getLeft(), state);
        String right = expression(binary.getRight(), state);
        Sort sort = join(sortOf(binary.getLeft().getResultType()), sortOf(binary.getRight().getResultType()));
        return switch (binary.getOp()) {
            case ADD -> "(+ " + left + " " + right + ")";
            case SUB -> sort == Sort.NAT ? "(natMinus " + left + " " + right + ")" : "(- " + left + " " + right + ")";
            case MUL -> "(* " + left + " " + right + ")";
            case DIV -> sort == Sort.REAL ? "(isaRealDiv " + left + " " + right + ")" : "(isaDiv " + left + " " + right + ")";
            case MOD -> "(isaMod " + left + " " + right + ")";
            case SHL -> "(shiftLeft " + left + " " + right + ")";
            case SHR -> "(shiftRight " + left + " " + right + ")";
            case BIT_AND -> "(bitAnd " + left + " " + right + ")";
            case BIT_OR -> "(bitOr " + left + " " + right + ")";
            case BIT_XOR -> "(bitXor " + left + " " + right + ")";
            case LT -> "(< " + left + " " + right + ")";
            case GT -> "(> " + left + " " + right + ")";
            case LE -> "(<= " + left + " " + right + ")";
            case GE -> "(>= " + left + " " + right + ")";
            case EQ -> "(= " + left + " " + right + ")";
            case NE -> "(not (= " + left + " " + right + "))";
            case AND -> "(and " + left + " " + right + ")";
            case OR -> "(or " + left + " " + right + ")";
        };
    }

    private String cast(IrExpr.Cast cast, String state) {
        String operand = expression(cast.getOperand(), state);
        Sort from = sortOf(cast.getPreType());
        Sort to = sortOf(cast.getTargetType());
        if (from == to) {
            return operand;
        }
        return switch (to) {
            case BOOL -> "(not (= " + operand + (from == Sort.REAL ? " 0.0))" : " 0))");
            case INT -> from == Sort.BOOL ? "(ite " + operand + " 1 0)"
                    : from == Sort.NAT ? operand : "(to_int " + operand + ")";
            case NAT -> from == Sort.BOOL ? "(ite " + operand + " 1 0)"
                    : from == Sort.INT ? "(isaNat " + operand + ")" : "(isaNat (to_int " + operand + "))";
            case REAL -> from == Sort.BOOL ? "(ite " + operand + " 1.0 0.0)" : "(to_real " + operand + ")";
            default -> operand;
        };
    }

    /**
     * A function the program declares and never defines: uninterpreted here, as it is in
     * Isabelle, where it is a free name.
     */
    private String call(IrExpr.Call call, String state) {
        String name = "fn_" + call.getFunction();
        if (!functionDeclarations.containsKey(name)) {
            StringJoiner sorts = new StringJoiner(" ");
            call.getArguments().forEach(a -> sorts.add(smtSort(sortOf(a.getResultType()))));
            functionDeclarations.put(name, "(declare-fun " + symbol(name) + " (" + sorts + ") "
                    + smtSort(sortOf(call.getResultType())) + ")");
        }
        if (call.getArguments().isEmpty()) {
            return symbol(name);
        }
        StringJoiner rendered = new StringJoiner(" ", "(" + symbol(name) + " ", ")");
        call.getArguments().forEach(a -> rendered.add(expression(a, state)));
        return rendered.toString();
    }

    private String literal(IrExpr.Literal literal) {
        Sort sort = sortOf(literal.getResultType());
        return switch (literal.getKind()) {
            case BOOL -> literal.getText().equals("true") ? "true" : "false";
            case INTEGER -> number(Long.toString(IsabelleRenderer.parseInteger(literal.getText())), sort);
            case FLOAT -> number(decimal(literal.getText()), Sort.REAL);
            case TIME -> number(Long.toString(IsabelleRenderer.parseTimeMillis(literal.getText())), sort);
        };
    }

    /** How long a timeout lasts: a literal, or a named constant read at the final state. */
    String duration(TimeRef duration, String finalState) {
        return switch (duration.getKind()) {
            case TIME_LITERAL -> Long.toString(IsabelleRenderer.parseTimeMillis(duration.getText()));
            case INTEGER -> Long.toString(IsabelleRenderer.parseInteger(duration.getText()));
            case NAME -> "(theNat (getVarVal " + finalState + " " + string(duration.getText()) + " pnil))";
        };
    }

    private String accessPath(IrExpr.VarRef ref, String state) {
        String rendered = "pnil";
        List<IrExpr.Access> accesses = ref.getAccesses();
        for (int i = accesses.size() - 1; i >= 0; i--) {
            IrExpr.Access access = accesses.get(i);
            String element;
            if (access instanceof IrExpr.FieldAccess field) {
                element = "(AccessField " + string(field.getField()) + ")";
            } else {
                IrExpr index = ((IrExpr.IndexAccess) access).getIndex();
                String value = expression(index, state);
                element = "(AccessIndex " + switch (sortOf(index.getResultType())) {
                    case NAT -> value;
                    case BOOL -> "(ite " + value + " 1 0)";
                    case REAL -> "(isaNat (to_int " + value + "))";
                    default -> "(isaNat " + value + ")";
                } + ")";
            }
            rendered = "(pcons " + element + " " + rendered + ")";
        }
        return rendered;
    }

    String accessPathOf(IrExpr.VarRef ref, String state) {
        return accessPath(ref, state);
    }

    static String projection(IrType type) {
        return switch (sortOf(type)) {
            case BOOL -> "theBool";
            case NAT -> "theNat";
            case REAL -> "theReal";
            default -> "theInt";
        };
    }

    static String constructor(IrType type) {
        return switch (sortOf(type)) {
            case BOOL -> "ValBool";
            case NAT -> "ValNat";
            case REAL -> "ValReal";
            default -> "ValInt";
        };
    }

    private static String complementBase(IrType type) {
        if (type instanceof IrType.Builtin builtin) {
            return switch (builtin.kind()) {
                case UINT8 -> "255";
                case UINT16 -> "65535";
                case UINT32 -> "4294967295";
                default -> "18446744073709551615";
            };
        }
        return "18446744073709551615";
    }

    // ------------------------------------------------------------------ lexical

    private static String numeral(String text, Sort expected) {
        return number(text, expected);
    }

    /** A number in the sort the context wants: SMT-LIB does not mix Int and Real literals. */
    private static String number(String text, Sort sort) {
        boolean negative = text.startsWith("-");
        String digits = negative ? text.substring(1) : text;
        if (sort == Sort.REAL && !digits.contains(".")) {
            digits = digits + ".0";
        }
        return negative ? "(- " + digits + ")" : digits;
    }

    private static String decimal(String text) {
        String cleaned = text.replaceAll("[fFlL]$", "");
        try {
            String plain = new BigDecimal(cleaned).toPlainString();
            return plain.contains(".") ? plain : plain + ".0";
        } catch (NumberFormatException e) {
            throw new Untranslatable("cannot read the number " + text);
        }
    }

    static String string(String text) {
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    /** A name as an SMT symbol, quoted when it is not a simple one. */
    static String symbol(String name) {
        return SIMPLE_SYMBOL.matcher(name).matches() ? name : "|" + name.replace("|", "_") + "|";
    }
}
