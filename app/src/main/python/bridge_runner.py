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
_WEIGHT_FLUSH_INTERVAL_S = 0.10
_ESP_WEIGHT_DEQUE_MAXLEN = 4096
_MAX_EVENT_QUEUE_SIZE = 512
_SCHEME_RE = re.compile(r"^([A-Za-z][A-Za-z0-9+.-]*)://")
_ESP_TRUE_WORDS = frozenset({"1", "true", "yes", "on", "still", "stationary"})
_ESP_FALSE_WORDS = frozenset({"0", "false", "no", "off", "moving", "motion"})

_DEFAULT_MODALITIES: Dict[str, bool] = {
    "use_cam1": True,
    "use_cam2": True,
    "use_weight": True,
    "use_barcode": True,
    "use_visual": True,
    "use_ocr": True,
    "allow_show_and_put": True,
    "allow_toss_in": True,
    "enable_clump_guard": True,
    "enable_tamper_guard": True,
}
_MODALITY_ALIASES: Dict[str, str] = {
    "use_cam1": "use_cam1",
    "cam1": "use_cam1",
    "cam": "use_cam1",
    "use_cam2": "use_cam2",
    "cam2": "use_cam2",
    "dual": "use_cam2",
    "use_weight": "use_weight",
    "weight": "use_weight",
    "use_barcode": "use_barcode",
    "barcode": "use_barcode",
    "bc": "use_barcode",
    "use_visual": "use_visual",
    "visual": "use_visual",
    "art": "use_visual",
    "use_ocr": "use_ocr",
    "ocr": "use_ocr",
    "allow_show_and_put": "allow_show_and_put",
    "show": "allow_show_and_put",
    "way1": "allow_show_and_put",
    "allow_toss_in": "allow_toss_in",
    "toss": "allow_toss_in",
    "way2": "allow_toss_in",
    "enable_clump_guard": "enable_clump_guard",
    "clump": "enable_clump_guard",
    "stack": "enable_clump_guard",
    "enable_tamper_guard": "enable_tamper_guard",
    "tamper": "enable_tamper_guard",
}
_MODALITY_SHORT_LABELS: Tuple[Tuple[str, str], ...] = (
    ("use_weight", "weight"),
    ("use_cam1", "cam1"),
    ("use_cam2", "cam2"),
    ("use_barcode", "barcode"),
    ("use_visual", "visual"),
    ("use_ocr", "ocr"),
    ("allow_show_and_put", "show"),
    ("allow_toss_in", "toss"),
    ("enable_clump_guard", "clump"),
    ("enable_tamper_guard", "tamper"),
)
_MODALITY_TRUE_TOKENS = frozenset({"1", "true", "on"})
_MODALITY_FALSE_TOKENS = frozenset({"0", "false", "off"})
_DEFAULT_POLICY: Dict[str, bool] = {"strict_rigid_barcode": False}
_VALID_PACKAGING_TYPES = frozenset({
    "general",
    "auto",
    "rigid_box",
    "flexible_pouch",
    "bottle",
    "can",
    "jar",
    "rigid_plastic",
    "metallic_foil",
    "barcodeless",
})

