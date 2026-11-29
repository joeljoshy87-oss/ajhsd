"""Chaquopy-compatible Python relay bridge for GoCart Android Companion App.

Runs cleanly both inside embedded CPython on Android (Chaquopy 17.2.0 +
``websockets==12.0``) and in standalone desktop Python unit tests.

This module dynamically loads ``cloud.protocol`` and ``cloud.cart_client``
from the user-supplied ``mobile_part.zip`` bundle directory, shimming ``cv2``
only if OpenCV is unavailable so ``cloud.cart_client`` can be imported safely
without native OpenCV wheels on Android.
"""

from __future__ import annotations

import asyncio
import collections
import importlib
import json
import math
import os
import re
import sys
import threading
import time
import types
from typing import Any, Callable, Deque, Dict, Optional, Tuple
import urllib.parse

import websockets  # type: ignore

_MAX_CLIENT_FPS = 12.0
_DEFAULT_ACK_TIMEOUT_S = 2.0
_DEFAULT_MAX_BACKOFF_S = 15.0
_MAX_EVENT_QUEUE_SIZE = 512
_SCHEME_RE = re.compile(r"^([A-Za-z][A-Za-z0-9+.-]*)://")

_STATE_LOCK = threading.Lock()
_BUNDLE_STATE: Dict[str, Any] = {
    "loaded": False,
    "bundle_dir": None,
    "max_bytes": None,
    "has_cart_client": False,
    "pack_video_frame": None,
}
_CONTROLLER: Optional["_RelayController"] = None

_EVENT_COND = threading.Condition()
_EVENT_QUEUE: Deque[Dict[str, Any]] = collections.deque(maxlen=_MAX_EVENT_QUEUE_SIZE)


def _enqueue_event(event: Dict[str, Any]) -> None:
    """Append a structured event dict and wake any ``next_event_batch`` waiter."""
    with _EVENT_COND:
        _EVENT_QUEUE.append(event)
        _EVENT_COND.notify_all()


def _clear_events() -> None:
    with _EVENT_COND:
        _EVENT_QUEUE.clear()


def _inject_cv2_stub_if_missing() -> None:
    """Install a minimal dummy ``cv2`` module ONLY if OpenCV cannot be imported."""
    if sys.modules.get("cv2") is not None:
        return
    try:
        importlib.import_module("cv2")
        return
    except ImportError:
        pass

    stub = types.ModuleType("cv2")
    stub.__version__ = "0.0.0-chaquopy-stub"
    stub.IMWRITE_JPEG_QUALITY = 1
    stub.INTER_AREA = 3
    stub.CAP_PROP_BUFFERSIZE = 38
    sys.modules["cv2"] = stub


def load_bundle(bundle_dir: str) -> str:
    """Load and verify ``cloud.protocol`` + ``cloud.cart_client`` from ``bundle_dir``.

    Returns a JSON string: ``{"ok": true, "max_bytes": ..., "has_cart_client": ..., "bundle_dir": ...}``.
    """
    if not bundle_dir or not isinstance(bundle_dir, (str, os.PathLike)):
        raise ValueError(f"bundle_dir must be a non-empty path, got {bundle_dir!r}")

    bundle_path = os.path.abspath(os.fspath(bundle_dir))
    if not os.path.isdir(bundle_path):
        raise FileNotFoundError(f"Bundle directory does not exist: {bundle_path}")

    with _STATE_LOCK:
        # Purge any previously loaded cloud modules so re-uploads reload cleanly.
        for mod_name in list(sys.modules.keys()):
            if mod_name == "cloud" or mod_name.startswith("cloud."):
                sys.modules.pop(mod_name, None)

        importlib.invalidate_caches()
        sys.path[:] = [bundle_path] + [p for p in sys.path if p != bundle_path]

        _inject_cv2_stub_if_missing()

        protocol_mod = importlib.import_module("cloud.protocol")

        has_cart_client = False
        try:
            importlib.import_module("cloud.cart_client")
            has_cart_client = True
        except ImportError:
            has_cart_client = False

        magic = getattr(protocol_mod, "FRAME_MAGIC", None)
        header_size = getattr(protocol_mod, "HEADER_SIZE", None)
        max_bytes = getattr(protocol_mod, "DEFAULT_MAX_FRAME_BYTES", None)
        pack_fn = getattr(protocol_mod, "pack_video_frame", None)

        if magic != b"GCF1":
            raise RuntimeError(f"Unexpected FRAME_MAGIC {magic!r}; expected b'GCF1'")
        if header_size != 21:
            raise RuntimeError(f"Unexpected HEADER_SIZE {header_size!r}; expected 21")
        if (
            isinstance(max_bytes, bool)
            or not isinstance(max_bytes, int)
            or max_bytes <= 0
        ):
            raise RuntimeError(f"Invalid DEFAULT_MAX_FRAME_BYTES: {max_bytes!r}")
        if not callable(pack_fn):
            raise RuntimeError("cloud.protocol.pack_video_frame is not callable")

        _BUNDLE_STATE["loaded"] = True
        _BUNDLE_STATE["bundle_dir"] = bundle_path
        _BUNDLE_STATE["max_bytes"] = int(max_bytes)
        _BUNDLE_STATE["has_cart_client"] = has_cart_client
        _BUNDLE_STATE["pack_video_frame"] = pack_fn

        return json.dumps(
            {
                "ok": True,
                "max_bytes": int(max_bytes),
                "has_cart_client": has_cart_client,
                "bundle_dir": bundle_path,
            }
        )


