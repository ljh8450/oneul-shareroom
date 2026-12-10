package com.oneul.shareroom.billing.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.billing.infrastructure.StripeBilling.Redirect;
import com.oneul.shareroom.billing.infrastructure.StripeBilling.Session;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

@Repository
public class BillingRepository {
    private final JdbcTemplate db;

    BillingRepository(JdbcTemplate db) {
        this.db = db;
    }

    public record Entry(String eventId, String kind, Instant occurredAt, String outcome) {}

    public record Order(
            UUID id,
            UUID team,
            String plan,
            String price,
            int amount,
            String currency,
            String session,
            Redirect redirect,
            String customer,
            String subscription,
            String status,
            Instant paidUntil,
            long invoiceEnd,
            Instant cancelAt,
            long scheduleUpdated) {
        public boolean closed() {
            return status.equals("EXPIRED") || status.equals("CANCELED");
        }
    }

    private static Instant instant(ResultSet rs, String field) throws SQLException {
        var time = rs.getTimestamp(field);
        return time == null ? null : time.toInstant();
    }

    private Order order(ResultSet rs, int index) throws SQLException {
        return new Order(
                rs.getObject("id", UUID.class),
                rs.getObject("team_id", UUID.class),
                rs.getString("plan_key"),
                rs.getString("price_id"),
                rs.getInt("amount_minor"),
                rs.getString("currency"),
                rs.getString("session_id"),
                new Redirect(rs.getString("checkout_url"), instant(rs, "expires_at")),
                rs.getString("customer_id"),
                rs.getString("subscription_id"),
                rs.getString("status"),
                instant(rs, "paid_until"),
                rs.getLong("invoice_period_end"),
                instant(rs, "cancel_at"),
                rs.getLong("schedule_updated"));
    }

    public Order latest(UUID team) {
        return db
                .query(
                        "SELECT * FROM billing_orders WHERE team_id=? ORDER BY created_at DESC"
                                + " LIMIT 1",
                        this::order,
                        team)
                .stream()
                .findFirst()
                .orElse(null);
    }

    public List<Entry> history(UUID team) {
        return db.query(
                """
SELECT e.* FROM billing_events e JOIN billing_orders o ON e.order_id=o.id WHERE o.team_id=?
ORDER BY e.occurred_at DESC,e.received_at DESC LIMIT 30
""",
                (rs, n) ->
                        new Entry(
                                rs.getString("event_id"),
                                rs.getString("kind"),
                                instant(rs, "occurred_at"),
                                rs.getString("outcome")),
                team);
    }

    public List<Order> forRequest(UUID team, UUID key) {
        return db.query(
                "SELECT * FROM billing_orders WHERE team_id=? AND request_key=?",
                this::order,
                team,
                key);
    }

    public void createPending(UUID order, UUID team, UUID key, UUID actor, String plan, String price, int amount, Session session) {
        db.update(
                """
INSERT INTO billing_orders(id,team_id,request_key,requested_by,plan_key,price_id,amount_minor,currency,
    session_id,checkout_url,expires_at,status) VALUES(?,?,?,?,?,?,?,'krw',?,?,?,'PENDING')
""",
                order,
                team,
                key,
                actor,
                plan,
                price,
                amount,
                session.id(),
                session.redirect().url(),
                Timestamp.from(session.redirect().expiresAt()));
    }

    public void checkEnvironment(String mode) {
        // A test ledger and its effective entitlements must stay in the test database.
        db.update(
                "INSERT INTO billing_environment(singleton,mode) VALUES(TRUE,?) ON CONFLICT DO"
                        + " NOTHING",
                mode);
        if (!mode
                .equals(
                        db.queryForObject(
                                "SELECT mode FROM billing_environment WHERE singleton",
                                String.class))) throw new ApiFailure(BILLING_UNAVAILABLE);
    }

    public Order lockTeamAndFindOrder(UUID team, UUID orderId) {
        if (db.queryForList("SELECT id FROM teams WHERE id=? FOR UPDATE", UUID.class, team).isEmpty()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return db
                .query(
                        "SELECT * FROM billing_orders WHERE team_id=? AND id=?",
                        this::order,
                        team,
                        orderId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ApiFailure(VALIDATION_FAILED));
    }

    public boolean recordEvent(String eventId, UUID orderId, String type, String objectId, long created) {
        return db.update(
                        """
INSERT INTO billing_events(event_id,order_id,kind,provider_object,occurred_at,outcome)
VALUES(?,?,?,?,?,'IGNORED') ON CONFLICT DO NOTHING
""",
                        eventId,
                        orderId,
                        type,
                        objectId,
                        Timestamp.from(Instant.ofEpochSecond(created))) == 1;
    }

    public void markApplied(String eventId) {
        db.update("UPDATE billing_events SET outcome='APPLIED' WHERE event_id=?", eventId);
    }

    public void expire(UUID orderId) {
        db.update(
                "UPDATE billing_orders SET status='EXPIRED',checkout_url='' WHERE id=?",
                orderId);
    }

    public void linkSubscription(UUID orderId, String customer, String sub) {
        db.update(
                "UPDATE billing_orders SET customer_id=?,subscription_id=? WHERE id=?",
                customer,
                sub,
                orderId);
    }

    public void cancel(UUID orderId, long created) {
        db.update(
                "UPDATE billing_orders SET status='CANCELED',cancel_at=?,checkout_url=''"
                        + " WHERE id=?",
                Timestamp.from(Instant.ofEpochSecond(created)),
                orderId);
    }

    public void scheduleCancellation(UUID orderId, long cancel, long created) {
        db.update(
                "UPDATE billing_orders SET cancel_at=?,schedule_updated=? WHERE id=?",
                cancel > 0 ? Timestamp.from(Instant.ofEpochSecond(cancel)) : null,
                created,
                orderId);
    }

    public void extendPaidPeriod(UUID orderId, Instant until) {
        db.update(
                "UPDATE billing_orders SET paid_until=? WHERE id=?",
                Timestamp.from(until),
                orderId);
    }

    public void recordInvoiceStatus(UUID orderId, boolean paid, long end) {
        db.update(
                """
UPDATE billing_orders SET status=?,invoice_period_end=?,checkout_url='' WHERE id=?
""",
                paid ? "ACTIVE" : "PAST_DUE",
                end,
                orderId);
    }
}
