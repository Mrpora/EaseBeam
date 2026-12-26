#!/usr/bin/env python3
"""Serve a locally compiled EaseBeam codec pack APK over LAN with a one-time token.

Usage:
    python3 codec/serve_local.py [path/to/codecpack.apk] [--port 18890] [--ttl-sec 600]

This script never builds or downloads FFmpeg binaries; it only serves the APK you
compiled yourself (via codec/Dockerfile or codec/ffmpeg/build.sh) on your local network
for the EaseBeam Companion direct build to fetch and push to your TV.
"""
import argparse
import hashlib
import hmac
import http.server
import secrets
import socket
import sys
import threading
from pathlib import Path

DEFAULT_CANDIDATES = [
    Path("codec/pack/build/outputs/apk/release/codecpack-release.apk"),
    Path("codec/pack/build/outputs/apk/debug/codecpack-debug.apk"),
]


def primary_lan_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.0.2.1", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def make_handler(apk_path: Path, expected_token: str):
    expected_route = f"/{expected_token}/codecpack.apk"
    apk_size = apk_path.stat().st_size

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if not hmac.compare_digest(self.path, expected_route):
                self.send_response(404)
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Length", str(apk_size))
            self.send_header("Connection", "close")
            self.end_headers()
            with apk_path.open("rb") as f:
                for chunk in iter(lambda: f.read(65536), b""):
                    self.wfile.write(chunk)

        def log_message(self, format, *args):
            sys.stdout.write(f"[serve_local] {self.client_address[0]} {format % args}\n")

    return Handler


def main() -> int:
    parser = argparse.ArgumentParser(description="Serve user-built EaseBeam codecpack APK over LAN")
    parser.add_argument("apk", nargs="?", help="Path to compiled codecpack APK")
    parser.add_argument("--port", type=int, default=18890)
    parser.add_argument("--ttl-sec", type=int, default=600)
    args = parser.parse_args()

    apk_path = Path(args.apk) if args.apk else next((p for p in DEFAULT_CANDIDATES if p.exists()), None)
    if apk_path is None or not apk_path.exists():
        print("ERROR: 未找到已编译的解码包 APK。请先运行 codec/Dockerfile 或 codec/ffmpeg/build.sh。")
        return 1

    token = secrets.token_hex(6)
    ip = primary_lan_ip()
    digest = sha256_file(apk_path)
    url = f"http://{ip}:{args.port}/{token}/codecpack.apk"

    server = http.server.ThreadingHTTPServer(("0.0.0.0", args.port), make_handler(apk_path, token))
    timer = threading.Timer(args.ttl_sec, server.shutdown)
    timer.daemon = True
    timer.start()

    print("=== EaseBeam 解码包局域网临时服务 ===")
    print(f"文件:   {apk_path.resolve()}")
    print(f"大小:   {apk_path.stat().st_size} bytes")
    print(f"SHA256: {digest}")
    print(f"地址:   {url}")
    print(f"有效期: {args.ttl_sec} 秒（到期自动关闭，Ctrl+C 可提前停止）")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        timer.cancel()
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
