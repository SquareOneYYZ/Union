package org.traccar.tollpricing;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.traccar.model.TollTraversal;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A vehicle that pays by the operator's transponder ({@link TollTransponders}): the 407's camera charge
 * is not applied, and flat facilities charge each plaza from the card's transponder column.
 */
public class TransponderPricingTest {

    private static FacilityRegistry registry;
    private static DistanceZonedCard card2026;

    @BeforeAll
    public static void load() throws Exception {
        registry = FacilityRegistry.loadResource();
        card2026 = DistanceZonedCard.loadResource("407-etr-2026-light.json");
    }

    private static BigDecimal price407(String entryLocal, double km, boolean transponder) throws Exception {
        Map<String, Double> zoneKm = new LinkedHashMap<>();
        zoneKm.put("Z6", km);
        return DistanceZonedEstimator.price(card2026, LocalDateTime.parse(entryLocal), "westbound", zoneKm,
                false, transponder).getAmount();
    }

    /**
     * Trips from a real ETR transponder statement (bill period 2026-11-05 to 2026-12-04): Hwy 427 to Dixie
     * Road and to Hwy 410, all in zone 6 westbound, at ETR's own billed km. Each was billed its toll plus
     * the $1.00 trip toll charge and no camera charge.
     */
    @Test
    public void the407MatchesAnEtrTransponderStatement() throws Exception {
        Object[][] trips = {
            {"2026-11-07T02:41", 9.280, "5.69"},     // Sat night: toll 4.69
            {"2026-11-07T17:43", 9.280, "8.72"},     // Sat 10 a.m. band: toll 7.72
            {"2026-11-08T18:38", 11.503, "10.57"},   // Sun: toll 9.57
            {"2026-11-17T16:59", 11.503, "12.52"},   // Tue 3:30 p.m. band: toll 11.52
            {"2026-11-23T11:09", 11.503, "9.23"},    // Mon 10:30 a.m. band: toll 8.23
        };
        for (Object[] t : trips) {
            BigDecimal transponder = price407((String) t[0], (Double) t[1], true);
            BigDecimal plate = price407((String) t[0], (Double) t[1], false);
            assertEquals(0, new BigDecimal((String) t[2]).compareTo(transponder), (String) t[0]);
            assertEquals(0, transponder.add(new BigDecimal("5.30")).compareTo(plate), (String) t[0]);
        }
    }

    @Test
    public void the407TransponderTripHasNoCameraLine() throws Exception {
        Map<String, Double> zoneKm = Map.of("Z6", 9.28);
        TollEstimate e = DistanceZonedEstimator.price(card2026, LocalDateTime.parse("2026-11-07T02:41"),
                "westbound", zoneKm, false, true);
        List<String> items = e.getLines().stream().map(TollEstimate.Line::item).toList();
        assertTrue(items.contains("trip_toll_charge"), items.toString());
        assertFalse(items.contains("camera_charge"), items.toString());
    }

    @Test
    public void the2027CardKeepsTheTripChargeAndDropsTheCameraCharge() throws Exception {
        DistanceZonedCard card2027 = DistanceZonedCard.loadResource("407-etr-2027-light.json");
        assertEquals(0, BigDecimal.ONE.compareTo(card2027.perTripFee("Trip Toll Charge", true)));
        assertNull(card2027.perTripFee("Camera Charge", true));
        assertEquals(0, new BigDecimal("5.40").compareTo(card2027.perTripFee("Camera Charge", false)));
    }

