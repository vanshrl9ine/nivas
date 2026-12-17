package com.nivas.billing.creditnote;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.PaymentOrderRepository;
import com.nivas.billing.domain.OrderStatus;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.billing.invoice.GstBreakdown;
import com.nivas.billing.invoice.Invoice;
import com.nivas.billing.invoice.InvoiceNumbering;
import com.nivas.billing.invoice.InvoiceRepository;
import com.nivas.config.BillingProperties;
import com.nivas.placement.PlacementRepository;
import com.nivas.placement.domain.Placement;

/**
 * Credit notes for booked days not delivered (BE2-04, F-09).
 *
 * <p>A paid order's amount is shared equally by the placements it booked, and
 * a released placement is credited its share of the days it will not run:
 * {@code amount × daysUnused / (daysBooked × placements)}, rounded down to the
 * paisa. Only a paid, invoiced order is credited; a free or unpaid booking has
 * nothing to give back. The note reverses part of the order's invoice, so it
 * takes the invoice's GST rate and supply type and carves its tax out the same
 * way. Numbers run gaplessly per financial year in their own series
 * ({@code NIVCN/2026-27/000001}).
 */
@Service
public class CreditNoteService {

    private static final Logger log = LoggerFactory.getLogger(CreditNoteService.class);
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    /**
     * A credit note as every response shows it (order read, delivery report,
     * a boost's end). {@code amount} is the total in rupees ({@code totalPaise / 100},
     * like an order's {@code amountRupees}), as contract §3.14 has it
     * (W3-QA2-BE2-1, DEC-108 a).
     */
    public record CreditNote(UUID id, String number, UUID placementId, String invoiceNumber, String reason,
            int daysUnused, int daysBooked, String currency, java.math.BigDecimal amount, long totalPaise,
            long taxablePaise, long cgstPaise, long sgstPaise, long igstPaise, Instant issuedAt) {

        public CreditNote(UUID id, String number, UUID placementId, String invoiceNumber, String reason,
                int daysUnused, int daysBooked, String currency, long totalPaise, long taxablePaise,
                long cgstPaise, long sgstPaise, long igstPaise, Instant issuedAt) {
            this(id, number, placementId, invoiceNumber, reason, daysUnused, daysBooked, currency,
                    java.math.BigDecimal.valueOf(totalPaise).movePointLeft(2), totalPaise, taxablePaise, cgstPaise,
                    sgstPaise, igstPaise, issuedAt);
        }
    }

    private final JdbcClient jdbc;
    private final PaymentOrderRepository orders;
    private final InvoiceRepository invoices;
    private final PlacementRepository placements;
    private final BillingProperties settings;
    private final Clock clock;

