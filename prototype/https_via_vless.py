#!/usr/bin/env python3
"""Validate latency and HTTPS download throughput through VLESS WS TLS nodes using stdlib only."""
import base64
import ipaddress
import json
import os
import socket
import ssl
import struct
import sys
import time
import uuid

sys.path.insert(0, os.path.dirname(__file__))
from vless_ws_probe import ws_recv, ws_send


def open_vless_ws(node, target_host, target_port, timeout=15.0):
    raw = socket.create_connection((node["server"], node["port"]), timeout=timeout)
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    sock = ctx.wrap_socket(raw, server_hostname=node.get("servername") or node.get("sni") or node["server"])
    key = base64.b64encode(os.urandom(16)).decode()
    ws_path = node.get("wsPath") or "/"
    ws_host = node.get("wsHeaders", {}).get("Host") or node.get("servername")
    req = (
        f"GET {ws_path} HTTP/1.1\r\nHost: {ws_host}\r\nUpgrade: websocket\r\n"
        f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
    )
    sock.sendall(req.encode())
    resp = b""
    while b"\r\n\r\n" not in resp:
        chunk = sock.recv(4096)
        if not chunk:
            raise EOFError("websocket handshake closed")
        resp += chunk
    if b" 101 " not in resp.split(b"\r\n", 1)[0]:
        raise RuntimeError("ws handshake failed: " + resp.split(b"\r\n", 1)[0].decode(errors="replace"))
    uid = uuid.UUID(node["uuid"]).bytes
    try:
        ip = ipaddress.ip_address(target_host)
        addr = (bytes([1]) if ip.version == 4 else bytes([3])) + ip.packed
    except ValueError:
        host_b = target_host.encode()
        addr = bytes([2, len(host_b)]) + host_b
    vless = (
        bytes([0]) + uid + bytes([0]) + bytes([1])
        + struct.pack(">H", target_port) + addr
    )
    ws_send(sock, vless, opcode=2)
    return sock


class VlessReader:
    def __init__(self, sock, timeout):
        self.sock = sock
        self.timeout = timeout
        self.pending = b""
        self.first = True

    def read(self, size=65536):
        while not self.pending:
            frame = ws_recv(self.sock, self.timeout)
            if self.first:
                addons = frame[1] if len(frame) > 1 else 0
                frame = frame[2 + addons:]
                self.first = False
            if frame:
                self.pending += frame
        out, self.pending = self.pending[:size], self.pending[size:]
        return out


class WsTlsChannel:
    def __init__(self, reader, sock):
        self.reader = reader
        self.sock = sock
        self.incoming = ssl.MemoryBIO()
        self.outgoing = ssl.MemoryBIO()
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        self.sslobj = ctx.wrap_bio(self.incoming, self.outgoing, server_hostname=None)

    def flush(self):
        data = self.outgoing.read()
        if data:
            ws_send(self.sock, data, opcode=2)

    def handshake(self, server_hostname):
        self.sslobj = self.sslobj.context.wrap_bio(self.incoming, self.outgoing, server_hostname=server_hostname)
        while True:
            try:
                self.sslobj.do_handshake()
                self.flush()
                return
            except ssl.SSLWantReadError:
                self.flush()
                chunk = self.reader.read()
                if not chunk:
                    raise EOFError("tls closed during handshake")
                self.incoming.write(chunk)
            except ssl.SSLWantWriteError:
                self.flush()

    def sendall(self, data):
        view = memoryview(data)
        while view:
            try:
                n = self.sslobj.write(view)
                view = view[n:]
                self.flush()
            except ssl.SSLWantReadError:
                self.flush()
                chunk = self.reader.read()
                if not chunk:
                    raise EOFError("tls closed while writing")
                self.incoming.write(chunk)
            except ssl.SSLWantWriteError:
                self.flush()

    def recv(self, size=65536):
        while True:
            try:
                data = self.sslobj.read(size)
                if not data:
                    raise EOFError("tls eof")
                return data
            except ssl.SSLWantReadError:
                chunk = self.reader.read()
                if not chunk:
                    raise EOFError("tls eof")
                self.incoming.write(chunk)
            except ssl.SSLWantWriteError:
                self.flush()


def reset_callback(channel):
    pass


def probe_https_download(node, host, path, max_bytes=1_000_000, timeout=25.0):
    t0 = time.perf_counter()
    sock = open_vless_ws(node, host, 443, timeout)
    t_vless = time.perf_counter()
    reader = VlessReader(sock, timeout)
    tls = WsTlsChannel(reader, sock)
    tls.handshake(host)
    t_tls = time.perf_counter()
    req = f"GET {path} HTTP/1.1\r\nHost: {host}\r\nUser-Agent: vapk-probe/0.1\r\nConnection: close\r\n\r\n".encode()
    tls.sendall(req)
    buf = b""
    first_at = None
    body = 0
    header_end = None
    status = ""
    while body < max_bytes:
        try:
            chunk = tls.recv(32768)
        except EOFError:
            break
        if first_at is None:
            first_at = time.perf_counter()
        buf += chunk
        if header_end is None and b"\r\n\r\n" in buf:
            header_end = buf.index(b"\r\n\r\n") + 4
            status = buf.split(b"\r\n", 1)[0].decode(errors="replace")
            body = len(buf) - header_end
        elif header_end is not None:
            body += len(chunk)
        else:
            body += len(chunk)
        if header_end is None:
            body = 0
        else:
            body = len(buf) - header_end
    t_done = time.perf_counter()
    sock.close()
    return {
        "connect_ms": round((t_vless - t0) * 1000),
        "tls_ms": round((t_tls - t_vless) * 1000),
        "ttfb_ms": round((first_at - t0) * 1000) if first_at else None,
        "status": status,
        "bytes": body,
        "total_ms": round((t_done - t0) * 1000),
        "speed_mbps": round(body * 8 / ((t_done - (first_at or t0)) * 1e6), 2) if body else 0,
    }


if __name__ == "__main__":
    pool_file = sys.argv[1] if len(sys.argv) > 1 else "/var/tmp/opencode/pool_edge.json"
    count = int(sys.argv[2]) if len(sys.argv) > 2 else 2
    pool = json.load(open(pool_file))
    for i, node in enumerate(pool["nodes"][:count]):
        print("NODE", i, node["name"], node["server"], node["port"])
        for label, host, path in [
            ("204", "www.gstatic.com", "/generate_204"),
            ("1MB", "proof.ovh.net", "/files/1Mb.dat"),
        ]:
            try:
                print(" ", label, probe_https_download(node, host, path, 1_000_000, 25.0))
            except Exception as e:
                print(" ", label, "ERR", type(e).__name__, e)