    @Test
    public void aPlateFeeMarkedNotApplicableFailsTheCard() throws Exception {
        // The real 2026 card with one change: the no-transponder camera charge reads N/A.
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode root;
        try (var in = getClass().getResourceAsStream("/toll-pricing/cards/407-etr-2026-light.json")) {
            root = mapper.readTree(in);
        }
        for (com.fasterxml.jackson.databind.JsonNode fee : root.path("fees")) {
            if (fee.path("name").asText().startsWith("Camera Charge")) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) fee).put("without_transponder", "N/A");
            }
        }
        byte[] bytes = mapper.writeValueAsBytes(root);
        Exception e = assertThrows(Exception.class, () -> DistanceZonedCard.load(new ByteArrayInputStream(bytes)));
        assertTrue(e.getMessage().contains("fee not per trip: Camera Charge = N/A"), e.getMessage());
    }

    /** Every plaza on every flat facility has a transponder rate, never above its plate rate. */
    @Test
    public void everyFlatPlazaHasATransponderRate() {
        Date[] dates = {
            Date.from(Instant.parse("2026-09-21T17:00:00Z")),
            Date.from(Instant.parse("2027-02-01T17:00:00Z")),
            Date.from(Instant.parse("2026-09-21T05:00:00Z")),   // NWP night band
        };
        List<String> problems = new ArrayList<>();
        int checked = 0;
        for (GantrySet s : registry.getGantrySets()) {
            for (GantrySet.Point p : s.getPoints()) {
                for (Date d : dates) {
                    GantrySet.Rate plate = s.rateAt(p, d, false);
                    GantrySet.Rate transponder = s.rateAt(p, d, true);
                    if (plate == null) {
                        continue;   // before the row's own effective date
                    }
                    checked++;
                    if (transponder == null) {
                        problems.add(p.facilityId() + ":" + p.plaza() + " no transponder rate");
                    } else if (transponder.amount().compareTo(plate.amount()) > 0) {
                        problems.add(p.facilityId() + ":" + p.plaza() + " transponder above plate");
                    }
                }
            }
        }
        assertTrue(checked > 900, "checked " + checked);
        assertTrue(problems.isEmpty(), problems.toString());
    }

    /** One published plaza per facility: the transponder rate is the card's transponder column. */
    @Test
    public void transponderRatesComeFromEachCardsTransponderColumn() {
        Date day = Date.from(Instant.parse("2026-09-21T17:00:00Z"));   // 11:00-13:00 local everywhere: NWP day band
        Map<String, String[]> expected = Map.of(   // plaza, plate, transponder
                "cfx", new String[] {"Pine Hills Main Plaza", "2.76", "1.38"},
                "istha", new String[] {"South Beloit", "4.90", "0.95"},
                "e470", new String[] {"Plaza A", "4.20", "2.60"},
                "nwp", new String[] {"Mainline", "8.85", "7.50"},
                "fte", new String[] {"296 - CR 470", "1.45", "1.16"},
                "a30", new String[] {"Pont P-10942", "4.40", "4.40"});
        Set<String> seen = new java.util.HashSet<>();
        for (GantrySet s : registry.getGantrySets()) {
            String[] want = expected.get(s.getFacilityId());
            assertNotNull(want, s.getFacilityId());
            for (GantrySet.Point p : s.getPoints()) {
                if (p.plaza().endsWith("|" + want[0]) && seen.add(s.getFacilityId())) {
                    assertEquals(0, new BigDecimal(want[1]).compareTo(s.rateAt(p, day, false).amount()), p.plaza());
                    assertEquals(0, new BigDecimal(want[2]).compareTo(s.rateAt(p, day, true).amount()), p.plaza());
                }
            }
        }
        assertEquals(expected.keySet(), seen);
    }

    private static List<PassageDetector.TrailPoint> sr408East() {
        List<PassageDetector.TrailPoint> trail = new ArrayList<>();
        long t = Instant.parse("2026-09-21T12:00:00Z").toEpochMilli();
        double step = (100 / 3.6 * 10) / (111320 * Math.cos(Math.toRadians(28.5482)));
        for (double lon = -81.505; lon <= -81.430; lon += step) {
            trail.add(new PassageDetector.TrailPoint(28.5482, lon, new Date(t)));
            t += 10_000;
        }
        return trail;
    }

    @Test
    public void aCfxTransponderTripIsChargedTheElectronicRate() {
        List<PassageDetector.TrailPoint> trail = sr408East();
        List<GantrySet> sets = registry.getGantrySets();
        FlatPricer.Result plate = FlatPricer.price(trail, sets, trail.get(0).fixTime());
        FlatPricer.Result epass = FlatPricer.price(trail, sets, trail.get(0).fixTime(),
                TollTransponders.parse("cfx,fte"));
        FlatPricer.Result other = FlatPricer.price(trail, sets, trail.get(0).fixTime(),
                TollTransponders.parse("istha"));   // an I-PASS only: CFX still bills the plate
        assertEquals(0, new BigDecimal("4.80").compareTo(plate.estimate().getAmount()));
        assertEquals(0, new BigDecimal("2.40").compareTo(epass.estimate().getAmount()));
        assertEquals(0, new BigDecimal("4.80").compareTo(other.estimate().getAmount()));
        assertEquals(TollTransponders.PAYMENT_LICENSE_PLATE, plate.paymentMethod());
        assertEquals(TollTransponders.PAYMENT_TRANSPONDER, epass.paymentMethod());
        assertEquals(TollTransponders.PAYMENT_LICENSE_PLATE, other.paymentMethod());
        assertEquals(List.of("cfx"), epass.inputs().get("transponderFacilities"));
        assertNull(plate.inputs().get("transponderFacilities"));
    }

    @Test
    public void theRowRecordsThePaymentMethodAndDropsThe407CameraCharge() {
        TraversalBuilder builder = new TraversalBuilder(registry);
        TraversalBuilder.Edge at403 = new TraversalBuilder.Edge(
                11, 43.526442, -79.735966, Date.from(Instant.parse("2026-03-17T12:12:00Z")));
        TraversalBuilder.Edge at400 = new TraversalBuilder.Edge(
                12, 43.783547, -79.535593, Date.from(Instant.parse("2026-03-17T12:40:00Z")));
        TollTraversal plate = builder.build(7, 105, 101, at403, at400, 42300, new Date(), () -> null, null,
                TollTransponders.parse("istha"));
        TollTraversal transponder = builder.build(7, 105, 101, at403, at400, 42300, new Date(), () -> null, null,
                TollTransponders.parse(" 407-ETR "));
        assertEquals(0, new BigDecimal("42.89").compareTo(plate.getAmount()));
        assertEquals(0, new BigDecimal("37.59").compareTo(transponder.getAmount()));
        assertEquals(TollTransponders.PAYMENT_LICENSE_PLATE, plate.getPaymentMethod());
        assertEquals(TollTransponders.PAYMENT_TRANSPONDER, transponder.getPaymentMethod());
        assertTrue(transponder.getInputs().contains("\"transponders\":\"407-etr\""), transponder.getInputs());
        assertFalse(transponder.getInputs().contains("camera_charge"), transponder.getInputs());
        assertTrue(plate.getInputs().contains("camera_charge"), plate.getInputs());
    }

    @Test
    public void aTripTollChargeMarkedNotApplicableForATransponderFailsTheCard() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode root;
        try (var in = getClass().getResourceAsStream("/toll-pricing/cards/407-etr-2026-light.json")) {
            root = mapper.readTree(in);
        }
        for (com.fasterxml.jackson.databind.JsonNode fee : root.path("fees")) {
            if (fee.path("name").asText().startsWith("Trip Toll Charge")) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) fee).put("with_transponder", "N/A");
            }
        }
        byte[] bytes = mapper.writeValueAsBytes(root);
        Exception e = assertThrows(Exception.class, () -> DistanceZonedCard.load(new ByteArrayInputStream(bytes)));
        assertTrue(e.getMessage().contains("Trip Toll Charge (with transponder) = N/A"), e.getMessage());
    }

    /**
     * Beachline West is one gantry where CFX and the Turnpike each charge a portion (CFX 1.38 either way;
     * Turnpike SunPass 0.86, toll-by-plate 1.16). Each portion follows its own operator's payment method.
     */
    @Test
    public void aSharedGantryChargesEachOperatorByItsOwnPaymentMethod() {
        List<PassageDetector.TrailPoint> trail = List.of(
                new PassageDetector.TrailPoint(28.44202, -81.386804, Date.from(Instant.parse("2026-09-21T15:00:00Z"))),
                new PassageDetector.TrailPoint(28.44602, -81.382804, Date.from(Instant.parse("2026-09-21T15:00:20Z"))));
        List<GantrySet> sets = registry.getGantrySets();
        FlatPricer.Result sunpassOnly = FlatPricer.price(trail, sets, trail.get(0).fixTime(),
                TollTransponders.parse("fte"));
        FlatPricer.Result both = FlatPricer.price(trail, sets, trail.get(0).fixTime(),
                TollTransponders.parse("cfx,fte"));
        FlatPricer.Result plate = FlatPricer.price(trail, sets, trail.get(0).fixTime());
        assertEquals(0, new BigDecimal("2.24").compareTo(sunpassOnly.estimate().getAmount()), sunpassOnly.inputs().toString());
        assertEquals(TollTransponders.PAYMENT_MIXED, sunpassOnly.paymentMethod());
        assertEquals(List.of("fte"), sunpassOnly.inputs().get("transponderFacilities"));
        assertEquals(0, new BigDecimal("2.24").compareTo(both.estimate().getAmount()));
        assertEquals(TollTransponders.PAYMENT_TRANSPONDER, both.paymentMethod());
        assertEquals(0, new BigDecimal("2.54").compareTo(plate.estimate().getAmount()));
    }

    /** A facility loaded without a transponder column never charges a transponder passage the plate rate. */
    @Test
    public void aTransponderPassageWithNoTransponderRateIsUnknownNotThePlateRate() throws Exception {
        List<java.io.InputStream> cards = new ArrayList<>();
        cards.add(getClass().getResourceAsStream("/toll-pricing/cards/a30-2026-02-28.json"));
        GantrySet plateOnly;
        try (var gantries = getClass().getResourceAsStream("/toll-pricing/gantries/a30.json")) {
            plateOnly = GantrySet.load("a30", cards, gantries, "category_b", "2_axle", true,
                    java.time.ZoneId.of("America/Toronto"));
        } finally {
            cards.get(0).close();
        }
        GantrySet.Point p = plateOnly.getPoints().get(0);
        Date day = Date.from(Instant.parse("2026-09-20T12:00:00Z"));
        assertNotNull(plateOnly.rateAt(p, day, false));
        assertNull(plateOnly.rateAt(p, day, true));
        List<PassageDetector.TrailPoint> trail = List.of(
                new PassageDetector.TrailPoint(p.lat() + 0.002, p.lon() - 0.002, day),
                new PassageDetector.TrailPoint(p.lat() - 0.002, p.lon() + 0.002, new Date(day.getTime() + 20_000)));
        FlatPricer.Result r = FlatPricer.price(trail, List.of(plateOnly), day, TollTransponders.parse("a30"));
        assertNull(r.estimate().getAmount());
        assertEquals(FlatPricer.REASON_NO_RATE, r.estimate().getReason());
        assertEquals(true, r.inputs().get("noRateTransponder"));
    }

    @Test
    public void aMistypedFacilityIsRecordedOnTheRow() {
        TraversalBuilder builder = new TraversalBuilder(registry);
        TraversalBuilder.Edge at403 = new TraversalBuilder.Edge(
                11, 43.526442, -79.735966, Date.from(Instant.parse("2026-03-17T12:12:00Z")));
        TraversalBuilder.Edge at400 = new TraversalBuilder.Edge(
                12, 43.783547, -79.535593, Date.from(Instant.parse("2026-03-17T12:40:00Z")));
        TollTraversal row = builder.build(7, 105, 101, at403, at400, 42300, new Date(), () -> null, null,
                TollTransponders.parse("407etr,sunpass,cfx"));
        assertEquals(0, new BigDecimal("42.89").compareTo(row.getAmount()));   // still the plate price
        assertTrue(row.getInputs().contains("\"unknownTransponders\":[\"407etr\",\"sunpass\"]"), row.getInputs());
        assertTrue(registry.getIds().containsAll(List.of("407-etr", "407-east", "cfx", "istha", "e470", "nwp", "fte", "a30")));
    }

    @Test
    public void a407EastRowKeepsThe407PaymentMethod() {
        TraversalBuilder builder = new TraversalBuilder(registry);
        TraversalBuilder.Edge enter = new TraversalBuilder.Edge(
                31, 43.94931, -79.02184, Date.from(Instant.parse("2026-09-21T12:00:00Z")));
        TraversalBuilder.Edge exit = new TraversalBuilder.Edge(
                32, 44.00385, -78.65991, Date.from(Instant.parse("2026-09-21T12:20:00Z")));
        TollTraversal row = builder.build(7, 105, 101, enter, exit, 30000, new Date(), () -> null, null,
                TollTransponders.parse("407-etr"));
        assertEquals("407-east", row.getFacilityId());
        assertEquals(TollEstimate.REASON_NOT_BILLABLE, row.getReason());
        assertEquals(TollTransponders.PAYMENT_TRANSPONDER, row.getPaymentMethod());
    }

    @Test
    public void unpricedRowsSayWhatTheDeviceIsKnownToPay() {
        TraversalBuilder builder = new TraversalBuilder(registry);
        TraversalBuilder.Edge exit = new TraversalBuilder.Edge(
                12, 43.783547, -79.535593, Date.from(Instant.parse("2026-03-17T12:40:00Z")));
        assertEquals(TollTransponders.PAYMENT_LICENSE_PLATE, builder.build(7, 105, 0, null, exit, 0, new Date(),
                () -> null, null, TollTransponders.NONE).getPaymentMethod());
        assertEquals(TollTransponders.PAYMENT_TRANSPONDER, builder.build(7, 105, 0, null, exit, 0, new Date(),
                () -> null, null, TollTransponders.parse("*")).getPaymentMethod());
        assertEquals(TollTransponders.PAYMENT_UNKNOWN, builder.build(7, 105, 0, null, exit, 0, new Date(),
                () -> null, null, TollTransponders.parse("407-etr")).getPaymentMethod());
    }

    @Test
    public void attributeParsing() {
        assertTrue(TollTransponders.parse(null).isNone());
        assertTrue(TollTransponders.parse(" , ").isNone());
        assertTrue(TollTransponders.parse(" None ").isNone());
        assertTrue(TollTransponders.parse("*").covers("anything"));
        TollTransponders t = TollTransponders.parse("CFX, fte");
        assertTrue(t.covers("cfx") && t.covers("fte"));
        assertFalse(t.covers("istha"));
        assertFalse(t.covers(null));
        assertEquals("cfx,fte", t.toString());
        assertEquals(TollTransponders.PAYMENT_MIXED, t.paymentMethod(List.of("cfx", "istha")));
        assertEquals(TollTransponders.PAYMENT_UNKNOWN, t.paymentMethod(List.of()));
        assertTrue(t.covers("CFX"));
        assertEquals("cfx,fte", TollTransponders.parse("[\"cfx\", \"fte\"]").toString());   // entered as JSON
        assertEquals(Set.of("sunpass"), TollTransponders.parse("cfx,SunPass").unknown(Set.of("cfx", "fte")));
        assertTrue(TollTransponders.parse("*").unknown(Set.of("cfx")).isEmpty());
        assertEquals(TollTransponders.PAYMENT_TRANSPONDER, TollTransponders.parse("*").paymentMethod(List.of()));
    }
}
