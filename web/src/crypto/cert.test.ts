import { X509Certificate } from "node:crypto";
import { p256 } from "@noble/curves/p256";
import { sha256 } from "@noble/hashes/sha2";
import { bytesToHex } from "@noble/hashes/utils";
import { describe, expect, it } from "vitest";
import {
  buildWebTransportCertHashes,
  CERT_EPOCH_SECONDS,
  epochForUnixSecs,
  generateDeterministicCert,
  normalizeSecret,
  P256_HALF_ORDER,
  P256_ORDER
} from "./cert.ts";

function parseDerSigRS(sigDer: Uint8Array): { r: bigint; s: bigint } {
  expect(sigDer[0]).toBe(0x30);
  let pos = 2;
  expect(sigDer[pos]).toBe(0x02);
  const rLen = sigDer[pos + 1]!;
  const rBytes = sigDer.subarray(pos + 2, pos + 2 + rLen);
  pos += 2 + rLen;
  expect(sigDer[pos]).toBe(0x02);
  const sLen = sigDer[pos + 1]!;
  const sBytes = sigDer.subarray(pos + 2, pos + 2 + sLen);
  expect(pos + 2 + sLen).toBe(sigDer.length);

  const toBigInt = (b: Uint8Array) =>
    b.reduce((acc, v) => (acc << 8n) | BigInt(v), 0n);
  return { r: toBigInt(rBytes), s: toBigInt(sBytes) };
}

