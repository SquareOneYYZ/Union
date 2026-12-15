package org.traccar.tollpricing;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A per-kilometre, zone-by-zone rate card (407 ETR is the first), read as-is from the sourced JSON
 * that {@code scripts/toll_research/build_rate_cards.py} writes.
 *
 * <p>The card is the operator's published table transcribed, not a normalised model, so this class
 * does the interpreting: band labels such as {@code "9:30 a.m."} become clock times, and per-trip
 * fees are read out of the fee table's prose ({@code "$5.30 per trip"}). Anything it cannot read
 * is an error at load time, never a default - a rate that is not in the card is unknown, not zero.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class DistanceZonedCard {

    public static final String DAY_WEEKDAY = "weekday";
    public static final String DAY_WEEKEND_OR_HOLIDAY = "weekend_or_holiday";

    private static final Pattern BAND_LABEL =
            Pattern.compile("^\\s*(\\d{1,2})(?::(\\d{2}))?\\s*([ap])\\.m\\.\\s*$");
    private static final Pattern PER_TRIP = Pattern.compile("\\$(\\d+(?:\\.\\d+)?) per trip");

    /**
     * The only fee a transponder trip may skip ({@code N/A} in the card's transponder column): the camera
     * charge. N/A anywhere else (the trip toll charge) is a misread card and fails the load.
     */
    private static final String TRANSPONDER_OPTIONAL_FEE = "Camera Charge";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Rate {
        @JsonProperty("zone_code")
        private String zoneCode;
        @JsonProperty("direction")
        private String direction;
        @JsonProperty("day_type")
        private String dayType;
        @JsonProperty("band_start_local")
        private String bandStartLocal;
        @JsonProperty("rate_cents_per_km")
        private BigDecimal rateCentsPerKm;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Fee {
        @JsonProperty("name")
        private String name;
        @JsonProperty("with_transponder")
        private String withTransponder;
        @JsonProperty("without_transponder")
        private String withoutTransponder;
    }

    @JsonProperty("facility")
    private String facility;
    @JsonProperty("currency")
    private String currency;
    @JsonProperty("rate_model_type")
    private String rateModelType;
    @JsonProperty("valid_from")
    private String validFrom;
    @JsonProperty("source_url")
    private String sourceUrl;
    @JsonProperty("band_boundaries_local")
    private Map<String, List<String>> bandBoundariesLocal;
    @JsonProperty("rates")
    private List<Rate> rates;
    @JsonProperty("fees")
    private List<Fee> fees;

    private final Map<String, BigDecimal> rateIndex = new HashMap<>();

    public static DistanceZonedCard load(InputStream in) throws IOException {
        DistanceZonedCard card = new ObjectMapper().readValue(in, DistanceZonedCard.class);
        card.validate();
        return card;
    }

    public static DistanceZonedCard loadResource(String name) throws IOException {
        try (InputStream in = DistanceZonedCard.class.getResourceAsStream("/toll-pricing/cards/" + name)) {
            if (in == null) {
                throw new IOException("rate card not on classpath: " + name);
            }
            return load(in);
        }
    }

    private void validate() throws IOException {
        if (!"distance_zoned".equals(rateModelType)) {
            throw new IOException("not a distance_zoned card: " + rateModelType);
        }
        if (currency == null || validFrom == null || sourceUrl == null) {
            throw new IOException("card lacks currency, valid_from or source_url");
        }
        for (Map.Entry<String, List<String>> e : bandBoundariesLocal.entrySet()) {
            for (String label : e.getValue()) {
                parseBand(label);
            }
        }
        for (Rate r : rates) {
            if (r.rateCentsPerKm == null) {
                throw new IOException("rate row without a rate: " + r.zoneCode);
            }
            rateIndex.put(key(r.zoneCode, r.direction, r.dayType, r.bandStartLocal), r.rateCentsPerKm);
        }
        // Every zone x direction x band the card declares must have a rate: a cell the operator's page
        // left blank fails here at load, not months later when a trip first lands in it.
        List<String> directions = new ArrayList<>();
        for (Rate r : rates) {
            if (!directions.contains(r.direction)) {
                directions.add(r.direction);
            }
        }
        for (Map.Entry<String, List<String>> e : bandBoundariesLocal.entrySet()) {
            for (String band : e.getValue()) {
                for (String zone : zoneCodes()) {
                    for (String direction : directions) {
                        if (!rateIndex.containsKey(key(zone, direction, e.getKey(), band))) {
                            throw new IOException("card " + validFrom + " has no rate for "
                                    + key(zone, direction, e.getKey(), band));
                        }
                    }
                }
            }
        }
        for (boolean transponder : new boolean[] {false, true}) {
            perTripFee("Trip Toll Charge", transponder);
            perTripFee("Camera Charge", transponder);
        }
    }

    private static String key(String zone, String direction, String dayType, String band) {
        return zone + '|' + direction + '|' + dayType + '|' + band;
    }

    /** {@code "9:30 a.m."} to 09:30, {@code "6 p.m."} to 18:00. */
    static LocalTime parseBand(String label) throws IOException {
        Matcher m = BAND_LABEL.matcher(label);
        if (!m.matches()) {
            throw new IOException("unreadable band label: " + label);
        }
        int hour = Integer.parseInt(m.group(1)) % 12;
        if (m.group(3).equals("p")) {
            hour += 12;
        }
        int minute = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
        return LocalTime.of(hour, minute);
    }

    /**
     * The band in force at {@code time}. Before the first band of the day, the previous evening's
     * last band is still running, as on the operator's chart.
     */
    public String resolveBand(String dayType, LocalTime time) {
        List<String> labels = bandBoundariesLocal.get(dayType);
        if (labels == null || labels.isEmpty()) {
            return null;
        }
        String chosen = null;
        LocalTime chosenStart = null;
        String latest = null;
        LocalTime latestStart = null;
        for (String label : labels) {
            LocalTime start;
            try {
                start = parseBand(label);
            } catch (IOException e) {
                throw new IllegalStateException(e); // validated at load
            }
            if (latestStart == null || start.isAfter(latestStart)) {
                latest = label;
                latestStart = start;
            }
            if (!time.isBefore(start) && (chosenStart == null || start.isAfter(chosenStart))) {
                chosen = label;
                chosenStart = start;
            }
        }
        return chosen != null ? chosen : latest;
    }

    /** Cents per km, or {@code null} when the card has no such cell. */
    public BigDecimal rate(String zone, String direction, String dayType, String band) {
        return rateIndex.get(key(zone, direction, dayType, band));
    }

    /** A per-trip fee for a plate-billed (no transponder) vehicle, read from the fee table. */
    public BigDecimal perTripFee(String namePrefix) throws IOException {
        return perTripFee(namePrefix, false);
    }

    /**
     * A per-trip fee from the fee table's transponder or no-transponder column. {@code null} when the
     * transponder column says {@code N/A} for the camera charge: it does not apply to a transponder trip.
     * Any other text that is not a per-trip amount fails, as at load - N/A for any other fee, and N/A in the
     * no-transponder column, which the fleet's default estimate depends on.
     */
    public BigDecimal perTripFee(String namePrefix, boolean transponder) throws IOException {
        for (Fee fee : fees) {
            if (fee.name != null && fee.name.startsWith(namePrefix)) {
                String text = transponder ? fee.withTransponder : fee.withoutTransponder;
                text = text == null ? "" : text.trim();
                Matcher m = PER_TRIP.matcher(text);
                if (m.find()) {
                    return new BigDecimal(m.group(1));
                }
                if (transponder && namePrefix.equals(TRANSPONDER_OPTIONAL_FEE) && text.equalsIgnoreCase("N/A")) {
                    return null;
                }
                throw new IOException("fee not per trip: " + namePrefix
                        + (transponder ? " (with transponder) = " : " = ") + text);
            }
        }
        throw new IOException("fee missing from card: " + namePrefix);
    }

    public String getFacility() {
        return facility;
    }

    public String getCurrency() {
        return currency;
    }

    public String getValidFrom() {
        return validFrom;
    }

    public String getSourceUrl() {
        return sourceUrl;
    }

    public List<String> zoneCodes() {
        List<String> zones = new ArrayList<>();
        for (Rate r : rates) {
            if (!zones.contains(r.zoneCode)) {
                zones.add(r.zoneCode);
            }
        }
        return zones;
    }
}
