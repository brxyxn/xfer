#!/usr/bin/env python3
"""Check the local Xfer listener without sending a token or any file data."""

import hashlib
import ipaddress
import os
import re
import socket
import ssl
import subprocess
import sys


def listener():
    result = subprocess.run(
        ["/usr/sbin/lsof", "-nP", "-a", "-c", "/^Xfer$/", "-i4TCP", "-sTCP:LISTEN", "-Fn"],
        capture_output=True, text=True, check=False,
    )
    addresses = re.findall(r"^n([0-9.]+|\*):([0-9]+)$", result.stdout, re.MULTILINE)
    if len(addresses) != 1:
        sys.exit("Expected one Xfer listener. Open one copy of Xfer with the QR code visible.")
    host, port = addresses[0]
    if host in ("*", "0.0.0.0"):
        ifconfig = subprocess.check_output(["/sbin/ifconfig"], text=True)
        hosts = set(re.findall(r"^en[0-9]+:.*?\n((?:[ \t].*\n)+)", ifconfig, re.MULTILINE))
        options = {ip for block in hosts for ip in re.findall(r"\binet ([0-9.]+)", block)}
        selected = os.environ.get("XFER_IP")
        if selected:
            options &= {selected}
        if len(options) != 1:
            sys.exit("Set XFER_IP to the IPv4 address displayed in Xfer diagnostics.")
        host = str(ipaddress.IPv4Address(options.pop()))
    return host, int(port)


def main():
    host, port = listener()
    if sys.argv[1:] == ["--endpoint"]:
        print(f"{host}:{port}")
        return
    print(f"Testing Xfer at {host}:{port}", flush=True)
    if not ssl.HAS_TLSv1_3:
        sys.exit("This Python runtime lacks TLS 1.3 support.")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    # Only inspect the local certificate. This probe never authenticates.
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    stage = "TCP connection"
    try:
        with socket.create_connection((host, port), timeout=6) as raw:
            print("TCP connected", flush=True)
            stage = "TLS handshake"
            with context.wrap_socket(raw) as secure:
                print(f"{secure.version()} negotiated using {secure.cipher()[0]}")
                print("Certificate SHA-256", hashlib.sha256(secure.getpeercert(True)).hexdigest())
    except OSError as exc:
        sys.exit(f"{stage} failed: {exc}")


if __name__ == "__main__":
    main()
