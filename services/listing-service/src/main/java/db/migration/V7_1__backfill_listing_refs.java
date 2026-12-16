package db.migration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Brings listings created before round 2 up to the V6/V7 rules (BE1-03):
 * <ol>
 * <li>a city that the registry knows under another spelling ({@code bengaluru},
 * {@code Bangalore}, {@code " Pune "}) is rewritten to the canonical name and
 * the registry's state; a city it does not know is left alone and listed in
 * the log, for a person to decide;</li>
 * <li>a closed listing without a closed time gets its last update time, the
 * best record there is of when it closed;</li>
 * <li>every listing without a ref gets one, in batches of {@value #BATCH};</li>
 * <li>{@code public_ref} becomes NOT NULL.</li>
 * </ol>
 * Idempotent: each step only touches rows that still need it, so running it
 * again changes nothing. Search learns of the new refs and slugs from the index
 * rebuild that follows (docs/runbooks/launch-backfill.md), not from events.
 */
public class V7_1__backfill_listing_refs extends BaseJavaMigration {

    private static final Logger log = LoggerFactory.getLogger(V7_1__backfill_listing_refs.class);

    static final int BATCH = 500;

    /** What one run changed; {@code unmatchedCities} maps each unknown city to its listing count. */
    public record Result(int canonicalised, int closedAt, int refs, Map<String, Integer> unmatchedCities) {
    }

    @Override
    public void migrate(Context context) throws Exception {
        Result result = backfill(context.getConnection());
        log.info("Listing backfill: {} cities canonicalised, {} closed times set, {} refs assigned",
                result.canonicalised(), result.closedAt(), result.refs());
        result.unmatchedCities().forEach((city, count) -> log.warn(
                "Listing backfill: city '{}' is not in the registry ({} listings); left as it is", city, count));
    }

    public static Result backfill(Connection connection) throws SQLException {
        int canonicalised = canonicaliseCities(connection);
        Map<String, Integer> unmatched = unmatchedCities(connection);
        int closedAt = update(connection, """
                UPDATE properties SET closed_at = updated_at
                WHERE closed_at IS NULL AND status IN ('SOLD', 'RENTED', 'ARCHIVED', 'EXPIRED')
                """);
        int refs = assignRefs(connection);
        update(connection, "ALTER TABLE properties ALTER COLUMN public_ref SET NOT NULL");
        return new Result(canonicalised, closedAt, refs, unmatched);
    }

    /**
     * The registry city each listing's city names: the slug of the text, its
     * name in any case, or an alias. Only rows whose stored spelling differs
     * are written.
     */
    private static int canonicaliseCities(Connection connection) throws SQLException {
        return update(connection, """
                WITH matched AS (
                    SELECT p.id, c.name, c.state
                    FROM properties p
                    JOIN LATERAL (
                        SELECT c.name, c.state FROM cities c
                        WHERE c.slug = place_slug(p.city)
                           OR lower(c.name) = lower(trim(p.city))
                           OR c.id = (SELECT r.target_id FROM place_slug_redirects r
                                      WHERE r.kind = 'CITY' AND r.old_city_slug = place_slug(p.city))
                        ORDER BY (c.slug = place_slug(p.city)) DESC
                        LIMIT 1
                    ) c ON true
                    WHERE p.city IS DISTINCT FROM c.name OR p.state IS DISTINCT FROM c.state
                )
                UPDATE properties p SET city = m.name, state = m.state
                FROM matched m
                WHERE p.id = m.id
                """);
    }

    private static Map<String, Integer> unmatchedCities(Connection connection) throws SQLException {
        Map<String, Integer> unmatched = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                        SELECT p.city, count(*) AS listings FROM properties p
                        WHERE NOT EXISTS (SELECT 1 FROM cities c WHERE c.name = p.city)
                        GROUP BY p.city ORDER BY p.city
                        """)) {
            while (rows.next()) {
                unmatched.put(rows.getString("city"), rows.getInt("listings"));
            }
        }
        return unmatched;
    }

    private static int assignRefs(Connection connection) throws SQLException {
        int assigned = 0;
        while (true) {
            List<UUID> batch = new ArrayList<>(BATCH);
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id FROM properties WHERE public_ref IS NULL ORDER BY id LIMIT " + BATCH)) {
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        batch.add(rows.getObject("id", UUID.class));
                    }
                }
            }
            if (batch.isEmpty()) {
                return assigned;
            }
            Set<String> usedHere = new HashSet<>();
            try (PreparedStatement taken = connection.prepareStatement(
                    "SELECT 1 FROM properties WHERE public_ref = ?");
                    PreparedStatement write = connection.prepareStatement(
                            "UPDATE properties SET public_ref = ? WHERE id = ? AND public_ref IS NULL")) {
                for (UUID id : batch) {
                    String ref = unusedRef(candidate -> usedHere.contains(candidate)
                            || exists(taken, candidate));
                    usedHere.add(ref);
                    write.setString(1, ref);
                    write.setObject(2, id);
                    write.addBatch();
                }
                for (int count : write.executeBatch()) {
                    assigned += Math.max(count, 0);
                }
            }
        }
    }

    private static boolean exists(PreparedStatement taken, String ref) {
        try {
            taken.setString(1, ref);
            try (ResultSet rows = taken.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not check listing ref", e);
        }
    }

    private static int update(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            return statement.executeUpdate(sql);
        }
    }

    // The ref generator as it was when this migration was written, copied here so
    // the migration never changes behaviour when the application's ListingRefs
    // does (B1-W1-6): 8 characters of Crockford-style base32, 3 attempts.
    private static final String REF_ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz";
    private static final int REF_LENGTH = 8;
    private static final int REF_ATTEMPTS = 3;
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    private static String unusedRef(java.util.function.Predicate<String> taken) {
        for (int attempt = 0; attempt < REF_ATTEMPTS; attempt++) {
            char[] ref = new char[REF_LENGTH];
            for (int i = 0; i < REF_LENGTH; i++) {
                ref[i] = REF_ALPHABET.charAt(RANDOM.nextInt(REF_ALPHABET.length()));
            }
            String candidate = new String(ref);
            if (!taken.test(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("No free listing ref after " + REF_ATTEMPTS + " attempts");
    }
}
