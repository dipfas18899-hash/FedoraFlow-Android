#!/usr/bin/env bash
set -euo pipefail

# FedoraFlow Guest Camera Bridge Helper
#
# Reads the on-demand HTTP multipart/x-mixed-replace MJPEG stream served by Android's
# CameraMjpegBridge at /tmp/camera.sock (boundary: --fedoraflow) and provides quick
# probe, snapshot, viewer, and v4l2loopback piping helpers.
#
# Note on PRoot vs AVF:
# - Inside Mode B (PRoot), Android's kernel does not expose v4l2loopback /dev/video* nodes.
#   Use `--probe`, `--save`, `--pipe`, or `--viewer` (ffplay) directly against /tmp/camera.sock.
# - Inside Mode A (AVF VM) or a host kernel with v4l2loopback loaded, `--v4l2 /dev/video0`
#   pipes the live MJPEG frames into a virtual V4L2 camera device via ffmpeg.

SOCK_PATH="${FEDORAFLOW_CAMERA_SOCK:-/tmp/camera.sock}"
MODE="--probe"
ARG=""

usage() {
  cat <<EOF
Usage: $(basename "$0") [--socket PATH] [--probe | --save OUT.jpg | --pipe | --viewer | --v4l2 [DEVICE]]

Options:
  --socket PATH       Unix domain socket path (default: ${SOCK_PATH})
  --probe             Connect, validate HTTP header + one MJPEG JPEG frame, print info (default)
  --save OUT.jpg      Capture a single JPEG frame from camera.sock to OUT.jpg
  --pipe              Stream raw multipart MJPEG chunks (after HTTP header) to stdout
  --viewer            Open live preview in ffplay (requires ffmpeg/ffplay)
  --v4l2 [DEVICE]     Feed MJPEG into a v4l2loopback device (default: /dev/video0)
  --help              Show this help text

Examples:
  $(basename "$0") --probe
  $(basename "$0") --save /tmp/frame.jpg
  $(basename "$0") --pipe | ffplay -f mpjpeg -i -
  $(basename "$0") --v4l2 /dev/video0
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --socket)
      SOCK_PATH="${2:?missing path for --socket}"
      shift 2
      ;;
    --probe|--pipe|--viewer)
      MODE="$1"
      shift
      ;;
    --save)
      MODE="$1"
      ARG="${2:?missing output file for --save}"
      shift 2
      ;;
    --v4l2)
      MODE="$1"
      if [[ $# -ge 2 && "${2}" != --* ]]; then
        ARG="$2"
        shift 2
      else
        ARG="/dev/video0"
        shift
      fi
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

if [[ ! -S "${SOCK_PATH}" ]]; then
  echo "ERROR: Camera socket not found or not a Unix socket: ${SOCK_PATH}" >&2
  echo "Enable the Camera Bridge in FedoraFlow Telemetry first." >&2
  exit 1
fi

run_python_reader() {
  python3 - "$1" "$2" "$3" <<'PYEOF'
import socket
import sys

mode = sys.argv[1]
sock_path = sys.argv[2]
out_path = sys.argv[3]


def read_line(sock_file):
    line = sock_file.readline()
    if not line:
        raise EOFError("Unexpected EOF from camera socket")
    return line


def skip_http_headers(sock_file):
    headers = []
    first = read_line(sock_file)
    if first.startswith(b"HTTP/"):
        headers.append(first.decode("ascii", errors="replace").strip())
        while True:
            line = read_line(sock_file)
            if line in (b"\r\n", b"\n"):
                break
            headers.append(line.decode("ascii", errors="replace").strip())
        return headers, b""
    return headers, first


def read_one_frame(sock_file, buffered=b""):
    while True:
        line = buffered if buffered else read_line(sock_file)
        buffered = b""
        if line.startswith(b"--"):
            boundary = line.decode("ascii", errors="replace").strip()
            break
    content_length = None
    content_type = ""
    while True:
        line = read_line(sock_file)
        if line in (b"\r\n", b"\n"):
            break
        text = line.decode("ascii", errors="replace").strip()
        lower = text.lower()
        if lower.startswith("content-length:"):
            content_length = int(text.split(":", 1)[1].strip())
        elif lower.startswith("content-type:"):
            content_type = text.split(":", 1)[1].strip()
    if content_length is None or content_length <= 0:
        raise ValueError("Missing or invalid Content-Length in MJPEG chunk")
    jpeg = sock_file.read(content_length)
    if len(jpeg) != content_length:
        raise EOFError(f"Short JPEG read: got {len(jpeg)} of {content_length} bytes")
    # Consume optional trailing CRLF
    return boundary, content_type, jpeg


with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
    s.settimeout(8.0)
    s.connect(sock_path)
    s.settimeout(8.0 if mode != "--pipe" else None)
    f = s.makefile("rb", buffering=0)
    headers, leftover = skip_http_headers(f)

    if mode == "--pipe":
        out = sys.stdout.buffer
        if leftover:
            out.write(leftover)
        while True:
            chunk = s.recv(65536)
            if not chunk:
                break
            out.write(chunk)
            out.flush()
    else:
        boundary, ctype, jpeg = read_one_frame(f, leftover)
        valid_jpeg = jpeg.startswith(b"\xff\xd8") and jpeg.endswith(b"\xff\xd9")
        if mode == "--save":
            with open(out_path, "wb") as dst:
                dst.write(jpeg)
            print(f"Saved {len(jpeg)} bytes ({ctype}, valid_jpeg={valid_jpeg}) to {out_path}")
        else:
            print(f"Connected to {sock_path}")
            if headers:
                print("HTTP:", " | ".join(headers))
            print(f"Boundary: {boundary} | Content-Type: {ctype} | Bytes: {len(jpeg)} | JPEG SOI/EOI OK: {valid_jpeg}")
        if not valid_jpeg:
            sys.exit(2)
PYEOF
}

case "${MODE}" in
  --probe)
    run_python_reader "--probe" "${SOCK_PATH}" ""
    ;;
  --save)
    run_python_reader "--save" "${SOCK_PATH}" "${ARG}"
    ;;
  --pipe)
    run_python_reader "--pipe" "${SOCK_PATH}" ""
    ;;
  --viewer)
    command -v ffplay >/dev/null 2>&1 || {
      echo "ERROR: ffplay not found. Install ffmpeg in Fedora: dnf install -y ffmpeg-free" >&2
      exit 1
    }
    exec bash -c '"$0" --socket "$1" --pipe | ffplay -loglevel warning -fflags nobuffer -f mpjpeg -i -' \
      "$0" "${SOCK_PATH}"
    ;;
  --v4l2)
    command -v ffmpeg >/dev/null 2>&1 || {
      echo "ERROR: ffmpeg not found. Install ffmpeg in Fedora: dnf install -y ffmpeg-free" >&2
      exit 1
    }
    if [[ ! -e "${ARG}" ]]; then
      echo "ERROR: V4L2 device not found: ${ARG}" >&2
      echo "v4l2loopback kernel support is required (typically unavailable in PRoot; use --viewer or --pipe instead)." >&2
      exit 1
    fi
    exec bash -c '"$0" --socket "$1" --pipe | ffmpeg -loglevel warning -f mpjpeg -i - -pix_fmt yuv420p -f v4l2 "$2"' \
      "$0" "${SOCK_PATH}" "${ARG}"
    ;;
esac
