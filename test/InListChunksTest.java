import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.InListChunks;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

class InListChunksTest extends UnitTest {

    private static final int SIZE = InListChunks.SIZE;

    @Test
    void noItemsRunsNoLookup() {
        var calls = new ArrayList<List<Integer>>();

        assertEquals(List.of(), InListChunks.lookup(List.<Integer>of(), chunk -> record(calls, chunk)));
        assertEquals(List.of(), calls);
    }

    @Test
    void oneItemIsOneChunk() {
        var calls = new ArrayList<List<Integer>>();

        assertEquals(List.of("0"), InListChunks.lookup(List.of(0), chunk -> record(calls, chunk)));
        assertEquals(List.of(List.of(0)), calls);
    }

    @Test
    void aFullChunkIsOneLookup() {
        var calls = new ArrayList<List<Integer>>();

        assertEquals(strings(0, SIZE), InListChunks.lookup(items(SIZE), chunk -> record(calls, chunk)));
        assertEquals(List.of(items(SIZE)), calls);
    }

    @Test
    void oneItemPastAChunkIsASecondLookupOfThatItem() {
        var calls = new ArrayList<List<Integer>>();

        assertEquals(strings(0, SIZE + 1), InListChunks.lookup(items(SIZE + 1), chunk -> record(calls, chunk)));
        assertEquals(List.of(items(SIZE), List.of(SIZE)), calls);
    }

    @Test
    void everyItemIsLookedUpOnceInOrderAndTheAnswersKeepThatOrder() {
        var calls = new ArrayList<List<Integer>>();

        var answers = InListChunks.lookup(items(2 * SIZE + 1), chunk -> record(calls, chunk));

        assertEquals(strings(0, 2 * SIZE + 1), answers);
        assertEquals(List.of(range(0, SIZE), range(SIZE, 2 * SIZE), List.of(2 * SIZE)), calls);
    }

    private static List<String> record(List<List<Integer>> calls, List<Integer> chunk) {
        calls.add(List.copyOf(chunk));
        return chunk.stream().map(String::valueOf).toList();
    }

    private static List<Integer> items(int n) {
        return range(0, n);
    }

    private static List<Integer> range(int from, int to) {
        return IntStream.range(from, to).boxed().toList();
    }

    private static List<String> strings(int from, int to) {
        return IntStream.range(from, to).mapToObj(String::valueOf).toList();
    }
}
