package org.traccar.schedule;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Group;
import org.traccar.model.Position;
import org.traccar.model.TollTraversal;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Request;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.argThat;

public class TaskTollPricingTest {

    private static Event event(long id, String type, long positionId, String time) {
        Event e = new Event();
        e.setId(id);
        e.setType(type);
        e.setDeviceId(7);
        e.setPositionId(positionId);
        e.setEventTime(Date.from(Instant.parse(time)));
        return e;
    }

    private static Position position(long id, double lat, double lon, String time) {
        Position p = new Position();
        p.setId(id);
        p.setLatitude(lat);
        p.setLongitude(lon);
        p.setFixTime(Date.from(Instant.parse(time)));
        return p;
    }

    private static TaskTollPricing task(Storage storage) {
        return task(storage, 0);
    }

    private static TaskTollPricing task(Storage storage, int settleSeconds) {
        Config config = mock(Config.class);
        when(config.getBoolean(Keys.TOLL_PRICING_ENABLE)).thenReturn(true);
        when(config.getInteger(Keys.TOLL_PRICING_PERIOD)).thenReturn(300);
        when(config.getInteger(Keys.TOLL_PRICING_SETTLE)).thenReturn(settleSeconds);
        TaskTollPricing task = new TaskTollPricing(config, storage);
        task.schedule(mock(ScheduledExecutorService.class)); // loads the registry, starts its own thread
        return task;
    }