def normalize_colab_ws_url(raw_url: str) -> str:
    """Normalize a Colab HTTPS/HTTP/WS/bare URL to ``ws(s)://<host>/ws/cart?...``."""
    if not isinstance(raw_url, str):
        raise ValueError("Colab URL must be a string")
    text = raw_url.strip()
    if not text:
        raise ValueError("Colab URL must not be empty")

    match = _SCHEME_RE.match(text)
    if match is None:
        target_scheme = "wss"
        parse_input = f"https://{text}"
    else:
        raw_scheme = match.group(1).lower()
        if raw_scheme in ("https", "wss"):
            target_scheme = "wss"
        elif raw_scheme in ("http", "ws"):
            target_scheme = "ws"
        else:
            raise ValueError(f"Unsupported URL scheme: {raw_scheme!r}")
        parse_input = f"{raw_scheme}{text[len(match.group(1)):]}"

    parts = urllib.parse.urlsplit(parse_input)
    if not parts.netloc or not parts.hostname or any(ch.isspace() for ch in parts.netloc):
        raise ValueError(f"URL is missing valid host: {raw_url!r}")

    stripped_path = parts.path.rstrip("/")
    if not stripped_path:
        norm_path = "/ws/cart"
    elif stripped_path.endswith("/ws/cart"):
        norm_path = stripped_path
    else:
        norm_path = f"{stripped_path}/ws/cart"

    if parts.query:
        query_pairs = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
        norm_query = urllib.parse.urlencode(
            query_pairs, safe="", quote_via=urllib.parse.quote
        )
    else:
        norm_query = ""

    return urllib.parse.urlunsplit(
        (target_scheme, parts.netloc, norm_path, norm_query, "")
    )


def _parse_command_dict(line: str) -> Optional[Dict[str, Any]]:
    """Parse a 1-line command into a structured action dict, or ``None`` if blank."""
    if not isinstance(line, str):
        return None
    text = line.strip()
    if not text:
        return None

    lower = text.lower()
    if lower in {"q", "quit", "exit"}:
        return {"action": "quit"}
    if lower in {"r", "reset"}:
        return {"action": "cmd", "payload": {"type": "reset_session"}}
    if lower in {"f", "flush"}:
        return {"action": "cmd", "payload": {"type": "flush_evidence"}}

    if lower.startswith("b ") or lower.startswith("b\t"):
        code = text[2:].strip()
        if code:
            return {
                "action": "cmd",
                "payload": {"type": "barcode", "code": code, "ts": time.monotonic()},
            }
        return {"action": "error", "message": "Missing barcode value after 'b'."}

    if lower.startswith("barcode ") or lower.startswith("barcode\t"):
        code = text[8:].strip()
        if code:
            return {
                "action": "cmd",
                "payload": {"type": "barcode", "code": code, "ts": time.monotonic()},
            }
        return {"action": "error", "message": "Missing barcode value after 'barcode'."}

    if text.isascii() and text.isdigit() and len(text) >= 4:
        return {
            "action": "cmd",
            "payload": {"type": "barcode", "code": text, "ts": time.monotonic()},
        }

    return {
        "action": "error",
        "message": f"Unknown command: {text!r}. Use 'b <code>', 4+ digit barcode, 'r', 'f', or 'q'.",
    }


