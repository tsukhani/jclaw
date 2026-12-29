/** The note a model gets for an attached file it can open, spelled out once for the tests that compare whole prompts. */
public final class AttachedFileNoteFixture {

    private AttachedFileNoteFixture() {}

    public static String attachedFileNote(String filename, String path) {
        return "[Attached file: " + filename + " — in your workspace at \"" + path + "\". You have not seen what is in it:"
                + " open it with a tool before you answer about it, or say that you have not opened it.]";
    }
}
