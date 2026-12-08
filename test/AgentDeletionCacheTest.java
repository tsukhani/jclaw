import jakarta.persistence.Cache;
import jakarta.persistence.metamodel.EntityType;
import models.Agent;
import models.AgentToolConfig;
import models.ChannelConfig;
import models.Config;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentDeletionCascade;
import services.AgentService;
import services.ConfigService;
import services.Tx;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What an agent delete leaves in Hibernate's second-level cache (JF-905): the agents it does not delete, and the
 * cached types the delete does not reach, stay cached, while nothing it deletes, its config rows and the rows the
 * database cascade takes included, is still served from the cache afterwards.
 */
class AgentDeletionCacheTest extends UnitTest {

    private static Cache cache() {
        return Tx.run(() -> JPA.em().getEntityManagerFactory().getCache());
    }

    private static Agent create(String prefix) {
        return Tx.run(() -> AgentService.create(prefix + "-" + System.nanoTime(), "test-provider", "test-model"));
    }

    private static void delete(Long agentId) {
        Tx.run(() -> {
            Agent agent = Agent.findById(agentId);
            if (agent != null) AgentService.delete(agent);
        });
    }

    @Test
    void deletingAnAgentLeavesAnotherAgentInTheCache() {
        var kept = create("jf905-kept");
        var doomed = create("jf905-doomed");
        try {
            Tx.run(() -> Agent.findById(kept.id));
            assertTrue(cache().contains(Agent.class, kept.id), "the agent must be cached first, or this measures nothing");

            delete(doomed.id);

            assertTrue(cache().contains(Agent.class, kept.id));
            assertEquals(kept.name, Tx.run(() -> Agent.<Agent>findById(kept.id).name));
        } finally {
            delete(doomed.id);
            delete(kept.id);
        }
    }

    @Test
    void deletingAnAgentLeavesATypeItDoesNotReachInTheCache() {
        var doomed = create("jf905-doomed-other");
        var channel = Tx.run(() -> {
            var row = new ChannelConfig();
            row.channelType = "jf905-" + System.nanoTime();
            row.configJson = "{}";
            row.save();
            return row;
        });
        try {
            Tx.run(() -> ChannelConfig.findById(channel.id));
            assertTrue(cache().contains(ChannelConfig.class, channel.id),
                    "the row must be cached first, or this measures nothing");

            delete(doomed.id);

            assertTrue(cache().contains(ChannelConfig.class, channel.id));
        } finally {
            delete(doomed.id);
            Tx.run(() -> ChannelConfig.delete("id = ?1", channel.id));
        }
    }

    @Test
    void deletingAnAgentTakesItsConfigRowsOutOfTheCache() {
        var doomed = create("jf905-config");
        var key = "agent." + doomed.name + ".shell.bypassAllowlist";
        try {
            Tx.run(() -> ConfigService.set(key, "false"));
            Long configId = Tx.run(() -> Config.findByKey(key).id);
            Tx.run(() -> Config.findById(configId));
            assertTrue(cache().contains(Config.class, configId), "the row must be cached first, or this measures nothing");

            delete(doomed.id);

            assertFalse(cache().contains(Config.class, configId));
            assertNull(Tx.run(() -> Config.findById(configId)));
            assertNull(ConfigService.get(key));
        } finally {
            delete(doomed.id);
        }
    }

    @Test
    void deletingAParentTakesTheRowsItsCascadeDeletesOutOfTheCache() {
        var parent = create("jf905-parent");
        var child = create("jf905-child");
        try {
            Tx.run(() -> {
                Agent row = Agent.findById(child.id);
                row.parentAgent = Agent.findById(parent.id);
                row.save();
            });
            Long childToolRowId = Tx.run(() -> AgentToolConfig.findByAgentAndTool(Agent.findById(child.id), "browser").id);
            Tx.run(() -> Agent.findById(child.id));
            Tx.run(() -> AgentToolConfig.findById(childToolRowId));
            assertTrue(cache().contains(Agent.class, child.id), "the child must be cached first, or this measures nothing");
            assertTrue(cache().contains(AgentToolConfig.class, childToolRowId),
                    "the child's tool row must be cached first, or this measures nothing");

            delete(parent.id);

            assertFalse(cache().contains(Agent.class, child.id));
            assertFalse(cache().contains(AgentToolConfig.class, childToolRowId));
            assertNull(Tx.run(() -> Agent.findById(child.id)));
            assertNull(Tx.run(() -> AgentToolConfig.findById(childToolRowId)));
        } finally {
            delete(parent.id);
            delete(child.id);
        }
    }

    /**
     * The database deletes these rows without Hibernate, which evicts nothing for them: a cached type the cascade
     * reaches and {@link AgentDeletionCascade#CASCADE_CACHED_TYPES} leaves out stays cached after its rows are gone.
     */
    @Test
    void everyCachedTypeTheAgentCascadeReachesIsEvicted() {
        var entities = Tx.run(() -> JPA.em().getMetamodel().getEntities()).stream()
                .<Class<?>>map(EntityType::getJavaType).toList();
        var reached = new HashSet<Class<?>>(Set.of(Agent.class));
        for (boolean grew = true; grew; ) {
            grew = false;
            for (var type : entities) {
                if (!reached.contains(type) && cascadeParents(type).stream().anyMatch(reached::contains)) {
                    reached.add(type);
                    grew = true;
                }
            }
        }
        var cached = reached.stream()
                .filter(type -> type != Agent.class && type.isAnnotationPresent(org.hibernate.annotations.Cache.class))
                .map(Class::getSimpleName).sorted().toList();

        assertTrue(cached.size() >= 2, "the walk must still find the cascade's cached types; it found " + cached);
        assertEquals(cached, AgentDeletionCascade.CASCADE_CACHED_TYPES.stream().map(Class::getSimpleName).sorted().toList());
    }

    /** The entity types a row of {@code type} is deleted with, by an {@code ON DELETE CASCADE} foreign key. */
    private static List<Class<?>> cascadeParents(Class<?> type) {
        var parents = new ArrayList<Class<?>>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (var field : c.getDeclaredFields()) {
                var onDelete = field.getAnnotation(OnDelete.class);
                if (onDelete != null && onDelete.action() == OnDeleteAction.CASCADE) parents.add(field.getType());
            }
        }
        return parents;
    }
}
