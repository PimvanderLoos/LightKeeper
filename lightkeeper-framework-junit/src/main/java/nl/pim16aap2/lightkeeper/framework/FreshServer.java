package nl.pim16aap2.lightkeeper.framework;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marker annotation that forces a fresh server process for an individual test method.
 *
 * <p>In an ordinary (unannotated) test class, each annotated method closes any active class-shared server process and
 * starts a new process against the same class session, retaining its world and plugin data.
 *
 * <p>In a {@link ReusableServer}-annotated test class, each annotated method starts its own isolated fresh server
 * process and session without stopping or polluting the launch-scoped reusable server.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface FreshServer
{
}
