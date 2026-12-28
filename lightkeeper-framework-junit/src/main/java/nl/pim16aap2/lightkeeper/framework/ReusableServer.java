package nl.pim16aap2.lightkeeper.framework;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Opt-in marker annotation that allows a test class to reuse a launch-scoped LightKeeper server process across
 * compatible {@code @ReusableServer} test classes in the same JUnit launch.
 *
 * <p>Unannotated test classes remain isolated with their own private server process and session. Classes annotated
 * with {@code @ReusableServer} share one running server process per compatible prepared runtime or explicit runtime
 * manifest within the JUnit launch, while method-scoped and class-scoped synthetic players as well as captured
 * server errors are cleaned up between tests and classes. The shared server is shut down when the JUnit launch ends.
 *
 * <p>Because {@code @ReusableServer} classes share live world and server state, reserve it for well-behaved tests
 * that run sequentially and do not rely on a clean server boot or mutate global server lifecycle. Keep parallel
 * classes and destructive lifecycle tests unannotated.
 *
 * <p>A {@link FreshServer}-annotated test method inside a {@code @ReusableServer} class receives its own isolated
 * fresh server process and session without stopping or polluting the shared reusable server.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ReusableServer
{
}
