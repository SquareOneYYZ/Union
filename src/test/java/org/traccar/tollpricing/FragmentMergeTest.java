package org.traccar.tollpricing;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.traccar.model.TollTraversal;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * One 407 drive the map's toll tags split in two (docs/toll-pricing/20 §3.6): Hwy 403 to Hwy 400
 * eastbound, entered 2026-03-17 12:12 (42.89 as one trip), cut between Mississauga Road and Hurontario.
 */
public class FragmentMergeTest {

    // Mid-segment points: Mississauga Rd-Mavis (~km 41.3) and Mavis-Hurontario (~km 44.05).
    private static final double[] GAP_START = {43.6294195, -79.749962};
    private static final double[] GAP_END = {43.6473465, -79.726657};
    private static final double[] HWY_403 = {43.526442, -79.735966};
    private static final double[] HWY_400 = {43.783547, -79.535593};

    private static TraversalBuilder builder;

    @BeforeAll
    public static void load() throws Exception {
        builder = new TraversalBuilder(FacilityRegistry.loadResource());
    }

    private static Date at(String time) {
        return Date.from(Instant.parse(time));
    }

    private static TollTraversal fragment(long id, long enterEventId, long exitEventId,
                                          double[] from, String fromTime, double[] to, String toTime) {
        TollTraversal row = builder.build(7, exitEventId, enterEventId,
                new TraversalBuilder.Edge(enterEventId * 10, from[0], from[1], at(fromTime)),
                new TraversalBuilder.Edge(exitEventId * 10, to[0], to[1], at(toTime)),
                1000, new Date(), () -> null, null, TollTransponders.NONE);
        row.setId(id);
        return row;
    }

    @Test
    public void aSplitDriveIsChargedAsOneTrip() throws Exception {
        TollTraversal first = fragment(501, 1, 2, HWY_403, "2026-03-17T12:12:00Z", GAP_START, "2026-03-17T12:22:00Z");
        TollTraversal second = fragment(0, 3, 4, GAP_END, "2026-03-17T12:23:30Z", HWY_400, "2026-03-17T12:40:00Z");
        assertNotNull(first.getAmount());
        assertNotNull(second.getAmount());
        // Unmerged, the per-trip fees (1.00 + 5.30) would be paid twice.
        assertEquals(1, first.getAmount().add(second.getAmount()).compareTo(new BigDecimal("42.89")));

        TollTraversal merged = builder.mergeFragment(first, second, new Date(), TollTransponders.NONE);

        assertNotNull(merged);
        assertEquals(0, first.getAmount().add(merged.getAmount()).compareTo(new BigDecimal("42.89")));
        assertEquals(4, merged.getExitEventId());
        assertEquals(3, merged.getEnterEventId());                 // its own enter event
        assertEquals(HWY_403[0], merged.getEnterLatitude());       // but the drive's enter position
        assertEquals(0, merged.getEnterTime().compareTo(at("2026-03-17T12:12:00Z")));
        assertEquals("407-etr", merged.getFacilityId());
        Map<?, ?> inputs = new ObjectMapper().readValue(merged.getInputs(), Map.class);
        assertEquals(501, ((Number) inputs.get("mergedFrom")).intValue());
        assertEquals(0, new BigDecimal(inputs.get("tripTotal").toString()).compareTo(new BigDecimal("42.89")));
        assertEquals(1, ((Number) inputs.get("driveEnterEventId")).intValue());
    }

    @Test
    public void theRowsAddUpEvenIfTheDeviceSettingChangedBetweenFragments() {
        // The first piece was stored plate-billed; a transponder is set before the second is priced.
        TollTraversal first = fragment(501, 1, 2, HWY_403, "2026-03-17T12:12:00Z", GAP_START, "2026-03-17T12:22:00Z");
        first.setAmount(first.getAmount().subtract(new BigDecimal("5.30")));   // as if stored by transponder
        TollTraversal second = fragment(0, 3, 4, GAP_END, "2026-03-17T12:23:30Z", HWY_400, "2026-03-17T12:40:00Z");
        TollTraversal merged = builder.mergeFragment(first, second, new Date(), TollTransponders.NONE);
        assertNotNull(merged);
        assertEquals(0, first.getAmount().add(merged.getAmount()).compareTo(new BigDecimal("42.89")));
    }

