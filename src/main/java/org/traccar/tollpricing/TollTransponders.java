package org.traccar.tollpricing;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which facilities a vehicle pays by the operator's transponder, from the device attribute
 * {@value #ATTRIBUTE}: a comma-separated list of facility ids from {@code facilities.json} (for example
 * {@code 407-etr} or {@code istha,cfx,fte}), or {@code *} for every facility. It may be set on the device
 * or on any group above it (the nearest wins; {@code none} on a device opts it out of its group's setting).
 * Unset means none: the fleet default (decided 2026-11-06, confirmed 2026-11-27) is no transponder, billed
 * by plate.
 *
 * <p>An id that names no loaded facility is a typo, not a transponder: it is listed by {@link #unknown} and
 * recorded on the row, so a mistyped setting is visible instead of silently pricing by plate.
 *
 * <p>The setting is read when the trip is priced, not as it was on the trip's date: a backfill or re-price
 * applies today's setting to past trips. Every row records the value it was priced with.
 *
 * <p>Per facility, not one switch, because a transponder pays only on its own network: a 407 ETR
 * transponder is not an I-PASS, and SunPass is read on CFX but not in Colorado. List every facility the
 * vehicle's transponder is accepted on.
 *
 * <p>What changes for a transponder trip: on the 407 the per-km rates are the same, the camera charge is
 * not applied and the trip toll charge is; on a flat facility each plaza is charged from the card's
 * transponder column ({@code facilities.json} {@code transponder_column}).
 */
public final class TollTransponders {

    public static final String ATTRIBUTE = "tollTransponders";

    public static final String PAYMENT_LICENSE_PLATE = "license_plate";
    public static final String PAYMENT_TRANSPONDER = "transponder";
    /** A trip across operators charged by transponder on some and by plate on others. */
    public static final String PAYMENT_MIXED = "mixed";
    /** An unpriced row of a vehicle with a transponder on some facilities only: which applies is unknown. */
    public static final String PAYMENT_UNKNOWN = "unknown";

    public static final TollTransponders NONE = new TollTransponders(false, Set.of());

    private final boolean all;
    private final Set<String> facilities;

    private TollTransponders(boolean all, Set<String> facilities) {
        this.all = all;
        this.facilities = Set.copyOf(facilities);
    }

    /**
     * Parses the attribute value; null, blank or {@code none} is {@link #NONE}. Ids are trimmed and
     * lower-cased, and brackets and quotes are dropped, so a value entered as a JSON array
     * ({@code ["cfx","fte"]}) still reads.
     */
    public static TollTransponders parse(String value) {
        if (value == null || value.isBlank() || value.trim().equalsIgnoreCase("none")) {
            return NONE;
        }
        Set<String> ids = new TreeSet<>();
        for (String part : value.replaceAll("[\\[\\]\"']", "").split(",")) {
            String id = part.trim().toLowerCase(Locale.ROOT);
            if (id.equals("*")) {
                return new TollTransponders(true, Set.of());
            }
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return ids.isEmpty() ? NONE : new TollTransponders(false, ids);
    }

    /** Whether the vehicle pays this facility by transponder. */
    public boolean covers(String facilityId) {
        return all || facilityId != null && facilities.contains(facilityId.toLowerCase(Locale.ROOT));
    }

    /** The listed ids that are not among {@code known} (compared lower-case); empty for {@code *}. */
    public Set<String> unknown(Collection<String> known) {
        Set<String> lower = new TreeSet<>();
        known.forEach(k -> lower.add(k.toLowerCase(Locale.ROOT)));
        Set<String> unknown = new TreeSet<>(facilities);
        unknown.removeAll(lower);
        return unknown;
    }

    public boolean isNone() {
        return !all && facilities.isEmpty();
    }

    /**
     * The payment method of a trip charged by these facilities: transponder or plate when they agree,
     * mixed when not. With no facility (an unpriced row): plate with no transponder, transponder with one
     * everywhere, unknown with one on some facilities.
     */
    public String paymentMethod(Collection<String> charged) {
        if (charged.isEmpty()) {
            return all ? PAYMENT_TRANSPONDER : isNone() ? PAYMENT_LICENSE_PLATE : PAYMENT_UNKNOWN;
        }
        long covered = charged.stream().filter(this::covers).count();
        if (covered == 0) {
            return PAYMENT_LICENSE_PLATE;
        }
        return covered == charged.size() ? PAYMENT_TRANSPONDER : PAYMENT_MIXED;
    }

    /** The attribute value this was parsed from, normalised: {@code *}, or the sorted ids. */
    @Override
    public String toString() {
        return all ? "*" : String.join(",", new TreeSet<>(facilities));
    }
}
