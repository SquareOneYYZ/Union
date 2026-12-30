"""Rows leave the DB once archived, so a column missing from the export is
lost for good. The archived column lists must cover the whole table."""

from datetime import date

import pandas as pd

import archive_cold_storage as acs
from fakes import FakeConn

# Columns of the live tables (information_schema, prod, 2026-12-30). When a
# migration adds a column, add it here and to the archiver together.
TC_POSITIONS = {
    "id", "protocol", "deviceid", "servertime", "devicetime", "fixtime",
    "valid", "latitude", "longitude", "altitude", "speed", "course",
    "address", "attributes", "accuracy", "network", "geofenceids",
}
TC_EVENTS = {
    "id", "type", "eventtime", "deviceid", "positionid", "geofenceid",
    "attributes", "maintenanceid",
}


def test_every_table_column_is_archived():
    assert sorted(acs.POSITIONS_COLUMNS) == sorted(TC_POSITIONS)
    assert sorted(acs.EVENTS_COLUMNS) == sorted(TC_EVENTS)


def test_protocol_and_geofenceids_reach_the_parquet(tmp_path, s3, monkeypatch):
    row = dict.fromkeys(acs.POSITIONS_COLUMNS)
    row.update(id=1, deviceid=7, protocol="teltonika", geofenceids="[3,9]",
               servertime="2025-03-01 00:00:00",
               devicetime="2025-03-01 00:00:00",
               fixtime="2025-03-01 00:00:00")
    conn = FakeConn(groups=[{"deviceid": 7, "yr": 2025, "mo": 3, "cnt": 1}],
                    rows=[row])
    uploaded = []
    fake_upload = acs.do_upload

    def capture(cfg, path, key):
        uploaded.append(pd.read_parquet(path))
        return fake_upload(cfg, path, key)

    monkeypatch.setattr(acs, "do_upload", capture)

    _total, failures = acs.archive_positions(
        conn, acs.PropsConfig({}), date(2026, 2, 1), str(tmp_path),
        dry_run=False, key_prefix="rehearsal", deleter=None)

    assert failures == 0
    select = next(sql for sql, _ in conn.executed if "latitude" in sql)
    assert "protocol" in select and "geofenceids" in select
    assert uploaded[0].loc[0, "protocol"] == "teltonika"
    assert uploaded[0].loc[0, "geofenceids"] == "[3,9]"
