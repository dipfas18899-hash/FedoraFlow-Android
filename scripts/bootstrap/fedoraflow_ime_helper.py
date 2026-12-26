#!/usr/bin/env python3
"""FedoraFlow-Android — AT-SPI2 text-input focus watcher for automatic Gboard integration.

Listens for AT-SPI2 focus events inside Fedora desktop apps (GTK/Qt/Firefox/Chromium)
and sends newline-delimited commands ("SHOW\\n" or "HIDE\\n") to Android over /tmp/ime.sock.
Degrades cleanly without failing if python3-pyatspi or AT-SPI bus is unavailable.
"""

from __future__ import annotations

import argparse
import socket
import sys

EDITABLE_ROLES = {
    "entry",
    "password text",
    "text",
    "document text",
    "search text",
    "combo box",
    "terminal",
}


def send_ime_signal(socket_path: str, command: str) -> None:
    payload = f"{command}\n".encode("utf-8")
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
            sock.settimeout(0.5)
            sock.connect(socket_path)
            sock.sendall(payload)
    except OSError:
        # Host socket may not be listening yet or workspace may be closed.
        pass


def is_editable_source(source) -> bool:
    try:
        role_name = (source.getRoleName() or "").strip().lower()
        if role_name in EDITABLE_ROLES:
            state_set = source.getState()
            if role_name == "terminal":
                return True
            if state_set is not None:
                import pyatspi  # type: ignore

                if state_set.contains(pyatspi.STATE_EDITABLE):
                    return True
            return role_name in {"entry", "password text", "search text"}
    except Exception:
        return False
    return False


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="FedoraFlow AT-SPI2 IME focus watcher")
    parser.add_argument("--socket", default="/tmp/ime.sock", help="Host Unix domain socket path")
    parser.add_argument("--send-test", choices=("SHOW", "HIDE"), help="Send a single test signal and exit")
    args = parser.parse_args(argv)

    if args.send_test:
        send_ime_signal(args.socket, args.send_test)
        return 0

    try:
        import pyatspi  # type: ignore
    except ImportError:
        print("[fedoraflow-ime] python3-pyatspi not installed; automatic IME disabled.", file=sys.stderr)
        return 0

    last_state = {"visible": False}

    def on_focus_event(event) -> None:
        try:
            focused = bool(event.detail1) if "state-changed:focused" in event.type else True
            editable = focused and is_editable_source(event.source)
            if editable and not last_state["visible"]:
                last_state["visible"] = True
                send_ime_signal(args.socket, "SHOW")
            elif not editable and last_state["visible"] and event.type.startswith("focus:"):
                last_state["visible"] = False
                send_ime_signal(args.socket, "HIDE")
        except Exception:
            pass

    try:
        pyatspi.Registry.registerEventListener(on_focus_event, "object:state-changed:focused")
        pyatspi.Registry.registerEventListener(on_focus_event, "focus:")
        pyatspi.Registry.start()
    except Exception as exc:
        print(f"[fedoraflow-ime] AT-SPI listener stopped: {exc}", file=sys.stderr)
        return 0
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