def parse_command(line: str) -> str:
    """Parse a 1-line command string and return a JSON string, or ``\"\"`` on blank input."""
    parsed = _parse_command_dict(line)
    if parsed is None:
        return ""
    return json.dumps(parsed, ensure_ascii=False)


def _coerce_bytes(buf: Any) -> Optional[bytes]:
    """Convert Java ``byte[]`` / Chaquopy buffer / bytes-like to ``bytes`` in C."""
    if buf is None:
        return None
    if isinstance(buf, bytes):
        return buf
    return bytes(buf)


def _redact_ws_url(ws_url: str) -> str:
    """Redact ``token`` query values before emitting URL strings in logs/events."""
    try:
        parts = urllib.parse.urlsplit(ws_url)
        if not parts.query:
            return ws_url
        redacted_pairs = [
            (k, "***" if k.lower() == "token" else v)
            for k, v in urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
        ]
        return urllib.parse.urlunsplit(
            (
                parts.scheme,
                parts.netloc,
                parts.path,
                urllib.parse.urlencode(
                    redacted_pairs, safe="", quote_via=urllib.parse.quote
                ),
                "",
            )
        )
    except Exception:
        return ws_url


class _RelayController:
    """Background asyncio WebSocket relay with 1-slot mailbox and ack-pacing."""

    def __init__(
        self,
        ws_url: str,
        pack_fn: Callable[..., bytes],
        max_bytes: int,
        *,
        fps: float = _MAX_CLIENT_FPS,
        ack_timeout_s: float = _DEFAULT_ACK_TIMEOUT_S,
        max_backoff_s: float = _DEFAULT_MAX_BACKOFF_S,
    ) -> None:
        self.ws_url = ws_url
        self.safe_url = _redact_ws_url(ws_url)
        self._pack_fn = pack_fn
        self._max_bytes = int(max_bytes)
        self._fps = min(_MAX_CLIENT_FPS, max(0.5, float(fps)))
        self._min_frame_interval = 1.0 / self._fps
        self._ack_timeout_s = max(0.05, float(ack_timeout_s))
        self._max_backoff_s = max(0.1, float(max_backoff_s))

        self._stop_event = threading.Event()
        self._ready_event = threading.Event()
        self._mailbox_lock = threading.Lock()
        self._latest_frame: Optional[Tuple[float, bytes]] = None
        self._dropped_frames: int = 0
        self._ws_connected: bool = False
        self._ack_ready: bool = True
        self._last_send_ts: float = 0.0
        self._stop_reason: str = "stopped"

        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._async_stop_event: Optional[asyncio.Event] = None
        self._mailbox_event: Optional[asyncio.Event] = None
        self._cmd_queue: Optional[asyncio.Queue] = None
        self._thread: Optional[threading.Thread] = None
        self._ack_timestamps: Deque[float] = collections.deque(maxlen=24)

    def start(self) -> None:
        self._thread = threading.Thread(
            target=self._run_thread,
            name="gocart-ws-relay",
            daemon=True,
        )
        self._thread.start()
        self._ready_event.wait(timeout=5.0)

    def stop(self, reason: str = "stopped", timeout_s: float = 5.0) -> None:
        self._stop_reason = reason
        self._stop_event.set()
        with self._mailbox_lock:
            self._ws_connected = False
        loop = self._loop
        async_stop = self._async_stop_event
        if loop is not None and async_stop is not None and not loop.is_closed():
            try:
                loop.call_soon_threadsafe(async_stop.set)
            except RuntimeError:
                pass
        thread = self._thread
        if thread is not None and thread.is_alive() and threading.current_thread() is not thread:
            thread.join(timeout=timeout_s)

    def can_accept_frame(self) -> bool:
        if self._stop_event.is_set():
            return False
        with self._mailbox_lock:
            if not self._ws_connected:
                return False
            if self._latest_frame is not None:
                return False
            if not self._ack_ready:
                if (time.monotonic() - self._last_send_ts) < self._ack_timeout_s:
                    return False
            return True

    def push_frame(self, ts: Any, cam1_jpg: Any, cam2_jpg: Any = None) -> bool:
        if self._stop_event.is_set():
            return False

        try:
            cam1_bytes = _coerce_bytes(cam1_jpg)
        except Exception as exc:
            _enqueue_event(
                {
                    "type": "log",
                    "level": "error",
                    "message": f"[Error] cam1 coerce failed: {exc}",
                }
            )
            return False

        if not cam1_bytes:
            return False

        cam2_bytes: Optional[bytes] = None
        if cam2_jpg is not None:
            try:
                coerced_cam2 = _coerce_bytes(cam2_jpg)
                if coerced_cam2:
                    cam2_bytes = coerced_cam2
            except Exception:
                cam2_bytes = None

        if ts is None:
            ts_val = time.monotonic()
        else:
            try:
                ts_val = float(ts)
            except (TypeError, ValueError):
                ts_val = time.monotonic()
            if not math.isfinite(ts_val) or ts_val < 0.0:
                ts_val = time.monotonic()

        try:
            packet = self._pack_fn(ts_val, cam1_bytes, cam2_bytes, max_bytes=self._max_bytes)
        except ValueError:
            if cam2_bytes is not None:
                try:
                    packet = self._pack_fn(ts_val, cam1_bytes, None, max_bytes=self._max_bytes)
                except Exception as exc:
                    _enqueue_event(
                        {
                            "type": "log",
                            "level": "error",
                            "message": f"[Error] Frame pack failed: {exc}",
                        }
                    )
                    return False
            else:
                return False
        except Exception as exc:
            _enqueue_event(
                {
                    "type": "log",
                    "level": "error",
                    "message": f"[Error] Frame pack failed: {exc}",
                }
            )
            return False

        with self._mailbox_lock:
            if self._latest_frame is not None:
                self._dropped_frames += 1
            self._latest_frame = (ts_val, packet)
            loop = self._loop
            ev = self._mailbox_event

        if loop is not None and ev is not None and not loop.is_closed():
            try:
                loop.call_soon_threadsafe(ev.set)
            except RuntimeError:
                pass
        return True

    def request_quit(self) -> bool:
        if self._stop_event.is_set():
            return False
        self._stop_reason = "command_quit"
        self._stop_event.set()
        with self._mailbox_lock:
            self._ws_connected = False
        loop = self._loop
        async_stop = self._async_stop_event
        if loop is not None and async_stop is not None and not loop.is_closed():
            try:
                loop.call_soon_threadsafe(async_stop.set)
            except RuntimeError:
                pass
        return True

    def enqueue_payload(self, payload: Dict[str, Any]) -> bool:
        if self._stop_event.is_set():
            return False
        loop = self._loop
        cmd_queue = self._cmd_queue
        if loop is None or cmd_queue is None or loop.is_closed():
            return False
        try:
            loop.call_soon_threadsafe(cmd_queue.put_nowait, payload)
            return True
        except RuntimeError:
            return False

    def _take_frame(self) -> Optional[Tuple[float, bytes]]:
        with self._mailbox_lock:
            item = self._latest_frame
            self._latest_frame = None
            return item

    def _compute_fps(self, now: float) -> float:
        self._ack_timestamps.append(now)
        if len(self._ack_timestamps) < 2:
            return 0.0
        span = self._ack_timestamps[-1] - self._ack_timestamps[0]
        if span <= 0.0:
            return 0.0
        return (len(self._ack_timestamps) - 1) / span

    def _handle_server_message(self, msg: Dict[str, Any], ack_event: asyncio.Event) -> None:
        mtype = msg.get("type")
        if mtype == "ack":
            with self._mailbox_lock:
                self._ack_ready = True
                local_dropped = self._dropped_frames
            ack_event.set()
            if msg.get("decode_error"):
                _enqueue_event(
                    {
                        "type": "log",
                        "level": "error",
                        "ts": msg.get("ts"),
                        "message": f"[Server] Ack decode_error (ts={msg.get('ts')})",
                    }
                )
                return

            now = time.monotonic()
            fps = self._compute_fps(now)
            infer_ms = msg.get("infer_ms", 0.0)
            dropped = msg.get("dropped_frames", local_dropped)
            _enqueue_event(
                {
                    "type": "stream",
                    "infer_ms": infer_ms,
                    "fps": round(fps, 1),
                    "dropped_frames": dropped,
                    "ts": msg.get("ts"),
                    "message": f"[Stream] infer={infer_ms} ms | fps={fps:.1f} | dropped={dropped}",
                }
            )
            return

        if mtype == "weight_ack":
            return

        if mtype == "decision":
            dec = msg.get("decision") or {}
            status = dec.get("status", "UNKNOWN")
            text = dec.get("customer_message", "")
            items = int(dec.get("cart_total_items", 0) or 0)
            cents = int(dec.get("cart_total_price_cents", 0) or 0)
            att = bool(dec.get("requires_attendant", False))
            ev_urls = dec.get("evidence_urls")
            prefix = "[ALERT]" if att else "[Decision]"
            _enqueue_event(
                {
                    "type": "decision",
                    "session_id": msg.get("session_id"),
                    "status": status,
                    "customer_message": text,
                    "cart_total_items": items,
                    "cart_total_price_cents": cents,
                    "requires_attendant": att,
                    "evidence_urls": ev_urls if isinstance(ev_urls, dict) else None,
                    "decision": dec,
                    "message": f"{prefix} {status} | {text} | Cart: {items} items (${cents / 100.0:.2f})",
                }
            )
            return

        if mtype == "bom_state":
            items = int(msg.get("total_items", 0) or 0)
            cents = int(msg.get("total_price_cents", 0) or 0)
            _enqueue_event(
                {
                    "type": "bom",
                    "session_id": msg.get("session_id"),
                    "total_items": items,
                    "total_price_cents": cents,
                    "items": msg.get("items", []),
                    "message": f"[Cart] {items} items | Total: ${cents / 100.0:.2f}",
                }
            )
            return

        if mtype == "barcode_ack":
            code = msg.get("code")
            accepted = bool(msg.get("accepted", True))
            _enqueue_event(
                {
                    "type": "barcode",
                    "code": code,
                    "accepted": accepted,
                    "message": f"[Barcode] code={code} ok={accepted}",
                }
            )
            return

        if mtype == "evidence_flushed":
            session_id = msg.get("session_id")
            _enqueue_event(
                {
                    "type": "log",
                    "level": "info",
                    "session_id": session_id,
                    "message": f"[Evidence] Flushed session={session_id}",
                }
            )
            return

        if mtype == "error":
            detail = msg.get("detail") or msg.get("message") or str(msg)
            _enqueue_event(
                {
                    "type": "log",
                    "level": "error",
                    "detail": detail,
                    "message": f"[ServerError] {detail}",
                }
            )
            return

        _enqueue_event(
            {
                "type": "log",
                "level": "info",
                "raw": msg,
                "message": f"[Server] {msg}",
            }
        )

    def _run_thread(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self._loop = loop
        try:
            loop.run_until_complete(self._async_main())
        except Exception as exc:
            _enqueue_event(
                {
                    "type": "log",
                    "level": "error",
                    "detail": str(exc),
                    "message": f"[RelayError] {exc}",
                }
            )
        finally:
            try:
                pending = asyncio.all_tasks(loop)
                for task in pending:
                    task.cancel()
                if pending:
                    loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
                loop.run_until_complete(loop.shutdown_asyncgens())
            except Exception:
                pass
            loop.close()

    async def _async_main(self) -> None:
        async_stop_event = asyncio.Event()
        mailbox_event = asyncio.Event()
        cmd_queue: asyncio.Queue = asyncio.Queue()

        self._async_stop_event = async_stop_event
        self._mailbox_event = mailbox_event
        self._cmd_queue = cmd_queue
        if self._stop_event.is_set():
            async_stop_event.set()
        if self._latest_frame is not None:
            mailbox_event.set()
        self._ready_event.set()

        backoff_s = 1.0
        try:
            while not self._stop_event.is_set():
                try:
                    _enqueue_event(
                        {
                            "type": "ws_status",
                            "state": "connecting",
                            "url": self.safe_url,
                            "message": f"[WS] Connecting to {self.safe_url} ...",
                        }
                    )
                    async with websockets.connect(
                        self.ws_url,
                        max_size=self._max_bytes + 1024,
                        ping_interval=20.0,
                        ping_timeout=20.0,
                    ) as ws:
                        backoff_s = 1.0
                        ack_event = asyncio.Event()
                        ack_event.set()
                        ws_send_lock = asyncio.Lock()

                        with self._mailbox_lock:
                            self._ws_connected = True
                            self._ack_ready = True
                            if self._latest_frame is not None:
                                mailbox_event.set()

                        _enqueue_event(
                            {
                                "type": "ws_status",
                                "state": "connected",
                                "url": self.safe_url,
                                "message": "[WS] Connected.",
                            }
                        )

                        async def _recv_loop() -> None:
                            async for raw in ws:
                                if self._stop_event.is_set():
                                    break
                                if isinstance(raw, (bytes, bytearray)):
                                    continue
                                try:
                                    msg = json.loads(raw)
                                except Exception:
                                    continue
                                if isinstance(msg, dict):
                                    self._handle_server_message(msg, ack_event)

                        async def _video_send_loop() -> None:
                            last_send_ts = 0.0
                            while not self._stop_event.is_set():
                                try:
                                    await asyncio.wait_for(mailbox_event.wait(), timeout=0.25)
                                except asyncio.TimeoutError:
                                    continue
                                mailbox_event.clear()

                                if self._stop_event.is_set():
                                    break

                                try:
                                    await asyncio.wait_for(
                                        ack_event.wait(), timeout=self._ack_timeout_s
                                    )
                                except asyncio.TimeoutError:
                                    with self._mailbox_lock:
                                        self._ack_ready = True
                                    ack_event.set()

                                if self._stop_event.is_set():
                                    break

                                now = time.monotonic()
                                wait_s = self._min_frame_interval - (now - last_send_ts)
                                if wait_s > 0.0:
                                    await asyncio.sleep(wait_s)

                                item = self._take_frame()
                                if item is None:
                                    continue

                                _ts, packet = item
                                ack_event.clear()
                                send_ts = time.monotonic()
                                with self._mailbox_lock:
                                    self._ack_ready = False
                                    self._last_send_ts = send_ts
                                last_send_ts = send_ts
                                async with ws_send_lock:
                                    await ws.send(packet)

                        async def _cmd_send_loop() -> None:
                            while not self._stop_event.is_set():
                                get_task = asyncio.create_task(cmd_queue.get())
                                stop_task = asyncio.create_task(async_stop_event.wait())
                                done, pending = await asyncio.wait(
                                    {get_task, stop_task},
                                    return_when=asyncio.FIRST_COMPLETED,
                                )
                                for p in pending:
                                    p.cancel()
                                await asyncio.gather(*pending, return_exceptions=True)
                                if self._stop_event.is_set() or stop_task in done:
                                    break
                                cmd = get_task.result()
                                async with ws_send_lock:
                                    await ws.send(json.dumps(cmd))

                        tasks = [
                            asyncio.create_task(_recv_loop()),
                            asyncio.create_task(_video_send_loop()),
                            asyncio.create_task(_cmd_send_loop()),
                        ]
                        stop_waiter = asyncio.create_task(async_stop_event.wait())
                        try:
                            done, pending = await asyncio.wait(
                                [*tasks, stop_waiter],
                                return_when=asyncio.FIRST_COMPLETED,
                            )
                            for p in pending:
                                p.cancel()
                            await asyncio.gather(*pending, return_exceptions=True)
                            for t in done:
                                if t is not stop_waiter:
                                    exc = t.exception()
                                    if exc is not None:
                                        raise exc
                        finally:
                            with self._mailbox_lock:
                                self._ws_connected = False
                                self._ack_ready = True
                except asyncio.CancelledError:
                    break
                except Exception as exc:
                    with self._mailbox_lock:
                        self._ws_connected = False
                        self._ack_ready = True
                    if self._stop_event.is_set():
                        break
                    _enqueue_event(
                        {
                            "type": "ws_status",
                            "state": "disconnected",
                            "backoff_s": backoff_s,
                            "error": str(exc),
                            "message": f"[WS] Disconnected ({exc}); reconnecting in {backoff_s:.1f}s...",
                        }
                    )
                    try:
                        await asyncio.wait_for(async_stop_event.wait(), timeout=backoff_s)
                    except asyncio.TimeoutError:
                        pass
                    backoff_s = min(self._max_backoff_s, backoff_s * 2.0)
        finally:
            self._stop_event.set()
            with self._mailbox_lock:
                self._ws_connected = False
            _enqueue_event(
                {
                    "type": "stopped",
                    "reason": self._stop_reason,
                    "message": f"[Relay] Stopped ({self._stop_reason}).",
                }
            )


def start_relay(
    ws_url: str,
    bundle_dir: str,
    *,
    fps: float = _MAX_CLIENT_FPS,
    ack_timeout_s: float = _DEFAULT_ACK_TIMEOUT_S,
    max_backoff_s: float = _DEFAULT_MAX_BACKOFF_S,
) -> bool:
    """Load bundle from ``bundle_dir`` and start the background WebSocket relay."""
    stop_relay()

    if bundle_dir:
        load_bundle(bundle_dir)

    with _STATE_LOCK:
        if not _BUNDLE_STATE["loaded"] or not callable(_BUNDLE_STATE["pack_video_frame"]):
            raise RuntimeError("Bundle not loaded; call load_bundle(bundle_dir) first.")
        pack_fn = _BUNDLE_STATE["pack_video_frame"]
        max_bytes = int(_BUNDLE_STATE["max_bytes"])

    normalized_url = normalize_colab_ws_url(ws_url)
    _clear_events()

    controller = _RelayController(
        normalized_url,
        pack_fn,
        max_bytes,
        fps=fps,
        ack_timeout_s=ack_timeout_s,
        max_backoff_s=max_backoff_s,
    )
    with _STATE_LOCK:
        global _CONTROLLER
        _CONTROLLER = controller
    controller.start()
    return True


def stop_relay() -> None:
    """Stop the active background WebSocket relay, if any."""
    with _STATE_LOCK:
        global _CONTROLLER
        controller = _CONTROLLER
        _CONTROLLER = None
    if controller is not None:
        controller.stop(reason="stopped")


def can_accept_frame() -> bool:
    """Return True when the relay is connected, mailbox is empty, and ack gate is open."""
    controller = _CONTROLLER
    if controller is None:
        return False
    return controller.can_accept_frame()


def push_frame(ts: float, cam1_jpg: Any, cam2_jpg: Any = None) -> bool:
    """Pack GCF1 frame(s) via loaded ``cloud.protocol.pack_video_frame`` into 1-slot mailbox."""
    controller = _CONTROLLER
    if controller is None:
        return False
    return controller.push_frame(ts, cam1_jpg, cam2_jpg)


def send_command(line: str) -> str:
    """Parse a 1-line command, dispatch to the relay if running, and return JSON status."""
    parsed = _parse_command_dict(line)
    if parsed is None:
        return json.dumps({"ok": False, "action": "noop", "message": "Empty command."})

    action = parsed["action"]
    if action == "error":
        return json.dumps({"ok": False, "action": "error", "message": parsed["message"]})

    controller = _CONTROLLER
    if action == "quit":
        if controller is None:
            return json.dumps({"ok": False, "action": "quit", "message": "Relay is not running."})
        accepted = controller.request_quit()
        return json.dumps({"ok": accepted, "action": "quit"})

    payload = parsed["payload"]
    if controller is None:
        return json.dumps(
            {
                "ok": False,
                "action": "cmd",
                "payload": payload,
                "message": "Relay is not running.",
            }
        )

    accepted = controller.enqueue_payload(payload)
    result: Dict[str, Any] = {"ok": accepted, "action": "cmd", "payload": payload}
    if not accepted:
        result["message"] = "Relay is stopping."
    return json.dumps(result)


def next_event_batch(wait_s: float = 0.15) -> str:
    """Wait up to ``wait_s`` for relay events and return a JSON array string."""
    timeout = max(0.0, float(wait_s))
    with _EVENT_COND:
        if not _EVENT_QUEUE and timeout > 0.0:
            _EVENT_COND.wait(timeout=timeout)
        batch = list(_EVENT_QUEUE)
        _EVENT_QUEUE.clear()
    return json.dumps(batch, ensure_ascii=False)


__all__ = [
    "can_accept_frame",
    "load_bundle",
    "next_event_batch",
    "normalize_colab_ws_url",
    "parse_command",
    "push_frame",
    "send_command",
    "start_relay",
    "stop_relay",
]