    @Test
    public void aThirdFragmentAddsOnlyItsIncrement() {
        // The second row of an earlier merge starts where the drive did, so chaining stays exact.
        TollTraversal first = fragment(501, 1, 2, HWY_403, "2026-03-17T12:12:00Z", GAP_START, "2026-03-17T12:22:00Z");
        double[] beyond = {43.669851, -79.700818};   // Hwy 410
        TollTraversal second = fragment(0, 3, 4, GAP_END, "2026-03-17T12:23:30Z", beyond, "2026-03-17T12:26:00Z");
        TollTraversal merged = builder.mergeFragment(first, second, new Date(), TollTransponders.NONE);
        assertNotNull(merged);
        merged.setId(502);
        double[] after = {43.68, -79.68};
        TollTraversal third = fragment(0, 5, 6, after, "2026-03-17T12:27:00Z", HWY_400, "2026-03-17T12:40:00Z");
        TollTraversal merged2 = builder.mergeFragment(merged, third, new Date(), TollTransponders.NONE);
        assertNotNull(merged2);
        BigDecimal total = first.getAmount().add(merged.getAmount()).add(merged2.getAmount());
        assertEquals(0, total.compareTo(new BigDecimal("42.89")));
    }

    @Test
    public void leavingAndComingBackAtTheSameSpotStaysTwoTrips() {
        // A stop off an interchange: four minutes, no progress along the corridor; ETR bills two trips.
        TollTraversal first = fragment(501, 1, 2, HWY_403, "2026-03-17T12:12:00Z", GAP_START, "2026-03-17T12:22:00Z");
        TollTraversal second = fragment(0, 3, 4, GAP_START, "2026-03-17T12:26:00Z", HWY_400, "2026-03-17T12:40:00Z");
        assertNull(builder.mergeFragment(first, second, new Date(), TollTransponders.NONE));
    }

    @Test
    public void aLongGapStaysTwoTrips() {
        TollTraversal first = fragment(501, 1, 2, HWY_403, "2026-03-17T12:12:00Z", GAP_START, "2026-03-17T12:22:00Z");
        TollTraversal second = fragment(0, 3, 4, GAP_END, "2026-03-17T12:28:00Z", HWY_400, "2026-03-17T12:45:00Z");
        assertNull(builder.mergeFragment(first, second, new Date(), TollTransponders.NONE));
    }

    @Test
    public void turningBackStaysTwoTrips() {
        TollTraversal first = fragment(501, 1, 2, HWY_403, "2026-03-17T12:12:00Z", GAP_START, "2026-03-17T12:22:00Z");
        TollTraversal second = fragment(0, 3, 4, GAP_END, "2026-03-17T12:23:30Z", HWY_403, "2026-03-17T12:40:00Z");
        assertNull(builder.mergeFragment(first, second, new Date(), TollTransponders.NONE));
    }

    @Test
    public void anAlreadyMergedOrUnpricedRowIsNotMergedAgain() {
        TollTraversal first = fragment(501, 1, 2, HWY_403, "2026-03-17T12:12:00Z", GAP_START, "2026-03-17T12:22:00Z");
        TollTraversal second = fragment(0, 3, 4, GAP_END, "2026-03-17T12:23:30Z", HWY_400, "2026-03-17T12:40:00Z");
        first.setMergedIntoId(9);
        assertNull(builder.mergeFragment(first, second, new Date(), TollTransponders.NONE));
        first.setMergedIntoId(0);
        first.setAmount(null);
        assertNull(builder.mergeFragment(first, second, new Date(), TollTransponders.NONE));
    }

    @Test
    public void aTransponderDriveStillPaysTheTripChargeOnce() {
        TollTransponders etr = TollTransponders.parse("407-etr");
        TollTraversal first = builder.build(7, 2, 1,
                new TraversalBuilder.Edge(10, HWY_403[0], HWY_403[1], at("2026-03-17T12:12:00Z")),
                new TraversalBuilder.Edge(20, GAP_START[0], GAP_START[1], at("2026-03-17T12:22:00Z")),
                1000, new Date(), () -> null, null, etr);
        first.setId(501);
        TollTraversal second = builder.build(7, 4, 3,
                new TraversalBuilder.Edge(30, GAP_END[0], GAP_END[1], at("2026-03-17T12:23:30Z")),
                new TraversalBuilder.Edge(40, HWY_400[0], HWY_400[1], at("2026-03-17T12:40:00Z")),
                1000, new Date(), () -> null, null, etr);
        TollTraversal merged = builder.mergeFragment(first, second, new Date(), etr);
        assertNotNull(merged);
        assertEquals(0, first.getAmount().add(merged.getAmount()).compareTo(new BigDecimal("37.59")));
        assertEquals("transponder", merged.getPaymentMethod());
    }
}
