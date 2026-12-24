import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares that a test makes, on purpose, a Slack call that test mode refuses: {@link SlackRefusalGuard} lets the
 * test's refusals pass, and fails the test if it makes none, so the allowance cannot outlive its reason (JF-1457).
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ExpectsSlackRefusals {}
