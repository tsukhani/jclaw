import jakarta.persistence.metamodel.EntityType;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.JPA;
import services.Tx;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The second-level-cached types whose rows the database's {@code ON DELETE CASCADE} removes with another's. It deletes
 * them without Hibernate, which evicts nothing for them, so a delete that relies on it must evict each of these itself
 * (JF-905).
 */
public final class CascadeCachedTypes {

    private CascadeCachedTypes() {}

    /** The simple names, sorted, of the cached types a delete of a {@code root} row reaches, {@code root}'s own left out. */
    public static List<String> reachedFrom(Class<?> root) {
        var entities = Tx.run(() -> JPA.em().getMetamodel().getEntities()).stream()
                .<Class<?>>map(EntityType::getJavaType).toList();
        var reached = new HashSet<Class<?>>(Set.of(root));
        for (boolean grew = true; grew; ) {
            grew = false;
            for (var type : entities) {
                if (!reached.contains(type) && cascadeParents(type).stream().anyMatch(reached::contains)) {
                    reached.add(type);
                    grew = true;
                }
            }
        }
        return reached.stream().filter(type -> type != root && type.isAnnotationPresent(Cache.class))
                .map(Class::getSimpleName).sorted().toList();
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
