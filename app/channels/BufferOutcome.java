package channels;

/** What a Telegram inbound buffer did with a message it was offered. */
public enum BufferOutcome {
    /** Handed on at once, through the dispatcher it came with. */
    PASSED,
    /** Held in a new bucket, which its dispatcher hands on when the bucket flushes. */
    OPENED,
    /** Merged into a bucket an earlier message opened; its own dispatcher never runs. */
    JOINED
}
