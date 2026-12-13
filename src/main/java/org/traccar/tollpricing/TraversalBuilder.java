package org.traccar.tollpricing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.traccar.model.TollTraversal;

import java.math.BigDecimal;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Builds the one row a toll exit produces, from values the job has already read. No I/O, so every
 * outcome - priced, unknown, unmatched - is unit-testable. Every exit yields exactly one row: an
 * unpriceable exit gets a reason rather than being skipped, which is what keeps the job's watermark
 * (the highest exit event id in the table) moving.
 */
public final class TraversalBuilder {

    public static final String REASON_NO_ENTER_EVENT = "NO_ENTER_EVENT";
    public static final String REASON_NO_POSITION = "NO_POSITION";
    public static final String REASON_NO_FACILITY = "NO_FACILITY";
    public static final String REASON_ERROR = "ERROR";
    /** On a fragment whose drive continued in a later row ({@code mergedIntoId}); its amount still counts. */
    public static final String REASON_MERGED = "MERGED";

    /** Longest gap between one fragment's exit and the next one's enter that can still be one drive. */
    static final long MERGE_MAX_GAP_MS = 5 * 60_000L;
    /** Slowest average speed along the corridor across that gap that still means "never left it". */
    static final double MERGE_MIN_SPEED_KMH = 60;
    /** Within a sub-second gap, a re-enter this far behind the previous exit is fix noise. */
    static final double MERGE_BACKTRACK_KM = 0.3;

    /** Fleet constant (D2): light vehicles. */
    public static final String VEHICLE_CLASS = "light";
    /** Fleet default (D3): billed by licence plate; a device's {@link TollTransponders} overrides it. */
    public static final String PAYMENT_METHOD = TollTransponders.PAYMENT_LICENSE_PLATE;

    /** A traversal edge: the position an enter or exit event points at. */
    public record Edge(long positionId, double latitude, double longitude, Date fixTime) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final FacilityRegistry registry;

    public TraversalBuilder(FacilityRegistry registry) {
        this.registry = registry;
    }

    /**
     * @param enterEventId 0 when no enter event precedes this exit
     * @param enter        null when there is no enter event or its position is gone
     * @param exit         null when the exit's position is gone
     * @param tollDistance the exit event's odometer distance, metres
     */
    public TollTraversal build(long deviceId, long exitEventId, long enterEventId,
                               Edge enter, Edge exit, double tollDistance, Date now) {
        return build(deviceId, exitEventId, enterEventId, enter, exit, tollDistance, now, () -> null, null,
                TollTransponders.NONE);
    }

    public TollTraversal build(long deviceId, long exitEventId, long enterEventId,
                               Edge enter, Edge exit, double tollDistance, Date now,
                               Supplier<List<PassageDetector.TrailPoint>> trail, Date trailStart) {
        return build(deviceId, exitEventId, enterEventId, enter, exit, tollDistance, now, trail, trailStart,
                TollTransponders.NONE);
    }