    @Test
    public void pairsExitWithPrecedingEnterAndInsertsOneRow() throws Exception {
        Storage storage = mock(Storage.class);
        TollTraversal last = new TollTraversal();
        last.setExitEventId(100);
        when(storage.getObject(eq(TollTraversal.class), any())).thenReturn(last);
        Event exit = event(105, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 12, "2026-03-17T12:40:00Z");
        exit.set("tollDistance", 42300.0);
        when(storage.getObjects(eq(Event.class), any())).thenReturn(
                List.of(exit),
                List.of(event(98, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 1, "2026-03-17T11:00:00Z"),
                        event(101, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-17T12:12:00Z"),
                        exit));
        when(storage.getObject(eq(Position.class), any())).thenReturn(
                position(11, 43.526442, -79.735966, "2026-03-17T12:12:00Z"),
                position(12, 43.783547, -79.535593, "2026-03-17T12:40:00Z"));

        task(storage).run();

        ArgumentCaptor<TollTraversal> row = ArgumentCaptor.forClass(TollTraversal.class);
        verify(storage).addObject(row.capture(), any());
        assertEquals(101, row.getValue().getEnterEventId());
        assertEquals(105, row.getValue().getExitEventId());
        assertEquals(0, new BigDecimal("42.89").compareTo(row.getValue().getAmount()));
        assertEquals(42300.0, row.getValue().getDistance());
        assertEquals("license_plate", row.getValue().getPaymentMethod());   // no Device: fleet default
    }

    @Test
    public void aDeviceWithA407TransponderIsPricedWithoutTheCameraCharge() throws Exception {
        Storage storage = mock(Storage.class);
        TollTraversal last = new TollTraversal();
        last.setExitEventId(100);
        when(storage.getObject(eq(TollTraversal.class), any())).thenReturn(last);
        Device device = new Device();
        device.setId(7);
        device.set("tollTransponders", "407-etr");
        when(storage.getObject(eq(Device.class), any())).thenReturn(device);
        Event exit = event(105, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 12, "2026-03-17T12:40:00Z");
        when(storage.getObjects(eq(Event.class), any())).thenReturn(
                List.of(exit),
                List.of(event(101, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-17T12:12:00Z"), exit));
        when(storage.getObject(eq(Position.class), any())).thenReturn(
                position(11, 43.526442, -79.735966, "2026-03-17T12:12:00Z"),
                position(12, 43.783547, -79.535593, "2026-03-17T12:40:00Z"));

        task(storage).run();

        ArgumentCaptor<TollTraversal> row = ArgumentCaptor.forClass(TollTraversal.class);
        verify(storage).addObject(row.capture(), any());
        assertEquals(0, new BigDecimal("37.59").compareTo(row.getValue().getAmount()));   // 42.89 less 5.30
        assertEquals("transponder", row.getValue().getPaymentMethod());
    }

    /** Two 407 trips by one device in one run: one row each, and the device and its groups read once. */
    private static List<TollTraversal> runTwoTrips(Device device, Group... groups) throws Exception {
        Storage storage = mock(Storage.class);
        TollTraversal last = new TollTraversal();
        last.setExitEventId(100);
        when(storage.getObject(eq(TollTraversal.class), any())).thenReturn(last);
        when(storage.getObject(eq(Device.class), any())).thenReturn(device);
        if (groups.length > 0) {
            when(storage.getObject(eq(Group.class), any())).thenReturn(groups[0], java.util.Arrays.copyOfRange(groups, 1, groups.length));
        }
        Event exit1 = event(105, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 12, "2026-03-17T12:40:00Z");
        Event exit2 = event(115, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 12, "2026-03-18T12:40:00Z");
        when(storage.getObjects(eq(Event.class), any())).thenReturn(
                List.of(exit1, exit2),
                List.of(event(101, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-17T12:12:00Z"), exit1),
                List.of(event(111, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-18T12:12:00Z"), exit2));
        when(storage.getObject(eq(Position.class), any())).thenReturn(
                position(11, 43.526442, -79.735966, "2026-03-17T12:12:00Z"),
                position(12, 43.783547, -79.535593, "2026-03-17T12:40:00Z"),
                position(11, 43.526442, -79.735966, "2026-03-18T12:12:00Z"),
                position(12, 43.783547, -79.535593, "2026-03-18T12:40:00Z"));

        task(storage).run();

        ArgumentCaptor<TollTraversal> rows = ArgumentCaptor.forClass(TollTraversal.class);
        verify(storage, times(2)).addObject(rows.capture(), any());
        verify(storage, times(1)).getObject(eq(Device.class), any());
        verify(storage, times(groups.length)).getObject(eq(Group.class), any());
        return rows.getAllValues();
    }

    private static Group group(long id, long parent, String transponders) {
        Group g = new Group();
        g.setId(id);
        g.setGroupId(parent);
        if (transponders != null) {
            g.set("tollTransponders", transponders);
        }
        return g;
    }

    @Test
    public void aTransponderSetOnAParentGroupApplies() throws Exception {
        Device device = new Device();
        device.setId(7);
        device.setGroupId(11);
        for (TollTraversal row : runTwoTrips(device, group(11, 8, null), group(8, 0, "407-etr"))) {
            assertEquals(0, new BigDecimal("37.59").compareTo(row.getAmount()));
            assertEquals("transponder", row.getPaymentMethod());
        }
    }

    @Test
    public void noneOnTheDeviceOptsOutOfItsGroup() throws Exception {
        Device device = new Device();
        device.setId(7);
        device.setGroupId(11);
        device.set("tollTransponders", "none");
        for (TollTraversal row : runTwoTrips(device)) {   // the group is never read
            assertEquals(0, new BigDecimal("42.89").compareTo(row.getAmount()));
            assertEquals("license_plate", row.getPaymentMethod());
        }
    }

    @Test
    public void aDeviceWithoutTheSettingIsBilledByPlate() throws Exception {
        Device device = new Device();
        device.setId(7);
        for (TollTraversal row : runTwoTrips(device)) {
            assertEquals(0, new BigDecimal("42.89").compareTo(row.getAmount()));
            assertEquals("license_plate", row.getPaymentMethod());
        }
    }

    @Test
    public void exitAfterAnotherExitHasNoEnterAndAmountIsLeftNull() throws Exception {
        Storage storage = mock(Storage.class);
        TollTraversal last = new TollTraversal();
        last.setExitEventId(100);
        when(storage.getObject(eq(TollTraversal.class), any())).thenReturn(last);
        Event exit = event(105, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 12, "2026-03-17T12:40:00Z");
        when(storage.getObjects(eq(Event.class), any())).thenReturn(
                List.of(exit),
                List.of(event(101, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-17T12:12:00Z"),
                        event(103, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 1, "2026-03-17T12:20:00Z"),
                        exit));
        when(storage.getObject(eq(Position.class), any())).thenReturn(
                position(12, 43.783547, -79.535593, "2026-03-17T12:40:00Z"));

        task(storage).run();

        ArgumentCaptor<TollTraversal> row = ArgumentCaptor.forClass(TollTraversal.class);
        ArgumentCaptor<Request> request = ArgumentCaptor.forClass(Request.class);
        verify(storage).addObject(row.capture(), request.capture());
        assertNull(row.getValue().getAmount());
        assertEquals("NO_ENTER_EVENT", row.getValue().getReason());
        // amount is excluded from the insert so the column stays NULL, never 0 or "null"
        Columns columns = request.getValue().getColumns();
        assertTrue(columns instanceof Columns.Exclude);
        assertTrue(!columns.getColumns(TollTraversal.class, "set").contains("amount"));
    }

    @Test
    public void emptyTableStartsAtNewestEventAndPricesNothingYet() throws Exception {
        Storage storage = mock(Storage.class);
        when(storage.getObject(eq(TollTraversal.class), any())).thenReturn(null);
        Event newest = new Event();
        newest.setId(5000);
        when(storage.getObject(eq(Event.class), any())).thenReturn(newest);

        task(storage).run();

        verify(storage, never()).getObjects(eq(Event.class), any());
        verify(storage, never()).addObject(any(), any());
    }

    /** The 407 drive of the first test, split by the map between Mississauga Road and Hurontario. */
    @Test
    public void aSplit407DriveIsPricedOnceAndTheFirstRowMarkedMerged() throws Exception {
        Storage storage = mock(Storage.class);
        TollTraversal last = new TollTraversal();
        last.setExitEventId(100);
        List<TollTraversal> inserted = new ArrayList<>();
        AtomicLong ids = new AtomicLong(500);
        when(storage.addObject(any(TollTraversal.class), any())).thenAnswer(invocation -> {
            TollTraversal row = invocation.getArgument(0);
            inserted.add(row);
            return ids.incrementAndGet();
        });
        when(storage.getObject(eq(TollTraversal.class), any())).thenAnswer(
                invocation -> inserted.isEmpty() ? last : inserted.get(0));
        Event exit1 = event(103, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 13, "2026-03-17T12:22:00Z");
        Event exit2 = event(107, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 17, "2026-03-17T12:40:00Z");
        Event enter1 = event(101, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-17T12:12:00Z");
        Event enter2 = event(105, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 15, "2026-03-17T12:23:30Z");
        when(storage.getObjects(eq(Event.class), any())).thenReturn(
                List.of(exit1, exit2),
                List.of(enter1, exit1),
                List.of(enter1, exit1, enter2, exit2));
        Position gapStart = position(13, 43.6294195, -79.749962, "2026-03-17T12:22:00Z");
        when(storage.getObject(eq(Position.class), any())).thenReturn(
                position(11, 43.526442, -79.735966, "2026-03-17T12:12:00Z"),
                gapStart,
                position(15, 43.6473465, -79.726657, "2026-03-17T12:23:30Z"),
                position(17, 43.783547, -79.535593, "2026-03-17T12:40:00Z"),
                gapStart);

        task(storage).run();

        assertEquals(2, inserted.size());
        TollTraversal second = inserted.get(1);
        assertEquals(105, second.getEnterEventId());
        assertEquals(11, second.getEnterPositionId());   // the drive's enter
        assertEquals(0, inserted.get(0).getAmount().add(second.getAmount()).compareTo(new BigDecimal("42.89")));
        verify(storage).updateObject(argThat((TollTraversal row) -> row.getId() == 501
                && "MERGED".equals(row.getReason()) && row.getMergedIntoId() == 502), any());
    }

    @Test
    public void anExitWaitsForTheSettlePeriodBeforeItIsPriced() throws Exception {
        Storage storage = mock(Storage.class);
        TollTraversal last = new TollTraversal();
        last.setExitEventId(100);
        when(storage.getObject(eq(TollTraversal.class), any())).thenReturn(last);
        Event newest = new Event();
        newest.setId(110);
        when(storage.getObject(eq(Event.class), any())).thenReturn(newest);
        Event exit = event(105, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 12, "2026-03-17T12:40:00Z");
        when(storage.getObjects(eq(Event.class), any())).thenReturn(
                List.of(exit),
                List.of(event(101, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-17T12:12:00Z"), exit));
        when(storage.getObject(eq(Position.class), any())).thenReturn(
                position(11, 43.526442, -79.735966, "2026-03-17T12:12:00Z"),
                position(12, 43.783547, -79.535593, "2026-03-17T12:40:00Z"));
        AtomicLong now = new AtomicLong(1_000_000);
        TaskTollPricing task = task(storage, 600);
        task.setClock(now::get);

        task.run();                    // id 110 first seen
        now.addAndGet(300_000);
        task.run();                    // only 5 minutes later
        verify(storage, never()).getObjects(eq(Event.class), any());

        now.addAndGet(300_000);
        task.run();                    // 10 minutes: everything up to 110 has settled
        verify(storage).addObject(any(TollTraversal.class), any());
    }

    @Test
    public void aTransponderSettingThatIsNotTextIsBilledByPlateAndDoesNotStopPricing() throws Exception {
        Device device = new Device();
        device.setId(7);
        device.getAttributes().put("tollTransponders", true);   // a JSON true saved through the API
        for (TollTraversal row : runTwoTrips(device)) {
            assertEquals(0, new BigDecimal("42.89").compareTo(row.getAmount()));
            assertEquals("license_plate", row.getPaymentMethod());
        }
    }

    @Test
    public void anExitThatFailsUnexpectedlyGetsAnErrorRowAndPricingMovesOn() throws Exception {
        Storage storage = mock(Storage.class);
        TollTraversal last = new TollTraversal();
        last.setExitEventId(100);
        when(storage.getObject(eq(TollTraversal.class), any())).thenReturn(last);
        Event exit = event(105, Event.TYPE_DEVICE_TOLLROUTE_EXIT, 12, "2026-03-17T12:40:00Z");
        when(storage.getObjects(eq(Event.class), any())).thenReturn(
                List.of(exit),
                List.of(event(101, Event.TYPE_DEVICE_TOLLROUTE_ENTER, 11, "2026-03-17T12:12:00Z"), exit));
        when(storage.getObject(eq(Position.class), any())).thenThrow(new IllegalStateException("bad row"));

        task(storage).run();

        ArgumentCaptor<TollTraversal> row = ArgumentCaptor.forClass(TollTraversal.class);
        verify(storage).addObject(row.capture(), any());
        assertEquals(105, row.getValue().getExitEventId());
        assertEquals("ERROR", row.getValue().getReason());
        assertNull(row.getValue().getAmount());
    }
}