describe("deterministic 13-day ECDSA P-256 certificate", () => {
  it("normalizes pairing secrets consistently", () => {
    expect(normalizeSecret("  tes-maps 1! ")).toBe("TESMAPS1");
    expect(normalizeSecret("ab_cd-1234")).toBe("ABCD1234");
  });

  it("produces OpenSSL-verifiable X.509 v3 DER certificates for Golden Vectors 1 & 2", () => {
    const v1 = generateDeterministicCert("TESMAPS1", 1600, "9.9.0.1");
    const v2 = generateDeterministicCert("TESMAPS1", 1600, "127.0.0.1");

    // Log exact cross-language golden vectors for Rust comparison
    console.log(
      `GOLDEN VECTOR 1 (TESMAPS1, epoch=1600, ip=9.9.0.1):\n` +
        `  sha256(certDer) = ${v1.sha256Hex}\n` +
        `  tbsDer.length   = ${v1.tbsDer.length}\n` +
        `  certDer.length  = ${v1.certDer.length}\n` +
        `  pubKey65        = ${bytesToHex(v1.publicKey)}\n` +
        `  serial16        = ${bytesToHex(v1.serial)}\n` +
        `  sigDer          = ${bytesToHex(v1.signatureDer)}`
    );
    console.log(
      `GOLDEN VECTOR 2 (TESMAPS1, epoch=1600, ip=127.0.0.1):\n` +
        `  sha256(certDer) = ${v2.sha256Hex}\n` +
        `  tbsDer.length   = ${v2.tbsDer.length}\n` +
        `  certDer.length  = ${v2.certDer.length}\n` +
        `  pubKey65        = ${bytesToHex(v2.publicKey)}\n` +
        `  serial16        = ${bytesToHex(v2.serial)}\n` +
        `  sigDer          = ${bytesToHex(v2.signatureDer)}`
    );

    for (const [vec, expectedIp] of [
      [v1, "9.9.0.1"],
      [v2, "127.0.0.1"]
    ] as const) {
      // Exact TBSCertificate DER size invariant: 4B header + 270B body = 274B
      expect(vec.tbsDer.length).toBe(274);
      expect(vec.publicKey.length).toBe(65);
      expect(vec.publicKey[0]).toBe(0x04);
      expect(vec.serial.length).toBe(16);
      expect(vec.serial[0]! & 0xc0).toBe(0x40);
      expect(vec.sha256Hash.length).toBe(32);

      // Verify low-S normalization and noble ECDSA verification
      const { r, s } = parseDerSigRS(vec.signatureDer);
      expect(r > 0n && r < P256_ORDER).toBe(true);
      expect(s > 0n && s <= P256_HALF_ORDER).toBe(true);
      expect(
        p256.verify(vec.signatureDer, sha256(vec.tbsDer), vec.publicKey, {
          prehash: false,
          lowS: true
        })
      ).toBe(true);

      // Verify with Node.js OpenSSL X509Certificate parser & self-signature verifier
      const x509 = new X509Certificate(vec.certDer);
      expect(x509.subject).toBe("CN=tesmaps");
      expect(x509.issuer).toBe("CN=tesmaps");
      expect(x509.subjectAltName).toBe(`IP Address:${expectedIp}`);
      expect(x509.ca).toBe(false);
      expect(x509.keyUsage).toEqual(["1.3.6.1.5.5.7.3.1"]);
      expect(x509.verify(x509.publicKey)).toBe(true);

      // Verify OpenSSL SHA-256 fingerprint matches sha256Hex byte-for-byte
      const opensslFingerprint = x509.fingerprint256.replace(/:/g, "").toLowerCase();
      expect(opensslFingerprint).toBe(vec.sha256Hex);

      // Verify validity window is exact 13 days
      const validFromSecs = Math.floor(Date.parse(x509.validFrom) / 1000);
      const validToSecs = Math.floor(Date.parse(x509.validTo) / 1000);
      expect(validFromSecs).toBe(1600 * CERT_EPOCH_SECONDS);
      expect(validToSecs).toBe(1601 * CERT_EPOCH_SECONDS);
      expect(validToSecs - validFromSecs).toBe(CERT_EPOCH_SECONDS);
    }

    // Pin cross-language Golden Vectors 1 & 2 for regression protection
    expect(v1.sha256Hex).toBe(
      "e114053c394999393da1d8591ef86536df04e02d20db7fb35df62ce732768720"
    );
    expect(v2.sha256Hex).toBe(
      "b06dea2c2127acaddcfb28ee2978503ac69515c6a501517a70d4749d9f8ca6fc"
    );

    // Determinism across repeated calls & whitespace/case formatting
    const v1Again = generateDeterministicCert("  tes-maps-1 ", 1600, "9.9.0.1");
    expect(v1Again.sha256Hex).toBe(v1.sha256Hex);
    expect(bytesToHex(v1Again.certDer)).toBe(bytesToHex(v1.certDer));
    expect(v1.sha256Hex).not.toBe(v2.sha256Hex);
  });

  it("builds 3-epoch WebTransport serverCertificateHashes [epoch, epoch-1, epoch+1]", () => {
    const unixSecs = 1600 * CERT_EPOCH_SECONDS + 12_345;
    expect(epochForUnixSecs(unixSecs)).toBe(1600);

    const bundle = buildWebTransportCertHashes("TESMAPS1", "9.9.0.1", unixSecs);
    expect(bundle.epoch).toBe(1600);
    expect(bundle.hashes).toHaveLength(3);
    expect(bundle.hashes.map((h) => h.algorithm)).toEqual([
      "sha-256",
      "sha-256",
      "sha-256"
    ]);
    expect(bytesToHex(bundle.hashes[0]!.value)).toBe(
      generateDeterministicCert("TESMAPS1", 1600, "9.9.0.1").sha256Hex
    );
    expect(bytesToHex(bundle.hashes[1]!.value)).toBe(
      generateDeterministicCert("TESMAPS1", 1599, "9.9.0.1").sha256Hex
    );
    expect(bytesToHex(bundle.hashes[2]!.value)).toBe(
      generateDeterministicCert("TESMAPS1", 1601, "9.9.0.1").sha256Hex
    );
  });

  it("rejects malformed IPs and empty secrets", () => {
    expect(() => generateDeterministicCert("   --- ", 1600, "9.9.0.1")).toThrow();
    expect(() => generateDeterministicCert("TESMAPS1", 1600, "9.9.0.256")).toThrow();
    expect(() => generateDeterministicCert("TESMAPS1", 1600, "9.9.01.1")).toThrow();
    expect(() => generateDeterministicCert("TESMAPS1", 1600, "example.com")).toThrow();
  });
});
