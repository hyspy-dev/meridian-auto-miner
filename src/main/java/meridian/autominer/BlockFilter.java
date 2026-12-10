package meridian.autominer;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import meridian.core.api.BlockView;

/**
 * Which blocks a job is for: the Mine list (empty: every block) less the Ignore list. An entry is a
 * block id ({@code Ore_Copper_Stone}), matched whole; {@code *} in one stands for any run of
 * characters ({@code *_Ore_*}, {@code Ore_*}). Case does not matter. A block in one of its states
 * ({@code *Furniture_Village_Brazier_State_Definitions_Off}) is matched by its block's id.
 *
 * <p>An ignored block is never broken - not as a target, not to get at one. With {@code through}
 * off a job breaks only its targets: one walled in by other blocks is left.
 */
record BlockFilter(List<String> mine, List<String> ignore, boolean through) {

    static final BlockFilter ANY = new BlockFilter(List.of(), List.of(), true);

    BlockFilter {
        mine = clean(mine);
        ignore = clean(ignore);
    }

    /** Whether the job is for every block there is: nothing listed to mine, nothing ignored. */
    boolean everything() {
        return mine.isEmpty() && ignore.isEmpty();
    }

    /** A block the job digs. */
    Predicate<BlockView> target() {
        List<Pattern> m = patterns(mine);
        List<Pattern> i = patterns(ignore);
        return t -> {
            String id = id(t);
            return id != null && !any(i, id) && (m.isEmpty() || any(m, id));
        };
    }

    /** A block the job may break to get at a target: any not ignored; with {@code through} off, targets only. */
    Predicate<BlockView> mayBreak() {
        List<Pattern> i = patterns(ignore);
        Predicate<BlockView> target = target();
        return t -> {
            String id = id(t);
            if (id == null) {
                return true;
            }
            return !any(i, id) && (through || target.test(t));
        };
    }

    /** The lists as one line for the status: {@code Ore_* - Rock_Stone}. */
    String describe() {
        String m = mine.isEmpty() ? "every block" : String.join(", ", mine);
        return ignore.isEmpty() ? m : m + " except " + String.join(", ", ignore);
    }

    /** A block type's id, its state's part taken off. */
    static String id(BlockView t) {
        if (t == null || t.name() == null) {
            return null;
        }
        String n = t.name();
        while (n.startsWith("*")) {
            n = n.substring(1);
        }
        int state = n.indexOf("_State_Definitions_");
        return state > 0 ? n.substring(0, state) : n;
    }

    private static boolean any(List<Pattern> patterns, String id) {
        for (Pattern p : patterns) {
            if (p.matcher(id).matches()) {
                return true;
            }
        }
        return false;
    }

    private static List<Pattern> patterns(List<String> entries) {
        List<Pattern> out = new ArrayList<>(entries.size());
        for (String e : entries) {
            out.add(Pattern.compile(globToRegex(e), Pattern.CASE_INSENSITIVE));
        }
        return out;
    }

    /** {@code *} for any run of characters, everything else as it is. */
    static String globToRegex(String glob) {
        StringBuilder re = new StringBuilder();
        int from = 0;
        for (int i = 0; i < glob.length(); i++) {
            if (glob.charAt(i) == '*') {
                if (i > from) {
                    re.append(Pattern.quote(glob.substring(from, i)));
                }
                re.append(".*");
                from = i + 1;
            }
        }
        if (from < glob.length()) {
            re.append(Pattern.quote(glob.substring(from)));
        }
        return re.toString();
    }

    private static List<String> clean(List<String> entries) {
        List<String> out = new ArrayList<>();
        if (entries != null) {
            for (String e : entries) {
                String s = e == null ? "" : e.strip();
                if (!s.isEmpty() && !out.contains(s)) {
                    out.add(s);
                }
            }
        }
        return List.copyOf(out);
    }

    /** Entries from a line: separated by commas or spaces. */
    static List<String> parse(String line) {
        List<String> out = new ArrayList<>();
        if (line != null) {
            for (String s : line.split("[,\\s]+")) {
                if (!s.isBlank()) {
                    out.add(s.strip());
                }
            }
        }
        return out;
    }

    @Override
    public String toString() {
        return describe();
    }
}
