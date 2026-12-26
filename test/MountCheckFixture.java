import tools.LockedMountCheck;

import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** For a test that pins a confined Linux command's whole argv and not the check ahead of the command. */
final class MountCheckFixture {

    private MountCheckFixture() {}

    /** {@code argv} without the check ({@link LockedMountCheck}), which must go ahead of its command, once. */
    static List<String> withoutCheck(List<String> argv) {
        assertEquals(1, Collections.frequency(argv, LockedMountCheck.MOUNTS), "one check goes ahead of the command: " + argv);
        var shell = argv.indexOf(LockedMountCheck.MOUNTS) - 5;
        var command = shell + 4 + Integer.parseInt(argv.get(shell + 6));
        return Stream.concat(argv.subList(0, shell).stream(), argv.subList(command, argv.size()).stream()).toList();
    }
}
