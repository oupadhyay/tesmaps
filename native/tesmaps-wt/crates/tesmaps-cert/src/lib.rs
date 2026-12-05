use p256::ecdsa::signature::Signer;
use p256::ecdsa::{Signature, SigningKey};
use sha2::{Digest, Sha256};
use std::fmt;
use std::net::Ipv4Addr;
use std::time::{SystemTime, UNIX_EPOCH};

/// Fixed 13-day validity window (`13 * 86_400 = 1_123_200` seconds), strictly <= 14 days
/// as required by W3C WebTransport `serverCertificateHashes`.
pub const EPOCH_DURATION_SECS: u64 = 13 * 86_400;

const OID_ECDSA_WITH_SHA256: &[u8] = &[0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02];
const OID_EC_PUBLIC_KEY: &[u8] = &[0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01];
const OID_PRIME256V1: &[u8] = &[0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07];
const OID_COMMON_NAME: &[u8] = &[0x55, 0x04, 0x03];
const OID_BASIC_CONSTRAINTS: &[u8] = &[0x55, 0x1D, 0x13];
const OID_KEY_USAGE: &[u8] = &[0x55, 0x1D, 0x0F];
const OID_EXT_KEY_USAGE: &[u8] = &[0x55, 0x1D, 0x25];
const OID_SERVER_AUTH: &[u8] = &[0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01];
const OID_SUBJECT_ALT_NAME: &[u8] = &[0x55, 0x1D, 0x11];

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CertError {
    InvalidIpv4(String),
    KeyDerivationExhausted,
    DateOutOfUtcTimeRange(i64),
}

impl fmt::Display for CertError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            CertError::InvalidIpv4(ip) => write!(f, "invalid IPv4 address: {ip}"),
            CertError::KeyDerivationExhausted => {
                write!(f, "failed to derive valid P-256 scalar within 256 counters")
            }
            CertError::DateOutOfUtcTimeRange(year) => {
                write!(f, "year {year} outside ASN.1 UTCTime range (1950..=2049)")
            }
        }
    }
}

impl std::error::Error for CertError {}

#[derive(Debug, Clone)]
pub struct GeneratedCert {
    pub secret_norm: String,
    pub epoch: u64,
    pub not_before_unix: u64,
    pub not_after_unix: u64,
    pub ip: Ipv4Addr,
    pub serial: [u8; 16],
    pub private_scalar: [u8; 32],
    pub public_key_uncompressed: [u8; 65],
    pub tbs_der: Vec<u8>,
    pub signature_der: Vec<u8>,
    pub cert_der: Vec<u8>,
    pub pkcs8_key_der: Vec<u8>,
    pub sha256_hash: [u8; 32],
}

impl GeneratedCert {
    pub fn sha256_hex(&self) -> String {
        hex_lower(&self.sha256_hash)
    }

    pub fn public_key_hex(&self) -> String {
        hex_lower(&self.public_key_uncompressed)
    }
}

/// Normalizes a pairing secret identically to JS:
/// `secret.trim().toUpperCase().replace(/[^A-Z0-9]/g, "")`.
pub fn normalize_secret(secret: &str) -> String {
    secret
        .trim()
        .to_uppercase()
        .chars()
        .filter(|c| c.is_ascii_uppercase() || c.is_ascii_digit())
        .collect()
}

pub fn epoch_for_unix_secs(unix_secs: u64) -> u64 {
    unix_secs / EPOCH_DURATION_SECS
}

pub fn current_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

pub fn current_epoch() -> u64 {
    epoch_for_unix_secs(current_unix_secs())
}

pub fn hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0F) as usize] as char);
    }
    out
}

/// Generates the deterministic 13-day ECDSA P-256 X.509 v3 DER certificate,
/// PKCS#8 v1 private key DER, and SHA-256 fingerprint for `(secret, epoch, ip)`.
pub fn generate_cert_str_ip(
    secret: &str,
    epoch: u64,
    ip: &str,
) -> Result<GeneratedCert, CertError> {
    let ipv4: Ipv4Addr = ip
        .trim()
        .parse()
        .map_err(|_| CertError::InvalidIpv4(ip.to_string()))?;
    generate_cert(secret, epoch, ipv4)
}