    /**
     * @param trail      reads the positions to test against flat facilities' toll points; only called
     *                   when the traversal is not on a distance-zoned corridor
     * @param trailStart where that trail starts (the enter, or an earlier fragment's exit), for offsets
     * @param transponders the facilities the device pays by transponder (its {@value TollTransponders#ATTRIBUTE})
     */
    public TollTraversal build(long deviceId, long exitEventId, long enterEventId,
                               Edge enter, Edge exit, double tollDistance, Date now,
                               Supplier<List<PassageDetector.TrailPoint>> trail, Date trailStart,
                               TollTransponders transponders) {
        TollTraversal row = new TollTraversal();
        row.setDeviceId(deviceId);
        row.setExitEventId(exitEventId);
        row.setEnterEventId(enterEventId);
        row.setDistance(tollDistance);
        row.setVehicleClass(VEHICLE_CLASS);
        row.setPaymentMethod(transponders.paymentMethod(List.of()));
        row.setCalcVersion(TollEstimate.CALC_VERSION);
        row.setPricedAt(now);
        if (enter != null) {
            row.setEnterPositionId(enter.positionId());
            row.setEnterTime(enter.fixTime());
            row.setEnterLatitude(enter.latitude());
            row.setEnterLongitude(enter.longitude());
        }
        if (exit != null) {
            row.setExitPositionId(exit.positionId());
            row.setExitTime(exit.fixTime());
            row.setExitLatitude(exit.latitude());
            row.setExitLongitude(exit.longitude());
        }

        Map<String, Object> inputs = new LinkedHashMap<>();
        if (!transponders.isNone()) {
            inputs.put("transponders", transponders.toString());
            Set<String> unknown = transponders.unknown(registry.getIds());
            if (!unknown.isEmpty()) {
                inputs.put("unknownTransponders", unknown);   // a typo: those ids price nothing by transponder
            }
        }
        if (enterEventId == 0) {
            return unpriced(row, REASON_NO_ENTER_EVENT, inputs);
        }
        if (enter == null || exit == null || enter.fixTime() == null) {
            return unpriced(row, REASON_NO_POSITION, inputs);
        }
        Optional<FacilityRegistry.Facility> facility = registry.match(
                enter.latitude(), enter.longitude(), exit.latitude(), exit.longitude());
        if (facility.isEmpty()) {
            List<GantrySet> flat = registry.flatNear(
                    enter.latitude(), enter.longitude(), exit.latitude(), exit.longitude());
            if (flat.isEmpty()) {
                return unpriced(row, REASON_NO_FACILITY, inputs);
            }
            return priceFlat(row, flat, trail, trailStart != null ? trailStart : enter.fixTime(), inputs, transponders);
        }
        row.setFacilityId(facility.get().id());
        row.setCurrency(facility.get().currency());
        row.setPaymentMethod(transponders.paymentMethod(List.of(facility.get().id())));
        try {
            DistanceZonedPricer.Result result = facility.get().pricer().price(
                    enter.latitude(), enter.longitude(), enter.fixTime().toInstant(),
                    exit.latitude(), exit.longitude(), transponders.covers(facility.get().id()));
            TollEstimate e = result.estimate();
            if (result.facilityId() != null) {
                // Wholly on the toll-free continuation (407 East): the payment method stays the corridor's.
                row.setFacilityId(result.facilityId());
            }
            row.setAmount(e.getAmount());
            row.setReason(e.getReason());
            row.setDayType(e.getDayType());
            row.setBand(e.getBand());
            row.setCardValidFrom(e.getCardValidFrom());
            Object direction = result.inputs().get("direction");
            row.setDirection(direction != null ? direction.toString() : null);
            inputs.putAll(result.inputs());
            inputs.put("lines", e.getLines());
        } catch (Exception e) {
            inputs.put("error", e.toString());
            return unpriced(row, REASON_ERROR, inputs);
        }
        row.setInputs(json(inputs));
        return row;
    }

    /**
     * Joins a distance-zoned fragment to the one before it, when the map's toll tags split one drive in
     * two (docs/toll-pricing/20 §3.6): the operator bills that drive as one trip, so its per-trip fees
     * (trip charge, camera charge) count once and the km in the gap are charged.
     *
     * <p>The two are one drive only when both rows are priced on the same corridor in the same
     * direction, and the vehicle got from the first exit to the second enter within
     * {@value #MERGE_MAX_GAP_MS} ms, moving the right way along the corridor at
     * {@value #MERGE_MIN_SPEED_KMH} km/h or more on average. An exit and re-entry at an interchange
     * (a stop, a drop-off) makes little or no corridor progress in that time and is left as two trips,
     * which is how the operator bills it.
     *
     * <p>The returned row prices the whole drive from the first fragment's enter (its enter position
     * and time are the drive's; its {@code enterEventId} stays its own, and {@code inputs.driveEnterEventId}
     * names the first). Rows already written are never rewritten (the storage layer cannot store NULL
     * into one), so its {@code amount} is the whole drive's price less what the earlier rows already
     * hold, as stored: the drive's total is the sum of its rows, and {@code inputs.tripTotal} holds it.
     * The caller marks {@code previous} {@link #REASON_MERGED}.
     *
     * @param previous the device's row for the exit just before {@code current}'s enter
     * @return the merged row, or null when the two are separate trips or either cannot be priced
     */
    public TollTraversal mergeFragment(TollTraversal previous, TollTraversal current, Date now,
                                       TollTransponders transponders) {
        if (previous.getAmount() == null || current.getAmount() == null || previous.getMergedIntoId() != 0
                || current.getFacilityId() == null || !current.getFacilityId().equals(previous.getFacilityId())
                || current.getDirection() == null || !current.getDirection().equals(previous.getDirection())
                || current.getCurrency() == null || !current.getCurrency().equals(previous.getCurrency())
                || previous.getEnterTime() == null || previous.getExitTime() == null
                || current.getEnterTime() == null || current.getExitTime() == null) {
            return null;
        }
        Optional<FacilityRegistry.Facility> facility = registry.getFacilities().stream()
                .filter(f -> f.id().equals(current.getFacilityId())).findFirst();
        if (facility.isEmpty()) {
            return null;   // flat facilities: the trail already counts the gap's gantries once
        }
        long gapMs = current.getEnterTime().getTime() - previous.getExitTime().getTime();
        if (gapMs < 0 || gapMs > MERGE_MAX_GAP_MS) {
            return null;
        }
        ZonedCorridor corridor = facility.get().corridor();
        ZonedCorridor.Projection left = corridor.project(previous.getExitLatitude(), previous.getExitLongitude());
        ZonedCorridor.Projection back = corridor.project(current.getEnterLatitude(), current.getEnterLongitude());
        if (left == null || back == null) {
            return null;
        }
        double progressKm = (back.km() - left.km())
                * (ZonedCorridor.WESTBOUND.equals(current.getDirection()) ? -1 : 1);
        if (progressKm < -MERGE_BACKTRACK_KM) {
            return null;
        }
        double hours = gapMs / 3_600_000.0;
        if (gapMs >= 1000 && Math.max(progressKm, 0) / hours < MERGE_MIN_SPEED_KMH) {
            return null;
        }

        Edge start = new Edge(previous.getEnterPositionId(), previous.getEnterLatitude(),
                previous.getEnterLongitude(), previous.getEnterTime());
        Edge end = new Edge(current.getExitPositionId(), current.getExitLatitude(),
                current.getExitLongitude(), current.getExitTime());
        TollTraversal whole = build(current.getDeviceId(), current.getExitEventId(), current.getEnterEventId(),
                start, end, current.getDistance(), now, () -> null, null, transponders);
        // What the earlier rows hold, as stored (never re-priced: a setting or card change since must not
        // make the rows stop adding up): the previous row's own amount, or its drive's total if it is
        // itself a merge.
        Map<String, Object> previousInputs = readInputs(previous.getInputs());
        Object previousTotal = previousInputs.get("tripTotal");
        BigDecimal prior = previousTotal != null ? new BigDecimal(previousTotal.toString()) : previous.getAmount();
        Object driveEnter = previousInputs.getOrDefault("driveEnterEventId", previous.getEnterEventId());
        if (whole.getAmount() == null
                || !current.getFacilityId().equals(whole.getFacilityId())
                || !current.getDirection().equals(whole.getDirection())) {
            return null;
        }
        BigDecimal increment = whole.getAmount().subtract(prior);
        if (increment.signum() < 0) {
            return null;
        }
        Map<String, Object> inputs = readInputs(whole.getInputs());
        inputs.put("mergedFrom", previous.getId());
        inputs.put("driveEnterEventId", driveEnter);
        inputs.put("tripTotal", whole.getAmount());
        inputs.put("earlierFragments", prior);
        inputs.put("gapSeconds", gapMs / 1000);
        inputs.put("gapProgressKm", Math.round(progressKm * 1000) / 1000.0);
        whole.setAmount(increment);
        whole.setInputs(json(inputs));
        return whole;
    }

