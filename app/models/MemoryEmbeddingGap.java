package models;

/** Why a stored memory has no current vector (JF-1793). A memory that has one, or that nothing has tried, has no gap. */
public enum MemoryEmbeddingGap {
    /** The last attempt failed, and the next start tries again. */
    DUE,
    /** The model embeds other texts but not this one. Only a new text, another model or Re-embed now tries it again. */
    REFUSED
}
