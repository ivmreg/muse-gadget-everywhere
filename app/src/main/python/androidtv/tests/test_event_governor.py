"""Event route governor: interactive events survive telemetry floods.

Replay traces are synthetic. The flood trace failed on the pre-governor
code: delivery was strict FIFO, so the button press sat behind hundreds
of queued home.state events (and a longer flood evicted it outright).
"""
import json
from pathlib import Path

import pytest

from androidtv.compat import AndroidExecutor, android_account
from androidtv.events import EventStore
from androidtv.runtime import Runtime

TRACES = Path(__file__).parent / "fixtures" / "event_traces"


class Native:
    def __init__(self, **settings):
        self.config = settings
        self.calls = []

    def settings(self):
        return json.dumps(self.config)

    def invoke(self, command, params):
        self.calls.append((command, json.loads(params)))
        return json.dumps({"ok": True, "payload": {}})

    def drainEvents(self):
        return "[]"


@pytest.fixture
def governed(tmp_path):
    now = [1000.0]
    store = EventStore(tmp_path / "events.sqlite", clock=lambda: now[0])
    runtime = Runtime(AndroidExecutor(android_account(str(tmp_path))),
                      Native(notify_muse=True), store)
    runtime._now = lambda: now[0]
    yield runtime, now
    runtime.close()


def replay(runtime, now, name, step_s=1.0):
    """Feed a trace through Runtime.emit; return delivered types in order."""
    for item in json.loads((TRACES / name).read_text()):
        runtime.emit(item["type"], item["data"])
        runtime.tick()
        now[0] += step_s
    delivered = []
    while True:
        row = runtime.store.pending()
        if row is None:
            return delivered
        delivered.append(row["type"])
        runtime.store.delivered(row["id"], True)


def test_replay_button_is_delivered_before_telemetry_backlog(governed):
    runtime, now = governed
    delivered = replay(runtime, now, "ha_flood_then_button.json")
    assert delivered[0] == "screen.action"
    assert delivered.count("screen.action") == 1


def test_replay_power_chatter_coalesces_and_alarm_is_delivered(governed):
    runtime, now = governed
    delivered = replay(runtime, now, "power_chatter.json", step_s=10.0)
    assert delivered.count("power.changed") <= 2
    assert "alarm.missed" in delivered
    assert delivered[0] == "alarm.missed"


def test_queued_interactive_survives_telemetry_eviction(tmp_path):
    now = [1000.0]
    store = EventStore(tmp_path / "e.sqlite", clock=lambda: now[0])
    button = store.emit("screen.action", {"button": "clear"}, notify=True, ttl_s=86400)
    for i in range(300):
        now[0] += 1
        store.emit("home.state", {"entity_id": f"sensor.s{i}", "state": "on"}, notify=True)
    assert store.db.execute("SELECT count(*) FROM events").fetchone()[0] == 200
    assert store.pending()["id"] == button["id"]
    store.close()


def test_pending_is_fifo_within_class(tmp_path):
    store = EventStore(tmp_path / "e.sqlite", clock=lambda: 1000.0)
    store.emit("home.state", {"entity_id": "sensor.a", "state": "on"}, notify=True)
    first = store.emit("alarm.missed", {"label": "a"}, notify=True)
    second = store.emit("call.missed", {}, notify=True)
    assert store.pending()["id"] == first["id"]
    store.delivered(first["id"], True)
    assert store.pending()["id"] == second["id"]
    store.close()


def test_home_state_latest_wins_per_entity_in_cloud_queue(governed):
    runtime, now = governed
    runtime.emit("home.state", {"entity_id": "light.kitchen", "state": "on"})
    runtime.emit("home.state", {"entity_id": "light.kitchen", "state": "off"})
    runtime.emit("home.state", {"entity_id": "light.hall", "state": "on"})
    rows = [r for r in runtime.store.recent() if r["type"] == "home.state"]
    assert len(rows) == 2
    kitchen = next(r for r in rows if r["data"]["entity_id"] == "light.kitchen")
    assert kitchen["data"]["state"] == "off"
    assert kitchen["delivery"] == "queued"


def test_scenes_still_see_coalesced_events(governed):
    runtime, now = governed
    runtime.run("automation.put", {"id": "seen", "event": "home.state",
                                   "actions": [{"command": "screen.show", "params": {"text": "x"}}]})
    runtime.emit("home.state", {"entity_id": "light.kitchen", "state": "on"})
    runtime.tick()
    now[0] += 31  # past the scene cooldown
    runtime.emit("home.state", {"entity_id": "light.kitchen", "state": "off"})
    runtime.tick()
    assert [c[0] for c in runtime.native.calls] == ["screen.show", "screen.show"]


def test_power_coalescing_boundaries(governed):
    runtime, now = governed
    emit = lambda percent, plugged=True: runtime.emit(
        "power.changed", {"percent": percent, "plugged": plugged})["delivery"]
    assert emit(43.0) == "queued"
    now[0] += 60
    assert emit(44.0) == "local"          # same bucket, within 5 minutes
    assert emit(52.0) == "queued"         # crossed a 10-point boundary
    now[0] += 60
    assert emit(53.0, plugged=False) == "queued"  # plugged flipped
    now[0] += 60
    assert emit(54.0, plugged=False) == "local"
    now[0] += 301
    assert emit(54.5, plugged=False) == "queued"  # 5 minutes elapsed


def test_custom_type_classification(tmp_path):
    now = [1000.0]
    store = EventStore(tmp_path / "e.sqlite", clock=lambda: now[0])
    store.emit("home.state", {"entity_id": "sensor.a", "state": "on"}, notify=True)
    custom = store.emit("custom.thing", {"n": 1}, notify=True)
    assert store.pending()["id"] == custom["id"]  # explicit notify: interactive
    store.close()


def test_recent_reports_event_class(governed):
    runtime, now = governed
    runtime.emit("screen.action", {"button": "clear"})
    runtime.emit("home.state", {"entity_id": "sensor.a", "state": "on"})
    classes = {r["type"]: r["class"] for r in runtime.store.recent()}
    assert classes == {"screen.action": "interactive", "home.state": "telemetry"}
