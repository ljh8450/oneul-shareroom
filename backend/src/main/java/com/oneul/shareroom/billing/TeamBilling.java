package com.oneul.shareroom.billing;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.billing.StripeBilling.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.entitlement.TeamEntitlements;
import com.oneul.shareroom.team.application.TeamService;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
class TeamBilling {
    private final JdbcTemplate db;
    private final TeamService teams;
    private final TeamEntitlements access;
    private final StripeBilling stripe;
    private final Clock clock;

    TeamBilling(
            JdbcTemplate db,
            TeamService teams,
            TeamEntitlements access,
            StripeBilling stripe,
            Clock clock) {
        this.db = db;
        this.teams = teams;
        this.access = access;
        this.stripe = stripe;
        this.clock = clock;
    }

    record Plan(
            String key,
            String name,
            int amountMinor,
            String currency,
            String interval,
            Integer historyDepth,
            boolean testMode) {}

    List<Plan> plans() {
        return stripe.enabled()
                ? List.of(
                        new Plan(
                                PLAN,
                                "팀 월간",
                                stripe.amount(),
                                "KRW",
                                "MONTH",
                                null,
                                stripe.testMode()))
                : List.of();
    }

    record Entry(String eventId, String kind, Instant occurredAt, String outcome) {}

    record View(
            UUID teamId,
            String planKey,
            String status,
            Instant renewalAt,
            Instant paidUntil,
            Integer amountKrw,
            Instant cancelAt,
            boolean portalAvailable,
            List<Entry> history) {}

    record Checkout(Redirect redirect, boolean created) {}

