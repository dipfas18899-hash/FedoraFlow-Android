#!/usr/bin/env python3
"""
FedoraFlow guest notification bridge daemon.

Claims org.freedesktop.Notifications on the session D-Bus and forwards desktop
notifications to Android over a Unix domain socket (default: /tmp/notify.sock)
using 4-byte big-endian length-prefixed UTF-8 JSON frames (max 2 MiB payload).

Dependencies inside Fedora guest:
    dnf install -y python3-dbus python3-gobject
Optional (for raw D-Bus image-data icon conversion):
    dnf install -y python3-pillow
"""

from __future__ import annotations

import argparse
import base64
import io
import json
import os
import signal
import socket
import struct
import sys
from pathlib import Path
from typing import Any, Optional

MAX_PAYLOAD_BYTES = 2 * 1024 * 1024
MAX_ICON_BYTES = 1024 * 1024
DEFAULT_SOCKET_PATH = os.environ.get("FEDORAFLOW_NOTIFY_SOCK", "/tmp/notify.sock")


def extract_urgency(hints: dict[str, Any]) -> int:
    raw = hints.get("urgency", 1)
    try:
        val = int(raw)
    except (TypeError, ValueError):
        return 1
    return max(0, min(2, val))


def encode_icon_base64(app_icon: str, hints: dict[str, Any]) -> Optional[str]:
    """Encodes an optional PNG file path or freedesktop image-data hint to Base64."""
    icon_path = str(app_icon or "").strip()
    if icon_path.startswith("file://"):
        icon_path = icon_path[len("file://"):]

    if icon_path and os.path.isfile(icon_path):
        try:
            data = Path(icon_path).read_bytes()
            if 0 < len(data) <= MAX_ICON_BYTES:
                return base64.b64encode(data).decode("ascii")
        except OSError:
            pass

    image_data = hints.get("image-data") or hints.get("image_data") or hints.get("icon_data")
    if image_data is not None and len(image_data) >= 7:
        try:
            from PIL import Image  # type: ignore

            width, height, rowstride, has_alpha, bits_per_sample, channels, raw = image_data
            if bits_per_sample == 8 and channels in (3, 4) and 0 < width <= 512 and 0 < height <= 512:
                mode = "RGBA" if has_alpha and channels == 4 else "RGB"
                raw_bytes = bytes(raw)
                img = Image.frombytes(mode, (int(width), int(height)), raw_bytes, "raw", mode, int(rowstride))
                buf = io.BytesIO()
                img.save(buf, format="PNG")
                png_bytes = buf.getvalue()
                if 0 < len(png_bytes) <= MAX_ICON_BYTES:
                    return base64.b64encode(png_bytes).decode("ascii")
        except Exception:
            pass
    return None


def build_frame(payload: dict[str, Any]) -> bytes:
    """Serializes payload as a 4-byte big-endian length-prefixed UTF-8 JSON frame."""
    encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) > MAX_PAYLOAD_BYTES and payload.get("iconBase64"):
        trimmed = dict(payload)
        trimmed["iconBase64"] = None
        encoded = json.dumps(trimmed, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) == 0 or len(encoded) > MAX_PAYLOAD_BYTES:
        raise ValueError(f"Notification payload size {len(encoded)} outside 1..{MAX_PAYLOAD_BYTES}")
    return struct.pack(">I", len(encoded)) + encoded


def send_frame(socket_path: str, payload: dict[str, Any], timeout_s: float = 2.0) -> bool:
    frame = build_frame(payload)
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
            sock.settimeout(timeout_s)
            sock.connect(socket_path)
            sock.sendall(frame)
        return True
    except OSError as exc:
        print(f"[fedoraflow-notify] unable to send to {socket_path}: {exc}", file=sys.stderr, flush=True)
        return False


