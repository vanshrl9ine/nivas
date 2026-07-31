package com.nivas.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.nivas.billing.BillingService;
import com.nivas.billing.OrderService;
import com.nivas.billing.dto.BillingDtos.CheckoutRequest;
import com.nivas.billing.dto.BillingDtos.CheckoutResponse;
import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.catalog.dto.PropertyDtos.PropertyDetailResponse;
import com.nivas.common.exception.ConflictException;
import com.nivas.home.HomeService;
import com.nivas.home.dto.HomeDtos.HomePage;
import com.nivas.home.dto.HomeDtos.HomeSection;
import com.nivas.placement.PlacementService;
import com.nivas.placement.domain.Surface;
import com.nivas.search.document.PropertyDocument;
import com.nivas.security.AppUserPrincipal;
import com.nivas.support.IntegrationTest;
import com.nivas.support.TestListings;
import com.nivas.support.TestPlans;

/**
 * Slots: the inventory sellers actually buy.
 *
 * <p>A home page position is a finite thing sold for a period, so the failure
 * mode that matters is selling the same one twice. The application checks
 * availability before booking, but that check and the insert are not atomic —
 * two buyers can both be told a slot is free. The Postgres exclusion constraint
 * is what makes that unsellable, and the tests here hold it to that rather than
 * only exercising the friendly path above it.
 */
@IntegrationTest
class PlacementIT {

    private static final Duration PIPELINE_TIMEOUT = Duration.ofSeconds(30);
    private static final String CITY = "Bengaluru";

    /** What BOOST_CITY_HOME actually sells; the hero belongs to the maximizer. */
    private static final Surface BOOSTED = Surface.CITY_HOME_FEATURED;

    @Autowired
    private PlacementService placementService;

    @Autowired
    private BillingService billingService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private HomeService homeService;

    @Autowired
    private MockPaymentGateway gateway;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private ElasticsearchOperations elasticsearch;

    @Autowired
    private TestListings listings;

    @Autowired
    private TestPlans plans;

    private AppUserPrincipal seller;

    @BeforeEach
    void setUp() {
        seller = listings.newSeller();
        plans.grantGenerousQuota(seller.getId());
        // Placements are city-scoped and these tests count what is live in one
        // city, so previous tests' bookings must not leak into the assertions.
        jdbc.sql("DELETE FROM placements").update();
    }

