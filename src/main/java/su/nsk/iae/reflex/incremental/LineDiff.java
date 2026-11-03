package su.nsk.iae.reflex.incremental;

import java.util.ArrayList;
import java.util.List;

/**
 * The lines one text has and another lacks, by longest common subsequence - enough to say
 * which statements of a condition were added, removed or changed.
 */
final class LineDiff {

    private LineDiff() {
    }

    /** {@code - line} for each line only {@code before} has, {@code + line} for each only {@code after} has. */
    static List<String> diff(String before, String after) {
        String[] a = before.split("\n");
        String[] b = after.split("\n");
        int[][] common = new int[a.length + 1][b.length + 1];
        for (int i = a.length - 1; i >= 0; i--) {
            for (int j = b.length - 1; j >= 0; j--) {
                common[i][j] = a[i].equals(b[j])
                        ? common[i + 1][j + 1] + 1
                        : Math.max(common[i + 1][j], common[i][j + 1]);
            }
        }
        List<String> lines = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < a.length || j < b.length) {
            if (i < a.length && j < b.length && a[i].equals(b[j])) {
                i++;
                j++;
            } else if (j < b.length && (i == a.length || common[i][j + 1] >= common[i + 1][j])) {
                lines.add("+ " + b[j++]);
            } else {
                lines.add("- " + a[i++]);
            }
        }
        return lines;
    }
}
