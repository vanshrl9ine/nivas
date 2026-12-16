package com.nivas.migration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.stereotype.Component;

import com.nivas.common.Slugs;

/**
 * Runs just before {@code V6__scope_keys_to_slugs} (B1-W1-11, B2-W1-6) and
 * stops the migration with a clear message when rewriting scope keys to slugs
 * would put two ACTIVE placements on the same slot for overlapping dates, for
 * example one keyed {@code new delhi} and one {@code new-delhi}. Without it V6
 * would fail on the exclusion constraint with only a database error.
 *
 * <p>It is a callback rather than part of V6 so V6's checksum, already applied
 * on integrated databases, does not change. It computes the keys V6 will
 * write the same way: {@link Slugs#slugify} (V6's {@code v6_slug}), then, for a
 * locality surface, the listing's global locality slug when the key was its
 * bare name.
 */
@Component
public class ScopeKeyCollisionCheck implements Callback {

    static final MigrationVersion V6 = MigrationVersion.fromVersion("6");

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_EACH_MIGRATE;
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
        return true;
    }

    @Override
    public void handle(Event event, Context context) {
        if (context.getMigrationInfo() == null || !V6.equals(context.getMigrationInfo().getVersion())) {
            return;
        }
        List<String> collisions;
        try {
            collisions = collisions(context.getConnection());
        } catch (SQLException ex) {
            throw new FlywayException("Could not check scope keys before V6: " + ex.getMessage(), ex);
        }
        if (!collisions.isEmpty()) {
            throw new FlywayException("V6 would give two ACTIVE placements the same slot: their scope keys are "
                    + "spelled differently but become the same slug. Cancel or move one of each pair, then run "
                    + "the migration again. " + String.join("; ", collisions));
        }
    }

    @Override
    public String getCallbackName() {
        return "scope-key-collision-check";
    }

    private record Row(String id, String surface, String scopeType, String key, String target, int slot,
            LocalDate startsOn, LocalDate endsOn) {
    }

    static List<String> collisions(Connection connection) throws SQLException {
        Map<String, List<Row>> bySlot = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT p.id, p.surface, s.scope_type, p.scope_key, p.slot_index, p.starts_on, p.ends_on,
                       r.city, r.locality_slug
                FROM placements p
                JOIN placement_surfaces s ON s.code = p.surface
                LEFT JOIN listing_ref r ON r.id = p.property_id
                WHERE p.status = 'ACTIVE' AND p.scope_key <> ''
                """);
                ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                String key = rs.getString("scope_key");
                String target = Slugs.slugify(key);
                String city = rs.getString("city");
                String localitySlug = rs.getString("locality_slug");
                if ("LOCALITY".equals(rs.getString("scope_type")) && city != null && localitySlug != null
                        && localitySlug.equals(Slugs.slugify(city) + "-" + target)) {
                    target = localitySlug;
                }
                Row row = new Row(rs.getString("id"), rs.getString("surface"), rs.getString("scope_type"), key,
                        target, rs.getInt("slot_index"), rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate());
                bySlot.computeIfAbsent(row.surface() + "|" + row.target() + "|" + row.slot(), k -> new ArrayList<>())
                        .add(row);
            }
        }
        List<String> found = new ArrayList<>();
        for (List<Row> rows : bySlot.values()) {
            for (int i = 0; i < rows.size(); i++) {
                for (int j = i + 1; j < rows.size(); j++) {
                    Row a = rows.get(i);
                    Row b = rows.get(j);
                    boolean overlap = a.startsOn().isBefore(b.endsOn()) && b.startsOn().isBefore(a.endsOn());
                    if (overlap && !Objects.equals(a.key(), b.key())) {
                        found.add("%s slot %d: placement %s ('%s') and %s ('%s') both become '%s'".formatted(
                                a.surface(), a.slot(), a.id(), a.key(), b.id(), b.key(), a.target()));
                    }
                }
            }
        }
        return found;
    }
}
