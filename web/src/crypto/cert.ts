import { p256 } from "@noble/curves/p256";
import { sha256 } from "@noble/hashes/sha2";
import { bytesToHex, utf8ToBytes } from "@noble/hashes/utils";

/** 13 days in seconds (Chromium serverCertificateHashes requires <= 14 days). */
export const CERT_EPOCH_SECONDS = 13 * 86_400; // 1_123_200

/** NIST P-256 curve order n. */
export const P256_ORDER =
  0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551n;

export const P256_HALF_ORDER = P256_ORDER >> 1n;

export interface DeterministicCertResult {
  readonly secretNorm: string;
  readonly epoch: number;
  readonly ip: string;
  readonly notBeforeUnix: number;
  readonly notAfterUnix: number;
  readonly privateKey: Uint8Array;
  readonly publicKey: Uint8Array;
  readonly serial: Uint8Array;
  readonly tbsDer: Uint8Array;
  readonly signatureDer: Uint8Array;
  readonly certDer: Uint8Array;
  readonly sha256Hash: Uint8Array;
  readonly sha256Hex: string;
}

export interface WebTransportCertHash {
  readonly algorithm: "sha-256";
  readonly value: Uint8Array<ArrayBuffer>;
}

/** Normalize pairing code per locked cross-language contract. */
export function normalizeSecret(secret: string): string {
  return secret.trim().toUpperCase().replace(/[^A-Z0-9]/g, "");
}

/** Compute 13-day epoch index for a Unix timestamp in seconds. */
export function epochForUnixSecs(unixSecs: number): number {
  if (!Number.isFinite(unixSecs) || unixSecs < 0) {
    throw new RangeError(`Invalid unixSecs: ${unixSecs}`);
  }
  return Math.floor(unixSecs / CERT_EPOCH_SECONDS);
}

/** Parse dotted-quad IPv4 string into 4 raw octets. */
export function parseIpv4(ip: string): Uint8Array {
  const parts = ip.split(".");
  if (parts.length !== 4) {
    throw new Error(`Invalid IPv4 address: "${ip}"`);
  }
  const out = new Uint8Array(4);
  for (let i = 0; i < 4; i++) {
    const part = parts[i] ?? "";
    if (!/^\d{1,3}$/.test(part)) {
      throw new Error(`Invalid IPv4 octet "${part}" in "${ip}"`);
    }
    const val = Number(part);
    if (!Number.isInteger(val) || val < 0 || val > 255) {
      throw new Error(`IPv4 octet out of range "${part}" in "${ip}"`);
    }
    if (part.length > 1 && part.startsWith("0")) {
      throw new Error(`Non-canonical IPv4 octet "${part}" in "${ip}"`);
    }
    out[i] = val;
  }
  return out;
}

function concatBytes(...chunks: readonly Uint8Array[]): Uint8Array<ArrayBuffer> {
  let total = 0;
  for (const chunk of chunks) {
    total += chunk.length;
  }
  const out = new Uint8Array(new ArrayBuffer(total));
  let offset = 0;
  for (const chunk of chunks) {
    out.set(chunk, offset);
    offset += chunk.length;
  }
  return out;
}

function bytesToBigIntBE(bytes: Uint8Array): bigint {
  let acc = 0n;
  for (let i = 0; i < bytes.length; i++) {
    acc = (acc << 8n) | BigInt(bytes[i]!);
  }
  return acc;
}

function derEncodeLength(len: number): Uint8Array {
  if (len < 0x80) {
    return Uint8Array.of(len);
  }
  if (len <= 0xff) {
    return Uint8Array.of(0x81, len);
  }
  if (len <= 0xffff) {
    return Uint8Array.of(0x82, (len >> 8) & 0xff, len & 0xff);
  }
  throw new RangeError(`DER length too large: ${len}`);
}

function derTlv(tag: number, content: Uint8Array): Uint8Array {
  const lenBytes = derEncodeLength(content.length);
  return concatBytes(Uint8Array.of(tag), lenBytes, content);
}

function derSequence(items: readonly Uint8Array[]): Uint8Array {
  return derTlv(0x30, concatBytes(...items));
}

function derSet(items: readonly Uint8Array[]): Uint8Array {
  return derTlv(0x31, concatBytes(...items));
}

function derExplicitTag(tagNum: number, inner: Uint8Array): Uint8Array {
  return derTlv(0xa0 | tagNum, inner);
}

function derUnsignedInteger(bigEndianBytes: Uint8Array): Uint8Array {
  let start = 0;
  while (start < bigEndianBytes.length - 1 && bigEndianBytes[start] === 0) {
    start++;
  }
  const trimmed = bigEndianBytes.subarray(start);
  if ((trimmed[0] ?? 0) & 0x80) {
    return derTlv(0x02, concatBytes(Uint8Array.of(0x00), trimmed));
  }
  return derTlv(0x02, trimmed);
}

function derBitString(bytes: Uint8Array, unusedBits = 0): Uint8Array {
  return derTlv(0x03, concatBytes(Uint8Array.of(unusedBits), bytes));
}

