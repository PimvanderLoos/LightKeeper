package nl.pim16aap2.lightkeeper.framework.internal;

import org.jspecify.annotations.Nullable;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Tracks synthetic players and their resource scope for test lifecycle cleanup.
 */
@Singleton
final class PlayerScopeRegistry
{
    private static final System.Logger LOG = System.getLogger(PlayerScopeRegistry.class.getName());

    private final Map<UUID, ScopeBinding> createdPlayers = new ConcurrentHashMap<>();
    private final ThreadLocal<@Nullable String> activeClassExecutionId = new ThreadLocal<>();
    private final ThreadLocal<ScopeBinding> activeResourceScope = ThreadLocal.withInitial(ScopeBinding::classScope);

    @Inject
    PlayerScopeRegistry()
    {
    }

    void register(UUID playerId)
    {
        createdPlayers.put(playerId, activeResourceScope.get());
    }

    void unregister(UUID playerId)
    {
        createdPlayers.remove(playerId);
    }

    void beginClassScope(String classExecutionId)
    {
        final String resolvedClassExecutionId = validateExecutionId(classExecutionId, "classExecutionId");
        activeClassExecutionId.set(resolvedClassExecutionId);
        activeResourceScope.set(ScopeBinding.classScope(resolvedClassExecutionId));
    }

    void beginMethodScope(String methodExecutionId)
    {
        final String resolvedMethodExecutionId = validateExecutionId(methodExecutionId, "methodExecutionId");
        activeResourceScope.set(ScopeBinding.methodScope(activeClassExecutionId.get(), resolvedMethodExecutionId));
    }

    void beginMethodScope(String classExecutionId, String methodExecutionId)
    {
        final String resolvedClassExecutionId = validateExecutionId(classExecutionId, "classExecutionId");
        final String resolvedMethodExecutionId = validateExecutionId(methodExecutionId, "methodExecutionId");
        activeClassExecutionId.set(resolvedClassExecutionId);
        activeResourceScope.set(ScopeBinding.methodScope(resolvedClassExecutionId, resolvedMethodExecutionId));
    }

    void endMethodScope(String methodExecutionId, Consumer<UUID> playerRemover)
    {
        final String resolvedMethodExecutionId = validateExecutionId(methodExecutionId, "methodExecutionId");
        cleanupPlayersByScope(
            scopeBinding ->
                scopeBinding.scope() == ResourceScope.METHOD &&
                    resolvedMethodExecutionId.equals(scopeBinding.methodExecutionId()),
            playerRemover
        );
        final @Nullable String currentClassExecutionId = activeClassExecutionId.get();
        if (currentClassExecutionId == null)
        {
            activeResourceScope.remove();
        }
        else
        {
            activeResourceScope.set(ScopeBinding.classScope(currentClassExecutionId));
        }
    }

    void endClassScope(String classExecutionId, Consumer<UUID> playerRemover)
    {
        final String resolvedClassExecutionId = validateExecutionId(classExecutionId, "classExecutionId");
        cleanupPlayersByScope(
            scopeBinding -> resolvedClassExecutionId.equals(scopeBinding.classExecutionId()),
            playerRemover
        );
        clearThreadScope();
    }

    void invalidateClassScope(String classExecutionId)
    {
        final String resolvedClassExecutionId = validateExecutionId(classExecutionId, "classExecutionId");
        createdPlayers.entrySet().removeIf(
            entry -> resolvedClassExecutionId.equals(entry.getValue().classExecutionId())
        );
        clearThreadScope();
    }

    void clearThreadScope()
    {
        activeClassExecutionId.remove();
        activeResourceScope.remove();
    }

    void cleanupAll(Consumer<UUID> playerRemover)
    {
        cleanupPlayersByScope(scopeBinding -> true, playerRemover);
        clearThreadScope();
    }

    void invalidateAll()
    {
        createdPlayers.clear();
        clearThreadScope();
    }

    private void cleanupPlayersByScope(Predicate<ScopeBinding> scopeSelector, Consumer<UUID> playerRemover)
    {
        final Map<UUID, ScopeBinding> playerSnapshot = Map.copyOf(createdPlayers);
        for (final Map.Entry<UUID, ScopeBinding> entry : playerSnapshot.entrySet())
        {
            final UUID playerId = entry.getKey();
            final ScopeBinding scopeBinding = entry.getValue();
            if (!scopeSelector.test(scopeBinding))
                continue;
            try
            {
                playerRemover.accept(playerId);
            }
            catch (Exception exception)
            {
                LOG.log(
                    System.Logger.Level.WARNING,
                    "Failed to remove synthetic player from scope cleanup: " + playerId,
                    exception
                );
            }
            finally
            {
                createdPlayers.remove(playerId, scopeBinding);
            }
        }
    }

    private static String validateExecutionId(String executionId, String parameterName)
    {
        final String trimmedExecutionId =
            Objects.requireNonNull(executionId, parameterName + " may not be null.").trim();
        if (trimmedExecutionId.isEmpty())
            throw new IllegalArgumentException(parameterName + " may not be blank.");
        return trimmedExecutionId;
    }

    private record ScopeBinding(
        ResourceScope scope,
        @Nullable String classExecutionId,
        @Nullable String methodExecutionId)
    {
        private ScopeBinding
        {
            Objects.requireNonNull(scope, "scope may not be null.");
            if (scope == ResourceScope.CLASS && methodExecutionId != null)
                throw new IllegalArgumentException("methodExecutionId must be null for CLASS scope.");
            if (scope == ResourceScope.METHOD && methodExecutionId == null)
                throw new IllegalArgumentException("methodExecutionId may not be null for METHOD scope.");
        }

        private static ScopeBinding classScope()
        {
            return new ScopeBinding(ResourceScope.CLASS, null, null);
        }

        private static ScopeBinding classScope(String classExecutionId)
        {
            return new ScopeBinding(ResourceScope.CLASS, classExecutionId, null);
        }

        private static ScopeBinding methodScope(@Nullable String classExecutionId, String methodExecutionId)
        {
            return new ScopeBinding(ResourceScope.METHOD, classExecutionId, methodExecutionId);
        }
    }

    private enum ResourceScope
    {
        CLASS,
        METHOD
    }
}
