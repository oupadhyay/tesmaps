#!/usr/bin/env python3
"""
Puts the head unit certificate that Android Auto wants into ~/.tesmaps/headunit, as tools/fetch-aa-identity.ps1 does on
the PC. Same source: the pair that the aasdk project publishes, from one fixed commit. It belongs to a third party: keep
it out of git and use it only with your own phone. Prints no key.
"""
import base64
import os
import re
import subprocess
import textwrap
import urllib.request
from pathlib import Path

SOURCE = "https://raw.githubusercontent.com/opencardev/aasdk/9bf6adf933665dee26532201719fac14a047ccf1/cert/"
target = Path.home() / ".tesmaps/headunit"


def openssl(*args, data=None):
    return subprocess.run(["openssl", *args], input=data, check=True, capture_output=True, text=True).stdout


cert, key = (urllib.request.urlopen(SOURCE + name).read().decode() for name in ("headunit.crt", "headunit.key"))
# The published file splits its Base64 padding over two lines, which OpenSSL and Java refuse.
der = base64.b64decode(re.sub(r"-----[A-Z ]+-----|\s", "", cert))
cert = "-----BEGIN CERTIFICATE-----\n" + "\n".join(textwrap.wrap(base64.b64encode(der).decode(), 64)) + "\n-----END CERTIFICATE-----\n"
key = openssl("pkcs8", "-topk8", "-nocrypt", data=key)
if openssl("x509", "-noout", "-pubkey", data=cert) != openssl("pkey", "-pubout", data=key):
    raise SystemExit("The downloaded key does not belong to the certificate.")
target.mkdir(parents=True, exist_ok=True)
target.chmod(0o700)
for name, text in (("headunit.crt", cert), ("headunit.key", key)):
    file = os.open(target / name, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    os.write(file, text.encode())
    os.close(file)
print(f"Installed in {target}. " + openssl("x509", "-noout", "-issuer", "-enddate", data=cert).replace("\n", ". "))