function derOctetString(bytes: Uint8Array): Uint8Array {
  return derTlv(0x04, bytes);
}

function derBooleanTrue(): Uint8Array {
  return Uint8Array.of(0x01, 0x01, 0xff);
}

function derUtf8String(text: string): Uint8Array {
  return derTlv(0x0c, utf8ToBytes(text));
}

function derOid(arcs: readonly number[]): Uint8Array {
  if (arcs.length < 2) {
    throw new Error("OID must have at least 2 arcs");
  }
  const out: number[] = [arcs[0]! * 40 + arcs[1]!];
  for (let i = 2; i < arcs.length; i++) {
    let val = arcs[i]!;
    if (val === 0) {
      out.push(0);
      continue;
    }
    const base128: number[] = [];
    while (val > 0) {
      base128.push(val & 0x7f);
      val >>>= 7;
    }
    for (let j = base128.length - 1; j >= 0; j--) {
      out.push(j === 0 ? base128[j]! : base128[j]! | 0x80);
    }
  }
  return derTlv(0x06, Uint8Array.from(out));
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function derUtcTime(unixSecs: number): Uint8Array {
  const d = new Date(unixSecs * 1000);
  const year = d.getUTCFullYear();
  if (year < 1950 || year > 2049) {
    throw new RangeError(`UTCTime year out of RFC 5280 range (1950..2049): ${year}`);
  }
  const yy = pad2(year % 100);
  const mm = pad2(d.getUTCMonth() + 1);
  const dd = pad2(d.getUTCDate());
  const hh = pad2(d.getUTCHours());
  const mi = pad2(d.getUTCMinutes());
  const ss = pad2(d.getUTCSeconds());
  const ascii = `${yy}${mm}${dd}${hh}${mi}${ss}Z`;
  return derTlv(0x17, utf8ToBytes(ascii));
}

// Pre-encoded static OIDs & sub-structures
const OID_ECDSA_WITH_SHA256 = derOid([1, 2, 840, 10045, 4, 3, 2]);
const OID_EC_PUBLIC_KEY = derOid([1, 2, 840, 10045, 2, 1]);
const OID_PRIME256V1 = derOid([1, 2, 840, 10045, 3, 1, 7]);
const OID_COMMON_NAME = derOid([2, 5, 4, 3]);
const OID_BASIC_CONSTRAINTS = derOid([2, 5, 29, 19]);
const OID_KEY_USAGE = derOid([2, 5, 29, 15]);
const OID_EXT_KEY_USAGE = derOid([2, 5, 29, 37]);
const OID_SERVER_AUTH = derOid([1, 3, 6, 1, 5, 5, 7, 3, 1]);
const OID_SUBJECT_ALT_NAME = derOid([2, 5, 29, 17]);

// AlgorithmIdentifier: SEQUENCE { OID ecdsa-with-SHA256 } (NO NULL per RFC 5758)
const ALG_ID_ECDSA_SHA256 = derSequence([OID_ECDSA_WITH_SHA256]);

// Name: SEQUENCE { SET { SEQUENCE { OID 2.5.4.3, UTF8String "tesmaps" } } }
const NAME_CN_TESMAPS = derSequence([
  derSet([derSequence([OID_COMMON_NAME, derUtf8String("tesmaps")])])
]);

// Version: [0] EXPLICIT INTEGER 2 (X.509 v3) -> A0 03 02 01 02
const VERSION_V3 = derExplicitTag(0, Uint8Array.of(0x02, 0x01, 0x02));

// Static extensions 1..3
const EXT_BASIC_CONSTRAINTS = derSequence([
  OID_BASIC_CONSTRAINTS,
  derBooleanTrue(),
  derOctetString(derSequence([]))
]);

// keyUsage: critical=TRUE, OCTET STRING { BIT STRING 0x07 0x80 } (digitalSignature)
const EXT_KEY_USAGE = derSequence([
  OID_KEY_USAGE,
  derBooleanTrue(),
  derOctetString(Uint8Array.of(0x03, 0x02, 0x07, 0x80))
]);

// extKeyUsage: non-critical, OCTET STRING { SEQUENCE { OID serverAuth } }
const EXT_EXT_KEY_USAGE = derSequence([
  OID_EXT_KEY_USAGE,
  derOctetString(derSequence([OID_SERVER_AUTH]))
]);

function derivePrivateScalar(secretNorm: string, epoch: number, ip: string): Uint8Array {
  for (let ctr = 0; ctr <= 255; ctr++) {
    const preimage = `tesmaps-p256-key-v1|${secretNorm}|${epoch}|${ip}|${ctr}`;
    const digest = sha256(utf8ToBytes(preimage));
    const d = bytesToBigIntBE(digest);
    if (d >= 1n && d < P256_ORDER) {
      return digest;
    }
  }
  throw new Error("Failed to derive valid P-256 private scalar within 256 iterations");
}

function deriveSerial(secretNorm: string, epoch: number, ip: string): Uint8Array {
  const preimage = `tesmaps-serial-v1|${secretNorm}|${epoch}|${ip}`;
  const full = sha256(utf8ToBytes(preimage));
  const serial = full.slice(0, 16);
  serial[0] = (serial[0]! & 0x3f) | 0x40;
  return serial;
}

/**
 * Deterministically derive the 13-day ECDSA P-256 self-signed X.509 certificate
 * and its SHA-256 hash matching the Rust wtransport server byte-for-byte.
 */
export function generateDeterministicCert(
  secret: string,
  epoch: number,
  ip: string
): DeterministicCertResult {
  const secretNorm = normalizeSecret(secret);
  if (secretNorm.length === 0) {
    throw new Error("Pairing secret must contain at least one alphanumeric character");
  }
  if (!Number.isInteger(epoch) || epoch < 0) {
    throw new RangeError(`Epoch must be a non-negative integer, got ${epoch}`);
  }
  const ipClean = ip.trim();
  const ipv4Octets = parseIpv4(ipClean);

  const privateKey = derivePrivateScalar(secretNorm, epoch, ipClean);
  const publicKey = p256.getPublicKey(privateKey, false); // 65B uncompressed 0x04||X||Y
  const serial = deriveSerial(secretNorm, epoch, ipClean);

  const notBeforeUnix = epoch * CERT_EPOCH_SECONDS;
  const notAfterUnix = (epoch + 1) * CERT_EPOCH_SECONDS;

  const validity = derSequence([derUtcTime(notBeforeUnix), derUtcTime(notAfterUnix)]);

  const spki = derSequence([
    derSequence([OID_EC_PUBLIC_KEY, OID_PRIME256V1]),
    derBitString(publicKey, 0)
  ]);

  // subjectAltName: non-critical, OCTET STRING { SEQUENCE { [7] IMPLICIT OCTET STRING <4-byte IPv4> } }
  const extSan = derSequence([
    OID_SUBJECT_ALT_NAME,
    derOctetString(derSequence([derTlv(0x87, ipv4Octets)]))
  ]);

  const extensions = derExplicitTag(
    3,
    derSequence([EXT_BASIC_CONSTRAINTS, EXT_KEY_USAGE, EXT_EXT_KEY_USAGE, extSan])
  );

  const tbsDer = derSequence([
    VERSION_V3,
    derUnsignedInteger(serial),
    ALG_ID_ECDSA_SHA256,
    NAME_CN_TESMAPS,
    validity,
    NAME_CN_TESMAPS,
    spki,
    extensions
  ]);

  // RFC 6979 deterministic ECDSA-SHA256, low-S normalized, DER SEQUENCE { INTEGER r, INTEGER s }
  const tbsHash = sha256(tbsDer);
  const sig = p256.sign(tbsHash, privateKey, { lowS: true, prehash: false });
  const signatureDer = sig.toDERRawBytes();

  const certDer = derSequence([
    tbsDer,
    ALG_ID_ECDSA_SHA256,
    derBitString(signatureDer, 0)
  ]);

  const rawHash = sha256(certDer);
  const sha256Hash = new Uint8Array(new ArrayBuffer(32));
  sha256Hash.set(rawHash);

  return {
    secretNorm,
    epoch,
    ip: ipClean,
    notBeforeUnix,
    notAfterUnix,
    privateKey,
    publicKey,
    serial,
    tbsDer,
    signatureDer,
    certDer,
    sha256Hash,
    sha256Hex: bytesToHex(sha256Hash)
  };
}

/**
 * Compute `[hash(epoch), hash(epoch - 1), hash(epoch + 1)]` for WebTransport
 * `serverCertificateHashes` to tolerate clock skew across 13-day boundaries.
 */
export function buildWebTransportCertHashes(
  secret: string,
  ip: string,
  unixSecs = Math.floor(Date.now() / 1000)
): {
  readonly epoch: number;
  readonly current: DeterministicCertResult;
  readonly hashes: WebTransportCertHash[];
} {
  const epoch = epochForUnixSecs(unixSecs);
  const current = generateDeterministicCert(secret, epoch, ip);
  const prev = epoch > 0 ? generateDeterministicCert(secret, epoch - 1, ip) : null;
  const next = generateDeterministicCert(secret, epoch + 1, ip);

  const hashes: WebTransportCertHash[] = [
    { algorithm: "sha-256", value: toOwnedBuffer(current.sha256Hash) }
  ];
  if (prev) {
    hashes.push({ algorithm: "sha-256", value: toOwnedBuffer(prev.sha256Hash) });
  }
  hashes.push({ algorithm: "sha-256", value: toOwnedBuffer(next.sha256Hash) });

  return { epoch, current, hashes };
}

function toOwnedBuffer(src: Uint8Array): Uint8Array<ArrayBuffer> {
  const copy = new Uint8Array(new ArrayBuffer(src.byteLength));
  copy.set(src);
  return copy;
}
