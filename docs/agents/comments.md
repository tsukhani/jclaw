# Comments: length and Javadoc

Read this before writing a comment longer than a line, or a Javadoc block. AGENTS.md holds the rule, the delete test and the examples.

**Length follows the code around it.** Match the density of the comments beside yours: a new entry in a list of one-line comments gets one line. A longer comment is right when each line carries something a reader would otherwise get wrong; one that needs a paragraph to justify a workaround usually means the code should change instead. In the prefix list JF-440 deleted (`managed-prefixes.ts`), `playwright.`, `jtokkit.` and `memory.` ran several lines because one was a deliberately-retained retired namespace and the other two covered keys written autonomously by a job — all genuinely surprising. Every ordinary entry beside them was a single line.

**Javadoc is held to the same bar.** Stating a public contract — parameters, return, thrown conditions, threading — earns its length. Prose rationale *inside* a Javadoc block does not: it faces the same delete test as any other comment, and a private helper usually needs no Javadoc at all. A ten-line block explaining why a two-line method exists is the same defect as a ten-line inline comment.

**Javadoc stays `/** */`.** Markdown doc comments (`///`, JEP 467) are not used, and no sweep converts to them (the operator, 2026-12-24): converting would touch nearly every file in `app/` and `test/` and change nothing a reader learns. A line comment starts with exactly `//`, since javadoc reads a `///` line as a doc comment (Sonar S7476).
