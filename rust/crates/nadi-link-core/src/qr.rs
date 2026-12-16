//! QR pairing payload URI encoding/decoding and pure-Rust QR matrix generation.

use qrcode::{Color, EcLevel, QrCode};
use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::crypto::{decode_pubkey_b64, derive_device_id, format_pubkey_fingerprint};
use crate::limits::PROTOCOL_VERSION;
use crate::protocol::{DeviceTier, DiscoveredPeer, Platform};
use crate::transfer::{percent_decode_utf8, percent_encode_utf8};

#[derive(Debug, Error)]
pub enum QrError {
    #[error("invalid QR pairing URI scheme or format")]
    InvalidFormat,
    #[error("unsupported QR protocol version: {0}")]
    UnsupportedProtocol(u32),
    #[error("QR payload missing required field `{0}`")]
    MissingField(&'static str),
    #[error("QR payload public key invalid: {0}")]
    InvalidPubkey(String),
    #[error("QR matrix encoding failed: {0}")]
    Encode(String),
}

/// Decoded pairing target parsed from a `nadi-link://pair?...` QR code.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct QrPairPayload {
    pub protocol: u32,
    pub device_id: String,
    pub device_name: String,
    pub platform: Platform,
    pub tier: DeviceTier,
    pub ip: String,
    pub tls_port: u16,
    pub pubkey_b64: String,
}

impl QrPairPayload {
    pub fn to_uri(&self) -> String {
        format!(
            "nadi-link://pair?v={}&id={}&name={}&platform={}&tier={}&ip={}&port={}&pk={}",
            self.protocol,
            percent_encode_utf8(&self.device_id),
            percent_encode_utf8(&self.device_name),
            self.platform.as_str(),
            self.tier.as_str(),
            percent_encode_utf8(&self.ip),
            self.tls_port,
            percent_encode_utf8(&self.pubkey_b64),
        )
    }

    pub fn from_uri(uri: &str) -> Result<Self, QrError> {
        let trimmed = uri.trim();
        let query = trimmed
            .strip_prefix("nadi-link://pair?")
            .ok_or(QrError::InvalidFormat)?;

        let mut v: Option<u32> = None;
        let mut device_id: Option<String> = None;
        let mut device_name: Option<String> = None;
        let mut platform: Option<Platform> = None;
        let mut tier = DeviceTier::Desktop;
        let mut ip: Option<String> = None;
        let mut tls_port: Option<u16> = None;
        let mut pubkey_b64: Option<String> = None;

        for pair in query.split('&') {
            let Some((raw_k, raw_v)) = pair.split_once('=') else {
                continue;
            };
            let val = percent_decode_utf8(raw_v).map_err(|_| QrError::InvalidFormat)?;
            match raw_k {
                "v" => v = val.parse::<u32>().ok(),
                "id" => device_id = Some(val),
                "name" => device_name = Some(val),
                "platform" => {
                    platform = match val.to_ascii_lowercase().as_str() {
                        "nadi" => Some(Platform::Nadi),
                        "linux" => Some(Platform::Linux),
                        "android" => Some(Platform::Android),
                        _ => None,
                    }
                }
                "tier" => {
                    tier = match val.to_ascii_lowercase().as_str() {
                        "desktop" => DeviceTier::Desktop,
                        "standard" => DeviceTier::Standard,
                        "root" => DeviceTier::Root,
                        "color_os" | "coloros" => DeviceTier::ColorOs,
                        _ => DeviceTier::Desktop,
                    }
                }
                "ip" => ip = Some(val),
                "port" => tls_port = val.parse::<u16>().ok(),
                "pk" => pubkey_b64 = Some(val),
                _ => {}
            }
        }

        let protocol = v.ok_or(QrError::MissingField("v"))?;
        if protocol != PROTOCOL_VERSION {
            return Err(QrError::UnsupportedProtocol(protocol));
        }

        let pubkey_b64 = pubkey_b64.ok_or(QrError::MissingField("pk"))?;
        let pk = decode_pubkey_b64(&pubkey_b64)
            .map_err(|e| QrError::InvalidPubkey(e.to_string()))?;
        let derived_id = derive_device_id(&pk);
        let device_id = device_id.unwrap_or_else(|| derived_id.clone());
        if device_id != derived_id {
            return Err(QrError::InvalidPubkey(
                "QR device_id does not match Ed25519 pubkey".into(),
            ));
        }

        let ip = ip
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .ok_or(QrError::MissingField("ip"))?;
        let tls_port = tls_port
            .filter(|p| *p != 0)
            .ok_or(QrError::MissingField("port"))?;
        let device_name = device_name
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .ok_or(QrError::MissingField("name"))?;

        Ok(Self {
            protocol,
            device_id,
            device_name,
            platform: platform.unwrap_or(Platform::Nadi),
            tier,
            ip,
            tls_port,
            pubkey_b64,
        })
    }

    pub fn into_discovered_peer(self, now_ms: u64) -> Result<DiscoveredPeer, QrError> {
        let pk = decode_pubkey_b64(&self.pubkey_b64)
            .map_err(|e| QrError::InvalidPubkey(e.to_string()))?;
        Ok(DiscoveredPeer {
            device_id: self.device_id,
            device_name: self.device_name,
            platform: self.platform,
            tier: self.tier,
            capabilities: Vec::new(),
            ip: self.ip,
            tls_port: self.tls_port,
            pubkey_b64: self.pubkey_b64,
            fingerprint: format_pubkey_fingerprint(&pk),
            is_trusted: false,
            last_seen_ms: now_ms,
        })
    }
}

/// Square QR matrix ready for native Qt/Canvas or Compose rendering (`0` = light, `1` = dark).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct QrMatrix {
    pub size: usize,
    pub modules: Vec<u8>,
}

pub fn generate_qr_matrix(text: &str) -> Result<QrMatrix, QrError> {
    let code = QrCode::with_error_correction_level(text.as_bytes(), EcLevel::M)
        .map_err(|e| QrError::Encode(e.to_string()))?;
    let size = code.width();
    let modules = code
        .into_colors()
        .into_iter()
        .map(|c| match c {
            Color::Dark => 1,
            Color::Light => 0,
        })
        .collect();
    Ok(QrMatrix { size, modules })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::DeviceIdentity;

    #[test]
    fn qr_payload_uri_roundtrip_and_matrix() {
        let id = DeviceIdentity::generate("Nadi Workstation", Platform::Nadi).unwrap();
        let payload = QrPairPayload {
            protocol: PROTOCOL_VERSION,
            device_id: id.device_id.clone(),
            device_name: "Nadi 桌面工作站".into(),
            platform: Platform::Nadi,
            tier: DeviceTier::Desktop,
            ip: "192.168.1.42".into(),
            tls_port: 45887,
            pubkey_b64: id.pubkey_b64(),
        };
        let uri = payload.to_uri();
        assert!(uri.starts_with("nadi-link://pair?"));
        let decoded = QrPairPayload::from_uri(&uri).unwrap();
        assert_eq!(decoded, payload);

        let matrix = generate_qr_matrix(&uri).unwrap();
        assert!(matrix.size >= 29);
        assert_eq!(matrix.modules.len(), matrix.size * matrix.size);
    }
}
