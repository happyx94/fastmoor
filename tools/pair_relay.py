#!/usr/bin/env python3
"""Interop test: real `adb pair` (host client, ALICE) <-> our Kotlin pairing code (BOB) .

pyOpenSSL plays adbd's TLS 1.3 server and exports the 64-byte keying material ("adb-label\\0");
the Kotlin JVM oracle (tools/jvm_test.sh oracle) does SPAKE2 + HKDF + AES-GCM. If `adb pair` prints
"Successfully paired", our SPAKE2/AEAD/framing/EKM-label handling is byte-compatible with AOSP adb.

usage: build/venv/bin/python (needs pyOpenSSL: python3 -m venv build/venv && build/venv/bin/pip install pyOpenSSL) tools/pair_relay.py [code]
"""
import os, shutil, socket, struct, subprocess, sys, threading, time, datetime

from OpenSSL import SSL, crypto

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ADB = os.environ.get("ADB") or shutil.which("adb") or "adb"
CODE = sys.argv[1] if len(sys.argv) > 1 else "%06d" % (int.from_bytes(os.urandom(3), "big") % 1000000)


def make_cert():
    k = crypto.PKey(); k.generate_key(crypto.TYPE_RSA, 2048)
    c = crypto.X509(); c.get_subject().CN = "adbd-sim"; c.set_serial_number(1)
    c.gmtime_adj_notBefore(0); c.gmtime_adj_notAfter(3600); c.set_issuer(c.get_subject()); c.set_pubkey(k); c.sign(k, "sha256")
    return k, c


def recv_exact(conn, n):
    buf = b""
    while len(buf) < n:
        try:
            chunk = conn.recv(n - len(buf))
        except SSL.WantReadError:
            time.sleep(0.01); continue
        if not chunk:
            raise EOFError("peer closed after %d/%d bytes" % (len(buf), n))
        buf += chunk
    return buf


def read_packet(conn):
    h = recv_exact(conn, 6)
    ver, typ, n = h[0], h[1], struct.unpack(">I", h[2:])[0]
    return ver, typ, recv_exact(conn, n)


def main():
    key, cert = make_cert()
    ctx = SSL.Context(SSL.TLS_METHOD)
    ctx.set_min_proto_version(SSL.TLS1_3_VERSION); ctx.set_max_proto_version(SSL.TLS1_3_VERSION)
    ctx.use_privatekey(key); ctx.use_certificate(cert)
    ctx.set_verify(SSL.VERIFY_PEER, lambda *a: True)  # adb client presents its cert; accept any (like adbd pairing)
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0)); srv.listen(1)
    port = srv.getsockname()[1]
    oracle = subprocess.Popen(["bash", os.path.join(ROOT, "tools/jvm_test.sh"), "oracle"], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, text=True, bufsize=1)

    def ask(line):
        oracle.stdin.write(line + "\n"); oracle.stdin.flush()
        return oracle.stdout.readline().strip()

    result = {}

    def run_adb():
        env = dict(os.environ, ADB_MDNS_OPENSCREEN="0")
        p = subprocess.run([ADB, "pair", "127.0.0.1:%d" % port, CODE], capture_output=True, text=True, timeout=60, env=env)
        result["adb"] = (p.returncode, (p.stdout + p.stderr).strip())

    t = threading.Thread(target=run_adb); t.start()
    s, _ = srv.accept()
    conn = SSL.Connection(ctx, s); conn.set_accept_state(); conn.do_handshake()
    ekm = conn.export_keying_material(b"adb-label\x00", 64)
    oracle.stdin.write("EKM %s\nCODE %s\n" % (ekm.hex(), CODE)); oracle.stdin.flush()
    ver, typ, payload = read_packet(conn)
    print("client SPAKE2 msg: ver=%d type=%d len=%d" % (ver, typ, len(payload)))
    r = ask("SPAKE " + payload.hex())
    assert r.startswith("BOB "), r
    bob = bytes.fromhex(r[4:])
    conn.sendall(bytes([1, 0]) + struct.pack(">I", len(bob)) + bob)
    ver, typ, payload = read_packet(conn)
    print("client PeerInfo: type=%d len=%d" % (typ, len(payload)))
    r = ask("DEC " + payload.hex())
    print("oracle decrypt:", r[:90])
    ok_dec = r.startswith("PEER 0 ")
    r = ask("ENC")
    ct = bytes.fromhex(r[3:])
    conn.sendall(bytes([1, 1]) + struct.pack(">I", len(ct)) + ct)
    t.join(70)
    ask("QUIT") if oracle.poll() is None else None
    rc, out = result.get("adb", (None, "no result"))
    print("adb pair rc=%s output: %s" % (rc, out))
    ok = ok_dec and rc == 0 and "Successfully paired" in out
    print("INTEROP", "PASS" if ok else "FAIL", "code=%s decrypted_client_key=%s adb_says_paired=%s" % (CODE, ok_dec, "Successfully paired" in out))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
