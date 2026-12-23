#!/usr/bin/env python3
"""Minimal VLESS-over-WebSocket probe for quick logic validation.

Usage: python3 prototype/vless_ws_probe.py pool.json [count]
Validates real node connectivity and HTTP TTFB without Android/Xray.
"""
import base64
import json
import os
import socket
import ssl
import struct
import sys
import time
import uuid


def recv_exact(sock, n):
    data = bytearray()
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            raise EOFError("connection closed")
        data.extend(chunk)
    return bytes(data)


def ws_send(sock, payload, opcode=2):
    mask = os.urandom(4)
    header = bytearray([0x80 | opcode])
    n = len(payload)
    if n < 126:
        header.append(0x80 | n)
    elif n < 65536:
        header.append(0x80 | 126)
        header.extend(struct.pack(">H", n))
    else:
        header.append(0x80 | 127)
        header.extend(struct.pack(">Q", n))
    header.extend(mask)
    masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    sock.sendall(bytes(header) + masked)


def ws_recv(sock, timeout=10.0):
    sock.settimeout(timeout)
    while True:
        b1, b2 = recv_exact(sock, 2)
        opcode = b1 & 0x0F
        masked = b2 & 0x80
        length = b2 & 0x7F
        if length == 126:
            length = struct.unpack(">H", recv_exact(sock, 2))[0]
        elif length == 127:
            length = struct.unpack(">Q", recv_exact(sock, 8))[0]
        mask = recv_exact(sock, 4) if masked else b""
        payload = recv_exact(sock, length) if length else b""
        if masked:
            payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        if opcode == 9:  # ping
            ws_send(sock, payload, opcode=10)
            continue
        if opcode == 8:
            raise EOFError("websocket closed")
        return payload


def probe_node(node, host="connectivitycheck.gstatic.com", port=80, path="/generate_204", timeout=10.0):
    t0 = time.perf_counter()
    raw = socket.create_connection((node["server"], node["port"]), timeout=timeout)
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    sni = node.get("servername") or node.get("sni") or node["server"]
    sock = ctx.wrap_socket(raw, server_hostname=sni)
    t_tls = time.perf_counter()
    ws_key = base64.b64encode(os.urandom(16)).decode()
    ws_path = node.get("wsPath") or node.get("path") or "/"
    ws_host = node.get("wsHeaders", {}).get("Host") or sni
    upgrade = (
        f"GET {ws_path} HTTP/1.1\r\n"
        f"Host: {ws_host}\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {ws_key}\r\n"
        "Sec-WebSocket-Version: 13\r\n\r\n"
    )
    sock.sendall(upgrade.encode())
    resp = b""
    while b"\r\n\r\n" not in resp:
        chunk = sock.recv(4096)
        if not chunk:
            raise EOFError("handshake closed")
        resp += chunk
    if b" 101 " not in resp.split(b"\r\n", 1)[0]:
        raise RuntimeError("ws handshake failed: " + resp.split(b"\r\n", 1)[0].decode(errors="replace"))
    t_ws = time.perf_counter()

    uid = uuid.UUID(node["uuid"]).bytes
    host_b = host.encode()
    vless = (
        bytes([0]) + uid + bytes([0]) + bytes([1])
        + struct.pack(">H", port)
        + bytes([2]) + bytes([len(host_b)]) + host_b
    )
    http = f"GET {path} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode()
    ws_send(sock, vless + http, opcode=2)

    data = b""
    first_frame_at = None
    while b"\r\n\r\n" not in data:
        frame = ws_recv(sock, timeout)
        if first_frame_at is None:
            first_frame_at = time.perf_counter()
        if len(data) == 0 and len(frame) >= 2:
            # VLESS response header: version(1) + addons_len(1) + addons
            addons_len = frame[1]
            frame = frame[2 + addons_len:]
        data += frame
    t_http = time.perf_counter()
    status = data.split(b"\r\n", 1)[0].decode(errors="replace")
    sock.close()
    return {
        "tls_ms": round((t_tls - t0) * 1000, 1),
        "ws_ms": round((t_ws - t_tls) * 1000, 1),
        "ttfb_ms": round((t_http - t0) * 1000, 1),
        "status": status,
    }


def main():
    pool_file = sys.argv[1] if len(sys.argv) > 1 else "/var/tmp/opencode/pool_edge.json"
    count = int(sys.argv[2]) if len(sys.argv) > 2 else 5
    pool = json.load(open(pool_file))
    for node in pool["nodes"][:count]:
        name = f"{node['name']} {node['server']}:{node['port']}"
        try:
            result = probe_node(node)
            print(f"OK  {name}  {result}")
        except Exception as e:
            print(f"ERR {name}  {type(e).__name__}: {e}")


if __name__ == "__main__":
    main()
