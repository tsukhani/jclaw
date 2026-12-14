package utils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Gatherers;

/**
 * A lookup whose JPQL binds a caller-sized list into {@code IN :ids}, run over that list {@link #SIZE} items at a
 * time. H2 2.5 finds the rows through the index, then checks each row against the bound list one parameter at a
 * time, so one statement costs its rows times its ids, the square of the ids when each id has rows of its own
 * (JF-1049: 515 ms for 1,037 conversations' message counts). In chunks it costs its rows times {@link #SIZE}.
 */
public final class InListChunks {

    /**
     * A larger chunk rechecks more per row and a smaller one runs more statements. On the JF-1049 seed the groups call
     * took 65–67 ms at 12 and 16, 68–69 at 20 and 73–77 at 32; 16 runs a quarter fewer statements than 12 (JF-1056).
     */
    public static final int SIZE = 16;

    private InListChunks() {}

    /** {@code lookup} run on each chunk of {@code items} in order, never on an empty one, and its answers in that order. */
    public static <T, R> List<R> lookup(List<T> items, Function<List<T>, ? extends List<R>> lookup) {
        var out = new ArrayList<R>();
        items.stream().gather(Gatherers.windowFixed(SIZE)).forEach(chunk -> out.addAll(lookup.apply(chunk)));
        return out;
    }
}