    private record Order(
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
        boolean closed() {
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

    private Order latest(UUID team) {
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

    @Transactional
    public View view(UUID team, UUID actor) {
        teams.lockForLeader(team, actor);
        var current = latest(team);
        var history =
                db.query(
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
        if (current == null || current.status.equals("EXPIRED"))
            return new View(team, null, "NONE", null, null, null, null, false, history);
        return new View(
                team,
                current.plan,
                current.status,
                current.closed() ? null : current.paidUntil,
                current.paidUntil,
                current.amount,
                current.cancelAt,
                stripe.enabled() && current.customer != null && !current.closed(),
                history);
    }

    @Transactional
    public Checkout checkout(UUID team, UUID actor, UUID key, String plan) {
        teams.lockForLeader(team, actor);
        if (!PLAN.equals(plan)) throw new ApiFailure(VALIDATION_FAILED);
        if (!stripe.enabled()) throw new ApiFailure(BILLING_UNAVAILABLE);
        checkEnvironment();
        var existing =
                db.query(
                        "SELECT * FROM billing_orders WHERE team_id=? AND request_key=?",
                        this::order,
                        team,
                        key);
        var current = existing.isEmpty() ? latest(team) : existing.getFirst();
        if (current != null && (!existing.isEmpty() || !current.closed())) {
            if (!current.status.equals("PENDING")
                    || !current.redirect.expiresAt().isAfter(clock.instant()))
                throw new ApiFailure(BILLING_STATE_CONFLICT);
            return new Checkout(current.redirect, false);
        }
        UUID order = UUID.nameUUIDFromBytes((team + "/" + key).getBytes(StandardCharsets.UTF_8));
        var session = stripe.checkout(team, order);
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
                stripe.price(),
                stripe.amount(),
                session.id(),
                session.redirect().url(),
                Timestamp.from(session.redirect().expiresAt()));
        return new Checkout(session.redirect(), true);
    }

    @Transactional
    public Redirect portal(UUID team, UUID actor) {
        teams.lockForLeader(team, actor);
        var current = latest(team);
        if (current == null || current.closed() || current.customer == null)
            throw new ApiFailure(BILLING_STATE_CONFLICT);
        checkEnvironment();
        return stripe.portal(team, current.customer);
    }

    private void checkEnvironment() {
        // A test ledger and its effective entitlements must stay in the test database.
        db.update(
                "INSERT INTO billing_environment(singleton,mode) VALUES(TRUE,?) ON CONFLICT DO"
                        + " NOTHING",
                stripe.mode());
        if (!stripe.mode()
                .equals(
                        db.queryForObject(
                                "SELECT mode FROM billing_environment WHERE singleton",
                                String.class))) throw new ApiFailure(BILLING_UNAVAILABLE);
    }

    static void require(boolean condition) {
        if (!condition) throw new ApiFailure(VALIDATION_FAILED);
    }

    @Transactional
    public void receive(JsonNode event) {
        String type = event.path("type").asString("");
        boolean invoice = type.equals("invoice.paid") || type.equals("invoice.payment_failed");
        boolean expired = type.equals("checkout.session.expired");
        boolean deleted = type.equals("customer.subscription.deleted");
        boolean updated = type.equals("customer.subscription.updated");
        if (!(invoice || expired || deleted || updated)) return;
        require(
                event.path("livemode").isBoolean()
                        && event.path("livemode").asBoolean() != stripe.testMode()
                        && VERSION.equals(event.path("api_version").asString("")));
        var obj = event.path("data").path("object");
        var metadata = (invoice ? obj.path("subscription_details") : obj).path("metadata");
        if (!metadata.has("order") && !metadata.has("team"))
            return; // Another product on the Stripe account.
        UUID team = parseUuid(metadata.path("team").asString(""));
        UUID orderId = parseUuid(metadata.path("order").asString(""));
        checkEnvironment();
        String eventId = event.path("id").asString("");
        long created = event.path("created").asLong(0);
        require(
                eventId.startsWith("evt_")
                        && eventId.length() <= 255
                        && created > 0
                        && created <= clock.instant().getEpochSecond() + 300);
        require(
                !db.queryForList("SELECT id FROM teams WHERE id=? FOR UPDATE", UUID.class, team)
                        .isEmpty());
        var order =
                db
                        .query(
                                "SELECT * FROM billing_orders WHERE team_id=? AND id=?",
                                this::order,
                                team,
                                orderId)
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> new ApiFailure(VALIDATION_FAILED));
        require(order.plan.equals(metadata.path("plan").asString("")));
        String objectId = obj.path("id").asString("");
        require(!objectId.isBlank());
        String customer = obj.path("customer").asString("");
        String sub = invoice ? obj.path("subscription").asString("") : objectId;
        if (expired)
            require(
                    objectId.equals(order.session)
                            && obj.path("status").asString("").equals("expired"));
        else {
            require(
                    customer.startsWith("cus_")
                            && sub.startsWith("sub_")
                            && (order.customer == null || order.customer.equals(customer))
                            && (order.subscription == null || order.subscription.equals(sub)));
            verifyPrice(order, obj, invoice);
        }
        int inserted =
                db.update(
                        """
INSERT INTO billing_events(event_id,order_id,kind,provider_object,occurred_at,outcome)
VALUES(?,?,?,?,?,'IGNORED') ON CONFLICT DO NOTHING
""",
                        eventId,
                        order.id,
                        type,
                        objectId,
                        Timestamp.from(Instant.ofEpochSecond(created)));
        if (inserted == 0) return;
        // A paid invoice can arrive after the cancellation. Honor the purchased period
        // without reopening the subscription or replacing a subsequent purchase.
        if (order.closed()) {
            if (order.status.equals("CANCELED")
                    && type.equals("invoice.paid")
                    && created <= order.cancelAt.getEpochSecond()
                    && latest(team).id.equals(order.id)
                    && invoice(order, obj, true, eventId))
                db.update("UPDATE billing_events SET outcome='APPLIED' WHERE event_id=?", eventId);
            return;
        }
        boolean applied;
        if (expired) {
            applied = order.subscription == null && order.status.equals("PENDING");
            if (applied)
                db.update(
                        "UPDATE billing_orders SET status='EXPIRED',checkout_url='' WHERE id=?",
                        order.id);
        } else {
            db.update(
                    "UPDATE billing_orders SET customer_id=?,subscription_id=? WHERE id=?",
                    customer,
                    sub,
                    order.id);
            if (invoice) applied = invoice(order, obj, type.equals("invoice.paid"), eventId);
            else if (updated
                    && "incomplete_expired".equals(obj.path("status").asString(""))
                    && order.paidUntil == null) {
                db.update(
                        "UPDATE billing_orders SET status='EXPIRED',checkout_url='' WHERE id=?",
                        order.id);
                applied = true;
            } else if (deleted) {
                require(obj.path("status").asString("").equals("canceled"));
                db.update(
                        "UPDATE billing_orders SET status='CANCELED',cancel_at=?,checkout_url=''"
                                + " WHERE id=?",
                        Timestamp.from(Instant.ofEpochSecond(created)),
                        order.id);
                applied = true;
            } else {
                long cancel = cancelTime(obj);
                long previous = order.cancelAt == null ? 0 : order.cancelAt.getEpochSecond();
                applied = created > order.scheduleUpdated;
                if (created == order.scheduleUpdated && cancel != previous) {
                    // Stripe timestamps are in seconds. Resolve a tie from the current
                    // subscription.
                    var authoritative = stripe.subscription(sub);
                    require(
                            sub.equals(authoritative.path("id").asString(""))
                                    && customer.equals(
                                            authoritative.path("customer").asString("")));
                    cancel = cancelTime(authoritative);
                    applied = cancel != previous;
                }
                if (applied) {
                    db.update(
                            "UPDATE billing_orders SET cancel_at=?,schedule_updated=? WHERE id=?",
                            cancel > 0 ? Timestamp.from(Instant.ofEpochSecond(cancel)) : null,
                            created,
                            order.id);
                }
            }
        }
        if (applied)
            db.update("UPDATE billing_events SET outcome='APPLIED' WHERE event_id=?", eventId);
    }

    private static long cancelTime(JsonNode subscription) {
        long cancel = subscription.path("cancel_at").asLong(0);
        return cancel == 0 && subscription.path("cancel_at_period_end").asBoolean(false)
                ? subscription.path("current_period_end").asLong(0)
                : cancel;
    }

    private void verifyPrice(Order order, JsonNode obj, boolean invoice) {
        var lines = obj.path(invoice ? "lines" : "items");
        require(!lines.path("has_more").asBoolean(false) && lines.path("data").size() == 1);
        var line = lines.path("data").get(0);
        var price = line.path("price");
        require(
                order.price.equals(price.path("id").asString(""))
                        && order.currency.equals(price.path("currency").asString(""))
                        && price.path("unit_amount").asLong(-1) == order.amount
                        && price.path("recurring").path("interval").asString("").equals("month")
                        && price.path("recurring").path("interval_count").asInt(-1) == 1
                        && line.path("quantity").asInt(-1) == 1);
        if (invoice)
            require(
                    obj.path("id").asString("").startsWith("in_")
                            && order.currency.equals(obj.path("currency").asString(""))
                            && obj.path("amount_due").asLong(-1) == order.amount
                            && line.path("amount").asLong(-1) == order.amount
                            && "subscription".equals(line.path("type").asString(""))
                            && !line.path("proration").asBoolean(false)
                            && obj.path("subscription").equals(line.path("subscription")));
    }

    private boolean invoice(Order order, JsonNode obj, boolean paid, String eventId) {
        var period = obj.path("lines").path("data").get(0).path("period");
        long end = period.path("end").asLong(0), start = period.path("start").asLong(0);
        require(start > 0 && end > start);
        require(
                paid
                        ? "paid".equals(obj.path("status").asString(""))
                                && obj.path("amount_paid").asLong(-1) == order.amount
                                && !obj.path("paid_out_of_band").asBoolean(false)
                                && obj.path("amount_remaining").asLong(-1) == 0
                        : "open".equals(obj.path("status").asString(""))
                                && obj.path("amount_remaining").asLong(-1) > 0);
        if (order.paidUntil != null && end <= order.paidUntil.getEpochSecond()) return false;
        if (!paid && end <= order.invoiceEnd) return false;
        if (paid) {
            var until = Instant.ofEpochSecond(end);
            access.applyBilling(order.team, eventId, until);
            db.update(
                    "UPDATE billing_orders SET paid_until=? WHERE id=?",
                    Timestamp.from(until),
                    order.id);
        }
        if (!order.closed() && end >= order.invoiceEnd)
            db.update(
                    """
UPDATE billing_orders SET status=?,invoice_period_end=?,checkout_url='' WHERE id=?
""",
                    paid ? "ACTIVE" : "PAST_DUE",
                    end,
                    order.id);
        return true;
    }
}