/// Generates `[epoch, epoch - 1, epoch + 1]` certs for WebTransport rollover tolerance.
pub fn generate_epoch_window(
    secret: &str,
    center_epoch: u64,
    ip: Ipv4Addr,
) -> Result<[GeneratedCert; 3], CertError> {
    let cur = generate_cert(secret, center_epoch, ip)?;
    let prev = generate_cert(secret, center_epoch.saturating_sub(1), ip)?;
    let next = generate_cert(secret, center_epoch.saturating_add(1), ip)?;
    Ok([cur, prev, next])
}

pub fn generate_cert(secret: &str, epoch: u64, ip: Ipv4Addr) -> Result<GeneratedCert, CertError> {
    let secret_norm = normalize_secret(secret);
    let ip_str = ip.to_string();

    // 1. Derive private scalar d (32B BE): first ctr in 0..=255 where 1 <= d < n.
    let (signing_key, private_scalar) = derive_signing_key(&secret_norm, epoch, &ip_str)?;

    // Uncompressed SEC1 public key: 0x04 || X || Y (65 bytes).
    let encoded_point = signing_key.verifying_key().to_encoded_point(false);
    let pub_slice = encoded_point.as_bytes();
    debug_assert_eq!(pub_slice.len(), 65);
    debug_assert_eq!(pub_slice[0], 0x04);
    let mut public_key_uncompressed = [0u8; 65];
    public_key_uncompressed.copy_from_slice(pub_slice);

    // 2. Deterministic 16-byte positive serial number.
    let serial_input = format!("tesmaps-serial-v1|{secret_norm}|{epoch}|{ip_str}");
    let serial_digest = Sha256::digest(serial_input.as_bytes());
    let mut serial = [0u8; 16];
    serial.copy_from_slice(&serial_digest[..16]);
    serial[0] = (serial[0] & 0x3F) | 0x40;

    // 3. Validity window encoded as ASN.1 UTCTime.
    let not_before_unix = epoch
        .checked_mul(EPOCH_DURATION_SECS)
        .ok_or(CertError::DateOutOfUtcTimeRange(i64::MAX))?;
    let not_after_unix = (epoch.saturating_add(1))
        .checked_mul(EPOCH_DURATION_SECS)
        .ok_or(CertError::DateOutOfUtcTimeRange(i64::MAX))?;
    let not_before_utc = unix_secs_to_utctime(not_before_unix)?;
    let not_after_utc = unix_secs_to_utctime(not_after_unix)?;

    // 4. Build TBSCertificate DER.
    let tbs_der = build_tbs_certificate(
        &serial,
        &not_before_utc,
        &not_after_utc,
        &public_key_uncompressed,
        ip.octets(),
    );

    // 5. Sign TBSCertificate with RFC 6979 deterministic ECDSA-SHA256, low-S normalized, DER.
    let raw_sig: Signature = signing_key.sign(&tbs_der);
    let low_s_sig: Signature = raw_sig.normalize_s().unwrap_or(raw_sig);
    let signature_der = low_s_sig.to_der().as_bytes().to_vec();

    // 6. Final Certificate DER: SEQUENCE { tbsDer, sigAlg, BIT STRING (0x00 || sigDer) }.
    let sig_alg = build_ecdsa_sha256_alg_id();
    let sig_bit_string = der_bit_string(0x00, &signature_der);
    let mut cert_body = Vec::with_capacity(tbs_der.len() + sig_alg.len() + sig_bit_string.len());
    cert_body.extend_from_slice(&tbs_der);
    cert_body.extend_from_slice(&sig_alg);
    cert_body.extend_from_slice(&sig_bit_string);
    let cert_der = der_sequence(&cert_body);

    // 7. SHA-256 fingerprint of final DER cert.
    let sha256_hash: [u8; 32] = Sha256::digest(&cert_der).into();

    // 8. RFC 5958 PKCS#8 v1 private key DER (strict `ring`-compatible encoding).
    let pkcs8_key_der = build_pkcs8_ec_private_key(&private_scalar, &public_key_uncompressed);

    Ok(GeneratedCert {
        secret_norm,
        epoch,
        not_before_unix,
        not_after_unix,
        ip,
        serial,
        private_scalar,
        public_key_uncompressed,
        tbs_der,
        signature_der,
        cert_der,
        pkcs8_key_der,
        sha256_hash,
    })
}

