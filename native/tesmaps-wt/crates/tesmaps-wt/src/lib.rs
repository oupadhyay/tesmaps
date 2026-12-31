pub mod bbr;
pub mod delivery;
pub mod jni_bridge;
pub mod link;
pub mod server;
pub mod video;
pub mod video_queue;
pub mod wire;

pub use server::{CongestionMode, NetworkOptions};

use serde::Serialize;
use std::net::Ipv4Addr;
use tesmaps_cert::{current_epoch, generate_epoch_window, EPOCH_DURATION_SECS};

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CertHashEntry {
    pub epoch: u64,
    pub not_before_unix: u64,
    pub not_after_unix: u64,
    pub sha256_hex: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CertInfoPayload {
    pub loaded: bool,
    pub virtual_ip: String,
    pub secret_norm: String,
    pub epoch: u64,
    pub epoch_duration_secs: u64,
    pub not_before_unix: u64,
    pub not_after_unix: u64,
    pub sha256_hex: String,
    pub hashes: Vec<CertHashEntry>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CertInfoError {
    loaded: bool,
    virtual_ip: String,
    error: String,
}

/// Generates JSON describing the current + adjacent (`epoch`, `epoch-1`, `epoch+1`)
/// deterministic 13-day WebTransport certificate hashes.
pub fn cert_info_json(secret: &str, virtual_ip: &str) -> String {
    cert_info_json_for_epoch(secret, virtual_ip, current_epoch())
}

pub fn cert_info_json_for_epoch(secret: &str, virtual_ip: &str, epoch: u64) -> String {
    let ipv4: Ipv4Addr = match virtual_ip.trim().parse() {
        Ok(ip) => ip,
        Err(_) => {
            return serde_json::to_string(&CertInfoError {
                loaded: false,
                virtual_ip: virtual_ip.to_string(),
                error: format!("invalid IPv4 address: {virtual_ip}"),
            })
            .unwrap_or_else(|_| r#"{"loaded":false,"error":"serialization failed"}"#.to_string());
        }
    };

    match generate_epoch_window(secret, epoch, ipv4) {
        Ok([cur, prev, next]) => {
            let payload = CertInfoPayload {
                loaded: true,
                virtual_ip: ipv4.to_string(),
                secret_norm: cur.secret_norm.clone(),
                epoch: cur.epoch,
                epoch_duration_secs: EPOCH_DURATION_SECS,
                not_before_unix: cur.not_before_unix,
                not_after_unix: cur.not_after_unix,
                sha256_hex: cur.sha256_hex(),
                hashes: [cur, prev, next]
                    .into_iter()
                    .map(|c| CertHashEntry {
                        epoch: c.epoch,
                        not_before_unix: c.not_before_unix,
                        not_after_unix: c.not_after_unix,
                        sha256_hex: c.sha256_hex(),
                    })
                    .collect(),
            };
            serde_json::to_string(&payload)
                .unwrap_or_else(|_| r#"{"loaded":false,"error":"serialization failed"}"#.to_string())
        }
        Err(e) => serde_json::to_string(&CertInfoError {
            loaded: false,
            virtual_ip: virtual_ip.to_string(),
            error: e.to_string(),
        })
        .unwrap_or_else(|_| r#"{"loaded":false,"error":"serialization failed"}"#.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cert_info_json_reports_three_epoch_window() {
        let json = cert_info_json_for_epoch("TESMAPS1", "9.9.0.1", 1600);
        let parsed: serde_json::Value = serde_json::from_str(&json).expect("valid json");
        assert_eq!(parsed["loaded"], true);
        assert_eq!(parsed["virtualIp"], "9.9.0.1");
        assert_eq!(parsed["epoch"], 1600);
        assert_eq!(parsed["hashes"].as_array().unwrap().len(), 3);
        assert_eq!(parsed["hashes"][0]["epoch"], 1600);
        assert_eq!(parsed["hashes"][1]["epoch"], 1599);
        assert_eq!(parsed["hashes"][2]["epoch"], 1601);
        assert_eq!(parsed["sha256Hex"], parsed["hashes"][0]["sha256Hex"]);
    }
}
