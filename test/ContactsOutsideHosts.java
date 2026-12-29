import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Declares that a test class contacts hosts outside this machine on purpose, and why: {@link OutsideCallGuard} lets it. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ContactsOutsideHosts {
    String value();
}