def run_daemon(socket_path: str) -> int:
    try:
        import dbus
        import dbus.mainloop.glib
        import dbus.service
        from gi.repository import GLib
    except ImportError as exc:
        print(
            "[fedoraflow-notify] missing D-Bus bindings "
            f"({exc}). Install with: dnf install -y python3-dbus python3-gobject",
            file=sys.stderr,
        )
        return 1

    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
    bus = dbus.SessionBus()
    bus_name = dbus.service.BusName("org.freedesktop.Notifications", bus, do_not_queue=True)
    loop = GLib.MainLoop()

    class NotificationService(dbus.service.Object):
        def __init__(self, target_socket: str) -> None:
            super().__init__(bus_name, "/org/freedesktop/Notifications")
            self._socket_path = target_socket
            self._next_id = 1

        @dbus.service.method(
            "org.freedesktop.Notifications",
            in_signature="",
            out_signature="as",
        )
        def GetCapabilities(self):  # noqa: N802 (D-Bus spec casing)
            return ["body", "body-markup", "persistence", "icon-static"]

        @dbus.service.method(
            "org.freedesktop.Notifications",
            in_signature="susssasa{sv}i",
            out_signature="u",
        )
        def Notify(  # noqa: N802 (D-Bus spec casing)
            self,
            app_name,
            replaces_id,
            app_icon,
            summary,
            body,
            actions,
            hints,
            expire_timeout,
        ):
            del actions  # Reserved for future interactive Android action buttons.
            rep_id = int(replaces_id)
            if rep_id > 0:
                notif_id = rep_id
            else:
                notif_id = self._next_id
                self._next_id += 1

            hints_dict = {str(k): v for k, v in dict(hints).items()}
            payload: dict[str, Any] = {
                "appName": str(app_name or "Fedora"),
                "title": str(summary or ""),
                "body": str(body or ""),
                "urgency": extract_urgency(hints_dict),
                "replacesId": rep_id if rep_id > 0 else None,
                "expireTimeoutMs": int(expire_timeout) if int(expire_timeout) > 0 else None,
            }
            icon_b64 = encode_icon_base64(str(app_icon or ""), hints_dict)
            if icon_b64:
                payload["iconBase64"] = icon_b64

            send_frame(self._socket_path, payload)
            return dbus.UInt32(notif_id)

        @dbus.service.method(
            "org.freedesktop.Notifications",
            in_signature="u",
            out_signature="",
        )
        def CloseNotification(self, notif_id):  # noqa: N802
            # Reason 3 = closed by CloseNotification call
            self.NotificationClosed(dbus.UInt32(int(notif_id)), dbus.UInt32(3))

        @dbus.service.method(
            "org.freedesktop.Notifications",
            in_signature="",
            out_signature="ssss",
        )
        def GetServerInformation(self):  # noqa: N802
            return ("FedoraFlow", "org.fedoraflow", "1.0", "1.2")

        @dbus.service.signal(
            "org.freedesktop.Notifications",
            signature="uu",
        )
        def NotificationClosed(self, notif_id, reason):  # noqa: N802
            pass

    _service = NotificationService(socket_path)

    def _stop(*_args) -> None:
        loop.quit()

    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)
    print(f"[fedoraflow-notify] listening on org.freedesktop.Notifications -> {socket_path}", flush=True)
    loop.run()
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="FedoraFlow D-Bus -> Android notification daemon")
    parser.add_argument(
        "--socket",
        default=DEFAULT_SOCKET_PATH,
        help="Path to host notification Unix domain socket (default: /tmp/notify.sock)",
    )
    parser.add_argument(
        "--send-test",
        metavar="MESSAGE",
        help="Send a single test notification payload to the socket and exit",
    )
    args = parser.parse_args()

    if args.send_test is not None:
        ok = send_frame(
            args.socket,
            {
                "appName": "FedoraFlow",
                "title": "Bridge Test",
                "body": args.send_test,
                "urgency": 1,
            },
        )
        return 0 if ok else 1

    return run_daemon(args.socket)


if __name__ == "__main__":
    raise SystemExit(main())
