"""Standalone unit tests for ``android_app/app/src/main/python/bridge_runner.py``."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
import sys
import threading
import time
import types
import zipfile

import pytest
import websockets

REPO_ROOT = Path(__file__).resolve().parents[2]
PYTHON_SRC_DIR = REPO_ROOT / "android_app" / "app" / "src" / "main" / "python"
MOBILE_ZIP_PATH = REPO_ROOT / "mobile_part.zip"

if str(PYTHON_SRC_DIR) not in sys.path:
    sys.path.insert(0, str(PYTHON_SRC_DIR))

import bridge_runner  # noqa: E402


@pytest.fixture(autouse=True)
def _clean_bridge_state():
    """Ensure every test starts and ends with clean relay + sys.modules + event queue state."""
    bridge_runner.stop_relay()
    bridge_runner._clear_events()
    orig_sys_path = list(sys.path)
    yield
    bridge_runner.stop_relay()
    bridge_runner._clear_events()
    sys.path[:] = orig_sys_path
    for name in list(sys.modules.keys()):
        if name == "cloud" or name.startswith("cloud."):
            sys.modules.pop(name, None)
    with bridge_runner._STATE_LOCK:
        bridge_runner._BUNDLE_STATE.update(
            {
                "loaded": False,
                "bundle_dir": None,
                "max_bytes": None,
                "has_cart_client": False,
                "pack_video_frame": None,
            }
        )


def _extract_mobile_zip(dest: Path) -> Path:
    assert MOBILE_ZIP_PATH.is_file(), f"Missing {MOBILE_ZIP_PATH}"
    with zipfile.ZipFile(MOBILE_ZIP_PATH, "r") as zf:
        zf.extractall(dest)
    return dest


class _LocalWsServer:
    """Minimal asyncio WebSocket test server running on a background thread."""

    def __init__(self) -> None:
        self.received_binary: list[bytes] = []
        self.received_text: list[str] = []
        self.auto_ack: bool = True
        self._loop: asyncio.AbstractEventLoop | None = None
        self._stop_event: asyncio.Event | None = None
        self._ready = threading.Event()
        self._thread: threading.Thread | None = None
        self._clients: set = set()
        self.port: int = 0

    def start(self) -> int:
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()
        assert self._ready.wait(timeout=5.0), "Local WS server failed to start"
        return self.port

    def stop(self) -> None:
        if self._loop and self._stop_event and not self._loop.is_closed():
            self._loop.call_soon_threadsafe(self._stop_event.set)
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=5.0)

    def send_json(self, payload: dict) -> None:
        assert self._loop is not None
        raw = json.dumps(payload)

        async def _broadcast() -> None:
            for ws in list(self._clients):
                await ws.send(raw)

        fut = asyncio.run_coroutine_threadsafe(_broadcast(), self._loop)
        fut.result(timeout=3.0)

    def _run(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self._loop = loop
        loop.run_until_complete(self._serve())
        loop.close()

    async def _serve(self) -> None:
        self._stop_event = asyncio.Event()

        async def _handler(ws) -> None:
            self._clients.add(ws)
            try:
                async for msg in ws:
                    if isinstance(msg, (bytes, bytearray)):
                        self.received_binary.append(bytes(msg))
                        if self.auto_ack:
                            await ws.send(
                                json.dumps(
                                    {
                                        "type": "ack",
                                        "ts": 1.0,
                                        "infer_ms": 12.5,
                                        "dropped_frames": 0,
                                    }
                                )
                            )
                    else:
                        self.received_text.append(str(msg))
            finally:
                self._clients.discard(ws)

        async with websockets.serve(_handler, "127.0.0.1", 0) as server:
            self.port = server.sockets[0].getsockname()[1]
            self._ready.set()
            await self._stop_event.wait()


def _drain_events_until(predicate, timeout_s: float = 4.0) -> list[dict]:
    collected: list[dict] = []
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        remaining = max(0.01, min(0.15, deadline - time.monotonic()))
        batch = json.loads(bridge_runner.next_event_batch(remaining))
        if batch:
            collected.extend(batch)
        if predicate(collected):
            return collected
    return collected


def _wait_until(predicate, timeout_s: float = 4.0) -> bool:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.02)
    return bool(predicate())


def test_load_bundle_real_mobile_zip_and_reload(tmp_path: Path) -> None:
    bundle_a = _extract_mobile_zip(tmp_path / "bundle_a")
    bundle_b = _extract_mobile_zip(tmp_path / "bundle_b")

    res_a = json.loads(bridge_runner.load_bundle(str(bundle_a)))
    assert res_a["ok"] is True
    assert res_a["max_bytes"] == 2 * 1024 * 1024
    assert res_a["has_cart_client"] is True
    assert res_a["bundle_dir"] == str(bundle_a.resolve())
    assert sys.path[0] == str(bundle_a.resolve())

    import cloud.protocol as proto_a

    assert proto_a.FRAME_MAGIC == b"GCF1"
    assert proto_a.HEADER_SIZE == 21
    assert Path(proto_a.__file__).resolve().is_relative_to(bundle_a.resolve())

    # Reloading from a new directory purges stale cloud.* entries and loads bundle_b.
    res_b = json.loads(bridge_runner.load_bundle(str(bundle_b)))
    assert res_b["ok"] is True
    assert res_b["bundle_dir"] == str(bundle_b.resolve())
    assert sys.path[0] == str(bundle_b.resolve())

    import cloud.protocol as proto_b

    assert proto_b is not proto_a
    assert Path(proto_b.__file__).resolve().is_relative_to(bundle_b.resolve())


def test_load_bundle_shims_missing_cv2(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_no_cv2")
    monkeypatch.setitem(sys.modules, "cv2", None)
    for name in list(sys.modules.keys()):
        if name == "cloud" or name.startswith("cloud."):
            monkeypatch.delitem(sys.modules, name, raising=False)

    res = json.loads(bridge_runner.load_bundle(str(bundle_dir)))
    assert res["ok"] is True
    assert res["has_cart_client"] is True
    assert isinstance(sys.modules.get("cv2"), types.ModuleType)
    assert sys.modules["cv2"].__version__ == "0.0.0-chaquopy-stub"
    assert "cloud.cart_client" in sys.modules
    assert "cloud.protocol" in sys.modules


def test_load_bundle_preserves_existing_cv2(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_real_cv2")
    sentinel_cv2 = types.ModuleType("cv2")
    sentinel_cv2._sentinel = True  # type: ignore[attr-defined]
    monkeypatch.setitem(sys.modules, "cv2", sentinel_cv2)

    res = json.loads(bridge_runner.load_bundle(str(bundle_dir)))
    assert res["ok"] is True
    assert sys.modules["cv2"] is sentinel_cv2


def test_load_bundle_errors_on_missing_or_corrupt_bundle(tmp_path: Path) -> None:
    with pytest.raises(FileNotFoundError):
        bridge_runner.load_bundle(str(tmp_path / "does_not_exist"))

    bad_dir = tmp_path / "bad_bundle"
    (bad_dir / "cloud").mkdir(parents=True)
    (bad_dir / "cloud" / "__init__.py").write_text("", encoding="utf-8")
    (bad_dir / "cloud" / "protocol.py").write_text(
        "FRAME_MAGIC = b'BAD!'\nHEADER_SIZE = 21\nDEFAULT_MAX_FRAME_BYTES = 1024\n"
        "def pack_video_frame(*a, **kw): return b''\n",
        encoding="utf-8",
    )
    (bad_dir / "cloud" / "cart_client.py").write_text("", encoding="utf-8")

    with pytest.raises(RuntimeError, match="FRAME_MAGIC"):
        bridge_runner.load_bundle(str(bad_dir))


@pytest.mark.parametrize(
    ("raw_url", "expected"),
    [
        (
            "https://abc-123.trycloudflare.com/?token=secret_tok",
            "wss://abc-123.trycloudflare.com/ws/cart?token=secret_tok",
        ),
        (
            "http://192.168.1.50:8000/?token=secret_tok",
            "ws://192.168.1.50:8000/ws/cart?token=secret_tok",
        ),
        (
            "wss://abc-123.trycloudflare.com/ws/cart?token=secret_tok",
            "wss://abc-123.trycloudflare.com/ws/cart?token=secret_tok",
        ),
        (
            "ws://127.0.0.1:8000/ws/cart?token=secret_tok",
            "ws://127.0.0.1:8000/ws/cart?token=secret_tok",
        ),
        (
            "abc-123.trycloudflare.com/?token=secret_tok",
            "wss://abc-123.trycloudflare.com/ws/cart?token=secret_tok",
        ),
        (
            "  HTTPS://my-host.example.com/ws/cart/?token=a%2Bb%2Fc%3D%3D#frag  ",
            "wss://my-host.example.com/ws/cart?token=a%2Bb%2Fc%3D%3D",
        ),
        (
            "https://my-host.example.com/?token=a/b=c d",
            "wss://my-host.example.com/ws/cart?token=a%2Fb%3Dc%20d",
        ),
    ],
)
def test_normalize_colab_ws_url_variants(raw_url: str, expected: str) -> None:
    assert bridge_runner.normalize_colab_ws_url(raw_url) == expected


@pytest.mark.parametrize("bad_url", ["", "   ", "ftp://host/?token=abc", "https:///ws/cart"])
def test_normalize_colab_ws_url_rejects_invalid(bad_url: str) -> None:
    with pytest.raises(ValueError):
        bridge_runner.normalize_colab_ws_url(bad_url)


def test_parse_command_variants() -> None:
    b1 = json.loads(bridge_runner.parse_command("b 5449000000996"))
    assert b1["action"] == "cmd"
    assert b1["payload"]["type"] == "barcode"
    assert b1["payload"]["code"] == "5449000000996"
    assert isinstance(b1["payload"]["ts"], float) and b1["payload"]["ts"] >= 0.0

    b2 = json.loads(bridge_runner.parse_command("  BARCODE   SKU-9988  "))
    assert b2["action"] == "cmd"
    assert b2["payload"]["type"] == "barcode"
    assert b2["payload"]["code"] == "SKU-9988"

    b3 = json.loads(bridge_runner.parse_command("5449000000996"))
    assert b3["action"] == "cmd"
    assert b3["payload"]["type"] == "barcode"
    assert b3["payload"]["code"] == "5449000000996"

    b4 = json.loads(bridge_runner.parse_command("1234"))
    assert b4["payload"]["code"] == "1234"

    assert bridge_runner.parse_command("") == ""
    assert bridge_runner.parse_command("   ") == ""
    assert json.loads(bridge_runner.parse_command("123"))["action"] == "error"
    assert json.loads(bridge_runner.parse_command("b "))["action"] == "error"
    assert json.loads(bridge_runner.parse_command("unknown cmd"))["action"] == "error"

    assert json.loads(bridge_runner.parse_command("r")) == {
        "action": "cmd",
        "payload": {"type": "reset_session"},
    }
    assert json.loads(bridge_runner.parse_command("RESET")) == {
        "action": "cmd",
        "payload": {"type": "reset_session"},
    }
    assert json.loads(bridge_runner.parse_command("f")) == {
        "action": "cmd",
        "payload": {"type": "flush_evidence"},
    }
    assert json.loads(bridge_runner.parse_command("flush")) == {
        "action": "cmd",
        "payload": {"type": "flush_evidence"},
    }

    for quit_word in ("q", "quit", "EXIT"):
        assert json.loads(bridge_runner.parse_command(quit_word)) == {"action": "quit"}


def test_push_frame_and_commands_before_start() -> None:
    assert bridge_runner.can_accept_frame() is False
    assert bridge_runner.push_frame(1.0, b"jpg") is False
    resp = json.loads(bridge_runner.send_command("r"))
    assert resp["ok"] is False
    assert resp["action"] == "cmd"


def test_relay_end_to_end_gcf1_pack_next_event_batch_and_commands(tmp_path: Path) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_ws")
    server = _LocalWsServer()
    port = server.start()

    try:
        started = bridge_runner.start_relay(
            f"http://127.0.0.1:{port}/?token=tok123",
            str(bundle_dir),
            ack_timeout_s=0.25,
        )
        assert started is True

        from cloud.protocol import FRAME_MAGIC, HEADER_SIZE, unpack_video_frame

        events = _drain_events_until(
            lambda evs: any(
                e.get("type") == "ws_status" and e.get("state") == "connected" for e in evs
            )
        )
        assert any(
            e.get("type") == "ws_status" and e.get("state") == "connected" for e in events
        )
        assert bridge_runner.can_accept_frame() is True

        # Empty/None cam1 is safely ignored.
        assert bridge_runner.push_frame(1.0, None) is False
        assert bridge_runner.push_frame(1.0, b"") is False
        assert bridge_runner.can_accept_frame() is True

        # Push dual-cam frame using bytearray and memoryview (C byte coercion).
        cam1 = bytearray(b"\xff\xd8\xff\xe0CAM1_DATA\xff\xd9")
        cam2 = memoryview(b"\xff\xd8\xff\xe0CAM2_DATA\xff\xd9")
        server.auto_ack = False
        assert bridge_runner.push_frame(42.5, cam1, cam2) is True
        assert bridge_runner.can_accept_frame() is False

        assert _wait_until(lambda: len(server.received_binary) == 1)
        raw_pkt = server.received_binary[0]
        assert raw_pkt[:4] == FRAME_MAGIC
        assert len(raw_pkt) == HEADER_SIZE + len(cam1) + len(cam2)
        ts, unpacked1, unpacked2 = unpack_video_frame(raw_pkt)
        assert ts == pytest.approx(42.5)
        assert unpacked1 == bytes(cam1)
        assert unpacked2 == bytes(cam2)

        # Still awaiting ack -> gate remains closed until ack arrives.
        assert bridge_runner.can_accept_frame() is False
        server.send_json({"type": "ack", "ts": 42.5, "infer_ms": 9.2, "dropped_frames": 0})
        stream_events = _drain_events_until(
            lambda evs: any(e.get("type") == "stream" for e in evs)
        )
        assert any(e.get("type") == "stream" and e.get("infer_ms") == 9.2 for e in stream_events)
        assert _wait_until(bridge_runner.can_accept_frame)

        # Verify server -> client event translation via next_event_batch.
        server.send_json(
            {
                "type": "decision",
                "session_id": "s1",
                "decision": {
                    "status": "CONFIRMED_ADD",
                    "customer_message": "Added Cola",
                    "cart_total_items": 1,
                    "cart_total_price_cents": 199,
                    "requires_attendant": False,
                },
            }
        )
        server.send_json(
            {"type": "bom_state", "session_id": "s1", "total_items": 2, "total_price_cents": 398}
        )
        server.send_json({"type": "barcode_ack", "code": "5449000000996", "accepted": True})
        server.send_json({"type": "error", "detail": "bad payload"})

        forwarded = _drain_events_until(
            lambda evs: {"decision", "bom", "barcode", "log"}.issubset(
                {e.get("type") for e in evs}
            )
        )
        assert {"decision", "bom", "barcode", "log"}.issubset(
            {e.get("type") for e in forwarded}
        )

        # Verify send_command -> JSON sent over WebSocket.
        assert json.loads(bridge_runner.send_command("5449000000996"))["ok"] is True
        assert json.loads(bridge_runner.send_command("b EAN999"))["ok"] is True
        assert json.loads(bridge_runner.send_command("r"))["ok"] is True
        assert json.loads(bridge_runner.send_command("f"))["ok"] is True
        assert json.loads(bridge_runner.send_command("bad"))["ok"] is False

        assert _wait_until(lambda: len(server.received_text) == 4)
        parsed_cmds = [json.loads(raw) for raw in server.received_text]
        assert parsed_cmds[0]["type"] == "barcode"
        assert parsed_cmds[0]["code"] == "5449000000996"
        assert parsed_cmds[1]["type"] == "barcode"
        assert parsed_cmds[1]["code"] == "EAN999"
        assert parsed_cmds[2] == {"type": "reset_session"}
        assert parsed_cmds[3] == {"type": "flush_evidence"}

        # Verify 'q' stops relay and emits 'stopped' event in next_event_batch.
        quit_resp = json.loads(bridge_runner.send_command("q"))
        assert quit_resp == {"ok": True, "action": "quit"}
        stop_events = _drain_events_until(
            lambda evs: any(e.get("type") == "stopped" for e in evs)
        )
        assert any(e.get("type") == "stopped" for e in stop_events)
        assert bridge_runner.can_accept_frame() is False
    finally:
        bridge_runner.stop_relay()
        server.stop()


def test_ack_timeout_reopens_gate(tmp_path: Path) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_timeout")
    server = _LocalWsServer()
    server.auto_ack = False
    port = server.start()

    try:
        bridge_runner.start_relay(
            f"ws://127.0.0.1:{port}/ws/cart",
            str(bundle_dir),
            ack_timeout_s=0.15,
        )
        events = _drain_events_until(
            lambda evs: any(
                e.get("type") == "ws_status" and e.get("state") == "connected" for e in evs
            )
        )
        assert any(
            e.get("type") == "ws_status" and e.get("state") == "connected" for e in events
        )

        assert bridge_runner.push_frame(1.0, b"\xff\xd8\xff\xd9") is True
        assert _wait_until(lambda: len(server.received_binary) == 1)
        assert bridge_runner.can_accept_frame() is False
        assert _wait_until(bridge_runner.can_accept_frame, timeout_s=1.0)
    finally:
        bridge_runner.stop_relay()
        server.stop()


def test_parse_esp_signal_formats() -> None:
    p_json = json.loads(
        bridge_runner.parse_esp_signal(
            '{"grams": 330.5, "imu_stationary": true, "hands_present": false, "battery_mv": 3950}',
            ts=12.25,
        )
    )
    assert p_json["ok"] is True
    assert p_json["ts"] == pytest.approx(12.25)
    assert p_json["weight"]["grams"] == pytest.approx(330.5)
    assert p_json["imu_stationary"] is True
    assert p_json["hands_present"] is False
    assert p_json["battery_mv"] == 3950

    p_kv = json.loads(bridge_runner.parse_esp_signal("grams=125.0,imu=0,hands=1", ts=20.0))
    assert p_kv["ok"] is True
    assert p_kv["weight"]["grams"] == pytest.approx(125.0)
    assert p_kv["imu_stationary"] is False
    assert p_kv["hands_present"] is True

    p_raw = json.loads(bridge_runner.parse_esp_signal("RAW:84210", ts=30.0))
    assert p_raw["ok"] is True
    assert p_raw["weight"]["raw"] == 84210

    p_bc = json.loads(bridge_runner.parse_esp_signal("BARCODE:5449000000996", ts=31.0))
    assert p_bc["ok"] is True
    assert p_bc["barcode"] == "5449000000996"

    p_bare_float = json.loads(bridge_runner.parse_esp_signal("249.8", ts=32.0))
    assert p_bare_float["ok"] is True
    assert p_bare_float["weight"]["grams"] == pytest.approx(249.8)

    assert bridge_runner.parse_esp_signal("   ") == ""
    bad = json.loads(bridge_runner.parse_esp_signal("{bad json"))
    assert bad["ok"] is False


def test_esp_telemetry_batches_and_ws_source(tmp_path: Path) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_esp")
    colab_server = _LocalWsServer()
    esp_server = _LocalWsServer()
    esp_server.auto_ack = False
    colab_port = colab_server.start()
    esp_port = esp_server.start()

    try:
        started = bridge_runner.start_relay(
            f"ws://127.0.0.1:{colab_port}/ws/cart?token=tok",
            str(bundle_dir),
            esp_ws_url=f"ws://127.0.0.1:{esp_port}/ws",
        )
        assert started is True

        events = _drain_events_until(
            lambda evs: any(
                e.get("type") == "ws_status" and e.get("state") == "connected" for e in evs
            )
            and any(e.get("type") == "esp_status" and e.get("state") == "connected" for e in evs)
        )
        assert any(e.get("type") == "esp_status" and e.get("state") == "connected" for e in events)

        # Ingest direct telemetry + verify sticky IMU/hands state & batch delivery
        res1 = json.loads(
            bridge_runner.ingest_esp_signal(
                '{"grams": 330.5, "imu_stationary": true, "hands_present": false}',
                ts=100.0,
            )
        )
        assert res1["ok"] is True and res1["queued_weight"] is True

        res2 = json.loads(bridge_runner.ingest_esp_signal("G:331.0", ts=100.1))
        assert res2["ok"] is True and res2["queued_weight"] is True

        # Send weight and barcode from mock ESP32 WebSocket server
        esp_server.send_json({"raw": 90123, "barcode": "5449000000996"})

        # Also dispatch weight command via CLI command bar
        cmd_res = json.loads(bridge_runner.send_command("w 500.25"))
        assert cmd_res["ok"] is True

        assert _wait_until(
            lambda: sum(
                len(json.loads(raw).get("samples", []))
                for raw in colab_server.received_text
                if json.loads(raw).get("type") == "weight_batch"
            )
            >= 4
            and any(json.loads(raw).get("type") == "barcode" for raw in colab_server.received_text)
        )

        parsed_msgs = [json.loads(raw) for raw in colab_server.received_text]
        all_samples = [
            sample
            for msg in parsed_msgs
            if msg.get("type") == "weight_batch"
            for sample in msg.get("samples", [])
        ]
        assert any(s.get("grams") == pytest.approx(330.5) and s.get("imu_stationary") is True for s in all_samples)
        assert any(s.get("grams") == pytest.approx(331.0) and s.get("hands_present") is False for s in all_samples)
        assert any(s.get("raw") == 90123 for s in all_samples)
        assert any(s.get("grams") == pytest.approx(500.25) for s in all_samples)
        assert any(
            msg.get("type") == "barcode" and msg.get("code") == "5449000000996"
            for msg in parsed_msgs
        )
    finally:
        bridge_runner.stop_relay()
        esp_server.stop()
        colab_server.stop()


def test_parse_esp_signal_raw_est_g_and_hx711_ok() -> None:
    p_raw_est = json.loads(
        bridge_runner.parse_esp_signal(
            '{"raw": 2431224, "est_g": 125.4, "hx711_ok": true}',
            ts=50.0,
        )
    )
    assert p_raw_est["ok"] is True
    assert p_raw_est["hx711_ok"] is True
    assert p_raw_est["est_g"] == pytest.approx(125.4)
    assert p_raw_est["weight"]["raw"] == 2431224
    assert p_raw_est["weight"]["kind"] == "raw"
    assert p_raw_est["weight"]["est_g"] == pytest.approx(125.4)
    assert "grams" not in p_raw_est["weight"]

    # Even if display grams is also present alongside raw, raw stays authoritative.
    p_both = json.loads(
        bridge_runner.parse_esp_signal(
            '{"raw": 2431224, "grams": 125.4}',
            ts=51.0,
        )
    )
    assert p_both["ok"] is True
    assert p_both["weight"]["raw"] == 2431224
    assert "grams" not in p_both["weight"]
    assert p_both["est_g"] == pytest.approx(125.4)

    # Degraded HX711 offline heartbeat without weight fields parses cleanly.
    p_unplugged = json.loads(bridge_runner.parse_esp_signal('{"hx711_ok": false}', ts=52.0))
    assert p_unplugged["ok"] is True
    assert p_unplugged["hx711_ok"] is False
    assert p_unplugged["weight"] is None


def test_esp_raw_est_g_and_hx711_unplugged_heartbeat(tmp_path: Path) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_esp_raw")
    colab_server = _LocalWsServer()
    esp_server = _LocalWsServer()
    esp_server.auto_ack = False
    colab_port = colab_server.start()
    esp_port = esp_server.start()

    try:
        started = bridge_runner.start_relay(
            f"ws://127.0.0.1:{colab_port}/ws/cart?token=tok",
            str(bundle_dir),
            esp_ws_url=f"ws://127.0.0.1:{esp_port}/ws",
        )
        assert started is True

        _drain_events_until(
            lambda evs: any(
                e.get("type") == "ws_status" and e.get("state") == "connected" for e in evs
            )
            and any(e.get("type") == "esp_status" and e.get("state") == "connected" for e in evs)
        )

        # 1) raw + est_g + hx711_ok:true -> forwards raw to Colab, displays est_g in UI badge.
        res_ok = json.loads(
            bridge_runner.ingest_esp_signal(
                '{"raw": 2431224, "est_g": 125.4, "hx711_ok": true, '
                '"imu_stationary": true, "hands_present": false, "battery_mv": 3950}',
                ts=10.0,
            )
        )
        assert res_ok["ok"] is True
        assert res_ok["queued_weight"] is True

        telem_ok = _drain_events_until(
            lambda evs: any(
                e.get("type") == "esp_telemetry" and e.get("raw") == 2431224 for e in evs
            )
        )
        ev_ok = next(e for e in telem_ok if e.get("type") == "esp_telemetry" and e.get("raw") == 2431224)
        assert ev_ok["summary"] == "125.4g (raw) | Still | 3950mV"
        assert ev_ok["est_g"] == pytest.approx(125.4)
        assert ev_ok["grams"] is None
        assert ev_ok["hx711_ok"] is True

        assert _wait_until(
            lambda: any(
                json.loads(raw).get("type") == "weight_batch" for raw in colab_server.received_text
            )
        )
        batch_samples_1 = [
            sample
            for raw in colab_server.received_text
            for msg in [json.loads(raw)]
            if msg.get("type") == "weight_batch"
            for sample in msg.get("samples", [])
        ]
        assert any(
            s.get("raw") == 2431224 and "grams" not in s and "est_g" not in s
            and s.get("imu_stationary") is True and s.get("hands_present") is False
            for s in batch_samples_1
        )
        sent_count_before_unplug = len(batch_samples_1)

        # 2) Degraded heartbeat {"hx711_ok": false} -> no error, no queued weight, preserves sensors.
        res_off = json.loads(bridge_runner.ingest_esp_signal('{"hx711_ok": false}', ts=10.2))
        assert res_off["ok"] is True
        assert res_off["queued_weight"] is False

        telem_off = _drain_events_until(
            lambda evs: any(
                e.get("type") == "esp_telemetry" and e.get("hx711_ok") is False for e in evs
            )
        )
        ev_off = next(e for e in telem_off if e.get("type") == "esp_telemetry" and e.get("hx711_ok") is False)
        assert ev_off["summary"] == "HX711 unplugged | Still | 3950mV"
        assert ev_off["imu_stationary"] is True
        assert ev_off["hands_present"] is False
        assert ev_off["battery_mv"] == 3950
        assert not any(
            e.get("level") == "error" or "[Error]" in str(e.get("message", ""))
            for e in telem_off
        )

        # Also verify degraded heartbeat received over mock ESP WebSocket does not error or queue weight.
        esp_server.send_json({"hx711_ok": False})
        time.sleep(0.2)

        batch_samples_2 = [
            sample
            for raw in colab_server.received_text
            for msg in [json.loads(raw)]
            if msg.get("type") == "weight_batch"
            for sample in msg.get("samples", [])
        ]
        assert len(batch_samples_2) == sent_count_before_unplug

        # 3) Recovery when sensor is reconnected via ESP WS with raw + est_g.
        esp_server.send_json({"raw": 2432052, "est_g": 225.4, "hx711_ok": True})
        telem_rec = _drain_events_until(
            lambda evs: any(
                e.get("type") == "esp_telemetry" and e.get("raw") == 2432052 for e in evs
            )
        )
        ev_rec = next(e for e in telem_rec if e.get("type") == "esp_telemetry" and e.get("raw") == 2432052)
        assert ev_rec["summary"] == "225.4g (raw) | Still | 3950mV"
        assert ev_rec["hx711_ok"] is True
        assert not any(
            e.get("level") == "error" or "[Error]" in str(e.get("message", ""))
            for e in telem_rec
        )

        assert _wait_until(
            lambda: any(
                s.get("raw") == 2432052 and "grams" not in s
                for raw in colab_server.received_text
                for msg in [json.loads(raw)]
                if msg.get("type") == "weight_batch"
                for s in msg.get("samples", [])
            )
        )
    finally:
        bridge_runner.stop_relay()
        esp_server.stop()
        colab_server.stop()


def test_parse_command_tare_and_calibrate_variants() -> None:
    assert json.loads(bridge_runner.parse_command("tare")) == {
        "action": "cmd",
        "payload": {"type": "tare_scale"},
    }
    assert json.loads(bridge_runner.parse_command("  TARE  ")) == {
        "action": "cmd",
        "payload": {"type": "tare_scale"},
    }
    assert json.loads(bridge_runner.parse_command("tare 100"))["action"] == "error"

    cal1 = json.loads(bridge_runner.parse_command("cal 500"))
    assert cal1 == {
        "action": "cmd",
        "payload": {"type": "calibrate_scale", "known_grams": pytest.approx(500.0)},
    }
    cal2 = json.loads(bridge_runner.parse_command("  CAL\t250.75  "))
    assert cal2 == {
        "action": "cmd",
        "payload": {"type": "calibrate_scale", "known_grams": pytest.approx(250.75)},
    }

    for bad_cal in ("cal", "cal   ", "cal 0", "cal -50", "cal nan", "cal inf", "cal abc", "calibrate 500"):
        assert json.loads(bridge_runner.parse_command(bad_cal))["action"] == "error"


def test_send_enroll_command_validation_and_before_start() -> None:
    assert json.loads(bridge_runner.send_enroll_command("", 199))["ok"] is False
    assert json.loads(bridge_runner.send_enroll_command("   ", 199))["ok"] is False
    assert json.loads(bridge_runner.send_enroll_command("Soda", -1))["ok"] is False
    assert json.loads(bridge_runner.send_enroll_command("Soda", True))["ok"] is False  # type: ignore[arg-type]
    assert json.loads(bridge_runner.send_enroll_command("Soda", 199, weight_grams=-5.0))["ok"] is False
    assert json.loads(bridge_runner.send_enroll_command("Soda", 199, weight_grams=float("nan")))["ok"] is False
    assert json.loads(bridge_runner.send_enroll_command("Soda", 199, frame_count=0))["ok"] is False

    not_running = json.loads(
        bridge_runner.send_enroll_command(
            "Sparkling Water",
            249,
            sku_id="SKU_SPARKLING",
            barcode="012345678905",
            weight_grams=0.0,
            frame_count=4,
        )
    )
    assert not_running["ok"] is False
    assert not_running["action"] == "enroll"
    assert not_running["payload"] == {
        "type": "enroll_item",
        "name": "Sparkling Water",
        "price_cents": 249,
        "sku_id": "SKU_SPARKLING",
        "barcode": "012345678905",
        "weight_grams": 0.0,
        "frame_count": 4,
    }


def test_tare_calibrate_weight_ack_and_enroll_events_end_to_end(tmp_path: Path) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_tare_enroll")
    server = _LocalWsServer()
    port = server.start()

    try:
        started = bridge_runner.start_relay(
            f"ws://127.0.0.1:{port}/ws/cart?token=tok",
            str(bundle_dir),
        )
        assert started is True

        _drain_events_until(
            lambda evs: any(
                e.get("type") == "ws_status" and e.get("state") == "connected" for e in evs
            )
        )

        # 1) ESP reports stale-tare raw offset (+16845.4g local estimate).
        bridge_runner.ingest_esp_signal(
            '{"raw": 2570788, "est_g": 16845.4, "hx711_ok": true, "imu_stationary": true, "battery_mv": 3950}',
            ts=1.0,
        )
        init_telem = _drain_events_until(
            lambda evs: any(e.get("type") == "esp_telemetry" and e.get("raw") == 2570788 for e in evs)
        )
        ev_init = next(e for e in init_telem if e.get("type") == "esp_telemetry")
        assert ev_init["summary"] == "16845.4g (raw) | Still | 3950mV"

        # 2) Bare weight_ack without net_grams/is_settled emits nothing.
        server.send_json({"type": "weight_ack", "count": 1, "ts": 1.0})
        time.sleep(0.08)
        assert json.loads(bridge_runner.next_event_batch(0.05)) == []

        # 3) Send tare & cal commands over WS.
        assert json.loads(bridge_runner.send_command("tare"))["ok"] is True
        assert json.loads(bridge_runner.send_command("cal 500"))["ok"] is True
        assert _wait_until(
            lambda: any(json.loads(r).get("type") == "tare_scale" for r in server.received_text)
            and any(json.loads(r).get("type") == "calibrate_scale" for r in server.received_text)
        )
        cal_msg = next(
            json.loads(r)
            for r in server.received_text
            if json.loads(r).get("type") == "calibrate_scale"
        )
        assert cal_msg == {"type": "calibrate_scale", "known_grams": pytest.approx(500.0)}

        # 4) Server sends tare_ack -> immediately updates ESP badge to calibrated 0.0g + emits scale_ack.
        server.send_json(
            {
                "type": "tare_ack",
                "ok": True,
                "net_grams": 0.0,
                "tare_offset": 2570788.0,
                "counts_per_gram": 8.285,
            }
        )
        tare_events = _drain_events_until(
            lambda evs: any(e.get("type") == "scale_ack" and e.get("action") == "tare" for e in evs)
            and any(e.get("type") == "esp_telemetry" and e.get("net_grams") == 0.0 for e in evs)
        )
        tare_telem = next(
            e for e in tare_events if e.get("type") == "esp_telemetry" and e.get("net_grams") == 0.0
        )
        assert tare_telem["summary"] == "0.0g | Still | 3950mV"
        assert tare_telem["log"] is False
        tare_ack_ev = next(e for e in tare_events if e.get("type") == "scale_ack")
        assert tare_ack_ev["ok"] is True
        assert tare_ack_ev["net_grams"] == pytest.approx(0.0)
        assert "0.0g" in tare_ack_ev["message"]

        # 5) Server sends calibrate_ack (and error case) -> emits scale_ack.
        server.send_json(
            {
                "type": "calibrate_ack",
                "ok": True,
                "known_grams": 500.0,
                "net_grams": 500.0,
                "counts_per_gram": 8.312,
            }
        )
        server.send_json(
            {"type": "calibrate_ack", "ok": False, "error": "Weight too small"}
        )
        cal_events = _drain_events_until(
            lambda evs: sum(
                1 for e in evs if e.get("type") == "scale_ack" and e.get("action") == "calibrate"
            )
            >= 2
        )
        cal_ok = next(
            e for e in cal_events
            if e.get("type") == "scale_ack" and e.get("action") == "calibrate" and e.get("ok") is True
        )
        assert cal_ok["counts_per_gram"] == pytest.approx(8.312)
        assert "500.0g" in cal_ok["message"]
        cal_err = next(
            e for e in cal_events
            if e.get("type") == "scale_ack" and e.get("action") == "calibrate" and e.get("ok") is False
        )
        assert cal_err["error"] == "Weight too small"

        # 6) Rapid burst of weight_ack updates -> throttled esp_telemetry emission.
        for idx in range(6):
            server.send_json(
                {
                    "type": "weight_ack",
                    "count": 1,
                    "ts": 2.0 + idx * 0.01,
                    "net_grams": 330.2 + idx * 0.1,
                    "is_settled": False,
                }
            )
        time.sleep(0.08)
        burst_events = _drain_events_until(
            lambda evs: any(
                e.get("type") == "esp_telemetry" and e.get("is_settled") is False for e in evs
            )
        )
        weight_ack_telem = [
            e for e in burst_events
            if e.get("type") == "esp_telemetry" and e.get("is_settled") is False
        ]
        assert len(weight_ack_telem) == 1
        assert weight_ack_telem[0]["summary"].startswith("330.2g")

        # 7) send_enroll_command -> enroll_item WS message + enroll_progress + enroll_ack events.
        enroll_resp = json.loads(
            bridge_runner.send_enroll_command(
                "Sparkling Water",
                199,
                sku_id="SKU_WATER",
                barcode="",
                weight_grams=0.0,
                frame_count=4,
            )
        )
        assert enroll_resp["ok"] is True
        assert enroll_resp["action"] == "enroll"
        assert _wait_until(
            lambda: any(json.loads(r).get("type") == "enroll_item" for r in server.received_text)
        )
        enroll_cmd = next(
            json.loads(r)
            for r in server.received_text
            if json.loads(r).get("type") == "enroll_item"
        )
        assert enroll_cmd == {
            "type": "enroll_item",
            "name": "Sparkling Water",
            "price_cents": 199,
            "sku_id": "SKU_WATER",
            "barcode": "",
            "weight_grams": 0.0,
            "frame_count": 4,
        }

        server.send_json(
            {
                "type": "enroll_progress",
                "captured": 2,
                "total": 4,
                "sku_id": "SKU_WATER",
                "name": "Sparkling Water",
                "stage": "capturing",
            }
        )
        server.send_json(
            {
                "type": "enroll_ack",
                "ok": True,
                "sku_id": "SKU_WATER",
                "name": "Sparkling Water",
                "price_cents": 199,
                "weight_grams": 512.3,
                "weight_source": "load_cell",
                "barcode": "012345678905",
                "prototypes_indexed": 4,
            }
        )
        server.send_json(
            {
                "type": "enroll_ack",
                "ok": False,
                "sku_id": "SKU_FAIL",
                "error": "NO_FRAMES",
            }
        )

        enroll_events = _drain_events_until(
            lambda evs: any(e.get("type") == "enroll_progress" for e in evs)
            and sum(1 for e in evs if e.get("type") == "enroll_ack") >= 2
        )
        prog = next(e for e in enroll_events if e.get("type") == "enroll_progress")
        assert prog["captured"] == 2
        assert prog["total"] == 4
        assert "(2/4)" in prog["message"]

        ack_ok = next(
            e for e in enroll_events if e.get("type") == "enroll_ack" and e.get("ok") is True
        )
        assert ack_ok["sku_id"] == "SKU_WATER"
        assert ack_ok["weight_grams"] == pytest.approx(512.3)
        assert ack_ok["weight_source"] == "load_cell"
        assert ack_ok["barcode"] == "012345678905"
        assert ack_ok["prototypes_indexed"] == 4
        assert "512.3g via load_cell" in ack_ok["message"]

        ack_err = next(
            e for e in enroll_events if e.get("type") == "enroll_ack" and e.get("ok") is False
        )
        assert ack_err["error"] == "NO_FRAMES"
        assert "NO_FRAMES" in ack_err["message"]
    finally:
        bridge_runner.stop_relay()
        server.stop()


def test_parse_command_modalities_toggle_set_modes_and_status() -> None:
    assert json.loads(bridge_runner.parse_command("modes")) == {
        "action": "cmd",
        "payload": {"type": "get_modalities"},
    }
    assert json.loads(bridge_runner.parse_command("  STATUS ")) == {
        "action": "cmd",
        "payload": {"type": "get_modalities"},
    }
    assert json.loads(bridge_runner.parse_command("toggle all on")) == {
        "action": "cmd",
        "payload": {"type": "set_modalities", "preset": "all_on"},
    }
    assert json.loads(bridge_runner.parse_command("toggle all")) == {
        "action": "cmd",
        "payload": {"type": "set_modalities", "preset": "all_on"},
    }
    assert json.loads(bridge_runner.parse_command("toggle cam1 off")) == {
        "action": "cmd",
        "payload": {"type": "set_modalities", "updates": {"use_cam1": False}},
    }
    assert json.loads(bridge_runner.parse_command("toggle dual 0")) == {
        "action": "cmd",
        "payload": {"type": "set_modalities", "updates": {"use_cam2": False}},
    }
    # Flip against default True when omitted
    assert json.loads(bridge_runner.parse_command("toggle bc")) == {
        "action": "cmd",
        "payload": {"type": "set_modalities", "updates": {"use_barcode": False}},
    }
    assert json.loads(
        bridge_runner.parse_command("set_modes use_cam1=false,dual=0,ocr=on,way1=true,tamper=off")
    ) == {
        "action": "cmd",
        "payload": {
            "type": "set_modalities",
            "updates": {
                "use_cam1": False,
                "use_cam2": False,
                "use_ocr": True,
                "allow_show_and_put": True,
                "enable_tamper_guard": False,
            },
        },
    }
    for bad in (
        "toggle",
        "toggle unknown_flag off",
        "toggle cam1 maybe",
        "set_modes",
        "set_modes cam1",
        "set_modes bad=true",
        "set_modes cam1=yes",
    ):
        assert json.loads(bridge_runner.parse_command(bad))["action"] == "error"


def test_modality_outbound_suppression_and_modalities_state_sync(tmp_path: Path) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_modes")
    from cloud.protocol import unpack_video_frame  # type: ignore

    server = _LocalWsServer()
    port = server.start()

    try:
        started = bridge_runner.start_relay(
            f"ws://127.0.0.1:{port}/ws/cart?token=tok",
            str(bundle_dir),
        )
        assert started is True

        _drain_events_until(
            lambda evs: any(
                e.get("type") == "ws_status" and e.get("state") == "connected" for e in evs
            )
        )

        # 1) Disable use_cam2 only -> cam2_jpg is stripped before GCF1 pack
        server.send_json(
            {
                "type": "modalities_state",
                "session_id": "s1",
                "modalities": {
                    "use_weight": True,
                    "use_cam1": True,
                    "use_cam2": False,
                    "use_barcode": True,
                    "use_visual": True,
                    "use_ocr": True,
                    "allow_show_and_put": True,
                    "allow_toss_in": True,
                    "enable_clump_guard": True,
                    "enable_tamper_guard": True,
                },
            }
        )
        mod_evs_1 = _drain_events_until(
            lambda evs: any(e.get("type") == "modalities" for e in evs)
        )
        m1 = next(e for e in mod_evs_1 if e.get("type") == "modalities")
        assert m1["summary"] == "OFF: cam2"
        assert m1["message"] == "[Modes] OFF: cam2"

        assert bridge_runner.can_accept_frame() is True
        assert bridge_runner.push_frame(1.0, b"\xff\xd8cam1\xff\xd9", b"\xff\xd8cam2\xff\xd9") is True
        assert _wait_until(lambda: len(server.received_binary) >= 1)
        _, out_cam1, out_cam2 = unpack_video_frame(server.received_binary[-1])
        assert out_cam1 == b"\xff\xd8cam1\xff\xd9"
        assert out_cam2 is None

        # 2) Disable use_cam1 + use_weight while keeping use_barcode=True
        server.send_json(
            {
                "type": "modalities_state",
                "session_id": "s1",
                "modalities": {
                    "use_weight": False,
                    "use_cam1": False,
                    "use_cam2": False,
                    "use_barcode": True,
                    "use_visual": True,
                    "use_ocr": True,
                    "allow_show_and_put": True,
                    "allow_toss_in": True,
                    "enable_clump_guard": True,
                    "enable_tamper_guard": True,
                },
            }
        )
        mod_evs_2 = _drain_events_until(
            lambda evs: any(
                e.get("type") == "modalities" and "cam1" in str(e.get("summary")) for e in evs
            )
        )
        m2 = next(e for e in mod_evs_2 if e.get("type") == "modalities")
        assert "weight" in m2["summary"] and "cam1" in m2["summary"]

        # Toggle flip while active uses current modalities (use_cam1 is False -> flips to True)
        assert json.loads(bridge_runner.parse_command("toggle cam1")) == {
            "action": "cmd",
            "payload": {"type": "set_modalities", "updates": {"use_cam1": True}},
        }

        sent_bin_before = len(server.received_binary)
        assert bridge_runner.can_accept_frame() is False
        assert bridge_runner.push_frame(2.0, b"\xff\xd8cam1\xff\xd9") is False
        time.sleep(0.1)
        assert len(server.received_binary) == sent_bin_before

        # Weight sample is suppressed while ESP barcode is still allowed
        esp_res = json.loads(
            bridge_runner.ingest_esp_signal(
                '{"grams": 355.0, "barcode": "5449000000996"}',
                ts=12.0,
            )
        )
        assert esp_res["ok"] is True
        assert esp_res["queued_weight"] is False
        assert esp_res["queued_barcode"] is True

        assert _wait_until(
            lambda: any(
                json.loads(r).get("type") == "barcode" and json.loads(r).get("code") == "5449000000996"
                for r in server.received_text
            )
        )
        time.sleep(0.15)
        assert not any(json.loads(r).get("type") == "weight_batch" for r in server.received_text)

        # 3) Re-enable all via toggle all on -> sends preset="all_on"
        assert json.loads(bridge_runner.send_command("toggle all on"))["ok"] is True
        assert _wait_until(
            lambda: any(
                json.loads(r).get("type") == "set_modalities"
                and json.loads(r).get("preset") == "all_on"
                for r in server.received_text
            )
        )
    finally:
        bridge_runner.stop_relay()
        server.stop()


def test_send_enroll_command_packaging_type_compat_and_validation() -> None:
    for omitted_val in (None, "", "   ", "general", " GENERAL "):
        res = json.loads(
            bridge_runner.send_enroll_command(
                "Sparkling Water",
                249,
                sku_id="SKU_SPARKLING",
                barcode="012345678905",
                weight_grams=0.0,
                frame_count=4,
                packaging_type=omitted_val,
            )
        )
        assert res["ok"] is False
        assert "packaging_type" not in res["payload"]
        assert res["payload"] == {
            "type": "enroll_item",
            "name": "Sparkling Water",
            "price_cents": 249,
            "sku_id": "SKU_SPARKLING",
            "barcode": "012345678905",
            "weight_grams": 0.0,
            "frame_count": 4,
        }

    for pkg_in, pkg_expected in (
        ("auto", "auto"),
        ("  Auto ", "auto"),
        ("rigid_box", "rigid_box"),
        ("flexible_pouch", "flexible_pouch"),
    ):
        res = json.loads(
            bridge_runner.send_enroll_command(
                "Test Item",
                199,
                sku_id="SKU_TEST",
                barcode="",
                weight_grams=150.0,
                frame_count=4,
                packaging_type=pkg_in,
            )
        )
        assert res["ok"] is False
        assert res["payload"]["packaging_type"] == pkg_expected
        assert len(res["payload"]) == 8

    assert json.loads(
        bridge_runner.send_enroll_command("Test Item", 199, packaging_type="mystery_box")
    )["ok"] is False
    assert json.loads(
        bridge_runner.send_enroll_command("Test Item", 199, packaging_type=123)  # type: ignore[arg-type]
    )["ok"] is False


def test_enroll_packaging_type_and_policy_strict_rigid_end_to_end(tmp_path: Path) -> None:
    bundle_dir = _extract_mobile_zip(tmp_path / "bundle_pkg_policy")
    server = _LocalWsServer()
    port = server.start()

    try:
        started = bridge_runner.start_relay(
            f"ws://127.0.0.1:{port}/ws/cart?token=tok",
            str(bundle_dir),
        )
        assert started is True

        _drain_events_until(
            lambda evs: any(
                e.get("type") == "ws_status" and e.get("state") == "connected" for e in evs
            )
        )

        # 1) Explicit packaging_type="auto" sent over WS, resolved packaging_type surfaced in enroll_ack
        enroll_resp = json.loads(
            bridge_runner.send_enroll_command(
                "Cereal Box",
                399,
                sku_id="SKU_CEREAL",
                barcode="",
                weight_grams=0.0,
                frame_count=4,
                packaging_type="auto",
            )
        )
        assert enroll_resp["ok"] is True
        assert enroll_resp["payload"]["packaging_type"] == "auto"
        assert _wait_until(
            lambda: any(
                json.loads(r).get("type") == "enroll_item"
                and json.loads(r).get("packaging_type") == "auto"
                for r in server.received_text
            )
        )

        server.send_json(
            {
                "type": "enroll_ack",
                "ok": True,
                "sku_id": "SKU_CEREAL",
                "name": "Cereal Box",
                "price_cents": 399,
                "weight_grams": 420.0,
                "weight_source": "load_cell",
                "barcode": "5449000000996",
                "packaging_type": "rigid_box",
                "prototypes_indexed": 4,
            }
        )
        ack_events = _drain_events_until(
            lambda evs: any(e.get("type") == "enroll_ack" for e in evs)
        )
        ack = next(e for e in ack_events if e.get("type") == "enroll_ack")
        assert ack["ok"] is True
        assert ack["packaging_type"] == "rigid_box"
        assert "pkg=rigid_box" in ack["message"]

        # 2) Server modalities_state with sibling policy={"strict_rigid_barcode": True}
        server.send_json(
            {
                "type": "modalities_state",
                "session_id": "s1",
                "modalities": {
                    "use_weight": True,
                    "use_cam1": True,
                    "use_cam2": True,
                    "use_barcode": True,
                    "use_visual": True,
                    "use_ocr": True,
                    "allow_show_and_put": True,
                    "allow_toss_in": True,
                    "enable_clump_guard": True,
                    "enable_tamper_guard": True,
                },
                "policy": {"strict_rigid_barcode": True},
            }
        )
        mod_events = _drain_events_until(
            lambda evs: any(e.get("type") == "modalities" for e in evs)
        )
        m_ev = next(e for e in mod_events if e.get("type") == "modalities")
        assert len(m_ev["modalities"]) == 10
        assert m_ev["summary"] == "ALL ON"
        assert m_ev["policy"] == {"strict_rigid_barcode": True}
        assert "strict_rigid=ON" in m_ev["message"]

        # Dedicated strict_rigid command flips active policy state without touching 10-flag maps
        assert json.loads(bridge_runner.parse_command("strict_rigid")) == {
            "action": "cmd",
            "payload": {"type": "set_modalities", "strict_rigid_barcode": False},
        }
        assert json.loads(bridge_runner.parse_command("strict_rigid on")) == {
            "action": "cmd",
            "payload": {"type": "set_modalities", "strict_rigid_barcode": True},
        }
    finally:
        bridge_runner.stop_relay()
        server.stop()