fn derive_signing_key(
    secret_norm: &str,
    epoch: u64,
    ip_str: &str,
) -> Result<(SigningKey, [u8; 32]), CertError> {
    for ctr in 0u16..=255 {
        let input = format!("tesmaps-p256-key-v1|{secret_norm}|{epoch}|{ip_str}|{ctr}");
        let digest: [u8; 32] = Sha256::digest(input.as_bytes()).into();
        // `SigningKey::from_slice` checks 1 <= d < n without modular reduction.
        if let Ok(key) = SigningKey::from_slice(&digest) {
            return Ok((key, digest));
        }
    }
    Err(CertError::KeyDerivationExhausted)
}

fn build_ecdsa_sha256_alg_id() -> Vec<u8> {
    der_sequence(&der_oid(OID_ECDSA_WITH_SHA256))
}

fn build_cn_tesmaps_name() -> Vec<u8> {
    let mut atv = Vec::new();
    atv.extend_from_slice(&der_oid(OID_COMMON_NAME));
    atv.extend_from_slice(&der_tlv(0x0C, b"tesmaps")); // UTF8String "tesmaps"
    let rdn = der_tlv(0x31, &der_sequence(&atv)); // SET { SEQUENCE { OID, UTF8String } }
    der_sequence(&rdn)
}

fn build_spki(pub_key_65: &[u8; 65]) -> Vec<u8> {
    let mut alg_body = Vec::new();
    alg_body.extend_from_slice(&der_oid(OID_EC_PUBLIC_KEY));
    alg_body.extend_from_slice(&der_oid(OID_PRIME256V1));
    let alg = der_sequence(&alg_body);

    let key_bits = der_bit_string(0x00, pub_key_65);
    let mut body = Vec::with_capacity(alg.len() + key_bits.len());
    body.extend_from_slice(&alg);
    body.extend_from_slice(&key_bits);
    der_sequence(&body)
}

fn build_extensions(ipv4_octets: [u8; 4]) -> Vec<u8> {
    // 1. basicConstraints (2.5.29.19), critical=TRUE, OCTET STRING { SEQUENCE {} }
    let ext_bc = {
        let mut body = Vec::new();
        body.extend_from_slice(&der_oid(OID_BASIC_CONSTRAINTS));
        body.extend_from_slice(&[0x01, 0x01, 0xFF]); // BOOLEAN TRUE
        body.extend_from_slice(&der_octet_string(&der_sequence(&[])));
        der_sequence(&body)
    };

    // 2. keyUsage (2.5.29.15), critical=TRUE, OCTET STRING { BIT STRING 0x07 0x80 }
    let ext_ku = {
        let mut body = Vec::new();
        body.extend_from_slice(&der_oid(OID_KEY_USAGE));
        body.extend_from_slice(&[0x01, 0x01, 0xFF]); // BOOLEAN TRUE
        body.extend_from_slice(&der_octet_string(&der_bit_string(0x07, &[0x80])));
        der_sequence(&body)
    };

    // 3. extKeyUsage (2.5.29.37), non-critical, OCTET STRING { SEQUENCE { OID serverAuth } }
    let ext_eku = {
        let mut body = Vec::new();
        body.extend_from_slice(&der_oid(OID_EXT_KEY_USAGE));
        let eku_val = der_sequence(&der_oid(OID_SERVER_AUTH));
        body.extend_from_slice(&der_octet_string(&eku_val));
        der_sequence(&body)
    };

    // 4. subjectAltName (2.5.29.17), non-critical, OCTET STRING { SEQUENCE { [7] IMPLICIT <4B IPv4> } }
    let ext_san = {
        let mut body = Vec::new();
        body.extend_from_slice(&der_oid(OID_SUBJECT_ALT_NAME));
        let ip_gn = der_tlv(0x87, &ipv4_octets);
        let san_val = der_sequence(&ip_gn);
        body.extend_from_slice(&der_octet_string(&san_val));
        der_sequence(&body)
    };

    let mut exts_body =
        Vec::with_capacity(ext_bc.len() + ext_ku.len() + ext_eku.len() + ext_san.len());
    exts_body.extend_from_slice(&ext_bc);
    exts_body.extend_from_slice(&ext_ku);
    exts_body.extend_from_slice(&ext_eku);
    exts_body.extend_from_slice(&ext_san);
    let exts_seq = der_sequence(&exts_body);

    // [3] EXPLICIT SEQUENCE OF Extension
    der_tlv(0xA3, &exts_seq)
}

