/**
 * The JPA entities and the plain types their columns use. Not {@code @NullMarked}, for good: JPA fills an entity's
 * fields after its constructor, so NullAway would report every column that is never null as unset
 * (docs/agents/nullness.md).
 */
package models;
