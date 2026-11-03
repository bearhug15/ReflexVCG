package su.nsk.iae.reflex.incremental;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The names a condition's proof refers to, as they were when it was written and as they are
 * now - so a proof can follow its condition through an edit that renames them.
 *
 * <p>Three kinds of name move:
 *
 * <ul>
 *   <li><em>definitions</em> - requirements are numbered by their place among those of the
 *       same scope, so one added in front renames the ones after it. A definition whose text
 *       is unchanged but whose name is new is found by its hash: {@code req_2} is now
 *       {@code req_3}, and so are {@code req_2_def}, {@code base_req_2} and
 *       {@code part_req_2};</li>
 *   <li><em>states</em> - they are numbered along the path, so one statement more in front
 *       shifts every one after it: {@code st5} is now {@code st6};</li>
 *   <li><em>hypothesis labels</em>, which are made of those: {@code st5_condition_0} is now
 *       {@code st6_condition_1}.</li>
 * </ul>
 *
 * <p>States and labels are found by aligning the old hypotheses with the new, each written
 * with its state names and counters left out, as a longest common subsequence: two aligned
 * hypotheses say the same of corresponding states, and their state names, in order, pair
 * up. A name paired with two different names is dropped. Applying a renaming rewrites every
 * whole identifier at once, so {@code st5 -> st6} and {@code st6 -> st7} do not chain.
 *
 * <p>A renaming is a guess at which old name is which new one. Applied to a proof it is
 * exact only when the renamed hypotheses are all among the new ones, which is what
 * {@link ProofKeeper} checks before it keeps a proof without asking Isabelle; elsewhere it
 * only proposes a candidate, which Isabelle accepts or not.
 */
public final class ProofRenaming {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_']*");
    /** A state name, also where it begins a label: the {@code st5} of {@code st5_state}. */
    private static final Pattern STATE = Pattern.compile("(?<![A-Za-z0-9_'])st\\d+(?![0-9])");

    private ProofRenaming() {
    }

    /**
     * Definitions that moved: an old name whose text now stands under another name, and is
     * not what the old name holds now.
     */
    public static Map<String, String> definitions(Map<String, String> before, Map<String, String> now) {
        Map<String, String> byHash = new LinkedHashMap<>();
        now.forEach((name, hash) -> byHash.putIfAbsent(hash, name));
        Map<String, String> renamed = new LinkedHashMap<>();
        before.forEach((name, hash) -> {
            if (hash.equals(now.get(name))) {
                return;
            }
            String moved = byHash.get(hash);
            if (moved != null && !moved.equals(name) && !hash.equals(before.get(moved))) {
                renamed.put(name, moved);
            }
        });
        return renamed;
    }

    /**
     * Every name to rewrite: the moved definitions and the facts named after them, and the
     * states and labels found by aligning the old hypotheses with the new.
     *
     * @param before hypotheses as {@code label:"text"}, from the old file
     * @param now    the same, now
     */
    public static Map<String, String> of(Map<String, String> definitions, List<String> before, List<String> now) {
        Map<String, String> renaming = new LinkedHashMap<>();
        definitions.forEach((old, moved) -> {
            renaming.put(old, moved);
            renaming.put(old + "_def", moved + "_def");
            renaming.put("base_" + old, "base_" + moved);
            renaming.put("part_" + old, "part_" + moved);
        });
        List<String> oldLines = new ArrayList<>();
        before.forEach(line -> oldLines.add(apply(line, renaming)));

        Map<String, String> found = new LinkedHashMap<>();
        java.util.Set<String> conflicting = new java.util.HashSet<>();
        for (int[] pair : align(oldLines, now)) {
            String old = oldLines.get(pair[0]);
            String fresh = now.get(pair[1]);
            pairUp(label(old), label(fresh), found, conflicting);
            List<String> oldStates = states(old);
            List<String> newStates = states(fresh);
            for (int i = 0; i < Math.min(oldStates.size(), newStates.size()); i++) {
                pairUp(oldStates.get(i), newStates.get(i), found, conflicting);
            }
        }
        conflicting.forEach(found::remove);
        found.forEach((old, fresh) -> {
            if (!old.equals(fresh)) {
                renaming.putIfAbsent(old, fresh);
            }
        });
        return renaming;
    }

    /**
     * The labels of the new hypotheses nothing old aligns with: what an edit inserted, which
     * an old proof that names its facts does not know to use.
     */
    public static List<String> inserted(Map<String, String> definitions, List<String> before, List<String> now) {
        Map<String, String> renaming = new LinkedHashMap<>();
        definitions.forEach((old, moved) -> renaming.put("base_" + old, "base_" + moved));
        List<String> oldLines = new ArrayList<>();
        before.forEach(line -> oldLines.add(apply(line, renaming)));
        java.util.Set<Integer> aligned = new java.util.HashSet<>();
        align(oldLines, now).forEach(pair -> aligned.add(pair[1]));
        List<String> labels = new ArrayList<>();
        for (int j = 0; j < now.size(); j++) {
            if (!aligned.contains(j)) {
                labels.add(label(now.get(j)));
            }
        }
        return labels;
    }

    private static void pairUp(String old, String fresh, Map<String, String> found, java.util.Set<String> conflicting) {
        String earlier = found.putIfAbsent(old, fresh);
        if (earlier != null && !earlier.equals(fresh)) {
            conflicting.add(old);
        }
    }

    /** A text with every whole identifier the renaming names replaced, all at once. */
    public static String apply(String text, Map<String, String> renaming) {
        if (renaming.isEmpty()) {
            return text;
        }
        Matcher matcher = IDENTIFIER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String replacement = renaming.getOrDefault(matcher.group(), matcher.group());
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** The label of a hypothesis line {@code label:"text"}. */
    private static String label(String line) {
        int colon = line.indexOf(":\"");
        return colon < 0 ? line : line.substring(0, colon);
    }

    private static List<String> states(String line) {
        List<String> states = new ArrayList<>();
        Matcher matcher = STATE.matcher(line);
        while (matcher.find()) {
            states.add(matcher.group());
        }
        return states;
    }

    /** A hypothesis without what moves when the path does: state names and counters. */
    private static String shape(String line) {
        return Canonical.withCanonicalBoundNames(STATE.matcher(line).replaceAll("st#"))
                .replaceAll("_(condition|timeout|assume|state)_?\\d*", "_$1#");
    }

    /** Pairs of aligned positions, old then new, by longest common subsequence of shapes. */
    static List<int[]> align(List<String> before, List<String> now) {
        String[] a = before.stream().map(ProofRenaming::shape).toArray(String[]::new);
        String[] b = now.stream().map(ProofRenaming::shape).toArray(String[]::new);
        int[][] common = new int[a.length + 1][b.length + 1];
        for (int i = a.length - 1; i >= 0; i--) {
            for (int j = b.length - 1; j >= 0; j--) {
                common[i][j] = a[i].equals(b[j]) ? common[i + 1][j + 1] + 1
                        : Math.max(common[i + 1][j], common[i][j + 1]);
            }
        }
        List<int[]> pairs = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < a.length && j < b.length) {
            if (a[i].equals(b[j])) {
                pairs.add(new int[]{i++, j++});
            } else if (common[i + 1][j] >= common[i][j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        return pairs;
    }
}