_STATE_LOCK = threading.Lock()
_MODALITIES: Dict[str, bool] = dict(_DEFAULT_MODALITIES)
_POLICY: Dict[str, bool] = dict(_DEFAULT_POLICY)
_BUNDLE_STATE: Dict[str, Any] = {
    "loaded": False,
    "bundle_dir": None,
    "max_bytes": None,
    "has_cart_client": False,
    "pack_video_frame": None,
    "parse_weight_serial_line": None,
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
        parse_weight_fn = getattr(protocol_mod, "parse_weight_serial_line", None)
        _BUNDLE_STATE["parse_weight_serial_line"] = (
            parse_weight_fn if callable(parse_weight_fn) else None
        )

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


def _coerce_optional_bool(val: Any) -> Optional[bool]:
    """Normalize booleans, 0/1 ints, and common ESP state tokens."""
    if val is None:
        return None
    if isinstance(val, bool):
        return val
    if isinstance(val, (int, float)):
        if not math.isfinite(float(val)):
            return None
        return float(val) != 0.0
    if isinstance(val, str):
        tok = val.strip().lower()
        if tok in _ESP_TRUE_WORDS:
            return True
        if tok in _ESP_FALSE_WORDS:
            return False
    return None


def _coerce_finite_float(val: Any) -> Optional[float]:
    if val is None or isinstance(val, bool):
        return None
    try:
        num = float(val)
    except (TypeError, ValueError):
        return None
    return num if math.isfinite(num) else None


def _parse_weight_line_fallback(text: str) -> Optional[Tuple[str, Any]]:
    """Parse ``G:123.4``, ``RAW:4567``, or bare numbers when protocol parser is absent."""
    parse_fn = _BUNDLE_STATE.get("parse_weight_serial_line")
    if callable(parse_fn):
        parsed = parse_fn(text)
        if parsed is not None:
            return parsed

    upper = text.upper()
    if upper.startswith("RAW:"):
        num = _coerce_finite_float(text[4:].strip())
        return ("raw", int(round(num))) if num is not None else None
    if upper.startswith("HX711:"):
        num = _coerce_finite_float(text[6:].strip())
        return ("raw", int(round(num))) if num is not None else None
    if upper.startswith("G:"):
        num = _coerce_finite_float(text[2:].strip())
        return ("grams", num) if num is not None else None
    if upper.startswith("W:"):
        num = _coerce_finite_float(text[2:].strip())
        return ("grams", num) if num is not None else None
    if upper.startswith("WEIGHT:"):
        num = _coerce_finite_float(text[7:].strip())
        return ("grams", num) if num is not None else None

    try:
        if "." in text or "e" in text.lower():
            num = _coerce_finite_float(text)
            return ("grams", num) if num is not None else None
        return ("raw", int(text))
    except ValueError:
        return None


def _resolve_esp_timestamp(ts: Any = None) -> float:
    if ts is not None and not isinstance(ts, bool):
        try:
            val = float(ts)
            if math.isfinite(val) and val >= 0.0:
                return val
        except (TypeError, ValueError):
            pass
    return time.monotonic()


def _parse_esp_signal_dict(raw_line: str, ts: Any = None) -> Optional[Dict[str, Any]]:
    """Parse an ESP Wi-Fi/BT line or JSON packet into a normalized signal dict.

    Supports:
    - JSON objects: ``{"grams": 250.4, "imu_stationary": true, "hands_present": false, "barcode": "..."}``
    - Prefixed text: ``G:250.4``, ``W:250.4``, ``RAW:84210``, ``BARCODE:12345``, ``IMU:1``, ``HANDS:0``, ``TARE``
    - Comma/semicolon key-value telemetry: ``grams=250.4,imu=1,hands=0``
    - Bare numbers: ``250.4`` (grams) or ``84210`` (raw ADC)
    """
    if not isinstance(raw_line, str):
        return None
    text = raw_line.replace("\x00", "").strip()
    if not text:
        return None

    eff_ts = _resolve_esp_timestamp(ts)
    result: Dict[str, Any] = {
        "ok": True,
        "ts": eff_ts,
        "raw_line": text,
        "weight": None,
        "est_g": None,
        "hx711_ok": None,
        "barcode": None,
        "imu_stationary": None,
        "hands_present": None,
        "tare": False,
        "battery_mv": None,
        "battery_pct": None,
        "device_id": None,
    }

    if text.startswith("{") and text.endswith("}"):
        try:
            obj = json.loads(text)
        except Exception as exc:
            return {"ok": False, "error": f"Invalid ESP JSON: {exc}", "raw_line": text}
        if not isinstance(obj, dict):
            return {"ok": False, "error": "ESP JSON payload must be an object.", "raw_line": text}

        grams = None
        for key in ("grams", "weight_g", "weight"):
            if key in obj and obj[key] is not None:
                grams = _coerce_finite_float(obj[key])
                if grams is not None:
                    break
        raw_adc = None
        for key in ("raw", "hx711_raw", "adc"):
            if key in obj and obj[key] is not None:
                raw_adc = _coerce_finite_float(obj[key])
                if raw_adc is not None:
                    break
        est_g = None
        for key in ("est_g", "estimated_g", "display_g"):
            if key in obj and obj[key] is not None:
                est_g = _coerce_finite_float(obj[key])
                if est_g is not None:
                    break

        hx711_ok = _coerce_optional_bool(obj.get("hx711_ok"))
        if hx711_ok is not None:
            result["hx711_ok"] = hx711_ok

        # Raw ADC remains authoritative for server-side calibration even when est_g/display grams is present.
        if raw_adc is not None:
            raw_int = int(round(raw_adc))
            display_g = est_g if est_g is not None else grams
            weight_entry: Dict[str, Any] = {"ts": eff_ts, "raw": raw_int, "kind": "raw", "value": raw_int}
            if display_g is not None:
                weight_entry["est_g"] = display_g
                result["est_g"] = display_g
            result["weight"] = weight_entry
        elif grams is not None:
            result["weight"] = {"ts": eff_ts, "grams": grams, "kind": "grams", "value": grams}
            if est_g is not None:
                result["est_g"] = est_g
        elif est_g is not None:
            result["est_g"] = est_g

        for key in ("imu_stationary", "imu", "stationary"):
            if key in obj and obj[key] is not None:
                parsed_bool = _coerce_optional_bool(obj[key])
                if parsed_bool is not None:
                    result["imu_stationary"] = parsed_bool
                    break
        if result["imu_stationary"] is None and obj.get("motion") is not None:
            moving = _coerce_optional_bool(obj.get("motion"))
            if moving is not None:
                result["imu_stationary"] = not moving

        for key in ("hands_present", "hands", "ir_hand", "hand"):
            if key in obj and obj[key] is not None:
                parsed_bool = _coerce_optional_bool(obj[key])
                if parsed_bool is not None:
                    result["hands_present"] = parsed_bool
                    break

        for key in ("barcode", "code", "ean"):
            raw_bc = obj.get(key)
            if raw_bc is not None and str(raw_bc).strip():
                result["barcode"] = str(raw_bc).strip()
                break

        tare_flag = _coerce_optional_bool(obj.get("tare"))
        if tare_flag is True or str(obj.get("type", "")).strip().lower() == "tare":
            result["tare"] = True

        bat_mv = _coerce_finite_float(obj.get("battery_mv", obj.get("vbat_mv")))
        if bat_mv is not None:
            result["battery_mv"] = int(round(bat_mv))
        bat_pct = _coerce_finite_float(obj.get("battery_pct", obj.get("battery")))
        if bat_pct is not None:
            result["battery_pct"] = max(0.0, min(100.0, bat_pct))

        dev_id = obj.get("device_id") or obj.get("id")
        if dev_id is not None and str(dev_id).strip():
            result["device_id"] = str(dev_id).strip()

        has_signal = any(
            [
                result["weight"] is not None,
                result["est_g"] is not None,
                result["hx711_ok"] is not None,
                result["barcode"] is not None,
                result["imu_stationary"] is not None,
                result["hands_present"] is not None,
                result["tare"],
                result["battery_mv"] is not None,
                result["battery_pct"] is not None,
            ]
        )
        if not has_signal:
            return {"ok": False, "error": "ESP JSON contains no recognized telemetry fields.", "raw_line": text}
        return result

    # Tokenized CSV / semicolon / single prefixed token parsing
    tokens = [tok.strip() for tok in re.split(r"[,;]+", text) if tok.strip()]
    recognized = False
    for tok in tokens:
        upper = tok.upper()
        if upper in {"TARE", "TARE:1", "TARE=1", "TARE:TRUE", "TARE=TRUE"}:
            result["tare"] = True
            recognized = True
            continue

        if "=" in tok and ":" not in tok:
            k, v = tok.split("=", 1)
        elif ":" in tok:
            k, v = tok.split(":", 1)
        else:
            k, v = "", tok

        k_low = k.strip().lower()
        v_clean = v.strip()
        if k_low in {"g", "w", "weight", "weight_g", "grams"}:
            num = _coerce_finite_float(v_clean)
            if num is not None:
                if isinstance(result["weight"], dict) and "raw" in result["weight"]:
                    result["weight"]["est_g"] = num
                    result["est_g"] = num
                else:
                    result["weight"] = {"ts": eff_ts, "grams": num, "kind": "grams", "value": num}
                recognized = True
                continue
        elif k_low in {"raw", "hx711", "hx711_raw", "adc"}:
            num = _coerce_finite_float(v_clean)
            if num is not None:
                raw_int = int(round(num))
                prev_w = result["weight"]
                est_val = result["est_g"]
                if est_val is None and isinstance(prev_w, dict) and "grams" in prev_w:
                    est_val = float(prev_w["grams"])
                w_entry: Dict[str, Any] = {"ts": eff_ts, "raw": raw_int, "kind": "raw", "value": raw_int}
                if est_val is not None:
                    w_entry["est_g"] = est_val
                    result["est_g"] = est_val
                result["weight"] = w_entry
                recognized = True
                continue
        elif k_low in {"est_g", "estimated_g", "display_g"}:
            num = _coerce_finite_float(v_clean)
            if num is not None:
                result["est_g"] = num
                if isinstance(result["weight"], dict) and "raw" in result["weight"]:
                    result["weight"]["est_g"] = num
                recognized = True
                continue
        elif k_low in {"hx711_ok"}:
            flag = _coerce_optional_bool(v_clean)
            if flag is not None:
                result["hx711_ok"] = flag
                recognized = True
                continue
        elif k_low in {"b", "bc", "barcode", "code", "ean"}:
            if v_clean:
                result["barcode"] = v_clean
                recognized = True
                continue
        elif k_low in {"imu", "imu_stationary", "stationary"}:
            flag = _coerce_optional_bool(v_clean)
            if flag is not None:
                result["imu_stationary"] = flag
                recognized = True
                continue
        elif k_low in {"motion", "moving"}:
            flag = _coerce_optional_bool(v_clean)
            if flag is not None:
                result["imu_stationary"] = not flag
                recognized = True
                continue
        elif k_low in {"hands", "hands_present", "hand", "ir_hand"}:
            flag = _coerce_optional_bool(v_clean)
            if flag is not None:
                result["hands_present"] = flag
                recognized = True
                continue
        elif k_low in {"bat", "battery", "battery_pct"}:
            num = _coerce_finite_float(v_clean)
            if num is not None:
                result["battery_pct"] = max(0.0, min(100.0, num))
                recognized = True
                continue
        elif k_low in {"vbat", "battery_mv", "vbat_mv"}:
            num = _coerce_finite_float(v_clean)
            if num is not None:
                result["battery_mv"] = int(round(num))
                recognized = True
                continue
        elif not k_low:
            parsed_w = _parse_weight_line_fallback(v_clean)
            if parsed_w is not None:
                kind, val = parsed_w
                if kind == "raw":
                    result["weight"] = {"ts": eff_ts, "raw": int(val), "kind": "raw", "value": int(val)}
                else:
                    result["weight"] = {"ts": eff_ts, "grams": float(val), "kind": "grams", "value": float(val)}
                recognized = True

    if not recognized:
        return {"ok": False, "error": f"Unrecognized ESP signal: {text!r}", "raw_line": text}
    return result


def parse_esp_signal(raw_line: str, ts: Optional[float] = None) -> str:
    """Parse an ESP Wi-Fi/BT telemetry string into JSON (``""`` if blank)."""
    parsed = _parse_esp_signal_dict(raw_line, ts=ts)
    if parsed is None:
        return ""
    return json.dumps(parsed, ensure_ascii=False)


def _resolve_modality_flag(raw_flag: str) -> Optional[str]:
    """Resolve a user modality alias or canonical key to a ``CartModalityConfig`` field."""
    cleaned = raw_flag.strip().lower().replace("-", "_")
    return _MODALITY_ALIASES.get(cleaned)


def _parse_modality_bool(raw_val: str) -> Optional[bool]:
    """Parse ``on|off|1|0|true|false`` into a boolean, or ``None`` if invalid."""
    tok = raw_val.strip().lower()
    if tok in _MODALITY_TRUE_TOKENS:
        return True
    if tok in _MODALITY_FALSE_TOKENS:
        return False
    return None


def _get_active_modalities() -> Dict[str, bool]:
    """Return the active modality map from the running controller or module fallback."""
    controller = _CONTROLLER
    if controller is not None:
        return controller.get_modalities()
    with _STATE_LOCK:
        return dict(_MODALITIES)


def _get_active_policy() -> Dict[str, bool]:
    """Return the active policy map from the running controller or module fallback."""
    controller = _CONTROLLER
    if controller is not None:
        return controller.get_policy()
    with _STATE_LOCK:
        return dict(_POLICY)


def _format_modalities_summary(modalities: Dict[str, bool]) -> str:
    """Format a concise summary string (``ALL ON`` or ``OFF: ...``) for UI display."""
    off_labels = [
        label
        for key, label in _MODALITY_SHORT_LABELS
        if not modalities.get(key, True)
    ]
    if not off_labels:
        return "ALL ON"
    return "OFF: " + ", ".join(off_labels)


def _parse_toggle_command(text: str) -> Dict[str, Any]:
    """Parse ``toggle <flag|all> [on|off]`` into a ``set_modalities`` command or error."""
    parts = text.split()
    if len(parts) < 2 or len(parts) > 3:
        return {"action": "error", "message": "Usage: toggle <flag|all> [on|off]"}

    raw_flag = parts[1].strip()
    raw_state = parts[2].strip() if len(parts) == 3 else None

    parsed_state: Optional[bool] = None
    if raw_state is not None:
        parsed_state = _parse_modality_bool(raw_state)
        if parsed_state is None:
            return {
                "action": "error",
                "message": f"Invalid state {raw_state!r}; use on/off/1/0/true/false.",
            }

    if raw_flag.lower() == "all":
        if parsed_state is False:
            return {
                "action": "cmd",
                "payload": {
                    "type": "set_modalities",
                    "updates": {k: False for k in _DEFAULT_MODALITIES},
                },
            }
        return {
            "action": "cmd",
            "payload": {"type": "set_modalities", "preset": "all_on"},
        }

    canon_flag = _resolve_modality_flag(raw_flag)
    if canon_flag is None:
        return {
            "action": "error",
            "message": (
                f"Unknown modality flag: {raw_flag!r}. Valid: weight, cam1, cam2, "
                "ocr, barcode, visual, show, toss, clump, tamper, all."
            ),
        }

    if parsed_state is None:
        current = _get_active_modalities()
        target_val = not bool(current.get(canon_flag, True))
    else:
        target_val = parsed_state

    return {
        "action": "cmd",
        "payload": {"type": "set_modalities", "updates": {canon_flag: target_val}},
    }


def _parse_set_modes_command(text: str) -> Dict[str, Any]:
    """Parse ``set_modes k=v,...`` into a ``set_modalities`` updates payload or error."""
    arg = text[9:].strip()
    if not arg:
        return {"action": "error", "message": "Missing key=value pairs after 'set_modes'."}

    updates: Dict[str, bool] = {}
    for raw_pair in arg.split(","):
        pair = raw_pair.strip()
        if not pair or "=" not in pair:
            return {
                "action": "error",
                "message": f"Invalid mode assignment {pair!r}; expected key=value.",
            }
        k_raw, v_raw = pair.split("=", 1)
        canon_flag = _resolve_modality_flag(k_raw)
        if canon_flag is None:
            return {"action": "error", "message": f"Unknown modality flag: {k_raw.strip()!r}"}
        parsed_bool = _parse_modality_bool(v_raw)
        if parsed_bool is None:
            return {
                "action": "error",
                "message": f"Invalid boolean value for {k_raw.strip()!r}: {v_raw.strip()!r}",
            }
        updates[canon_flag] = parsed_bool

    if not updates:
        return {"action": "error", "message": "No modality updates provided after 'set_modes'."}
    return {"action": "cmd", "payload": {"type": "set_modalities", "updates": updates}}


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
    if lower == "tare":
        return {"action": "cmd", "payload": {"type": "tare_scale"}}
    if lower in {"modes", "status"}:
        return {"action": "cmd", "payload": {"type": "get_modalities"}}

    if lower == "strict_rigid" or lower.startswith("strict_rigid ") or lower.startswith("strict_rigid\t"):
        parts = text.split()
        if len(parts) > 2:
            return {"action": "error", "message": "Usage: strict_rigid [on|off]"}
        if len(parts) == 2:
            parsed_val = _parse_modality_bool(parts[1])
            if parsed_val is None:
                return {
                    "action": "error",
                    "message": f"Invalid state {parts[1]!r}; use on/off/1/0/true/false.",
                }
            target_val = parsed_val
        else:
            target_val = not bool(_get_active_policy().get("strict_rigid_barcode", False))
        return {
            "action": "cmd",
            "payload": {"type": "set_modalities", "strict_rigid_barcode": target_val},
        }

    if lower == "toggle" or lower.startswith("toggle ") or lower.startswith("toggle\t"):
        return _parse_toggle_command(text)

    if lower == "set_modes" or lower.startswith("set_modes ") or lower.startswith("set_modes\t"):
        return _parse_set_modes_command(text)

    if lower == "cal" or lower.startswith("cal ") or lower.startswith("cal\t"):
        arg = text[3:].strip()
        if not arg:
            return {"action": "error", "message": "Missing known weight (grams) after 'cal'."}
        known_grams = _coerce_finite_float(arg)
        if known_grams is None or known_grams <= 0.0:
            return {
                "action": "error",
                "message": f"Invalid calibration weight (must be > 0g): {arg!r}",
            }
        return {
            "action": "cmd",
            "payload": {"type": "calibrate_scale", "known_grams": float(known_grams)},
        }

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

    if (
        lower.startswith("w ")
        or lower.startswith("w\t")
        or lower.startswith("g ")
        or lower.startswith("g\t")
    ):
        arg = text[2:].strip()
        if not arg:
            return {"action": "error", "message": "Missing weight value after 'w'."}
        esp_input = arg if (":" in arg or arg.startswith("{")) else f"G:{arg}"
        parsed_esp = _parse_esp_signal_dict(esp_input)
        if parsed_esp and parsed_esp.get("ok"):
            return {"action": "esp_signal", "raw_line": esp_input, "parsed": parsed_esp}
        return {"action": "error", "message": f"Invalid weight value: {arg!r}"}

    if lower.startswith("raw ") or lower.startswith("raw\t"):
        arg = text[4:].strip()
        if not arg:
            return {"action": "error", "message": "Missing raw integer after 'raw'."}
        parsed_esp = _parse_esp_signal_dict(f"RAW:{arg}")
        if parsed_esp and parsed_esp.get("ok") and parsed_esp.get("weight"):
            return {"action": "esp_signal", "raw_line": f"RAW:{arg}", "parsed": parsed_esp}
        return {"action": "error", "message": f"Invalid raw integer: {arg!r}"}

    if lower.startswith("g:") or lower.startswith("raw:") or (text.startswith("{") and text.endswith("}")):
        parsed_esp = _parse_esp_signal_dict(text)
        if parsed_esp and parsed_esp.get("ok"):
            return {"action": "esp_signal", "raw_line": text, "parsed": parsed_esp}
        err_msg = (parsed_esp or {}).get("error") or f"Invalid telemetry: {text!r}"
        return {"action": "error", "message": str(err_msg)}

    if text.isascii() and text.isdigit() and len(text) >= 4:
        return {
            "action": "cmd",
            "payload": {"type": "barcode", "code": text, "ts": time.monotonic()},
        }

    return {
        "action": "error",
        "message": (
            f"Unknown command: {text!r}. Use 'b <code>', 'w <grams>', "
            "'tare', 'cal <grams>', 'r', 'f', or 'q'."
        ),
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
        esp_ws_url: Optional[str] = None,
    ) -> None:
        self.ws_url = ws_url
        self.safe_url = _redact_ws_url(ws_url)
        self.esp_ws_url = esp_ws_url.strip() if isinstance(esp_ws_url, str) and esp_ws_url.strip() else None
        self._pack_fn = pack_fn
        self._max_bytes = int(max_bytes)
        self._fps = min(_MAX_CLIENT_FPS, max(0.5, float(fps)))
        self._min_frame_interval = 1.0 / self._fps
        self._ack_timeout_s = max(0.05, float(ack_timeout_s))
        self._max_backoff_s = max(0.1, float(max_backoff_s))

        self._stop_event = threading.Event()
        self._ready_event = threading.Event()
        self._modalities_lock = threading.Lock()
        self._modalities: Dict[str, bool] = dict(_DEFAULT_MODALITIES)
        self._policy: Dict[str, bool] = dict(_DEFAULT_POLICY)
        self._mailbox_lock = threading.Lock()
        self._latest_frame: Optional[Tuple[float, bytes]] = None
        self._dropped_frames: int = 0
        self._ws_connected: bool = False
        self._ack_ready: bool = True
        self._last_send_ts: float = 0.0
        self._stop_reason: str = "stopped"

        self._esp_lock = threading.Lock()
        self._esp_samples: Deque[Dict[str, Any]] = collections.deque(
            maxlen=_ESP_WEIGHT_DEQUE_MAXLEN
        )
        self._esp_state: Dict[str, Any] = {
            "imu_stationary": None,
            "hands_present": None,
            "last_grams": None,
            "last_raw": None,
            "last_est_g": None,
            "server_net_grams": None,
            "server_is_settled": None,
            "hx711_ok": None,
            "battery_mv": None,
            "battery_pct": None,
            "samples_queued": 0,
            "samples_sent": 0,
            "last_telemetry_emit_ts": 0.0,
            "last_weight_ack_emit_ts": 0.0,
        }

        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._async_stop_event: Optional[asyncio.Event] = None
        self._mailbox_event: Optional[asyncio.Event] = None
        self._esp_flush_event: Optional[asyncio.Event] = None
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

    def get_modalities(self) -> Dict[str, bool]:
        with self._modalities_lock:
            return dict(self._modalities)

    def is_modality_enabled(self, flag: str) -> bool:
        with self._modalities_lock:
            return bool(self._modalities.get(flag, True))

    def update_modalities(self, raw_modalities: Any) -> Dict[str, bool]:
        with self._modalities_lock:
            next_mods = dict(self._modalities)
            if isinstance(raw_modalities, dict):
                for key in _DEFAULT_MODALITIES:
                    if key in raw_modalities and raw_modalities[key] is not None:
                        parsed = _coerce_optional_bool(raw_modalities[key])
                        next_mods[key] = parsed if parsed is not None else bool(raw_modalities[key])
            self._modalities = next_mods
            snapshot = dict(next_mods)

        with _STATE_LOCK:
            if _CONTROLLER is self:
                _MODALITIES.clear()
                _MODALITIES.update(snapshot)

        if not snapshot.get("use_cam1", True):
            with self._mailbox_lock:
                self._latest_frame = None
        if not snapshot.get("use_weight", True):
            with self._esp_lock:
                self._esp_samples.clear()
        return snapshot

    def get_policy(self) -> Dict[str, bool]:
        with self._modalities_lock:
            return dict(self._policy)

    def update_policy(self, raw_policy: Any) -> Dict[str, bool]:
        with self._modalities_lock:
            next_policy = dict(self._policy)
            if isinstance(raw_policy, dict) and "strict_rigid_barcode" in raw_policy:
                raw_val = raw_policy["strict_rigid_barcode"]
                if raw_val is not None:
                    parsed = _coerce_optional_bool(raw_val)
                    next_policy["strict_rigid_barcode"] = (
                        parsed if parsed is not None else bool(raw_val)
                    )
            self._policy = next_policy
            snapshot = dict(next_policy)

        with _STATE_LOCK:
            if _CONTROLLER is self:
                _POLICY.clear()
                _POLICY.update(snapshot)
        return snapshot

    def can_accept_frame(self) -> bool:
        if self._stop_event.is_set():
            return False
        if not self.is_modality_enabled("use_cam1"):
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
        with self._modalities_lock:
            use_cam1 = bool(self._modalities.get("use_cam1", True))
            use_cam2 = bool(self._modalities.get("use_cam2", True))
        if not use_cam1:
            return False
        if not use_cam2:
            cam2_jpg = None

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

    def ingest_esp_dict(self, parsed: Dict[str, Any]) -> Dict[str, Any]:
        """Queue normalized ESP telemetry into the weight/barcode pipeline."""
        if self._stop_event.is_set():
            return {"ok": False, "message": "Relay is stopping."}

        now = time.monotonic()
        weight_info = parsed.get("weight")
        barcode = parsed.get("barcode")
        tare = bool(parsed.get("tare"))
        use_weight = self.is_modality_enabled("use_weight")
        use_barcode = self.is_modality_enabled("use_barcode")
        eff_barcode = barcode if use_barcode else None

        with self._esp_lock:
            if parsed.get("imu_stationary") is not None:
                self._esp_state["imu_stationary"] = bool(parsed["imu_stationary"])
            if parsed.get("hands_present") is not None:
                self._esp_state["hands_present"] = bool(parsed["hands_present"])
            if parsed.get("battery_mv") is not None:
                self._esp_state["battery_mv"] = int(parsed["battery_mv"])
            if parsed.get("battery_pct") is not None:
                self._esp_state["battery_pct"] = float(parsed["battery_pct"])

            prev_hx711_ok = self._esp_state["hx711_ok"]
            hx711_ok = parsed.get("hx711_ok")
            if use_weight:
                if hx711_ok is not None:
                    self._esp_state["hx711_ok"] = bool(hx711_ok)
                elif isinstance(weight_info, dict):
                    self._esp_state["hx711_ok"] = True
            hx711_ok_changed = (
                use_weight
                and self._esp_state["hx711_ok"] is not None
                and self._esp_state["hx711_ok"] != prev_hx711_ok
            )

            eff_imu = self._esp_state["imu_stationary"]
            eff_hands = self._esp_state["hands_present"]

            queued_weight = False
            if use_weight and isinstance(weight_info, dict):
                sample: Dict[str, Any] = {"ts": float(parsed["ts"])}
                # Forward raw ADC counts authoritatively when present so server hx711_cal.json runs.
                if "raw" in weight_info and weight_info["raw"] is not None:
                    sample["raw"] = int(weight_info["raw"])
                    est_g = _coerce_finite_float(weight_info.get("est_g"))
                    if est_g is None:
                        est_g = _coerce_finite_float(parsed.get("est_g"))
                    self._esp_state["last_raw"] = sample["raw"]
                    self._esp_state["last_est_g"] = est_g
                    self._esp_state["last_grams"] = None
                elif "grams" in weight_info and weight_info["grams"] is not None:
                    sample["grams"] = float(weight_info["grams"])
                    self._esp_state["last_grams"] = sample["grams"]
                    self._esp_state["last_raw"] = None
                    self._esp_state["last_est_g"] = None
                if "raw" in sample or "grams" in sample:
                    if eff_imu is not None:
                        sample["imu_stationary"] = eff_imu
                    if eff_hands is not None:
                        sample["hands_present"] = eff_hands
                    self._esp_samples.append(sample)
                    self._esp_state["samples_queued"] += 1
                    queued_weight = True
            elif use_weight and parsed.get("est_g") is not None:
                est_only = _coerce_finite_float(parsed.get("est_g"))
                if est_only is not None:
                    self._esp_state["last_est_g"] = est_only

            last_emit = float(self._esp_state["last_telemetry_emit_ts"])
            should_emit = (
                (now - last_emit) >= 0.25
                or tare
                or bool(eff_barcode)
                or hx711_ok_changed
                or (self._esp_state["samples_queued"] == 1 and queued_weight)
            )
            if should_emit:
                self._esp_state["last_telemetry_emit_ts"] = now
            snap = dict(self._esp_state)

        if queued_weight:
            loop = self._loop
            flush_ev = self._esp_flush_event
            if loop is not None and flush_ev is not None and not loop.is_closed():
                try:
                    loop.call_soon_threadsafe(flush_ev.set)
                except RuntimeError:
                    pass

        queued_barcode = False
        if eff_barcode:
            queued_barcode = self.enqueue_payload(
                {"type": "barcode", "code": str(eff_barcode), "ts": float(parsed["ts"])}
            )

        if should_emit:
            self._emit_esp_telemetry_from_snap(
                snap,
                barcode=eff_barcode,
                tare=tare,
                log=bool(tare or eff_barcode),
            )

        return {
            "ok": True,
            "queued_weight": queued_weight,
            "queued_barcode": queued_barcode,
            "parsed": parsed,
        }

    @staticmethod
    def _format_esp_summary(snap: Dict[str, Any]) -> str:
        parts = []
        if snap.get("hx711_ok") is False:
            parts.append("HX711 unplugged")
        elif snap.get("server_net_grams") is not None:
            net_g = float(snap["server_net_grams"])
            disp_g = 0.0 if abs(net_g) < 0.05 else net_g
            parts.append(f"{disp_g:.1f}g")
        elif snap.get("last_grams") is not None:
            last_g = float(snap["last_grams"])
            disp_g = 0.0 if abs(last_g) < 0.05 else last_g
            parts.append(f"{disp_g:.1f}g")
        elif snap.get("last_raw") is not None and snap.get("last_est_g") is not None:
            disp_g = 0.0 if abs(float(snap["last_est_g"])) < 0.05 else float(snap["last_est_g"])
            parts.append(f"{disp_g:.1f}g (raw)")
        elif snap.get("last_raw") is not None:
            parts.append(f"raw:{snap['last_raw']}")
        elif snap.get("last_est_g") is not None:
            disp_g = 0.0 if abs(float(snap["last_est_g"])) < 0.05 else float(snap["last_est_g"])
            parts.append(f"{disp_g:.1f}g")
        if snap.get("imu_stationary") is True:
            parts.append("Still")
        elif snap.get("imu_stationary") is False:
            parts.append("Moving")
        if snap.get("hands_present") is True:
            parts.append("Hands")
        if snap.get("battery_pct") is not None:
            parts.append(f"{float(snap['battery_pct']):.0f}%")
        elif snap.get("battery_mv") is not None:
            parts.append(f"{int(snap['battery_mv'])}mV")
        return " | ".join(parts) if parts else "Signal"

    @classmethod
    def _emit_esp_telemetry_from_snap(
        cls,
        snap: Dict[str, Any],
        *,
        barcode: Optional[str] = None,
        tare: bool = False,
        log: bool = False,
    ) -> str:
        summary = cls._format_esp_summary(snap)
        if tare:
            msg_text = f"[ESP] Tare ({summary})"
        elif barcode:
            msg_text = f"[ESP] Barcode={barcode} ({summary})"
        else:
            msg_text = f"[ESP] {summary}"
        _enqueue_event(
            {
                "type": "esp_telemetry",
                "grams": snap.get("last_grams"),
                "raw": snap.get("last_raw"),
                "est_g": snap.get("last_est_g"),
                "net_grams": snap.get("server_net_grams"),
                "is_settled": snap.get("server_is_settled"),
                "hx711_ok": snap.get("hx711_ok"),
                "imu_stationary": snap.get("imu_stationary"),
                "hands_present": snap.get("hands_present"),
                "battery_mv": snap.get("battery_mv"),
                "battery_pct": snap.get("battery_pct"),
                "barcode": barcode,
                "tare": tare,
                "summary": summary,
                "message": msg_text,
                "log": bool(log),
            }
        )
        return summary

    def _drain_esp_samples(self, max_items: int = 1024) -> list[Dict[str, Any]]:
        batch = []
        with self._esp_lock:
            while self._esp_samples and len(batch) < max_items:
                batch.append(self._esp_samples.popleft())
        return batch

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
            net_grams = _coerce_finite_float(msg.get("net_grams"))
            is_settled = _coerce_optional_bool(msg.get("is_settled"))
            if net_grams is None and is_settled is None:
                return
            now = time.monotonic()
            with self._esp_lock:
                prev_net = self._esp_state["server_net_grams"]
                prev_settled = self._esp_state["server_is_settled"]
                if net_grams is not None:
                    self._esp_state["server_net_grams"] = net_grams
                if is_settled is not None:
                    self._esp_state["server_is_settled"] = is_settled
                last_ack_emit = float(self._esp_state["last_weight_ack_emit_ts"])
                settled_changed = is_settled is not None and is_settled != prev_settled
                should_emit = (
                    (now - last_ack_emit) >= 0.25
                    or (prev_net is None and net_grams is not None)
                    or settled_changed
                )
                if should_emit:
                    self._esp_state["last_weight_ack_emit_ts"] = now
                    self._esp_state["last_telemetry_emit_ts"] = now
                snap = dict(self._esp_state)
            if should_emit:
                self._emit_esp_telemetry_from_snap(snap, log=False)
            return

        if mtype in ("tare_ack", "calibrate_ack"):
            action = "tare" if mtype == "tare_ack" else "calibrate"
            ok = bool(msg.get("ok", True))
            net_grams = _coerce_finite_float(msg.get("net_grams"))
            known_grams = _coerce_finite_float(msg.get("known_grams"))
            tare_offset = _coerce_finite_float(msg.get("tare_offset"))
            counts_per_gram = _coerce_finite_float(msg.get("counts_per_gram"))
            is_settled = _coerce_optional_bool(msg.get("is_settled"))
            err = msg.get("error") or msg.get("detail") or msg.get("message")

            if ok and net_grams is not None:
                now = time.monotonic()
                with self._esp_lock:
                    self._esp_state["server_net_grams"] = net_grams
                    if is_settled is not None:
                        self._esp_state["server_is_settled"] = is_settled
                    elif action == "tare":
                        self._esp_state["server_is_settled"] = True
                    self._esp_state["last_weight_ack_emit_ts"] = now
                    self._esp_state["last_telemetry_emit_ts"] = now
                    snap = dict(self._esp_state)
                self._emit_esp_telemetry_from_snap(
                    snap,
                    tare=(action == "tare"),
                    log=False,
                )

            if ok:
                if action == "tare":
                    disp_g = 0.0 if (net_grams is None or abs(net_grams) < 0.05) else net_grams
                    message = f"[Scale] Tare OK ({disp_g:.1f}g)"
                else:
                    g_val = net_grams if net_grams is not None else known_grams
                    g_txt = f"{g_val:.1f}g" if g_val is not None else "OK"
                    cpg_txt = f" ({counts_per_gram:.3f} cnt/g)" if counts_per_gram is not None else ""
                    message = f"[Scale] Calibrated {g_txt}{cpg_txt}"
            else:
                label = "Tare" if action == "tare" else "Calibrate"
                message = f"[Scale] {label} failed: {err or 'unknown error'}"

            _enqueue_event(
                {
                    "type": "scale_ack",
                    "action": action,
                    "ok": ok,
                    "net_grams": net_grams,
                    "known_grams": known_grams,
                    "tare_offset": tare_offset,
                    "counts_per_gram": counts_per_gram,
                    "error": str(err) if (not ok and err) else None,
                    "message": message,
                }
            )
            return

        if mtype == "enroll_progress":
            raw_cap = msg.get("captured", 0)
            raw_tot = msg.get("total", msg.get("frame_count", 0))
            captured = int(raw_cap) if isinstance(raw_cap, (int, float)) and not isinstance(raw_cap, bool) else 0
            total = int(raw_tot) if isinstance(raw_tot, (int, float)) and not isinstance(raw_tot, bool) else 0
            sku_id = msg.get("sku_id")
            name = msg.get("name")
            stage = str(msg.get("stage") or msg.get("status") or "capturing")
            label = name or sku_id or "item"
            if total > 0:
                message = f"[Enroll] Capturing {label} ({captured}/{total})..."
            else:
                message = f"[Enroll] {stage} {label}..."
            _enqueue_event(
                {
                    "type": "enroll_progress",
                    "captured": captured,
                    "total": total,
                    "sku_id": sku_id,
                    "name": name,
                    "stage": stage,
                    "message": message,
                }
            )
            return

        if mtype == "enroll_ack":
            ok = bool(msg.get("ok", False))
            sku_id = msg.get("sku_id")
            name = msg.get("name")
            raw_price = msg.get("price_cents")
            price_cents = (
                int(raw_price)
                if isinstance(raw_price, (int, float)) and not isinstance(raw_price, bool)
                else None
            )
            raw_wg = (
                msg.get("weight_grams")
                if msg.get("weight_grams") is not None
                else msg.get("resolved_weight_grams")
            )
            weight_grams = _coerce_finite_float(raw_wg)
            weight_source = msg.get("weight_source")
            barcode = (
                msg.get("barcode")
                if msg.get("barcode") is not None
                else msg.get("resolved_barcode")
            )
            raw_proto = msg.get("prototypes_indexed")
            if raw_proto is None:
                raw_proto = msg.get("total_prototypes_indexed")
            prototypes_indexed = (
                int(raw_proto)
                if isinstance(raw_proto, (int, float)) and not isinstance(raw_proto, bool)
                else None
            )
            raw_pkg = msg.get("packaging_type")
            packaging_type = (
                str(raw_pkg).strip()
                if isinstance(raw_pkg, str) and raw_pkg.strip()
                else None
            )
            err = (
                msg.get("error")
                or msg.get("error_message")
                or msg.get("detail")
                or msg.get("message")
            )

            if ok:
                disp_name = name or sku_id or "Item"
                w_part = (
                    f" ({weight_grams:.1f}g via {weight_source or 'scale'})"
                    if (weight_grams is not None and weight_grams > 0.0)
                    else ""
                )
                bc_part = f" | bc={barcode}" if barcode else ""
                pkg_part = f" | pkg={packaging_type}" if packaging_type else ""
                message = (
                    f"[Enroll] Enrolled {disp_name}{w_part}{bc_part}{pkg_part}"
                    " — remove item from scale to scan"
                )
            else:
                message = f"[Enroll] Failed: {err or 'Enrollment failed'}"

            _enqueue_event(
                {
                    "type": "enroll_ack",
                    "ok": ok,
                    "sku_id": sku_id,
                    "name": name,
                    "price_cents": price_cents,
                    "weight_grams": weight_grams,
                    "weight_source": weight_source,
                    "barcode": barcode,
                    "packaging_type": packaging_type,
                    "prototypes_indexed": prototypes_indexed,
                    "error": str(err) if (not ok and err) else None,
                    "message": message,
                }
            )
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

        if mtype == "modalities_state":
            snapshot = self.update_modalities(msg.get("modalities"))
            policy_snapshot = self.update_policy(msg.get("policy"))
            summary = _format_modalities_summary(snapshot)
            strict_on = bool(policy_snapshot.get("strict_rigid_barcode", False))
            msg_text = f"[Modes] {summary}" + (" | strict_rigid=ON" if strict_on else "")
            _enqueue_event(
                {
                    "type": "modalities",
                    "session_id": msg.get("session_id"),
                    "modalities": snapshot,
                    "policy": policy_snapshot,
                    "summary": summary,
                    "message": msg_text,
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

    async def _esp_ws_reader_loop(
        self,
        esp_ws_url: str,
        async_stop_event: asyncio.Event,
    ) -> None:
        """Connect to an ESP Wi-Fi WebSocket endpoint with non-fatal reconnect backoff."""
        backoff_s = 1.0
        while not self._stop_event.is_set() and not async_stop_event.is_set():
            try:
                _enqueue_event(
                    {
                        "type": "esp_status",
                        "state": "connecting",
                        "message": f"[ESP] Connecting Wi-Fi WS {esp_ws_url} ...",
                    }
                )
                async with websockets.connect(
                    esp_ws_url,
                    ping_interval=15.0,
                    ping_timeout=15.0,
                ) as esp_ws:
                    backoff_s = 1.0
                    _enqueue_event(
                        {
                            "type": "esp_status",
                            "state": "connected",
                            "message": f"[ESP] Wi-Fi WS connected ({esp_ws_url})",
                        }
                    )
                    async for raw in esp_ws:
                        if self._stop_event.is_set() or async_stop_event.is_set():
                            break
                        text = (
                            raw.decode("utf-8", errors="replace")
                            if isinstance(raw, (bytes, bytearray))
                            else str(raw)
                        )
                        for line in text.splitlines():
                            parsed = _parse_esp_signal_dict(line)
                            if parsed and parsed.get("ok"):
                                self.ingest_esp_dict(parsed)
            except asyncio.CancelledError:
                break
            except Exception as exc:
                if self._stop_event.is_set() or async_stop_event.is_set():
                    break
                _enqueue_event(
                    {
                        "type": "esp_status",
                        "state": "reconnecting",
                        "error": str(exc),
                        "message": f"[ESP] Wi-Fi WS waiting ({exc}); retry in {backoff_s:.0f}s",
                    }
                )
                try:
                    await asyncio.wait_for(async_stop_event.wait(), timeout=backoff_s)
                except asyncio.TimeoutError:
                    pass
                backoff_s = min(5.0, backoff_s * 1.5)

    async def _async_main(self) -> None:
        async_stop_event = asyncio.Event()
        mailbox_event = asyncio.Event()
        esp_flush_event = asyncio.Event()
        cmd_queue: asyncio.Queue = asyncio.Queue()

        self._async_stop_event = async_stop_event
        self._mailbox_event = mailbox_event
        self._esp_flush_event = esp_flush_event
        self._cmd_queue = cmd_queue
        if self._stop_event.is_set():
            async_stop_event.set()
        if self._latest_frame is not None:
            mailbox_event.set()
        if self._esp_samples:
            esp_flush_event.set()
        self._ready_event.set()

        esp_ws_task: Optional[asyncio.Task] = None
        if self.esp_ws_url:
            esp_ws_task = asyncio.create_task(
                self._esp_ws_reader_loop(self.esp_ws_url, async_stop_event)
            )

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
                                if not self.is_modality_enabled("use_cam1"):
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

                        async def _esp_flush_loop() -> None:
                            while not self._stop_event.is_set():
                                batch = self._drain_esp_samples()
                                if batch:
                                    if self.is_modality_enabled("use_weight"):
                                        async with ws_send_lock:
                                            await ws.send(
                                                json.dumps({"type": "weight_batch", "samples": batch})
                                            )
                                        with self._esp_lock:
                                            self._esp_state["samples_sent"] += len(batch)
                                            if self._esp_samples:
                                                continue
                                try:
                                    await asyncio.wait_for(
                                        esp_flush_event.wait(), timeout=_WEIGHT_FLUSH_INTERVAL_S
                                    )
                                except asyncio.TimeoutError:
                                    pass
                                esp_flush_event.clear()

                        tasks = [
                            asyncio.create_task(_recv_loop()),
                            asyncio.create_task(_video_send_loop()),
                            asyncio.create_task(_cmd_send_loop()),
                            asyncio.create_task(_esp_flush_loop()),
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
                            with self._esp_lock:
                                self._esp_state["server_net_grams"] = None
                                self._esp_state["server_is_settled"] = None
                except asyncio.CancelledError:
                    break
                except Exception as exc:
                    with self._mailbox_lock:
                        self._ws_connected = False
                        self._ack_ready = True
                    with self._esp_lock:
                        self._esp_state["server_net_grams"] = None
                        self._esp_state["server_is_settled"] = None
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
            if esp_ws_task is not None:
                esp_ws_task.cancel()
                try:
                    await asyncio.gather(esp_ws_task, return_exceptions=True)
                except Exception:
                    pass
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
    esp_ws_url: Optional[str] = None,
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
        esp_ws_url=esp_ws_url,
    )
    with _STATE_LOCK:
        global _CONTROLLER
        _CONTROLLER = controller
        _MODALITIES.clear()
        _MODALITIES.update(_DEFAULT_MODALITIES)
        _POLICY.clear()
        _POLICY.update(_DEFAULT_POLICY)
    controller.start()
    return True


def stop_relay() -> None:
    """Stop the active background WebSocket relay, if any."""
    with _STATE_LOCK:
        global _CONTROLLER
        controller = _CONTROLLER
        _CONTROLLER = None
        _MODALITIES.clear()
        _MODALITIES.update(_DEFAULT_MODALITIES)
        _POLICY.clear()
        _POLICY.update(_DEFAULT_POLICY)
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


def ingest_esp_signal(raw_line: str, ts: Optional[float] = None) -> str:
    """Parse and enqueue an ESP Wi-Fi/BT signal (weight, IMU, hands, barcode) to the relay."""
    parsed = _parse_esp_signal_dict(raw_line, ts=ts)
    if parsed is None:
        return json.dumps({"ok": False, "action": "noop", "message": "Empty ESP signal."})
    if not parsed.get("ok"):
        return json.dumps(parsed, ensure_ascii=False)

    controller = _CONTROLLER
    if controller is None:
        return json.dumps(
            {
                "ok": False,
                "action": "esp_signal",
                "parsed": parsed,
                "message": "Relay is not running.",
            },
            ensure_ascii=False,
        )

    res = controller.ingest_esp_dict(parsed)
    return json.dumps(res, ensure_ascii=False)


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

    if action == "esp_signal":
        if controller is None:
            return json.dumps(
                {
                    "ok": False,
                    "action": "esp_signal",
                    "parsed": parsed["parsed"],
                    "message": "Relay is not running.",
                },
                ensure_ascii=False,
            )
        res = controller.ingest_esp_dict(parsed["parsed"])
        return json.dumps({"ok": bool(res.get("ok")), "action": "esp_signal", **res}, ensure_ascii=False)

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


def send_enroll_command(
    name: str,
    price_cents: int,
    sku_id: str = "",
    barcode: str = "",
    weight_grams: float = 0.0,
    frame_count: int = 4,
    packaging_type: Optional[str] = None,
) -> str:
    """Validate and enqueue an ``enroll_item`` command onto the active relay."""
    clean_name = str(name).strip() if name is not None else ""
    if not clean_name:
        return json.dumps(
            {"ok": False, "action": "enroll", "message": "Product name is required."},
            ensure_ascii=False,
        )

    if isinstance(price_cents, bool):
        return json.dumps(
            {"ok": False, "action": "enroll", "message": "Invalid price_cents."},
            ensure_ascii=False,
        )
    try:
        price_int = int(price_cents)
    except (TypeError, ValueError):
        return json.dumps(
            {"ok": False, "action": "enroll", "message": f"Invalid price_cents: {price_cents!r}"},
            ensure_ascii=False,
        )
    if price_int < 0:
        return json.dumps(
            {"ok": False, "action": "enroll", "message": "price_cents must be >= 0."},
            ensure_ascii=False,
        )

    if weight_grams is None:
        weight_val = 0.0
    else:
        parsed_w = _coerce_finite_float(weight_grams)
        if parsed_w is None or parsed_w < 0.0:
            return json.dumps(
                {"ok": False, "action": "enroll", "message": "weight_grams must be >= 0."},
                ensure_ascii=False,
            )
        weight_val = float(parsed_w)

    if isinstance(frame_count, bool):
        return json.dumps(
            {"ok": False, "action": "enroll", "message": "Invalid frame_count."},
            ensure_ascii=False,
        )
    try:
        fc_int = int(frame_count)
    except (TypeError, ValueError):
        return json.dumps(
            {"ok": False, "action": "enroll", "message": f"Invalid frame_count: {frame_count!r}"},
            ensure_ascii=False,
        )
    if fc_int <= 0:
        return json.dumps(
            {"ok": False, "action": "enroll", "message": "frame_count must be >= 1."},
            ensure_ascii=False,
        )

    clean_sku = str(sku_id).strip() if sku_id is not None else ""
    clean_barcode = str(barcode).strip() if barcode is not None else ""

    clean_pkg: Optional[str] = None
    if packaging_type is not None:
        if not isinstance(packaging_type, str):
            return json.dumps(
                {"ok": False, "action": "enroll", "message": "Invalid packaging_type."},
                ensure_ascii=False,
            )
        cand_pkg = packaging_type.strip().lower()
        if cand_pkg and cand_pkg != "general":
            if cand_pkg not in _VALID_PACKAGING_TYPES:
                return json.dumps(
                    {
                        "ok": False,
                        "action": "enroll",
                        "message": f"Unsupported packaging_type: {packaging_type!r}.",
                    },
                    ensure_ascii=False,
                )
            clean_pkg = cand_pkg

    payload: Dict[str, Any] = {
        "type": "enroll_item",
        "name": clean_name,
        "price_cents": price_int,
        "sku_id": clean_sku,
        "barcode": clean_barcode,
        "weight_grams": weight_val,
        "frame_count": fc_int,
    }
    if clean_pkg is not None:
        payload["packaging_type"] = clean_pkg

    controller = _CONTROLLER
    if controller is None:
        return json.dumps(
            {
                "ok": False,
                "action": "enroll",
                "payload": payload,
                "message": "Relay is not running.",
            },
            ensure_ascii=False,
        )

    accepted = controller.enqueue_payload(payload)
    result: Dict[str, Any] = {"ok": accepted, "action": "enroll", "payload": payload}
    if not accepted:
        result["message"] = "Relay is stopping."
    return json.dumps(result, ensure_ascii=False)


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
    "ingest_esp_signal",
    "load_bundle",
    "next_event_batch",
    "normalize_colab_ws_url",
    "parse_command",
    "parse_esp_signal",
    "push_frame",
    "send_command",
    "send_enroll_command",
    "start_relay",
    "stop_relay",
]