fn build_tbs_certificate(
    serial: &[u8; 16],
    not_before_utc: &str,
    not_after_utc: &str,
    pub_key_65: &[u8; 65],
    ipv4_octets: [u8; 4],
) -> Vec<u8> {
    let mut body = Vec::with_capacity(280);

    // version: [0] EXPLICIT INTEGER 2
    body.extend_from_slice(&[0xA0, 0x03, 0x02, 0x01, 0x02]);

    // serialNumber: INTEGER (16B, s[0] in 0x40..=0x7F -> positive, no padding)
    body.extend_from_slice(&der_integer_unsigned(serial));

    // signature: SEQUENCE { OID ecdsa-with-SHA256 }
    body.extend_from_slice(&build_ecdsa_sha256_alg_id());

    // issuer: CN=tesmaps
    let name = build_cn_tesmaps_name();
    body.extend_from_slice(&name);

    // validity: SEQUENCE { UTCTime(notBefore), UTCTime(notAfter) }
    let mut val_body = Vec::with_capacity(30);
    val_body.extend_from_slice(&der_tlv(0x17, not_before_utc.as_bytes()));
    val_body.extend_from_slice(&der_tlv(0x17, not_after_utc.as_bytes()));
    body.extend_from_slice(&der_sequence(&val_body));

    // subject: CN=tesmaps
    body.extend_from_slice(&name);

    // subjectPublicKeyInfo
    body.extend_from_slice(&build_spki(pub_key_65));

    // extensions [3] EXPLICIT
    body.extend_from_slice(&build_extensions(ipv4_octets));

    der_sequence(&body)
}

/// Builds RFC 5958 PKCS#8 v1 PrivateKeyInfo wrapping RFC 5915 ECPrivateKey.
/// Omits inner `[0] parameters` (already in outer AlgorithmIdentifier) and includes
/// `[1] publicKey` BIT STRING as strictly required by `ring`.
fn build_pkcs8_ec_private_key(scalar_32: &[u8; 32], pub_key_65: &[u8; 65]) -> Vec<u8> {
    // Inner RFC 5915 ECPrivateKey:
    // SEQUENCE { INTEGER 1, OCTET STRING scalar32, [1] EXPLICIT BIT STRING (0x00 || pubKey65) }
    let mut ec_body = Vec::with_capacity(110);
    ec_body.extend_from_slice(&[0x02, 0x01, 0x01]); // version = 1
    ec_body.extend_from_slice(&der_octet_string(scalar_32));
    ec_body.extend_from_slice(&der_tlv(0xA1, &der_bit_string(0x00, pub_key_65)));
    let ec_priv_key = der_sequence(&ec_body);

    // Outer PKCS#8 PrivateKeyInfo:
    // SEQUENCE { INTEGER 0, SEQUENCE { OID ecPublicKey, OID prime256v1 }, OCTET STRING ec_priv_key }
    let mut alg_body = Vec::new();
    alg_body.extend_from_slice(&der_oid(OID_EC_PUBLIC_KEY));
    alg_body.extend_from_slice(&der_oid(OID_PRIME256V1));

    let mut pkcs8_body = Vec::with_capacity(150);
    pkcs8_body.extend_from_slice(&[0x02, 0x01, 0x00]); // version = 0
    pkcs8_body.extend_from_slice(&der_sequence(&alg_body));
    pkcs8_body.extend_from_slice(&der_octet_string(&ec_priv_key));
    der_sequence(&pkcs8_body)
}

