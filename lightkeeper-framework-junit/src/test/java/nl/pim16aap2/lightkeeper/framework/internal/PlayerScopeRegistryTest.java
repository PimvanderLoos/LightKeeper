package nl.pim16aap2.lightkeeper.framework.internal;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class PlayerScopeRegistryTest
{
    @Test
    void endMethodScope_shouldRemoveOnlyMethodPlayersAndPreserveClassScopedPlayers()
    {
        // setup
        final PlayerScopeRegistry registry = new PlayerScopeRegistry();
        final UUID classPlayer = UUID.randomUUID();
        final UUID methodOnePlayer = UUID.randomUUID();
        final UUID methodTwoPlayer = UUID.randomUUID();
        final List<UUID> removed = new ArrayList<>();

        // execute
        registry.beginClassScope("class-a");
        registry.register(classPlayer);

        registry.beginMethodScope("class-a", "method-1");
        registry.register(methodOnePlayer);
        registry.endMethodScope("method-1", removed::add);

        final List<UUID> removedAfterMethodOne = List.copyOf(removed);

        registry.beginMethodScope("class-a", "method-2");
        registry.register(methodTwoPlayer);
        registry.endMethodScope("method-2", removed::add);

        final List<UUID> removedAfterMethodTwo = List.copyOf(removed);

        registry.endClassScope("class-a", removed::add);

        // verify
        assertThat(removedAfterMethodOne).containsExactly(methodOnePlayer);
        assertThat(removedAfterMethodTwo).containsExactly(methodOnePlayer, methodTwoPlayer);
        assertThat(removed).containsExactly(methodOnePlayer, methodTwoPlayer, classPlayer);
    }

    @Test
    void endClassScope_shouldRemoveClassAndStrayMethodPlayersOnlyForFinishedClass()
    {
        // setup
        final PlayerScopeRegistry registry = new PlayerScopeRegistry();
        final UUID classAPlayer = UUID.randomUUID();
        final UUID classAStrayMethodPlayer = UUID.randomUUID();
        final UUID classBPlayer = UUID.randomUUID();
        final List<UUID> removed = new ArrayList<>();

        registry.beginClassScope("class-a");
        registry.register(classAPlayer);
        registry.beginMethodScope("class-a", "method-1");
        registry.register(classAStrayMethodPlayer);
        registry.beginClassScope("class-b");
        registry.register(classBPlayer);

        // execute
        registry.endClassScope("class-a", removed::add);

        // verify
        assertThat(removed).containsExactlyInAnyOrder(classAPlayer, classAStrayMethodPlayer);
        removed.clear();
        registry.endClassScope("class-b", removed::add);
        assertThat(removed).containsExactly(classBPlayer);
    }

    @Test
    void endMethodScope_shouldRestoreClassScopeForAfterAllPlayers()
    {
        // setup
        final PlayerScopeRegistry registry = new PlayerScopeRegistry();
        final UUID methodPlayer = UUID.randomUUID();
        final UUID afterAllPlayer = UUID.randomUUID();
        final List<UUID> removed = new ArrayList<>();

        // execute
        registry.beginClassScope("class-a");
        registry.beginMethodScope("method-1");
        registry.register(methodPlayer);
        registry.endMethodScope("method-1", removed::add);
        registry.register(afterAllPlayer);
        registry.endClassScope("class-a", removed::add);

        // verify
        assertThat(removed).containsExactly(methodPlayer, afterAllPlayer);
    }

    @Test
    void invalidateClassScope_shouldDropTrackedPlayersWithoutInvokingRemover()
    {
        // setup
        final PlayerScopeRegistry registry = new PlayerScopeRegistry();
        final UUID classPlayer = UUID.randomUUID();
        final List<UUID> removed = new ArrayList<>();
        registry.beginClassScope("class-a");
        registry.register(classPlayer);

        // execute
        registry.invalidateClassScope("class-a");
        registry.cleanupAll(removed::add);

        // verify
        assertThat(removed).isEmpty();
    }

    @Test
    void beginClassScope_shouldRejectNullAndBlankIds()
    {
        // setup
        final PlayerScopeRegistry registry = new PlayerScopeRegistry();

        // execute + verify
        assertThatThrownBy(() -> registry.beginClassScope("   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("classExecutionId");
        assertThatThrownBy(() -> registry.endClassScope(" ", id ->
        {
        }))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("classExecutionId");
    }
}