    public CreditNoteService(JdbcClient jdbc, PaymentOrderRepository orders, InvoiceRepository invoices,
            PlacementRepository placements, BillingProperties settings, Clock clock) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.invoices = invoices;
        this.placements = placements;
        this.settings = settings;
        this.clock = clock;
    }

    /** The reason on a credit note for days a listing was held for review (DEC-96). */
    public static final String REVIEW_HOLD = "REVIEW_HOLD";

    /**
     * Credits a placement just released for the days from {@code from} on.
     *
     * @return the note, or empty when there is nothing to credit
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<CreditNote> creditRelease(Placement placement, LocalDate from, String reason) {
        return credit(placement, placement.daysLeftFrom(from), reason, null);
    }

    /**
     * Credits the days a placement's listing was held for review, from
     * {@code heldFrom} up to (not including) {@code until}, within its period
     * (DEC-96 d, f). One note per hold.
     *
     * @return the note, or empty when no booked day was held
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<CreditNote> creditHold(Placement placement, LocalDate heldFrom, LocalDate until) {
        return credit(placement, placement.daysBetween(heldFrom, until), REVIEW_HOLD, heldFrom);
    }

    private Optional<CreditNote> credit(Placement placement, int unused, String reason, LocalDate heldFrom) {
        if (placement.getOrderId() == null || unused <= 0) {
            return Optional.empty();
        }
        PaymentOrder order = orders.findById(placement.getOrderId()).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.PAID || order.getAmountPaise() <= 0) {
            return Optional.empty();
        }
        Invoice invoice = invoices.findByOrderId(order.getId()).orElse(null);
        if (invoice == null) {
            return Optional.empty();
        }
        // A placement moved to another listing (BE2-20) continues the row the
        // order booked: the share and the days booked are that row's.
        List<Placement> ofOrder = placements.findByOrderId(order.getId());
        Placement booking = originalBooking(placement, ofOrder);
        int booked = booking.daysBooked();
        int shares = (int) ofOrder.stream().filter(p -> p.getMovedFrom() == null).count();
        long total = amount(order.getAmountPaise(), unused, booked, shares);
        if (total <= 0) {
            return Optional.empty();
        }

        Instant issuedAt = clock.instant();
        String financialYear = InvoiceNumbering.financialYear(LocalDate.ofInstant(issuedAt, INDIA));
        long sequence = nextSequence(financialYear);
        String number = InvoiceNumbering.format(settings.invoicePrefix() + "CN", financialYear, sequence);
        GstBreakdown gst = GstBreakdown.inclusive(total, invoice.getGstRatePercent(),
                invoice.getSupplyType() == GstBreakdown.SupplyType.INTRA);

        UUID id = jdbc.sql("""
                INSERT INTO credit_notes (order_id, placement_id, user_id, credit_note_number, financial_year,
                    sequence_number, issued_at, invoice_number, reason, days_unused, days_booked, currency,
                    total_paise, taxable_paise, cgst_paise, sgst_paise, igst_paise, gst_rate_percent, supply_type,
                    held_from)
                VALUES (:order, :placement, :user, :number, :fy, :seq, :issuedAt, :invoice, :reason, :unused,
                    :booked, :currency, :total, :taxable, :cgst, :sgst, :igst, :rate, :supply, :heldFrom)
                RETURNING id
                """)
                .param("order", order.getId())
                .param("placement", placement.getId())
                .param("user", order.getUserId())
                .param("number", number)
                .param("fy", financialYear)
                .param("seq", sequence)
                .param("issuedAt", java.sql.Timestamp.from(issuedAt))
                .param("invoice", invoice.getInvoiceNumber())
                .param("reason", reason)
                .param("unused", unused)
                .param("booked", booked)
                .param("currency", order.getCurrency())
                .param("total", gst.totalPaise())
                .param("taxable", gst.taxablePaise())
                .param("cgst", gst.cgstPaise())
                .param("sgst", gst.sgstPaise())
                .param("igst", gst.igstPaise())
                .param("rate", gst.ratePercent())
                .param("supply", gst.supplyType().name())
                .param("heldFrom", heldFrom)
                .query(UUID.class)
                .single();
        log.info("Issued credit note {} of {} paise on order {} for placement {} ({} of {} days)", number,
                total, order.getId(), placement.getId(), unused, booked);
        return Optional.of(new CreditNote(id, number, placement.getId(), invoice.getInvoiceNumber(), reason, unused,
                booked, order.getCurrency(), gst.totalPaise(), gst.taxablePaise(), gst.cgstPaise(),
                gst.sgstPaise(), gst.igstPaise(), issuedAt));
    }

    @Transactional(readOnly = true)
    public List<CreditNote> forOrder(UUID orderId) {
        return jdbc.sql("""
                SELECT id, credit_note_number, placement_id, invoice_number, reason, days_unused, days_booked,
                       currency, total_paise, taxable_paise, cgst_paise, sgst_paise, igst_paise, issued_at
                FROM credit_notes WHERE order_id = :order ORDER BY issued_at, credit_note_number
                """)
                .param("order", orderId)
                .query((rs, row) -> new CreditNote(rs.getObject("id", UUID.class), rs.getString("credit_note_number"),
                        rs.getObject("placement_id", UUID.class), rs.getString("invoice_number"),
                        rs.getString("reason"), rs.getInt("days_unused"), rs.getInt("days_booked"),
                        rs.getString("currency"), rs.getLong("total_paise"), rs.getLong("taxable_paise"),
                        rs.getLong("cgst_paise"), rs.getLong("sgst_paise"), rs.getLong("igst_paise"),
                        rs.getTimestamp("issued_at").toInstant()))
                .list();
    }

    /** The row the order booked that this placement continues, following moves back. */
    static Placement originalBooking(Placement placement, List<Placement> ofOrder) {
        Placement current = placement;
        for (int hops = 0; current.getMovedFrom() != null && hops < ofOrder.size(); hops++) {
            UUID previous = current.getMovedFrom();
            Optional<Placement> earlier = ofOrder.stream().filter(p -> previous.equals(p.getId())).findFirst();
            if (earlier.isEmpty()) {
                break;
            }
            current = earlier.get();
        }
        return current;
    }

    /** The placement's share of the order, for its unused days; rounded down to the paisa. */
    static long amount(long orderPaise, int daysUnused, int daysBooked, int placementsInOrder) {
        if (orderPaise <= 0 || daysUnused <= 0 || daysBooked <= 0 || placementsInOrder <= 0) {
            return 0;
        }
        int unused = Math.min(daysUnused, daysBooked);
        return Math.multiplyExact(orderPaise, (long) unused) / ((long) daysBooked * placementsInOrder);
    }

    private long nextSequence(String financialYear) {
        jdbc.sql("""
                INSERT INTO credit_note_counters (financial_year, last_number) VALUES (:fy, 0)
                ON CONFLICT (financial_year) DO NOTHING
                """).param("fy", financialYear).update();
        long last = jdbc.sql("SELECT last_number FROM credit_note_counters WHERE financial_year = :fy FOR UPDATE")
                .param("fy", financialYear)
                .query(Long.class)
                .single();
        long next = last + 1;
        jdbc.sql("UPDATE credit_note_counters SET last_number = :next WHERE financial_year = :fy")
                .param("next", next)
                .param("fy", financialYear)
                .update();
        return next;
    }
}