fn unix_secs_to_utctime(unix_secs: u64) -> Result<String, CertError> {
    let days = (unix_secs / 86_400) as i64;
    let rem = unix_secs % 86_400;
    let hour = rem / 3_600;
    let minute = (rem % 3_600) / 60;
    let second = rem % 60;

    // Howard Hinnant's civil-from-days algorithm (UTC, proleptic Gregorian).
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64; // [0, 146096]
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365; // [0, 399]
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100); // [0, 365]
    let mp = (5 * doy + 2) / 153; // [0, 11]
    let day = doy - (153 * mp + 2) / 5 + 1; // [1, 31]
    let month = if mp < 10 { mp + 3 } else { mp - 9 }; // [1, 12]
    let year = y + if month <= 2 { 1 } else { 0 };

    if !(1950..=2049).contains(&year) {
        return Err(CertError::DateOutOfUtcTimeRange(year));
    }

    Ok(format!(
        "{:02}{:02}{:02}{:02}{:02}{:02}Z",
        year % 100,
        month,
        day,
        hour,
        minute,
        second
    ))
}

fn der_encode_len(len: usize, out: &mut Vec<u8>) {
    if len < 0x80 {
        out.push(len as u8);
    } else if len <= 0xFF {
        out.push(0x81);
        out.push(len as u8);
    } else if len <= 0xFFFF {
        out.push(0x82);
        out.push((len >> 8) as u8);
        out.push((len & 0xFF) as u8);
    } else {
        out.push(0x83);
        out.push((len >> 16) as u8);
        out.push(((len >> 8) & 0xFF) as u8);
        out.push((len & 0xFF) as u8);
    }
}

fn der_tlv(tag: u8, content: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(1 + 4 + content.len());
    out.push(tag);
    der_encode_len(content.len(), &mut out);
    out.extend_from_slice(content);
    out
}

fn der_sequence(content: &[u8]) -> Vec<u8> {
    der_tlv(0x30, content)
}

fn der_octet_string(content: &[u8]) -> Vec<u8> {
    der_tlv(0x04, content)
}

fn der_oid(encoded_body: &[u8]) -> Vec<u8> {
    der_tlv(0x06, encoded_body)
}

fn der_bit_string(unused_bits: u8, data: &[u8]) -> Vec<u8> {
    let mut content = Vec::with_capacity(1 + data.len());
    content.push(unused_bits);
    content.extend_from_slice(data);
    der_tlv(0x03, &content)
}