    /** The row for an exit the job could not handle at all, so one bad exit never stalls the rest. */
    public static TollTraversal error(long deviceId, long exitEventId, Date now, Exception error) {
        TollTraversal row = new TollTraversal();
        row.setDeviceId(deviceId);
        row.setExitEventId(exitEventId);
        row.setVehicleClass(VEHICLE_CLASS);
        row.setCalcVersion(TollEstimate.CALC_VERSION);
        row.setPricedAt(now);
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("error", error.toString());
        return unpriced(row, REASON_ERROR, inputs);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readInputs(String json) {
        try {
            return json == null ? new LinkedHashMap<>() : MAPPER.readValue(json, LinkedHashMap.class);
        } catch (JsonProcessingException e) {
            return new LinkedHashMap<>();
        }
    }

    private static TollTraversal priceFlat(TollTraversal row, List<GantrySet> sets,
                                           Supplier<List<PassageDetector.TrailPoint>> trail, Date start,
                                           Map<String, Object> inputs, TollTransponders transponders) {
        try {
            FlatPricer.Result result = FlatPricer.price(trail.get(), sets, start, transponders);
            TollEstimate e = result.estimate();
            row.setFacilityId(result.facilityId());
            row.setPaymentMethod(result.paymentMethod());
            row.setCurrency(e.getCurrency());
            row.setAmount(e.getAmount());
            row.setReason(e.getReason());
            row.setDayType(e.getDayType());
            row.setCardValidFrom(e.getCardValidFrom());
            inputs.putAll(result.inputs());
            if (start != null && row.getEnterTime() != null && start.before(row.getEnterTime())) {
                inputs.put("trailFrom", "previousFragmentExit");
            }
        } catch (RuntimeException e) {
            inputs.put("error", e.toString());
            return unpriced(row, REASON_ERROR, inputs);
        }
        row.setInputs(json(inputs));
        return row;
    }

    private static TollTraversal unpriced(TollTraversal row, String reason, Map<String, Object> inputs) {
        row.setAmount(null);
        row.setReason(reason);
        row.setInputs(json(inputs));
        return row;
    }

    private static String json(Map<String, Object> inputs) {
        try {
            return MAPPER.writeValueAsString(inputs);
        } catch (JsonProcessingException e) {
            return "{\"error\":\"inputs not serialisable\"}";
        }
    }
}
