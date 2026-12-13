package org.traccar.schedule;

import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Group;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.model.TollTraversal;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;
import org.traccar.tollpricing.FacilityRegistry;
import org.traccar.tollpricing.GantrySet;
import org.traccar.tollpricing.PassageDetector;
import org.traccar.tollpricing.TollTransponders;
import org.traccar.tollpricing.TraversalBuilder;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Prices toll traversals after the fact (docs/toll-pricing/23): every few minutes, takes the toll
 * exit events newer than the last one priced, pairs each with the device's preceding enter, and
 * writes one {@code tc_toll_traversal} row per exit.
 *
 * <p>Read-only over detection: it reads {@code tc_events} and {@code tc_positions} and writes only
 * {@code tc_toll_traversal}. It runs on its own thread so a slow database never delays the shared
 * scheduler's other tasks.
 *
 * <p>Query shapes, chosen for the production tables: new exits by primary-key range above the
 * watermark; the enter by {@code (deviceid, eventtime)} over a bounded window; positions by id.
 * The watermark is the highest {@code exiteventid} in the table. With an empty table it starts at
 * the current newest event id - pricing runs from launch forward, and the backlog since 2026-08-27
 * is a separate backfill.
 *
 * <p>Payment method: each device is billed by plate unless its {@code tollTransponders} setting (on
 * the device or a group above it) names the facility ({@link TollTransponders}); it is read once per
 * device per run, so a change applies from the next run, to exits not yet priced.
 *
 * <p>Settling ({@code toll.pricing.settle}): an exit is priced only once every event id up to it was
 * already visible a settle period ago. Ids from concurrent device threads can become visible out of
 * order, and some devices send their fixes late; pricing an exit on first sight could skip a lower id
 * for good (the watermark only moves up) or read a trail that is still missing fixes.
 *
 * <p>A 407-style fragment (the map's toll tags split one drive) is joined to the row before it
 * ({@link TraversalBuilder#mergeFragment}); the earlier row is marked {@code MERGED} and points at it.
 */
public class TaskTollPricing extends SingleScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskTollPricing.class);

    /** Longest traversal considered when looking back from an exit for its enter. */
    static final long MAX_TRAVERSAL_MS = TimeUnit.HOURS.toMillis(12);

    static final int BATCH = 500;

    /**
     * A device whose previous toll exit was this recent before the enter is on one road the map
     * split in two (the SR 528 Beachline toll=yes/no interleave): the trail is read from that exit,
     * so gantries in the gap are counted, and the two trails never overlap.
     */
    static final long FRAGMENT_GAP_MS = TimeUnit.MINUTES.toMillis(15);

    /** Upper bound on positions read for one traversal's trail; a trail that hits it is not priced. */
    static final int MAX_TRAIL = 5000;

    private record Pairing(Event enter, Event previousExit) {
    }

    /** A row to insert and, when it continues an earlier fragment's drive, that fragment's row. */
    private record Priced(TollTraversal row, TollTraversal mergedFrom) {
    }

    private final Storage storage;
    private final boolean enabled;
    private final int periodSeconds;
    private final long settleMs;
    /** (time seen, newest event id then), oldest first; only while settling. */
    private final Deque<long[]> seen = new ArrayDeque<>();
    private long settled;
    private LongSupplier clock = System::currentTimeMillis;
    private FacilityRegistry registry;
    private TraversalBuilder builder;
    private long watermark;

    @Inject
    public TaskTollPricing(Config config, Storage storage) {
        this.storage = storage;
        this.enabled = config.getBoolean(Keys.TOLL_PRICING_ENABLE);
        this.periodSeconds = config.getInteger(Keys.TOLL_PRICING_PERIOD);
        this.settleMs = TimeUnit.SECONDS.toMillis(Math.max(0, config.getInteger(Keys.TOLL_PRICING_SETTLE)));
    }

    /** For tests: the clock settling measures against. */
    void setClock(LongSupplier clock) {
        this.clock = clock;
    }

    @Override
    public void schedule(ScheduledExecutorService executor) {
        if (!enabled) {
            return;
        }
        try {
            registry = FacilityRegistry.loadResource();
        } catch (IOException e) {
            LOGGER.error("Toll pricing disabled: registry failed to load", e);
            return;
        }
        builder = new TraversalBuilder(registry);
        for (FacilityRegistry.Facility f : registry.getFacilities()) {
            LOGGER.info("Toll pricing facility {} (cards {}, osm_base {})",
                    f.id(), f.pricer().getCards(), f.corridor().getOsmBase());
        }
        for (GantrySet s : registry.getGantrySets()) {
            LOGGER.info("Toll pricing facility {} (cards {}, osm_base {}, {} toll points, unlocated plazas {})",
                    s.getFacilityId(), s.getCards(), s.getOsmBase(), s.getPoints().size(), s.getUnlocated());
        }
        if (!registry.getSkipped().isEmpty()) {
            LOGGER.info("Toll pricing: registry entries not yet priceable: {}", registry.getSkipped());
        }
        ScheduledExecutorService own = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "toll-pricing");
            thread.setDaemon(true);
            return thread;
        });
        own.scheduleWithFixedDelay(this, periodSeconds, periodSeconds, TimeUnit.SECONDS);
    }

    @Override
    public void run() {
        try {
            if (!advanceWatermark()) {
                return;
            }
            long cap = settledEventId();
            if (cap <= watermark) {
                return;
            }
            Condition range = new Condition.Compare("id", ">", "id", watermark);
            if (cap != Long.MAX_VALUE) {
                range = new Condition.And(range, new Condition.Compare("id", "<=", "cap", cap));
            }
            List<Event> exits = storage.getObjects(Event.class, new Request(
                    new Columns.All(),
                    new Condition.And(range, new Condition.Equals("type", Event.TYPE_DEVICE_TOLLROUTE_EXIT)),
                    new Order("id", false, BATCH)));
            int priced = 0;
            Map<Long, TollTransponders> transponders = new HashMap<>();
            Map<Long, Group> groups = new HashMap<>();
            for (Event exit : exits) {
                TollTransponders t = transponders.get(exit.getDeviceId());
                if (t == null) {
                    t = transponders(exit.getDeviceId(), groups);
                    transponders.put(exit.getDeviceId(), t);
                }
                Priced result;
                try {
                    result = priceOne(exit, t);
                } catch (RuntimeException e) {
                    LOGGER.warn("Toll pricing: exit {} of device {} failed; stored as ERROR",
                            exit.getId(), exit.getDeviceId(), e);
                    result = new Priced(TraversalBuilder.error(exit.getDeviceId(), exit.getId(), new Date(), e), null);
                }
                TollTraversal row = result.row();
                insert(row);
                if (result.mergedFrom() != null) {
                    // Not atomic with the insert: if this fails the totals still add up (the increment is
                    // stored); only the earlier row's link is missing.
                    markMerged(result.mergedFrom(), row.getId());
                }
                watermark = Math.max(watermark, exit.getId());
                if (row.getAmount() != null) {
                    priced++;
                }
            }
            if (!exits.isEmpty()) {
                LOGGER.info("Toll pricing: {} exits, {} priced, watermark {}", exits.size(), priced, watermark);
            }
        } catch (StorageException | RuntimeException e) {
            LOGGER.warn("Toll pricing run failed; retrying next period", e);
        }
    }

    /**
     * The highest event id that every exit up to may be priced at: the newest id seen at least a settle
     * period ago. Unbounded when settling is off. After a restart nothing is priced for one period.
     */
    private long settledEventId() throws StorageException {
        if (settleMs == 0) {
            return Long.MAX_VALUE;
        }
        long now = clock.getAsLong();
        Event newest = storage.getObject(Event.class, new Request(
                new Columns.Include("id"), new Order("id", true, 1)));
        if (newest != null) {
            seen.addLast(new long[] {now, newest.getId()});
        }
        while (!seen.isEmpty() && seen.peekFirst()[0] <= now - settleMs) {
            settled = Math.max(settled, seen.pollFirst()[1]);
        }
        return settled;
    }

    /** @return false when the watermark was only just initialised (nothing to do this run) */
    private boolean advanceWatermark() throws StorageException {
        TollTraversal latest = storage.getObject(TollTraversal.class, new Request(
                new Columns.Include("exitEventId"), new Order("exitEventId", true, 1)));
        if (latest != null) {
            watermark = Math.max(watermark, latest.getExitEventId());
        }
        if (watermark == 0) {
            Event newest = storage.getObject(Event.class, new Request(
                    new Columns.Include("id"), new Order("id", true, 1)));
            watermark = newest != null ? newest.getId() : 0;
            LOGGER.info("Toll pricing starts after event id {} (launch forward)", watermark);
            return false;
        }
        return true;
    }

    /**
     * The device's {@code tollTransponders} setting, from the device or the nearest group above it that
     * has one ({@link AttributeUtil#lookup}); none when unset or the device is gone. Groups are read once
     * per run. An id naming no facility is logged here and recorded on the row.
     */
    private TollTransponders transponders(long deviceId, Map<Long, Group> groups) throws StorageException {
        Device device = storage.getObject(Device.class, new Request(
                new Columns.Include("id", "groupId", "attributes"), new Condition.Equals("id", deviceId)));
        if (device == null) {
            return TollTransponders.NONE;
        }
        String value;
        try {
            value = AttributeUtil.lookup(new AttributeUtil.Provider() {
                @Override
                public Device getDevice() {
                    return device;
                }

                @Override
                public Group getGroup(long groupId) {
                    if (!groups.containsKey(groupId)) {
                        try {
                            groups.put(groupId, storage.getObject(Group.class, new Request(
                                    new Columns.All(), new Condition.Equals("id", groupId))));
                        } catch (StorageException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return groups.get(groupId);
                }

                @Override
                public Server getServer() {
                    return null;   // a device key: never looked up on the server
                }

                @Override
                public Config getConfig() {
                    return null;
                }
            }, Keys.TOLL_TRANSPONDERS);
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof StorageException storageException) {
                throw storageException;
            }
            throw e;
        } catch (ClassCastException e) {
            // Not text (a JSON true or array saved through the API): unreadable, so billed by plate.
            LOGGER.warn("Toll pricing: device {} tollTransponders is not text; billed by plate", deviceId);
            return TollTransponders.NONE;
        }
        TollTransponders t = TollTransponders.parse(value);
        if (!t.unknown(registry.getIds()).isEmpty()) {
            LOGGER.warn("Toll pricing: device {} tollTransponders '{}' names no facility: {} (known: {})",
                    deviceId, value, t.unknown(registry.getIds()), registry.getIds());
        }
        return t;
    }

    private Priced priceOne(Event exit, TollTransponders transponders) throws StorageException {
        Pairing pairing = findEnter(exit);
        Event enter = pairing.enter();
        TraversalBuilder.Edge enterEdge = enter != null ? edge(enter.getPositionId()) : null;
        TraversalBuilder.Edge exitEdge = edge(exit.getPositionId());
        Date trailStart = enterEdge != null ? enterEdge.fixTime() : null;
        Event previous = pairing.previousExit();
        if (enter != null && previous != null && previous.getEventTime() != null && enter.getEventTime() != null
                && enter.getEventTime().getTime() - previous.getEventTime().getTime() <= FRAGMENT_GAP_MS) {
            TraversalBuilder.Edge previousEdge = edge(previous.getPositionId());
            if (previousEdge != null && previousEdge.fixTime() != null) {
                trailStart = previousEdge.fixTime();
            }
        }
        Date from = trailStart;
        Date to = exitEdge != null ? exitEdge.fixTime() : null;
        Date now = new Date();
        TollTraversal row = builder.build(exit.getDeviceId(), exit.getId(), enter != null ? enter.getId() : 0,
                enterEdge, exitEdge, exit.getDouble("tollDistance"), now,
                () -> trail(exit.getDeviceId(), from, to), from, transponders);
        if (enter != null && previous != null && row.getAmount() != null && enter.getEventTime() != null
                && previous.getEventTime() != null
                && enter.getEventTime().getTime() - previous.getEventTime().getTime() <= FRAGMENT_GAP_MS) {
            TollTraversal before = storage.getObject(TollTraversal.class, new Request(
                    new Columns.All(), new Condition.Equals("exitEventId", previous.getId())));
            try {
                TollTraversal merged = before != null ? builder.mergeFragment(before, row, now, transponders) : null;
                if (merged != null) {
                    return new Priced(merged, before);
                }
            } catch (RuntimeException e) {
                // A failed merge must not cost the trip: keep it priced on its own.
                LOGGER.warn("Toll pricing: merging exit {} into its previous fragment failed", exit.getId(), e);
            }
        }
        return new Priced(row, null);
    }

    /**
     * Points an earlier fragment at the row its drive continued in; its amount is part of the total. Its
     * reason becomes MERGED only if it had none, so an estimate's own reason is kept.
     */
    private void markMerged(TollTraversal before, long intoId) throws StorageException {
        TollTraversal update = new TollTraversal();
        update.setId(before.getId());
        update.setReason(before.getReason() != null ? before.getReason() : TraversalBuilder.REASON_MERGED);
        update.setMergedIntoId(intoId);
        storage.updateObject(update, new Request(
                new Columns.Include("reason", "mergedIntoId"), new Condition.Equals("id", before.getId())));
    }

    /** The device's positions between two fix times, ordered, bounded; null when it cannot be read. */
    private List<PassageDetector.TrailPoint> trail(long deviceId, Date from, Date to) {
        if (from == null || to == null || !to.after(from)) {
            return null;
        }
        try {
            List<Position> positions = storage.getObjects(Position.class, new Request(
                    new Columns.Include("id", "latitude", "longitude", "fixTime"),
                    new Condition.And(
                            new Condition.Equals("deviceId", deviceId),
                            new Condition.Between("fixTime", "from", from, "to", to)),
                    new Order("fixTime", false, MAX_TRAIL)));
            if (positions.size() >= MAX_TRAIL) {
                // Read oldest first, so the exit end is missing: unknown beats an amount short of gantries.
                LOGGER.warn("Toll pricing: trail of device {} from {} to {} exceeds {} positions; not priced",
                        deviceId, from, to, MAX_TRAIL);
                return null;
            }
            List<PassageDetector.TrailPoint> trail = new ArrayList<>(positions.size());
            for (Position p : positions) {
                trail.add(new PassageDetector.TrailPoint(p.getLatitude(), p.getLongitude(), p.getFixTime()));
            }
            return trail;
        } catch (StorageException e) {
            LOGGER.warn("Toll pricing: trail read failed for device {}", deviceId, e);
            return null;
        }
    }

    /**
     * The device's latest toll event before this exit, if it is an enter. Another exit in between
     * means this exit has no enter of its own.
     */
    private Pairing findEnter(Event exit) throws StorageException {
        Date to = exit.getEventTime();
        if (to == null) {
            return new Pairing(null, null);
        }
        List<Event> events = storage.getObjects(Event.class, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("deviceId", exit.getDeviceId()),
                        new Condition.Between("eventTime",
                                "from", new Date(to.getTime() - MAX_TRAVERSAL_MS), "to", to)),
                new Order("eventTime")));
        Event candidate = null;
        Event lastExit = null;
        Event exitBeforeCandidate = null;
        for (Event e : events) {
            if (e.getId() >= exit.getId()) {
                continue;
            }
            if (Event.TYPE_DEVICE_TOLLROUTE_ENTER.equals(e.getType())) {
                candidate = e;
                exitBeforeCandidate = lastExit;
            } else if (Event.TYPE_DEVICE_TOLLROUTE_EXIT.equals(e.getType())) {
                candidate = null;
                lastExit = e;
            }
        }
        return new Pairing(candidate, candidate != null ? exitBeforeCandidate : null);
    }

    private TraversalBuilder.Edge edge(long positionId) throws StorageException {
        if (positionId == 0) {
            return null;
        }
        Position p = storage.getObject(Position.class, new Request(
                new Columns.All(), new Condition.Equals("id", positionId)));
        return p == null ? null
                : new TraversalBuilder.Edge(p.getId(), p.getLatitude(), p.getLongitude(), p.getFixTime());
    }

    /** NULL columns are left out of the insert so they default to NULL (the storage layer cannot write one). */
    private void insert(TollTraversal row) throws StorageException {
        Columns columns = row.getAmount() == null
                ? new Columns.Exclude("id", "amount")
                : new Columns.Exclude("id");
        row.setId(storage.addObject(row, new Request(columns)));
    }
}