fn der_integer_unsigned(bytes: &[u8]) -> Vec<u8> {
    let mut start = 0;
    while start + 1 < bytes.len() && bytes[start] == 0 {
        start += 1;
    }
    let slice = &bytes[start..];
    if slice[0] & 0x80 != 0 {
        let mut padded = Vec::with_capacity(1 + slice.len());
        padded.push(0x00);
        padded.extend_from_slice(slice);
        der_tlv(0x02, &padded)
    } else {
        der_tlv(0x02, slice)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use p256::ecdsa::signature::Verifier;
    use p256::ecdsa::{DerSignature, VerifyingKey};
    use std::sync::Arc;
    use x509_parser::extensions::{GeneralName, ParsedExtension};
    use x509_parser::prelude::{FromDer, X509Certificate, X509Version};

    #[test]
    fn normalize_secret_matches_contract() {
        assert_eq!(normalize_secret("  tes-maps 1! "), "TESMAPS1");
        assert_eq!(normalize_secret("aB12_cD34"), "AB12CD34");
    }

    #[test]
    fn utctime_conversion_exact() {
        assert_eq!(unix_secs_to_utctime(0).unwrap(), "700101000000Z");
        // Epoch 1600: 1600 * 1_123_200 = 1_797_120_000 (2026-12-13T00:00:00Z)
        assert_eq!(
            unix_secs_to_utctime(1600 * EPOCH_DURATION_SECS).unwrap(),
            "261213000000Z"
        );
        // Epoch 1601: 1601 * 1_123_200 = 1_798_243_200 (2026-12-26T00:00:00Z)
        assert_eq!(
            unix_secs_to_utctime(1601 * EPOCH_DURATION_SECS).unwrap(),
            "261226000000Z"
        );
        // Leap day 2024-02-29T12:34:56Z = 1_709_210_096
        assert_eq!(
            unix_secs_to_utctime(1_709_210_096).unwrap(),
            "240229123456Z"
        );
    }

    #[test]
    fn scalar_validation_rejects_zero_and_n() {
        assert!(SigningKey::from_slice(&[0u8; 32]).is_err());
        // P-256 curve order n
        let n_bytes: [u8; 32] = [
            0xFF, 0xFF, 0xFF, 0xFF, 0x00, 0x00, 0x00, 0x00, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF,
            0xFF, 0xFF, 0xBC, 0xE6, 0xFA, 0xAD, 0xA7, 0x17, 0x9E, 0x84, 0xF3, 0xB9, 0xCA, 0xC2,
            0xFC, 0x63, 0x25, 0x51,
        ];
        assert!(SigningKey::from_slice(&n_bytes).is_err());
        let mut n_minus_1 = n_bytes;
        n_minus_1[31] -= 1;
        assert!(SigningKey::from_slice(&n_minus_1).is_ok());
    }

    #[test]
    fn golden_vectors_1_and_2() {
        const V1_SHA256: &str =
            "e114053c394999393da1d8591ef86536df04e02d20db7fb35df62ce732768720";
        const V1_PUBKEY: &str =
            "04763e21c97160603264e759ed0e952ea92a26d397334d5a97f67225ea4bfb6efb28815ae6118517b6236ae8f0f90c6b3dbe92edaef5d7082e240485ccc982e5c4";
        const V2_SHA256: &str =
            "b06dea2c2127acaddcfb28ee2978503ac69515c6a501517a70d4749d9f8ca6fc";
        const V2_PUBKEY: &str =
            "04331992197ab16af4423e46dd1beef13b0fbfdbd9e4f6a92e1a0fc566f7328e451789c07575dae0ea8b746ad6ab225daadaf28c6a39babbb2db1d7037fac13f75";

        let v1 = generate_cert_str_ip("TESMAPS1", 1600, "9.9.0.1").expect("vector 1");
        let v2 = generate_cert_str_ip("TESMAPS1", 1600, "127.0.0.1").expect("vector 2");

        assert_eq!(v1.sha256_hex(), V1_SHA256);
        assert_eq!(v1.public_key_hex(), V1_PUBKEY);
        assert_eq!(v1.cert_der.len(), 363);

        assert_eq!(v2.sha256_hex(), V2_SHA256);
        assert_eq!(v2.public_key_hex(), V2_PUBKEY);
        assert_eq!(v2.cert_der.len(), 364);

        // Verify deterministic repeatability & secret normalization equivalence.
        let v1_repeat = generate_cert_str_ip("  tes-maps1 ", 1600, "9.9.0.1").expect("repeat");
        assert_eq!(v1.cert_der, v1_repeat.cert_der);
        assert_eq!(v1.sha256_hash, v1_repeat.sha256_hash);
        assert_ne!(v1.sha256_hash, v2.sha256_hash);

        // Verify exact TBSCertificate DER length (274 bytes) & valid low-S ECDSA signature.
        for (label, cert, expected_ip) in [
            ("Vector 1 (9.9.0.1)", &v1, [9, 9, 0, 1]),
            ("Vector 2 (127.0.0.1)", &v2, [127, 0, 0, 1]),
        ] {
            assert_eq!(cert.tbs_der.len(), 274, "{label} tbsDer length");
            let vk = VerifyingKey::from_sec1_bytes(&cert.public_key_uncompressed).unwrap();
            let der_sig = DerSignature::from_bytes(&cert.signature_der).unwrap();
            let sig = Signature::from_der(der_sig.as_bytes()).unwrap();
            assert!(sig.normalize_s().is_none(), "{label} must be low-S");
            vk.verify(&cert.tbs_der, &sig).expect("signature verifies");

            // Parse with x509-parser and assert X.509 v3 fields, SAN=IP, validity <= 14d.
            let (rem, parsed) = X509Certificate::from_der(&cert.cert_der).expect("valid X.509 DER");
            assert!(rem.is_empty(), "no trailing bytes");
            assert_eq!(parsed.version(), X509Version::V3);
            assert_eq!(parsed.subject().to_string(), "CN=tesmaps");
            assert_eq!(parsed.issuer().to_string(), "CN=tesmaps");

            let validity_secs = parsed.validity().not_after.timestamp()
                - parsed.validity().not_before.timestamp();
            assert_eq!(validity_secs, EPOCH_DURATION_SECS as i64);
            assert!(validity_secs <= 14 * 86_400);

            let mut found_san_ip = false;
            let mut found_bc = false;
            let mut found_ku = false;
            let mut found_eku = false;
            for ext in parsed.extensions() {
                match ext.parsed_extension() {
                    ParsedExtension::BasicConstraints(bc) => {
                        assert!(ext.critical);
                        assert!(!bc.ca);
                        found_bc = true;
                    }
                    ParsedExtension::KeyUsage(ku) => {
                        assert!(ext.critical);
                        assert!(ku.digital_signature());
                        found_ku = true;
                    }
                    ParsedExtension::ExtendedKeyUsage(eku) => {
                        assert!(!ext.critical);
                        assert!(eku.server_auth);
                        found_eku = true;
                    }
                    ParsedExtension::SubjectAlternativeName(san) => {
                        assert!(!ext.critical);
                        assert_eq!(san.general_names.len(), 1);
                        if let GeneralName::IPAddress(ip_bytes) = san.general_names[0] {
                            assert_eq!(ip_bytes, expected_ip);
                            found_san_ip = true;
                        }
                    }
                    _ => {}
                }
            }
            assert!(found_bc && found_ku && found_eku && found_san_ip);

            println!(
                "GOLDEN {label}: sha256={} tbsDer_len={} certDer_len={} pubKey={}",
                cert.sha256_hex(),
                cert.tbs_der.len(),
                cert.cert_der.len(),
                cert.public_key_hex()
            );
        }
    }

    #[test]
    fn loads_cleanly_into_wtransport_identity_and_rustls_ring() {
        let cert = generate_cert_str_ip("TESMAPS1", 1600, "9.9.0.1").expect("generate cert");

        // 1. Load into wtransport::Identity and check wtransport's own SHA-256 hash matches.
        let wt_cert = wtransport::tls::Certificate::from_der(cert.cert_der.clone())
            .expect("wtransport Certificate::from_der");
        assert_eq!(wt_cert.hash().as_ref(), &cert.sha256_hash);

        let wt_key = wtransport::tls::PrivateKey::from_der_pkcs8(cert.pkcs8_key_der.clone());
        let identity =
            wtransport::Identity::new(wtransport::tls::CertificateChain::single(wt_cert), wt_key);

        // Build full wtransport ServerConfig (validates key + cert match inside rustls + ring!).
        let _server_config = wtransport::ServerConfig::builder()
            .with_bind_default(0)
            .with_identity(identity)
            .build();

        // 2. Also explicitly build a rustls::ServerConfig with ring provider.
        #[allow(deprecated)]
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let cert_der = rustls_pki_types::CertificateDer::from(cert.cert_der.clone());
        let key_der = rustls_pki_types::PrivateKeyDer::Pkcs8(
            rustls_pki_types::PrivatePkcs8KeyDer::from(cert.pkcs8_key_der.clone()),
        );
        let _tls_cfg = rustls::ServerConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .expect("protocol versions")
            .with_no_client_auth()
            .with_single_cert(vec![cert_der], key_der)
            .expect("rustls with_single_cert (ring)");
    }
}
