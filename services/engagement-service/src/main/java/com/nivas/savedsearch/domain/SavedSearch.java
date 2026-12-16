package com.nivas.savedsearch.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.nivas.common.AuditableEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * A stored filter set, optionally alerting when new listings match.
 *
 * <p>The criteria are kept as the serialised search request rather than as
 * columns. Two reasons: replaying an alert then runs the <em>exact</em> query the
 * user built, and adding a new filter to search does not require a migration here.
 * The cost is that the criteria are opaque to SQL — acceptable, since nothing
 * queries across them. It is {@code jsonb} rather than {@code json} so that
 * becomes possible later without a rewrite.
 */
@Entity
@Table(name = "saved_searches")
public class SavedSearch extends AuditableEntity {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    /** identity-service's user id; no foreign key across the service boundary. */
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "name", nullable = false, length = 120)
    private String name;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "criteria", nullable = false, columnDefinition = "jsonb")
    private String criteria;

    @Enumerated(EnumType.STRING)
    @Column(name = "alert_frequency", nullable = false, length = 16)
    private AlertFrequency alertFrequency = AlertFrequency.OFF;

    @Column(name = "last_alerted_at")
    private Instant lastAlertedAt;

    @Column(name = "email_alerts", nullable = false)
    private boolean emailAlerts = true;

    @Column(name = "in_app_alerts", nullable = false)
    private boolean inAppAlerts = true;

    protected SavedSearch() {
        // for JPA
    }

    public SavedSearch(UUID userId, String name, String criteria, AlertFrequency alertFrequency) {
        this.userId = userId;
        this.name = name;
        this.criteria = criteria;
        this.alertFrequency = alertFrequency == null ? AlertFrequency.OFF : alertFrequency;
    }

    public void update(String name, String criteria, AlertFrequency alertFrequency) {
        this.name = name;
        this.criteria = criteria;
        this.alertFrequency = alertFrequency == null ? AlertFrequency.OFF : alertFrequency;
    }

    /** Which channels an alert goes out on; null leaves a channel as it is. */
    public void setChannels(Boolean email, Boolean inApp) {
        if (email != null) {
            this.emailAlerts = email;
        }
        if (inApp != null) {
            this.inAppAlerts = inApp;
        }
    }

    /** Unsubscribed (DEC-16): stays saved, never alerts. */
    public void turnAlertsOff() {
        this.alertFrequency = AlertFrequency.OFF;
    }

    /** Whether an alert would reach anyone: a frequency that alerts and at least one channel. */
    public boolean alerting() {
        return alertFrequency.alerts() && (emailAlerts || inAppAlerts);
    }

    public boolean isEmailAlerts() {
        return emailAlerts;
    }

    public boolean isInAppAlerts() {
        return inAppAlerts;
    }

    /**
     * The point in time an alert should look forward from.
     *
     * <p>A search that has never alerted uses its creation time, so subscribing
     * does not immediately dump the entire back catalogue into someone's inbox.
     */
    public Instant alertWatermark() {
        return lastAlertedAt != null ? lastAlertedAt : getCreatedAt();
    }

    public boolean isDueAt(Instant now) {
        if (!alertFrequency.alerts()) {
            return false;
        }
        if (lastAlertedAt == null) {
            return true;
        }
        return lastAlertedAt.plus(alertFrequency.minimumInterval()).isBefore(now);
    }

    /**
     * Records that the owner has been told about everything up to {@code upTo}.
     *
     * <p>Takes the instant the search <em>ran</em>, not "now". Using now would
     * skip any listing published while the job was working.
     */
    public void markAlerted(Instant upTo) {
        this.lastAlertedAt = upTo;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getName() {
        return name;
    }

    public String getCriteria() {
        return criteria;
    }

    public AlertFrequency getAlertFrequency() {
        return alertFrequency;
    }

    public Instant getLastAlertedAt() {
        return lastAlertedAt;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof SavedSearch saved) || id == null) {
            return false;
        }
        return id.equals(saved.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
