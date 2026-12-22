package com.nivas.notification.preferences;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.delivery.DeletedRecipients;
import com.nivas.notification.template.NotificationCategory;

/**
 * Per-user, per-category channel choices (BE3-17, F-32, §3.16).
 *
 * <p>TRANSACTIONAL and SECURITY are locked on and never stored. The rest start
 * from {@link #defaults}: alerts and listing updates on, tips and offers off
 * (a marketing opt-in is never pre-ticked, DPDP), WhatsApp off everywhere. SMS
 * is not used for these categories at launch, so their {@code sms} is null.
 */
@Component
public class NotificationPreferences {

    /** One category's row, as the API shows it. Locked rows are always on. */
    public record CategoryPreference(String key, Boolean email, Boolean inApp, Boolean sms, Boolean whatsapp,
            boolean locked) {
    }

    static final List<NotificationCategory> LOCKED = List.of(NotificationCategory.TRANSACTIONAL,
            NotificationCategory.SECURITY);
    static final List<NotificationCategory> CHOOSABLE = List.of(NotificationCategory.ALERTS,
            NotificationCategory.LISTING_UPDATES, NotificationCategory.TIPS_AND_OFFERS);

    private final JdbcClient jdbc;
    private final Clock clock;
    private final DeletedRecipients deletedRecipients;