    @Test
    @DisplayName("the database refuses two listings in the same slot for overlapping dates")
    void exclusionConstraintRejectsADoubleBooking() {
        UUID first = published("Hero slot, first buyer").id();
        UUID second = published("Hero slot, second buyer").id();
        UUID packageId = billingService.requirePackage("BOOST_CITY_HOME").getId();
        LocalDate today = LocalDate.now();

        insert(first, packageId, Surface.CITY_HOME_HERO, 0, today, today.plusDays(30));

        /*
         * Deliberately bypasses PlacementService.availability(). That check
         * cannot close this race — two requests can both read the slot as free
         * before either inserts — so the guarantee has to live in the database,
         * and a test that went through the friendly path would prove only that
         * the friendly path is friendly.
         */
        assertThatThrownBy(() ->
                insert(second, packageId, Surface.CITY_HOME_HERO, 0, today.plusDays(10), today.plusDays(40)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ex_placements_no_double_booking");
    }

    @Test
    @DisplayName("the same slot is resellable the day the previous booking ends")
    void adjacentPeriodsDoNotCollide() {
        UUID first = published("January buyer").id();
        UUID second = published("February buyer").id();
        UUID packageId = billingService.requirePackage("BOOST_CITY_HOME").getId();
        LocalDate today = LocalDate.now();

        insert(first, packageId, Surface.CITY_HOME_FEATURED, 1, today, today.plusDays(30));

        // The period is a half-open daterange, so a booking that starts on the
        // day the previous one ends does not overlap. A closed range here would
        // make every slot unsellable for a day between bookings — a bug worth a
        // test, because it would look like nothing more than an odd gap.
        assertThatCode(() ->
                insert(second, packageId, Surface.CITY_HOME_FEATURED, 1, today.plusDays(30), today.plusDays(60)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a sold-out surface is refused before anyone is charged")
    void soldOutSurfaceIsRefusedAtBooking() {
        var salesPackage = billingService.requirePackage("BOOST_CITY_HOME");
        LocalDate today = LocalDate.now();
        LocalDate until = today.plusDays(30);

        // The surface this package actually sells. Asking capacityOf() rather
        // than hard-coding six keeps the test honest if the inventory changes.
        int capacity = placementService.capacityOf(BOOSTED);
        for (int i = 0; i < capacity; i++) {
            placementService.book(salesPackage, published("Buyer " + i).id(), null, CITY, today, until);
        }

        assertThat(placementService.availability(BOOSTED, CITY, today, until).soldOut()).isTrue();

        UUID lateComer = published("One buyer too many").id();
        assertThatThrownBy(() ->
                placementService.book(salesPackage, lateComer, null, CITY, today, until))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("slots are free");

        // Another city is untouched: the constraint scopes by city, so selling
        // out Bengaluru must not sell out Pune.
        assertThat(placementService.availability(BOOSTED, "Pune", today, until).soldOut()).isFalse();
    }

    @Test
    @DisplayName("a booking against an order that does not exist fails as itself")
    void aBadOrderIdIsNotReportedAsALostSlot() {
        var salesPackage = billingService.requirePackage("BOOST_CITY_HOME");
        LocalDate today = LocalDate.now();

        /*
         * placements.order_id has a foreign key to orders. Every integrity
         * violation used to be translated into "that slot was taken while you
         * were checking out", so a caller passing a bad order id got a message
         * describing a race that had not happened — and the surface was wide
         * open at the time.
         */
        assertThatThrownBy(() -> placementService.book(
                salesPackage, published("Orphan booking").id(), UUID.randomUUID(),
                CITY, today, today.plusDays(30)))
                .isNotInstanceOf(ConflictException.class)
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(placementService.availability(BOOSTED, CITY, today, today.plusDays(30)).freeCount())
                .as("the failed booking must not have held a slot")
                .isEqualTo(placementService.capacityOf(BOOSTED));
    }

    @Test
    @DisplayName("an audience maximizer takes over the city home page it was bought for")
    void audienceMaximizerTakesOverTheCityPage() {
        PropertyDetailResponse hero = published("The whole page belongs to this one");

        assertThat(homeService.forCity(CITY).takeover())
                .as("nothing is bought yet")
                .isFalse();

        CheckoutResponse checkout = orderService.checkout(seller.getId(),
                new CheckoutRequest("AUDIENCE_MAXIMIZER", hero.id(), CITY));
        assertThat(deliver(checkout.gatewayOrderId())).isTrue();

        assertThat(placementService.isTakenOver(CITY, LocalDate.now()))
                .as("the pack books every hero slot, which is what a takeover is")
                .isTrue();

        // The page hydrates from Elasticsearch, so wait for the listing to
        // arrive through the outbox rather than sleeping.
        await().atMost(PIPELINE_TIMEOUT).untilAsserted(() -> {
            elasticsearch.indexOps(PropertyDocument.class).refresh();

            HomePage page = homeService.forCity(CITY);
            assertThat(page.takeover()).isTrue();
            assertThat(page.sections()).isNotEmpty();

            HomeSection first = page.sections().getFirst();
            assertThat(first.kind())
                    .as("paid placement has to be labelled as paid")
                    .isEqualTo("PROMOTED");
            assertThat(first.listings()).extracting(listing -> listing.id().toString())
                    .contains(hero.id().toString());
        });

        // A takeover is bought per city. The all-India page is not for sale this
        // way, and Pune's page belongs to Pune.
        assertThat(homeService.national().takeover()).isFalse();
        assertThat(homeService.forCity("Pune").takeover()).isFalse();
    }

    @Test
    @DisplayName("a refunded or failed order puts its slots back on sale")
    void cancellingAnOrderReleasesItsSlots() {
        var salesPackage = billingService.requirePackage("BOOST_CITY_HOME");
        LocalDate today = LocalDate.now();
        LocalDate until = today.plusDays(30);

        PropertyDetailResponse listing = published("Briefly promoted");
        // A real order, because placements.order_id is a foreign key.
        UUID orderId = orderService.checkout(seller.getId(),
                new CheckoutRequest("BOOST_CITY_HOME", listing.id(), CITY)).orderId();

        int before = placementService.availability(BOOSTED, CITY, today, until).freeCount();
        placementService.book(salesPackage, listing.id(), orderId, CITY, today, until);
        assertThat(placementService.availability(BOOSTED, CITY, today, until).freeCount())
                .isEqualTo(before - 1);

        placementService.cancelForOrder(orderId);

        assertThat(placementService.availability(BOOSTED, CITY, today, until).freeCount())
                .as("a cancelled booking must not hold inventory nobody is paying for")
                .isEqualTo(before);
    }

    // -- helpers -------------------------------------------------------------

    private PropertyDetailResponse published(String title) {
        return listings.published(seller, title, new BigDecimal("45000"));
    }

    private boolean deliver(String gatewayOrderId) {
        String body = """
                {
                  "id": "evt_%s",
                  "event": "payment.captured",
                  "payload": {"payment": {"entity": {
                    "id": "pay_%s", "order_id": "%s", "error_description": null
                  }}}
                }
                """.formatted(UUID.randomUUID(), UUID.randomUUID(), gatewayOrderId);
        return orderService.handleWebhook(body, gateway.signForTesting(body));
    }

    /** Writes a placement row directly, so the constraint is what is being tested. */
    private void insert(UUID propertyId, UUID packageId, Surface surface, int slot,
            LocalDate from, LocalDate to) {
        jdbc.sql("""
                INSERT INTO placements
                    (property_id, package_id, surface, scope_key, slot_index, starts_on, ends_on)
                VALUES (:propertyId, :packageId, :surface, :scopeKey, :slot, :startsOn, :endsOn)
                """)
                .param("propertyId", propertyId)
                .param("packageId", packageId)
                .param("surface", surface.name())
                .param("scopeKey", surface.scopeKey(CITY))
                .param("slot", slot)
                .param("startsOn", from)
                .param("endsOn", to)
                .update();
    }
}
