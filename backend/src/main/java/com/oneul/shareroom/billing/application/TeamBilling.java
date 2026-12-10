package com.oneul.shareroom.billing.application;

import com.oneul.shareroom.billing.infrastructure.StripeBilling;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.billing.infrastructure.StripeBilling.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.entitlement.application.TeamEntitlements;
import com.oneul.shareroom.team.application.TeamService;

import com.oneul.shareroom.billing.infrastructure.BillingRepository;
import com.oneul.shareroom.billing.infrastructure.BillingRepository.Entry;
import com.oneul.shareroom.billing.infrastructure.BillingRepository.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class TeamBilling {
    private final BillingRepository ledger;
    private final TeamService teams;
    private final TeamEntitlements access;
    private final StripeBilling stripe;
    private final Clock clock;

    TeamBilling(
            BillingRepository ledger,
            TeamService teams,
            TeamEntitlements access,
            StripeBilling stripe,
            Clock clock) {
        this.ledger = ledger;
        this.teams = teams;
        this.access = access;
        this.stripe = stripe;
        this.clock = clock;
    }

    public record Plan(
            String key,
            String name,
            int amountMinor,
            String currency,
            String interval,
            Integer historyDepth,
            boolean testMode) {}

    public List<Plan> plans() {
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

    public record View(
            UUID teamId,
            String planKey,
            String status,
            Instant renewalAt,
            Instant paidUntil,
            Integer amountKrw,
            Instant cancelAt,
            boolean portalAvailable,
            List<Entry> history) {}

    public record Checkout(Redirect redirect, boolean created) {}

    @Transactional
    public View view(UUID team, UUID actor) {
        teams.lockForLeader(team, actor);
        var current = ledger.latest(team);
        var history = ledger.history(team);
        if (current == null || current.status().equals("EXPIRED"))
            return new View(team, null, "NONE", null, null, null, null, false, history);
        return new View(
                team,
                current.plan(),
                current.status(),
                current.closed() ? null : current.paidUntil(),
                current.paidUntil(),
                current.amount(),
                current.cancelAt(),
                stripe.enabled() && current.customer() != null && !current.closed(),
                history);
    }

    @Transactional
    public Checkout checkout(UUID team, UUID actor, UUID key, String plan) {
        teams.lockForLeader(team, actor);
        if (!PLAN.equals(plan)) throw new ApiFailure(VALIDATION_FAILED);
        if (!stripe.enabled()) throw new ApiFailure(BILLING_UNAVAILABLE);
        ledger.checkEnvironment(stripe.mode());
        var existing = ledger.forRequest(team, key);
        var current = existing.isEmpty() ? ledger.latest(team) : existing.getFirst();
        if (current != null && (!existing.isEmpty() || !current.closed())) {
            if (!current.status().equals("PENDING")
                    || !current.redirect().expiresAt().isAfter(clock.instant()))
                throw new ApiFailure(BILLING_STATE_CONFLICT);
            return new Checkout(current.redirect(), false);
        }
        UUID order = UUID.nameUUIDFromBytes((team + "/" + key).getBytes(StandardCharsets.UTF_8));
        var session = stripe.checkout(team, order);
        ledger.createPending(order, team, key, actor, plan, stripe.price(), stripe.amount(), session);
        return new Checkout(session.redirect(), true);
    }

    @Transactional
    public Redirect portal(UUID team, UUID actor) {
        teams.lockForLeader(team, actor);
        var current = ledger.latest(team);
        if (current == null || current.closed() || current.customer() == null)
            throw new ApiFailure(BILLING_STATE_CONFLICT);
        ledger.checkEnvironment(stripe.mode());
        return stripe.portal(team, current.customer());
    }

    private static void require(boolean condition) {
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
        ledger.checkEnvironment(stripe.mode());
        String eventId = event.path("id").asString("");
        long created = event.path("created").asLong(0);
        require(
                eventId.startsWith("evt_")
                        && eventId.length() <= 255
                        && created > 0
                        && created <= clock.instant().getEpochSecond() + 300);
        var order = ledger.lockTeamAndFindOrder(team, orderId);
        require(order.plan().equals(metadata.path("plan").asString("")));
        String objectId = obj.path("id").asString("");
        require(!objectId.isBlank());
        String customer = obj.path("customer").asString("");
        String sub = invoice ? obj.path("subscription").asString("") : objectId;
        if (expired)
            require(
                    objectId.equals(order.session())
                            && obj.path("status").asString("").equals("expired"));
        else {
            require(
                    customer.startsWith("cus_")
                            && sub.startsWith("sub_")
                            && (order.customer() == null || order.customer().equals(customer))
                            && (order.subscription() == null || order.subscription().equals(sub)));
            verifyPrice(order, obj, invoice);
        }
        if (!ledger.recordEvent(eventId, order.id(), type, objectId, created)) return;
        // A paid invoice can arrive after the cancellation. Honor the purchased period
        // without reopening the subscription or replacing a subsequent purchase.
        if (order.closed()) {
            if (order.status().equals("CANCELED")
                    && type.equals("invoice.paid")
                    && created <= order.cancelAt().getEpochSecond()
                    && ledger.latest(team).id().equals(order.id())
                    && invoice(order, obj, true, eventId))
                ledger.markApplied(eventId);
            return;
        }
        boolean applied;
        if (expired) {
            applied = order.subscription() == null && order.status().equals("PENDING");
            if (applied)
                ledger.expire(order.id());
        } else {
            ledger.linkSubscription(order.id(), customer, sub);
            if (invoice) applied = invoice(order, obj, type.equals("invoice.paid"), eventId);
            else if (updated
                    && "incomplete_expired".equals(obj.path("status").asString(""))
                    && order.paidUntil() == null) {
                ledger.expire(order.id());
                applied = true;
            } else if (deleted) {
                require(obj.path("status").asString("").equals("canceled"));
                ledger.cancel(order.id(), created);
                applied = true;
            } else {
                long cancel = cancelTime(obj);
                long previous = order.cancelAt() == null ? 0 : order.cancelAt().getEpochSecond();
                applied = created > order.scheduleUpdated();
                if (created == order.scheduleUpdated() && cancel != previous) {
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
                    ledger.scheduleCancellation(order.id(), cancel, created);
                }
            }
        }
        if (applied)
            ledger.markApplied(eventId);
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
                order.price().equals(price.path("id").asString(""))
                        && order.currency().equals(price.path("currency").asString(""))
                        && price.path("unit_amount").asLong(-1) == order.amount()
                        && price.path("recurring").path("interval").asString("").equals("month")
                        && price.path("recurring").path("interval_count").asInt(-1) == 1
                        && line.path("quantity").asInt(-1) == 1);
        if (invoice)
            require(
                    obj.path("id").asString("").startsWith("in_")
                            && order.currency().equals(obj.path("currency").asString(""))
                            && obj.path("amount_due").asLong(-1) == order.amount()
                            && line.path("amount").asLong(-1) == order.amount()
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
                                && obj.path("amount_paid").asLong(-1) == order.amount()
                                && !obj.path("paid_out_of_band").asBoolean(false)
                                && obj.path("amount_remaining").asLong(-1) == 0
                        : "open".equals(obj.path("status").asString(""))
                                && obj.path("amount_remaining").asLong(-1) > 0);
        if (order.paidUntil() != null && end <= order.paidUntil().getEpochSecond()) return false;
        if (!paid && end <= order.invoiceEnd()) return false;
        if (paid) {
            var until = Instant.ofEpochSecond(end);
            access.applyBilling(order.team(), eventId, until);
            ledger.extendPaidPeriod(order.id(), until);
        }
        if (!order.closed() && end >= order.invoiceEnd())
            ledger.recordInvoiceStatus(order.id(), paid, end);
        return true;
    }
}