    public NotificationPreferences(JdbcClient jdbc, Clock clock, DeletedRecipients deletedRecipients) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.deletedRecipients = deletedRecipients;
    }

    static CategoryPreference defaults(NotificationCategory category) {
        boolean on = category != NotificationCategory.TIPS_AND_OFFERS;
        return new CategoryPreference(category.name(), on, on, null, false, false);
    }

    /** Every category, in the order the account page shows them. */
    public List<CategoryPreference> forUser(UUID userId) {
        Map<NotificationCategory, CategoryPreference> stored = stored(userId);
        List<CategoryPreference> all = new ArrayList<>();
        for (NotificationCategory category : CHOOSABLE) {
            all.add(stored.getOrDefault(category, defaults(category)));
        }
        for (NotificationCategory category : LOCKED) {
            all.add(new CategoryPreference(category.name(), true, true, null, false, true));
        }
        return all;
    }

    /**
     * Applies the choosable rows of {@code changes}; locked and unknown keys are
     * ignored, and a field left out keeps its current value. Turning WhatsApp on
     * records when (the consent, BE3-20). Nothing is stored for a deleted
     * account, whose old emails still carry unsubscribe links.
     */
    @Transactional
    public void update(UUID userId, List<CategoryPreference> changes) {
        if (deletedRecipients.contains(userId)) {
            return;
        }
        Map<NotificationCategory, CategoryPreference> current = stored(userId);
        for (CategoryPreference change : changes) {
            NotificationCategory category = choosable(change.key());
            if (category == null) {
                continue;
            }
            CategoryPreference was = current.getOrDefault(category, defaults(category));
            boolean whatsapp = change.whatsapp() != null ? change.whatsapp() : was.whatsapp();
            boolean optingIn = whatsapp && !Boolean.TRUE.equals(was.whatsapp());
            jdbc.sql("""
                    INSERT INTO notification_preferences (user_id, category, email, in_app, sms, whatsapp,
                            whatsapp_opted_in_at, updated_at)
                    VALUES (:user, :category, :email, :inApp, :sms, :whatsapp,
                            CASE WHEN :optingIn THEN CAST(:now AS timestamptz) END, :now)
                    ON CONFLICT (user_id, category) DO UPDATE SET
                        email = EXCLUDED.email, in_app = EXCLUDED.in_app, sms = EXCLUDED.sms,
                        whatsapp = EXCLUDED.whatsapp,
                        whatsapp_opted_in_at = CASE
                            WHEN NOT EXCLUDED.whatsapp THEN NULL
                            WHEN :optingIn THEN CAST(:now AS timestamptz)
                            ELSE notification_preferences.whatsapp_opted_in_at END,
                        updated_at = EXCLUDED.updated_at
                    """)
                    .param("user", userId)
                    .param("category", category.name())
                    .param("email", change.email() != null ? change.email() : was.email())
                    .param("inApp", change.inApp() != null ? change.inApp() : was.inApp())
                    // SMS is not offered for these categories at launch.
                    .param("sms", (Boolean) null)
                    .param("whatsapp", whatsapp)
                    .param("optingIn", optingIn)
                    .param("now", Timestamp.from(clock.instant()))
                    .update();
        }
    }

    /** The one-click category unsubscribe: email off for that category, the rest unchanged. */
    @Transactional
    public void emailOff(UUID userId, NotificationCategory category) {
        if (!CHOOSABLE.contains(category)) {
            return;
        }
        update(userId, List.of(new CategoryPreference(category.name(), false, null, null, null, false)));
    }

    /**
     * Whether a message of {@code category} may go to {@code userId} on
     * {@code channel}. Locked categories, and messages to no account (a code to
     * a bare number), always may.
     */
    public boolean allows(UUID userId, NotificationCategory category, NotificationChannel channel) {
        if (channel == NotificationChannel.WHATSAPP) {
            return whatsAppOptedIn(userId, category);
        }
        if (userId == null || category == null || !CHOOSABLE.contains(category)) {
            return true;
        }
        CategoryPreference preference = stored(userId).getOrDefault(category, defaults(category));
        return switch (channel) {
            case EMAIL -> Boolean.TRUE.equals(preference.email());
            case IN_APP, PUSH -> Boolean.TRUE.equals(preference.inApp());
            case SMS -> preference.sms() == null || preference.sms();
            case WHATSAPP -> false;
        };
    }

    /**
     * WhatsApp needs an explicit, recorded opt-in (BE3-20, tech-design §A5.5),
     * whatever the category: for a choosable category, WhatsApp turned on for
     * that category; for a message that cannot be switched off (a lead alert, a
     * receipt), WhatsApp turned on for any category, which is the person saying
     * yes to WhatsApp at all. Nobody is opted in by default, and a message to no
     * account never goes by WhatsApp this way (codes use the OTP endpoint).
     */
    public boolean whatsAppOptedIn(UUID userId, NotificationCategory category) {
        if (userId == null) {
            return false;
        }
        boolean anyCategory = category == null || !CHOOSABLE.contains(category);
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM notification_preferences
                                WHERE user_id = :user AND whatsapp AND whatsapp_opted_in_at IS NOT NULL
                                  AND (:anyCategory OR category = :category))
                """)
                .param("user", userId)
                .param("anyCategory", anyCategory)
                .param("category", anyCategory ? "" : category.name())
                .query(Boolean.class)
                .single();
    }

    private Map<NotificationCategory, CategoryPreference> stored(UUID userId) {
        Map<NotificationCategory, CategoryPreference> rows = new EnumMap<>(NotificationCategory.class);
        jdbc.sql("""
                SELECT category, email, in_app, sms, whatsapp FROM notification_preferences WHERE user_id = :user
                """)
                .param("user", userId)
                .query((rs, i) -> new CategoryPreference(rs.getString("category"), rs.getBoolean("email"),
                        rs.getBoolean("in_app"), (Boolean) rs.getObject("sms"), rs.getBoolean("whatsapp"), false))
                .list()
                .forEach(row -> {
                    NotificationCategory category = choosable(row.key());
                    if (category != null) {
                        rows.put(category, row);
                    }
                });
        return rows;
    }

    static NotificationCategory choosable(String key) {
        if (key == null) {
            return null;
        }
        try {
            NotificationCategory category = NotificationCategory.valueOf(key.strip().toUpperCase(java.util.Locale.ROOT));
            return CHOOSABLE.contains(category) ? category : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
