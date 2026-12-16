//! Unified in-process Android Link to Nadi OS engine (`nadi-link-core` runtime + callbacks).

use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant};

use futures_util::future::BoxFuture;
use nadi_link_core::clipboard_model::{
    ClipKind, ClipboardMessage, SnapshotMetadata, ValidatedPayload, detect_and_validate_image,
    now_timestamp_ms,
};
use nadi_link_core::crypto::DeviceIdentity;
use nadi_link_core::discovery::{
    DiscoveryConfig, DiscoveryHandle, collect_local_lan_ips_v4,
};
use nadi_link_core::error::{ApiErrorBody, ErrorCode};
use nadi_link_core::limits::{
    CAP_CLIPBOARD, CAP_FILES, CAP_QR_PAIR, DEFAULT_DISCOVERY_PORT, DEFAULT_TLS_PORT,
    PROTOCOL_VERSION,
};
use nadi_link_core::mtls_http::{
    MtlsClient, MtlsServerHandle, PairingManager, PeerCallbacks, TlsAuthPolicy, UploadProgressFn,
    start_mtls_server,
};
use nadi_link_core::protocol::{
    ClipboardPushResponse, ClipboardSummary, DeviceTier, DiscoveredPeer, PairState,
    PairedPeerStatus, PendingPairView, Platform, RootExecRequest, RootExecResponse,
    TransferDirection, TransferRecord, TransferState, TrustedPeer,
};
use nadi_link_core::qr::{QrPairPayload, generate_qr_matrix};
use nadi_link_core::store::{
    TrustRegistry, ensure_private_dir, load_or_create_identity, save_identity, write_atomic_secure,
};
use nadi_link_core::transfer::ReceivedFile;
use serde::{Deserialize, Serialize};
use tokio::sync::watch;
use tracing::{debug, info, warn};
use uuid::Uuid;

const MAX_TRANSFER_HISTORY: usize = 40;
const MONITOR_INTERVAL: Duration = Duration::from_secs(4);
const CONFIG_FILE_NAME: &str = "config.toml";

/// Persisted Android configuration stored in app-private `state_dir/config.toml`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AndroidLinkConfig {
    pub enabled: bool,
    pub sync_paused: bool,
    pub device_name: String,
    pub tls_port: u16,
    pub discovery_port: u16,
    #[serde(default)]
    pub allow_root_shell: bool,
}

impl Default for AndroidLinkConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            sync_paused: false,
            device_name: "Android Device".to_string(),
            tls_port: DEFAULT_TLS_PORT,
            discovery_port: DEFAULT_DISCOVERY_PORT,
            allow_root_shell: false,
        }
    }
}

/// Incoming remote clipboard item buffered until user pulls it via QS Tile or app UI.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PendingRemoteClipboard {
    pub message_id: String,
    pub peer_id: String,
    pub peer_name: String,
    pub kind: ClipKind,
    pub mime: String,
    pub text: Option<String>,
    pub image_path: Option<String>,
    pub size: usize,
    pub timestamp_ms: u64,
}

/// Notification payload emitted when a file batch lands in `staging_dir`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReceivedFileNotice {
    pub batch_id: String,
    pub peer_id: String,
    pub peer_name: String,
    pub file_name: String,
    pub temp_path: String,
    pub size: u64,
    pub file_index: usize,
    pub file_total: usize,
}

/// Full reactive snapshot serialized across JNI to Kotlin `StateFlow`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AndroidLinkSnapshot {
    pub enabled: bool,
    pub sync_paused: bool,
    pub allow_root_shell: bool,
    pub device_id: String,
    pub device_name: String,
    pub fingerprint: String,
    pub platform: Platform,
    pub tier: DeviceTier,
    pub capabilities: Vec<String>,
    pub tls_port: u16,
    pub discovery_port: u16,
    pub lan_ips: Vec<String>,
    pub qr_uri: String,
    pub qr_size: usize,
    pub qr_modules: Vec<u8>,
    pub discovered_peers: Vec<DiscoveredPeer>,
    pub paired_peers: Vec<PairedPeerStatus>,
    pub pending_pairs: Vec<PendingPairView>,
    pub pending_remote_clipboard: Option<PendingRemoteClipboard>,
    pub last_clipboard: Option<ClipboardSummary>,
    pub transfers: Vec<TransferRecord>,
}

/// Platform callback adapter implemented by JNI or mock unit tests.
pub trait EngineCallbacks: Send + Sync + 'static {
    fn on_state_changed(&self, snapshot_json: &str);
    fn on_pairing_requested(&self, pair_json: &str);
    fn on_clipboard_received(&self, clip_json: &str);
    fn on_file_received(&self, file_json: &str);
    fn on_transfer_updated(&self, transfer_json: &str);
    fn on_root_exec(&self, command: &str, timeout_secs: u64) -> Result<RootExecResponse, String>;
}

pub fn load_or_create_android_config(
    state_dir: &Path,
    default_name: &str,
) -> anyhow::Result<AndroidLinkConfig> {
    let path = state_dir.join(CONFIG_FILE_NAME);
    if path.exists() {
        let raw = std::fs::read_to_string(&path)?;
        let mut parsed: AndroidLinkConfig = toml::from_str(&raw)?;
        if parsed.device_name.trim().is_empty() {
            parsed.device_name = default_name.to_string();
        }
        return Ok(parsed);
    }

    let cfg = AndroidLinkConfig {
        device_name: if default_name.trim().is_empty() {
            "Android Device".to_string()
        } else {
            default_name.trim().to_string()
        },
        ..Default::default()
    };
    save_android_config(state_dir, &cfg)?;
    Ok(cfg)
}

pub fn save_android_config(state_dir: &Path, cfg: &AndroidLinkConfig) -> anyhow::Result<()> {
    let serialized = toml::to_string_pretty(cfg)?;
    write_atomic_secure(
        &state_dir.join(CONFIG_FILE_NAME),
        serialized.as_bytes(),
        0o600,
    )?;
    Ok(())
}

#[derive(Clone)]
pub struct AndroidLinkEngine {
    pub state_dir: PathBuf,
    pub staging_dir: PathBuf,
    pub identity: Arc<DeviceIdentity>,
    pub trust: TrustRegistry,
    pub pairing: PairingManager,
    pub discovery: DiscoveryHandle,
    pub config: Arc<RwLock<AndroidLinkConfig>>,
    peer_status: Arc<RwLock<HashMap<String, PairedPeerStatus>>>,
    pending_remote_clipboard: Arc<RwLock<Option<PendingRemoteClipboard>>>,
    last_local_pushed: Arc<RwLock<Option<ClipboardMessage>>>,
    last_clipboard: Arc<RwLock<Option<ClipboardSummary>>>,
    transfers: Arc<RwLock<VecDeque<TransferRecord>>>,
    active_cancels: Arc<RwLock<HashMap<String, watch::Sender<bool>>>>,
    callbacks: Arc<dyn EngineCallbacks>,
    shutdown_tx: watch::Sender<bool>,
}

impl AndroidLinkEngine {
    pub fn snapshot(&self) -> AndroidLinkSnapshot {
        let cfg = self.config.read().expect("config lock poisoned").clone();
        let trusted = self.trust.list();
        let status_map = self
            .peer_status
            .read()
            .expect("peer_status lock poisoned")
            .clone();

        let mut paired_peers: Vec<PairedPeerStatus> = trusted
            .iter()
            .map(|tp| {
                let mut status = status_map.get(&tp.device_id).cloned().unwrap_or_else(|| {
                    PairedPeerStatus {
                        device_id: tp.device_id.clone(),
                        device_name: tp.device_name.clone(),
                        platform: tp.platform,
                        tier: tp.tier,
                        capabilities: tp.capabilities.clone(),
                        fingerprint: String::new(),
                        connected: false,
                        ip: tp.last_known_ip.clone(),
                        tls_port: tp.tls_port,
                        rtt_ms: None,
                        last_seen_ms: None,
                        clipboard_enabled: tp.clipboard_enabled,
                        allow_root_shell: tp.allow_root_shell,
                    }
                });
                status.clipboard_enabled = tp.clipboard_enabled;
                status.allow_root_shell = tp.allow_root_shell;
                status.tier = tp.tier;
                status.capabilities = tp.capabilities.clone();
                status
            })
            .collect();
        paired_peers.sort_by(|a, b| {
            b.connected
                .cmp(&a.connected)
                .then(a.device_name.cmp(&b.device_name))
        });

        let discovered_peers: Vec<DiscoveredPeer> = self
            .discovery
            .list_peers()
            .into_iter()
            .filter(|d| !d.is_trusted)
            .collect();

        let lan_ips: Vec<String> = collect_local_lan_ips_v4()
            .into_iter()
            .map(|ip| ip.to_string())
            .collect();
        let primary_ip = lan_ips
            .first()
            .cloned()
            .unwrap_or_else(|| "127.0.0.1".to_string());

        let qr_payload = QrPairPayload {
            protocol: PROTOCOL_VERSION,
            device_id: self.identity.device_id.clone(),
            device_name: self.identity.device_name(),
            platform: self.identity.platform,
            tier: self.identity.tier(),
            ip: primary_ip,
            tls_port: cfg.tls_port,
            pubkey_b64: self.identity.pubkey_b64(),
        };
        let qr_uri = qr_payload.to_uri();
        let (qr_size, qr_modules) = match generate_qr_matrix(&qr_uri) {
            Ok(m) => (m.size, m.modules),
            Err(_) => (0, Vec::new()),
        };

        AndroidLinkSnapshot {
            enabled: cfg.enabled,
            sync_paused: cfg.sync_paused,
            allow_root_shell: cfg.allow_root_shell,
            device_id: self.identity.device_id.clone(),
            device_name: self.identity.device_name(),
            fingerprint: self.identity.fingerprint(),
            platform: self.identity.platform,
            tier: self.identity.tier(),
            capabilities: self.identity.capabilities(),
            tls_port: cfg.tls_port,
            discovery_port: cfg.discovery_port,
            lan_ips,
            qr_uri,
            qr_size,
            qr_modules,
            discovered_peers,
            paired_peers,
            pending_pairs: self.pairing.list_pending(),
            pending_remote_clipboard: self
                .pending_remote_clipboard
                .read()
                .expect("pending_remote_clipboard lock poisoned")
                .clone(),
            last_clipboard: self
                .last_clipboard
                .read()
                .expect("last_clipboard lock poisoned")
                .clone(),
            transfers: self
                .transfers
                .read()
                .expect("transfers lock poisoned")
                .iter()
                .cloned()
                .collect(),
        }
    }

    pub fn snapshot_json(&self) -> String {
        serde_json::to_string(&self.snapshot()).unwrap_or_else(|_| "{}".to_string())
    }

    pub fn publish_snapshot(&self) {
        let json = self.snapshot_json();
        self.callbacks.on_state_changed(&json);
    }

    pub fn pending_remote_clipboard_json(&self) -> String {
        let guard = self
            .pending_remote_clipboard
            .read()
            .expect("pending_remote_clipboard lock poisoned");
        match &*guard {
            Some(item) => serde_json::to_string(item).unwrap_or_else(|_| "null".to_string()),
            None => "null".to_string(),
        }
    }

    pub fn clear_pending_remote_clipboard(&self) {
        *self
            .pending_remote_clipboard
            .write()
            .expect("pending_remote_clipboard lock poisoned") = None;
        self.publish_snapshot();
    }

    pub fn set_enabled(&self, enabled: bool) -> Result<(), String> {
        {
            let mut guard = self.config.write().expect("config lock poisoned");
            guard.enabled = enabled;
            save_android_config(&self.state_dir, &guard).map_err(|e| e.to_string())?;
        }
        self.publish_snapshot();
        Ok(())
    }

    pub fn set_device_name(&self, name: &str) -> Result<(), String> {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return Err("Device name cannot be empty".to_string());
        }
        {
            let mut guard = self.config.write().expect("config lock poisoned");
            guard.device_name = trimmed.to_string();
            save_android_config(&self.state_dir, &guard).map_err(|e| e.to_string())?;
        }
        self.identity.set_device_name(trimmed.to_string());
        let _ = save_identity(&self.state_dir, &self.identity);
        self.publish_snapshot();
        Ok(())
    }

    pub fn set_sync_paused(&self, paused: bool) -> Result<(), String> {
        {
            let mut guard = self.config.write().expect("config lock poisoned");
            guard.sync_paused = paused;
            save_android_config(&self.state_dir, &guard).map_err(|e| e.to_string())?;
        }
        self.publish_snapshot();
        Ok(())
    }

    pub fn set_tier_and_capabilities(
        &self,
        tier: DeviceTier,
        capabilities: Vec<String>,
        allow_root_shell: bool,
    ) -> Result<(), String> {
        let mut effective_caps = capabilities;
        for req in [CAP_CLIPBOARD, CAP_FILES, CAP_QR_PAIR] {
            if !effective_caps.iter().any(|c| c == req) {
                effective_caps.push(req.to_string());
            }
        }
        let effective_root = allow_root_shell && tier != DeviceTier::Standard;
        self.identity.set_tier(tier);
        self.identity.set_capabilities(effective_caps);
        {
            let mut guard = self.config.write().expect("config lock poisoned");
            guard.allow_root_shell = effective_root;
            save_android_config(&self.state_dir, &guard).map_err(|e| e.to_string())?;
        }
        self.publish_snapshot();
        Ok(())
    }

    pub fn set_peer_clipboard_enabled(&self, device_id: &str, enabled: bool) -> Result<(), String> {
        self.trust
            .set_clipboard_enabled(device_id, enabled)
            .map_err(|e| e.to_string())?;
        self.publish_snapshot();
        Ok(())
    }

    pub async fn trigger_rescan(&self) {
        self.discovery.announce_now().await;
        probe_trusted_peers(self).await;
        self.publish_snapshot();
    }

    pub async fn start_pair(&self, device_id: &str) -> Result<PendingPairView, String> {
        let peer = self
            .discovery
            .get_peer(device_id)
            .ok_or_else(|| "Target device not found in LAN discovery cache".to_string())?;
        let view = self
            .pairing
            .start_outgoing_pairing(&peer)
            .await
            .map_err(|e| e.to_string())?;
        if let Ok(json) = serde_json::to_string(&view) {
            self.callbacks.on_pairing_requested(&json);
        }
        self.publish_snapshot();
        Ok(view)
    }

    pub async fn start_pair_direct(&self, ip: &str, port: u16) -> Result<PendingPairView, String> {
        let trimmed_ip = ip.trim();
        if trimmed_ip.is_empty() {
            return Err("Target IP cannot be empty".to_string());
        }
        let target_port = if port == 0 {
            self.config.read().expect("config lock poisoned").tls_port
        } else {
            port
        };
        let client = MtlsClient::new(self.identity.clone());
        let peer = client
            .probe_direct_peer(trimmed_ip, target_port)
            .await
            .map_err(|e| format!("Failed connecting to {trimmed_ip}:{target_port}: {e}"))?;
        if peer.device_id == self.identity.device_id {
            return Err("Cannot pair device with itself".to_string());
        }
        if self.trust.get_by_device_id(&peer.device_id).is_some() {
            return Err(format!("Already paired with {}", peer.device_name));
        }
        let view = self
            .pairing
            .start_outgoing_pairing(&peer)
            .await
            .map_err(|e| e.to_string())?;
        if let Ok(json) = serde_json::to_string(&view) {
            self.callbacks.on_pairing_requested(&json);
        }
        self.publish_snapshot();
        Ok(view)
    }

    pub async fn start_pair_from_qr_uri(&self, uri: &str) -> Result<PendingPairView, String> {
        let payload = QrPairPayload::from_uri(uri).map_err(|e| e.to_string())?;
        if payload.device_id == self.identity.device_id {
            return Err("Cannot pair device with itself".to_string());
        }
        if self.trust.get_by_device_id(&payload.device_id).is_some() {
            return Err(format!("Already paired with {}", payload.device_name));
        }
        let peer = payload
            .into_discovered_peer(now_timestamp_ms())
            .map_err(|e| e.to_string())?;
        let view = self
            .pairing
            .start_outgoing_pairing(&peer)
            .await
            .map_err(|e| e.to_string())?;
        if let Ok(json) = serde_json::to_string(&view) {
            self.callbacks.on_pairing_requested(&json);
        }
        self.publish_snapshot();
        Ok(view)
    }

    pub async fn approve_pair(&self, session_id: &str) -> Result<PendingPairView, String> {
        let cb: &dyn PeerCallbacks = self;
        let view = self
            .pairing
            .approve_local(session_id, Some(cb))
            .await
            .map_err(|e| e.to_string())?;
        if view.state == PairState::ApprovedLocal && view.is_initiator {
            let sid = view.session_id.clone();
            let engine = self.clone();
            tokio::spawn(async move {
                for _ in 0..60 {
                    tokio::time::sleep(Duration::from_secs(1)).await;
                    let cb_ref: &dyn PeerCallbacks = &engine;
                    match engine.pairing.poll_outgoing_pair(&sid, Some(cb_ref)).await {
                        Ok(v) if !matches!(v.state, PairState::Pending | PairState::ApprovedLocal) => {
                            engine.publish_snapshot();
                            break;
                        }
                        Ok(_) => {}
                        Err(err) => {
                            debug!("poll_outgoing_pair finished: {err}");
                            break;
                        }
                    }
                }
            });
        }
        self.publish_snapshot();
        Ok(view)
    }

    pub async fn reject_pair(&self, session_id: &str) -> Result<(), String> {
        self.pairing
            .reject_local(session_id)
            .await
            .map_err(|e| e.to_string())?;
        self.publish_snapshot();
        Ok(())
    }

    pub fn unpair_peer(&self, device_id: &str) -> Result<(), String> {
        self.trust.remove(device_id).map_err(|e| e.to_string())?;
        self.peer_status
            .write()
            .expect("peer_status lock poisoned")
            .remove(device_id);
        self.publish_snapshot();
        Ok(())
    }

    fn resolve_peer_endpoint(&self, peer_id: &str) -> Result<(TrustedPeer, String, u16), String> {
        let trusted = self
            .trust
            .get_by_device_id(peer_id)
            .ok_or_else(|| "Target device is not paired".to_string())?;

        let discovered_ip = self
            .discovery
            .get_peer(peer_id)
            .map(|p| (p.ip, p.tls_port));
        let status_ip = self
            .peer_status
            .read()
            .expect("peer_status lock poisoned")
            .get(peer_id)
            .and_then(|s| s.ip.clone().map(|ip| (ip, s.tls_port)));

        let (ip, tls_port) = discovered_ip
            .or(status_ip)
            .or_else(|| trusted.last_known_ip.clone().map(|ip| (ip, trusted.tls_port)))
            .ok_or_else(|| "Device is offline or has no LAN IP".to_string())?;

        Ok((trusted, ip, tls_port))
    }

    fn resolve_default_clipboard_targets(&self, peer_id: Option<&str>) -> Result<Vec<(TrustedPeer, String, u16)>, String> {
        if let Some(pid) = peer_id.map(str::trim).filter(|s| !s.is_empty()) {
            return Ok(vec![self.resolve_peer_endpoint(pid)?]);
        }

        let online_ids: Vec<String> = {
            let guard = self.peer_status.read().expect("peer_status lock poisoned");
            guard
                .values()
                .filter(|p| p.connected && p.clipboard_enabled)
                .map(|p| p.device_id.clone())
                .collect()
        };

        let mut out = Vec::new();
        for id in online_ids {
            if let Ok(ep) = self.resolve_peer_endpoint(&id) {
                out.push(ep);
            }
        }
        if out.is_empty() {
            return Err("No online paired Nadi OS PC available for clipboard".to_string());
        }
        Ok(out)
    }

    /// Explicitly push UTF-8 text from Android clipboard (QS Tile or button).
    pub async fn push_clipboard_text(
        &self,
        peer_id: Option<&str>,
        text: &str,
    ) -> Result<usize, String> {
        let targets = self.resolve_default_clipboard_targets(peer_id)?;
        let msg = ClipboardMessage::new_text(
            self.identity.device_id.clone(),
            now_timestamp_ms(),
            text.to_string(),
        )
        .map_err(|e| e.to_string())?;

        *self
            .last_local_pushed
            .write()
            .expect("last_local_pushed lock poisoned") = Some(msg.clone());

        let client = MtlsClient::new(self.identity.clone());
        let mut sent = 0usize;
        let mut last_err: Option<String> = None;

        for (mut tp, ip, port) in targets {
            tp.tls_port = port;
            match client.push_clipboard(&tp, &ip, &msg).await {
                Ok(_) => {
                    sent += 1;
                    *self
                        .last_clipboard
                        .write()
                        .expect("last_clipboard lock poisoned") = Some(ClipboardSummary {
                        direction: TransferDirection::Send,
                        peer_name: tp.device_name.clone(),
                        kind: msg.kind,
                        size: msg.size,
                        timestamp_ms: now_timestamp_ms(),
                        snapshot: Some(SnapshotMetadata::from(&msg)),
                    });
                }
                Err(e) => {
                    last_err = Some(e.to_string());
                }
            }
        }

        self.publish_snapshot();
        if sent > 0 {
            Ok(sent)
        } else {
            Err(last_err.unwrap_or_else(|| "Failed to push clipboard".to_string()))
        }
    }

    /// Explicitly push raw image bytes from Android clipboard (QS Tile or button).
    pub async fn push_clipboard_image(
        &self,
        peer_id: Option<&str>,
        bytes: &[u8],
    ) -> Result<usize, String> {
        let fmt = detect_and_validate_image(bytes).map_err(|e| e.to_string())?;
        let targets = self.resolve_default_clipboard_targets(peer_id)?;
        let msg = ClipboardMessage::new_image(
            self.identity.device_id.clone(),
            now_timestamp_ms(),
            fmt.as_mime(),
            bytes,
        )
        .map_err(|e| e.to_string())?;

        *self
            .last_local_pushed
            .write()
            .expect("last_local_pushed lock poisoned") = Some(msg.clone());

        let client = MtlsClient::new(self.identity.clone());
        let mut sent = 0usize;
        let mut last_err: Option<String> = None;

        for (mut tp, ip, port) in targets {
            tp.tls_port = port;
            match client.push_clipboard(&tp, &ip, &msg).await {
                Ok(_) => {
                    sent += 1;
                    *self
                        .last_clipboard
                        .write()
                        .expect("last_clipboard lock poisoned") = Some(ClipboardSummary {
                        direction: TransferDirection::Send,
                        peer_name: tp.device_name.clone(),
                        kind: msg.kind,
                        size: msg.size,
                        timestamp_ms: now_timestamp_ms(),
                        snapshot: Some(SnapshotMetadata::from(&msg)),
                    });
                }
                Err(e) => {
                    last_err = Some(e.to_string());
                }
            }
        }

        self.publish_snapshot();
        if sent > 0 {
            Ok(sent)
        } else {
            Err(last_err.unwrap_or_else(|| "Failed to push image clipboard".to_string()))
        }
    }

    /// Explicitly pull latest clipboard from an online paired peer (or fall back to cached push).
    pub async fn pull_clipboard(
        &self,
        peer_id: Option<&str>,
    ) -> Result<PendingRemoteClipboard, String> {
        if let Ok(targets) = self.resolve_default_clipboard_targets(peer_id) {
            let client = MtlsClient::new(self.identity.clone());
            for (mut tp, ip, port) in targets {
                tp.tls_port = port;
                if let Ok(msg) = client.pull_clipboard(&tp, &ip).await
                    && let Ok(validated) = msg.validate_and_decode()
                {
                    let pending = self.store_validated_remote_clipboard(&tp, &msg, &validated)?;
                    return Ok(pending);
                }
            }
        }

        self.pending_remote_clipboard
            .read()
            .expect("pending_remote_clipboard lock poisoned")
            .clone()
            .ok_or_else(|| "No remote clipboard available from PC".to_string())
    }

    fn store_validated_remote_clipboard(
        &self,
        peer: &TrustedPeer,
        msg: &ClipboardMessage,
        payload: &ValidatedPayload,
    ) -> Result<PendingRemoteClipboard, String> {
        let pending = match payload {
            ValidatedPayload::Text { mime, text } => PendingRemoteClipboard {
                message_id: msg.message_id.clone(),
                peer_id: peer.device_id.clone(),
                peer_name: peer.device_name.clone(),
                kind: ClipKind::Text,
                mime: mime.clone(),
                text: Some(text.clone()),
                image_path: None,
                size: msg.size,
                timestamp_ms: now_timestamp_ms(),
            },
            ValidatedPayload::Image {
                format,
                mime,
                bytes,
            } => {
                ensure_private_dir(&self.staging_dir).map_err(|e| e.to_string())?;
                let file_name = format!("clip_{}.{}", msg.message_id, format.file_extension());
                let dest = self.staging_dir.join(file_name);
                std::fs::write(&dest, bytes).map_err(|e| e.to_string())?;
                PendingRemoteClipboard {
                    message_id: msg.message_id.clone(),
                    peer_id: peer.device_id.clone(),
                    peer_name: peer.device_name.clone(),
                    kind: ClipKind::Image,
                    mime: mime.clone(),
                    text: None,
                    image_path: Some(dest.display().to_string()),
                    size: msg.size,
                    timestamp_ms: now_timestamp_ms(),
                }
            }
        };

        *self
            .pending_remote_clipboard
            .write()
            .expect("pending_remote_clipboard lock poisoned") = Some(pending.clone());
        *self
            .last_clipboard
            .write()
            .expect("last_clipboard lock poisoned") = Some(ClipboardSummary {
            direction: TransferDirection::Receive,
            peer_name: peer.device_name.clone(),
            kind: msg.kind,
            size: msg.size,
            timestamp_ms: now_timestamp_ms(),
            snapshot: Some(SnapshotMetadata::from(msg)),
        });

        self.publish_snapshot();
        Ok(pending)
    }

    pub fn cancel_transfer(&self, batch_id: &str) {
        if let Some(tx) = self
            .active_cancels
            .read()
            .expect("active_cancels lock poisoned")
            .get(batch_id)
        {
            let _ = tx.send(true);
        }
    }

    pub fn clear_transfers(&self) {
        self.transfers
            .write()
            .expect("transfers lock poisoned")
            .retain(|r| r.state == TransferState::Transferring);
        self.publish_snapshot();
    }

    fn upsert_transfer(&self, rec: TransferRecord) {
        let mut guard = self.transfers.write().expect("transfers lock poisoned");
        if let Some(existing) = guard.iter_mut().find(|r| r.id == rec.id) {
            *existing = rec;
        } else {
            guard.push_front(rec);
            while guard.len() > MAX_TRANSFER_HISTORY {
                guard.pop_back();
            }
        }
    }

    pub async fn send_files_to_peer(
        &self,
        peer_id: &str,
        paths: Vec<PathBuf>,
    ) -> Result<TransferRecord, String> {
        if paths.is_empty() {
            return Err("No files selected to send".to_string());
        }
        let (trusted, ip, tls_port) = self.resolve_peer_endpoint(peer_id)?;

        let mut valid_files: Vec<(PathBuf, u64)> = Vec::new();
        let mut total_bytes = 0u64;
        for p in paths {
            let meta = tokio::fs::metadata(&p)
                .await
                .map_err(|e| format!("Failed reading {}: {e}", p.display()))?;
            if !meta.is_file() {
                return Err(format!("Only regular files can be sent: {}", p.display()));
            }
            total_bytes = total_bytes.saturating_add(meta.len());
            valid_files.push((p, meta.len()));
        }

        let batch_id = Uuid::new_v4().to_string();
        let summary = if valid_files.len() == 1 {
            valid_files[0]
                .0
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("file")
                .to_string()
        } else {
            let first = valid_files[0]
                .0
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("file");
            format!("{first} +{} more", valid_files.len() - 1)
        };

        let (cancel_tx, cancel_rx) = watch::channel(false);
        self.active_cancels
            .write()
            .expect("active_cancels lock poisoned")
            .insert(batch_id.clone(), cancel_tx);

        let mut target_peer = trusted.clone();
        target_peer.tls_port = tls_port;
        let file_total = valid_files.len();
        let mut completed_prefix_bytes = 0u64;

        let mut record = TransferRecord {
            id: batch_id.clone(),
            peer_id: trusted.device_id.clone(),
            peer_name: trusted.device_name.clone(),
            direction: TransferDirection::Send,
            summary: summary.clone(),
            file_count: file_total,
            bytes_transferred: 0,
            total_bytes,
            state: TransferState::Transferring,
            error_message: None,
            dest_path: None,
            updated_at_ms: now_timestamp_ms(),
        };
        self.upsert_transfer(record.clone());
        if let Ok(json) = serde_json::to_string(&record) {
            self.callbacks.on_transfer_updated(&json);
        }
        self.publish_snapshot();

        let client = MtlsClient::new(self.identity.clone());
        let mut transfer_err: Option<String> = None;

        for (idx, (path, file_size)) in valid_files.into_iter().enumerate() {
            let eng = self.clone();
            let base_rec = record.clone();

            let cb: UploadProgressFn = Arc::new(move |sent_in_file, _| {
                let total_done = completed_prefix_bytes
                    .saturating_add(sent_in_file)
                    .min(total_bytes);
                let mut upd = base_rec.clone();
                upd.bytes_transferred = total_done;
                upd.updated_at_ms = now_timestamp_ms();
                eng.upsert_transfer(upd.clone());
                if let Ok(json) = serde_json::to_string(&upd) {
                    eng.callbacks.on_transfer_updated(&json);
                }
                eng.publish_snapshot();
            });

            match client
                .upload_file_path(
                    &target_peer,
                    &ip,
                    &path,
                    &batch_id,
                    idx + 1,
                    file_total,
                    Some(cb),
                    Some(cancel_rx.clone()),
                )
                .await
            {
                Ok(_) => {
                    completed_prefix_bytes = completed_prefix_bytes.saturating_add(file_size);
                    record.bytes_transferred = completed_prefix_bytes;
                    record.updated_at_ms = now_timestamp_ms();
                    self.upsert_transfer(record.clone());
                    self.publish_snapshot();
                }
                Err(err) => {
                    transfer_err = Some(err.to_string());
                    if matches!(err, nadi_link_core::mtls_http::NetError::Cancelled) {
                        record.state = TransferState::Cancelled;
                    } else {
                        record.state = TransferState::Failed;
                    }
                    record.error_message = transfer_err.clone();
                    record.updated_at_ms = now_timestamp_ms();
                    break;
                }
            }
        }

        self.active_cancels
            .write()
            .expect("active_cancels lock poisoned")
            .remove(&batch_id);

        if transfer_err.is_none() {
            record.bytes_transferred = total_bytes;
            record.state = TransferState::Completed;
            record.updated_at_ms = now_timestamp_ms();
        }

        self.upsert_transfer(record.clone());
        if let Ok(json) = serde_json::to_string(&record) {
            self.callbacks.on_transfer_updated(&json);
        }
        self.publish_snapshot();

        match transfer_err {
            None => Ok(record),
            Some(err) => Err(err),
        }
    }

    pub fn shutdown(&self) {
        let _ = self.shutdown_tx.send(true);
    }
}

impl PeerCallbacks for AndroidLinkEngine {
    fn receive_dir(&self) -> PathBuf {
        self.staging_dir.clone()
    }

    fn on_clipboard_push<'a>(
        &'a self,
        peer: &'a TrustedPeer,
        msg: ClipboardMessage,
        payload: ValidatedPayload,
    ) -> BoxFuture<'a, Result<ClipboardPushResponse, ApiErrorBody>> {
        Box::pin(async move {
            let cfg = self.config.read().expect("config lock poisoned").clone();
            if !cfg.enabled || cfg.sync_paused || !peer.clipboard_enabled {
                return Err(ApiErrorBody::new(
                    ErrorCode::SyncPaused,
                    "Clipboard sync paused on Android",
                ));
            }
            let message_id = msg.message_id.clone();
            let checksum = msg.checksum.clone();

            match self.store_validated_remote_clipboard(peer, &msg, &payload) {
                Ok(pending) => {
                    if let Ok(json) = serde_json::to_string(&pending) {
                        self.callbacks.on_clipboard_received(&json);
                    }
                    // On Tier 0 Android, clipboard is NEVER written silently: user pulls it via Pull QS Tile or UI.
                    Ok(ClipboardPushResponse {
                        ok: true,
                        applied: false,
                        deduplicated: false,
                        message_id,
                        checksum,
                    })
                }
                Err(err) => Err(ApiErrorBody::new(ErrorCode::ClipboardWriteFailed, err)),
            }
        })
    }

    fn on_clipboard_pull<'a>(
        &'a self,
        peer: &'a TrustedPeer,
    ) -> BoxFuture<'a, Result<ClipboardMessage, ApiErrorBody>> {
        Box::pin(async move {
            let cfg = self.config.read().expect("config lock poisoned").clone();
            if !cfg.enabled || cfg.sync_paused || !peer.clipboard_enabled {
                return Err(ApiErrorBody::new(
                    ErrorCode::SyncPaused,
                    "Clipboard sync paused on Android",
                ));
            }
            self.last_local_pushed
                .read()
                .expect("last_local_pushed lock poisoned")
                .clone()
                .ok_or_else(|| {
                    ApiErrorBody::new(
                        ErrorCode::ClipboardReadFailed,
                        "Use Send Clipboard Quick Tile on Android to push clipboard",
                    )
                })
        })
    }

    fn on_file_receiving<'a>(
        &'a self,
        peer: &'a TrustedPeer,
        batch_id: &'a str,
        file_name: &'a str,
        file_index: usize,
        file_total: usize,
        bytes_received: u64,
        total_bytes: u64,
    ) -> BoxFuture<'a, ()> {
        Box::pin(async move {
            let rec = TransferRecord {
                id: batch_id.to_string(),
                peer_id: peer.device_id.clone(),
                peer_name: peer.device_name.clone(),
                direction: TransferDirection::Receive,
                summary: if file_total > 1 {
                    format!("{file_name} ({file_index}/{file_total})")
                } else {
                    file_name.to_string()
                },
                file_count: file_total,
                bytes_transferred: bytes_received,
                total_bytes,
                state: TransferState::Transferring,
                error_message: None,
                dest_path: None,
                updated_at_ms: now_timestamp_ms(),
            };
            self.upsert_transfer(rec.clone());
            if let Ok(json) = serde_json::to_string(&rec) {
                self.callbacks.on_transfer_updated(&json);
            }
            self.publish_snapshot();
        })
    }

    fn on_file_received<'a>(
        &'a self,
        peer: &'a TrustedPeer,
        batch_id: &'a str,
        file_index: usize,
        file_total: usize,
        received: ReceivedFile,
    ) -> BoxFuture<'a, ()> {
        Box::pin(async move {
            let done = file_index >= file_total;
            let notice = ReceivedFileNotice {
                batch_id: batch_id.to_string(),
                peer_id: peer.device_id.clone(),
                peer_name: peer.device_name.clone(),
                file_name: received.file_name.clone(),
                temp_path: received.path.display().to_string(),
                size: received.size,
                file_index,
                file_total,
            };
            if let Ok(json) = serde_json::to_string(&notice) {
                self.callbacks.on_file_received(&json);
            }

            let rec = TransferRecord {
                id: batch_id.to_string(),
                peer_id: peer.device_id.clone(),
                peer_name: peer.device_name.clone(),
                direction: TransferDirection::Receive,
                summary: if file_total > 1 {
                    format!("{} ({file_index}/{file_total})", received.file_name)
                } else {
                    received.file_name.clone()
                },
                file_count: file_total,
                bytes_transferred: received.size,
                total_bytes: received.size,
                state: if done {
                    TransferState::Completed
                } else {
                    TransferState::Transferring
                },
                error_message: None,
                dest_path: Some(received.path.display().to_string()),
                updated_at_ms: now_timestamp_ms(),
            };
            self.upsert_transfer(rec.clone());
            if let Ok(json) = serde_json::to_string(&rec) {
                self.callbacks.on_transfer_updated(&json);
            }
            self.publish_snapshot();
        })
    }

    fn on_pair_requested<'a>(&'a self, view: PendingPairView) -> BoxFuture<'a, ()> {
        Box::pin(async move {
            if let Ok(json) = serde_json::to_string(&view) {
                self.callbacks.on_pairing_requested(&json);
            }
            self.publish_snapshot();
        })
    }

    fn on_pair_completed<'a>(&'a self, _peer: TrustedPeer) -> BoxFuture<'a, ()> {
        Box::pin(async move {
            self.publish_snapshot();
        })
    }

    fn on_root_exec<'a>(
        &'a self,
        _peer: &'a TrustedPeer,
        req: RootExecRequest,
    ) -> BoxFuture<'a, Result<RootExecResponse, ApiErrorBody>> {
        Box::pin(async move {
            let allow = self
                .config
                .read()
                .expect("config lock poisoned")
                .allow_root_shell;
            let tier = self.identity.tier();
            if !allow || tier == DeviceTier::Standard {
                return Err(ApiErrorBody::new(
                    ErrorCode::CapabilityUnsupported,
                    "Remote root shell is disabled or device is not rooted",
                ));
            }
            let cmd = req.command.clone();
            let timeout = if req.timeout_secs == 0 {
                15
            } else {
                req.timeout_secs.min(60)
            };
            let callbacks = self.callbacks.clone();
            match tokio::task::spawn_blocking(move || callbacks.on_root_exec(&cmd, timeout)).await {
                Ok(Ok(resp)) => Ok(resp),
                Ok(Err(err)) => Err(ApiErrorBody::new(ErrorCode::CommandRejected, err)),
                Err(join_err) => Err(ApiErrorBody::new(
                    ErrorCode::InternalError,
                    format!("Root command task failed: {join_err}"),
                )),
            }
        })
    }
}

pub struct StartedAndroidEngine {
    pub engine: AndroidLinkEngine,
    _server: MtlsServerHandle,
    tasks: Vec<tokio::task::JoinHandle<()>>,
}

impl StartedAndroidEngine {
    pub async fn start(
        state_dir: PathBuf,
        staging_dir: PathBuf,
        default_device_name: &str,
        tier: DeviceTier,
        capabilities: Vec<String>,
        callbacks: Arc<dyn EngineCallbacks>,
    ) -> anyhow::Result<Self> {
        ensure_private_dir(&state_dir)?;
        ensure_private_dir(&staging_dir)?;

        let cfg = load_or_create_android_config(&state_dir, default_device_name)?;
        let identity = Arc::new(load_or_create_identity(
            &state_dir,
            &cfg.device_name,
            Platform::Android,
        )?);
        if identity.device_name() != cfg.device_name {
            identity.set_device_name(cfg.device_name.clone());
            let _ = save_identity(&state_dir, &identity);
        }

        let mut eff_caps = capabilities;
        for req in [CAP_CLIPBOARD, CAP_FILES, CAP_QR_PAIR] {
            if !eff_caps.iter().any(|c| c == req) {
                eff_caps.push(req.to_string());
            }
        }
        identity.set_tier(tier);
        identity.set_capabilities(eff_caps);

        let trust = TrustRegistry::load_in_dir(&state_dir)?;
        let pairing = PairingManager::new(identity.clone(), trust.clone());
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let (discovery, disc_task) = DiscoveryHandle::start(
            identity.clone(),
            trust.clone(),
            DiscoveryConfig {
                discovery_port: cfg.discovery_port,
                tls_port: cfg.tls_port,
                ..Default::default()
            },
            shutdown_rx.clone(),
        )
        .await?;

        let engine = AndroidLinkEngine {
            state_dir: state_dir.clone(),
            staging_dir,
            identity: identity.clone(),
            trust: trust.clone(),
            pairing: pairing.clone(),
            discovery: discovery.clone(),
            config: Arc::new(RwLock::new(cfg.clone())),
            peer_status: Arc::new(RwLock::new(HashMap::new())),
            pending_remote_clipboard: Arc::new(RwLock::new(None)),
            last_local_pushed: Arc::new(RwLock::new(None)),
            last_clipboard: Arc::new(RwLock::new(None)),
            transfers: Arc::new(RwLock::new(VecDeque::new())),
            active_cancels: Arc::new(RwLock::new(HashMap::new())),
            callbacks,
            shutdown_tx,
        };

        let server = start_mtls_server(
            std::net::SocketAddr::from(([0, 0, 0, 0], cfg.tls_port)),
            identity.clone(),
            trust,
            pairing,
            Arc::new(engine.clone()),
            TlsAuthPolicy::AllowPairingRequests,
            shutdown_rx.clone(),
        )
        .await?;
        info!(
            "nadi-link-jni mTLS server started on port {} (device_id={})",
            server.local_addr().port(),
            identity.device_id
        );

        let monitor_task = spawn_lan_monitor(engine.clone(), shutdown_rx);
        engine.publish_snapshot();

        Ok(Self {
            engine,
            _server: server,
            tasks: vec![disc_task, monitor_task],
        })
    }

    pub async fn wait_until_shutdown(self) {
        let mut rx = self.engine.shutdown_tx.subscribe();
        while !*rx.borrow() {
            if rx.changed().await.is_err() {
                break;
            }
        }
        for t in self.tasks {
            let _ = t.await;
        }
    }
}

fn spawn_lan_monitor(
    engine: AndroidLinkEngine,
    mut shutdown_rx: watch::Receiver<bool>,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut disc_rx = engine.discovery.subscribe();
        let mut tick = tokio::time::interval(MONITOR_INTERVAL);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

        loop {
            probe_trusted_peers(&engine).await;
            tokio::select! {
                _ = shutdown_rx.changed() => {
                    if *shutdown_rx.borrow() {
                        break;
                    }
                }
                _ = tick.tick() => {}
                _ = disc_rx.changed() => {
                    engine.publish_snapshot();
                }
            }
        }
    })
}

async fn probe_trusted_peers(engine: &AndroidLinkEngine) {
    let cfg = engine.config.read().expect("config lock poisoned").clone();
    if !cfg.enabled {
        let mut guard = engine.peer_status.write().expect("peer_status lock poisoned");
        if guard.values().any(|s| s.connected) {
            for s in guard.values_mut() {
                s.connected = false;
                s.rtt_ms = None;
            }
            drop(guard);
            engine.publish_snapshot();
        }
        return;
    }

    let peers = engine.trust.list();
    let client = MtlsClient::new(engine.identity.clone());
    let mut changed = false;

    for tp in peers {
        let disc = engine.discovery.get_peer(&tp.device_id);
        let candidate_ip = disc
            .as_ref()
            .map(|d| d.ip.clone())
            .or_else(|| tp.last_known_ip.clone());
        let target_port = disc.as_ref().map(|d| d.tls_port).unwrap_or(tp.tls_port);

        let mut target = tp.clone();
        target.tls_port = target_port;

        let (connected, rtt_ms, active_ip, live_name, live_tier, live_caps) =
            if let Some(ref ip) = candidate_ip {
                let t0 = Instant::now();
                match client.heartbeat(&target, ip, cfg.tls_port).await {
                    Ok(hb) => {
                        let rtt = t0.elapsed().as_millis() as u64;
                        let _ = engine.trust.update_seen_peer(
                            &tp.device_id,
                            Some(ip),
                            target_port,
                            Some(&hb.device_name),
                            Some(hb.tier),
                            Some(&hb.capabilities),
                        );
                        (
                            true,
                            Some(rtt),
                            Some(ip.clone()),
                            hb.device_name,
                            hb.tier,
                            hb.capabilities,
                        )
                    }
                    Err(err) => {
                        warn!("heartbeat failed for {}: {err}", tp.device_id);
                        (
                            false,
                            None,
                            Some(ip.clone()),
                            tp.device_name.clone(),
                            tp.tier,
                            tp.capabilities.clone(),
                        )
                    }
                }
            } else {
                (
                    false,
                    None,
                    tp.last_known_ip.clone(),
                    tp.device_name.clone(),
                    tp.tier,
                    tp.capabilities.clone(),
                )
            };

        let fingerprint = match nadi_link_core::crypto::decode_pubkey_b64(&tp.pubkey_b64) {
            Ok(pk) => nadi_link_core::crypto::format_pubkey_fingerprint(&pk),
            Err(_) => String::new(),
        };

        let next = PairedPeerStatus {
            device_id: tp.device_id.clone(),
            device_name: live_name,
            platform: tp.platform,
            tier: live_tier,
            capabilities: live_caps,
            fingerprint,
            connected,
            ip: active_ip,
            tls_port: target_port,
            rtt_ms,
            last_seen_ms: if connected {
                Some(now_timestamp_ms())
            } else {
                engine
                    .peer_status
                    .read()
                    .expect("peer_status lock poisoned")
                    .get(&tp.device_id)
                    .and_then(|p| p.last_seen_ms)
            },
            clipboard_enabled: tp.clipboard_enabled,
            allow_root_shell: tp.allow_root_shell,
        };

        let mut guard = engine.peer_status.write().expect("peer_status lock poisoned");
        let prev = guard.get(&tp.device_id);
        if prev != Some(&next) {
            guard.insert(tp.device_id.clone(), next);
            changed = true;
        }
    }

    if changed {
        engine.publish_snapshot();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use nadi_link_core::limits::CAP_ROOT_SHELL;
    use std::sync::Mutex;

    #[derive(Default)]
    struct MockCallbacks {
        states: Mutex<Vec<String>>,
        clips: Mutex<Vec<String>>,
    }

    impl EngineCallbacks for MockCallbacks {
        fn on_state_changed(&self, snapshot_json: &str) {
            self.states.lock().unwrap().push(snapshot_json.to_string());
        }
        fn on_pairing_requested(&self, _pair_json: &str) {}
        fn on_clipboard_received(&self, clip_json: &str) {
            self.clips.lock().unwrap().push(clip_json.to_string());
        }
        fn on_file_received(&self, _file_json: &str) {}
        fn on_transfer_updated(&self, _transfer_json: &str) {}
        fn on_root_exec(&self, cmd: &str, _timeout_secs: u64) -> Result<RootExecResponse, String> {
            Ok(RootExecResponse {
                ok: true,
                exit_code: 0,
                stdout: format!("ran:{cmd}"),
                stderr: String::new(),
                duration_ms: 1,
            })
        }
    }

    #[tokio::test]
    async fn engine_config_clip_buffer_and_root_exec_gate() {
        let dir = tempfile::tempdir().unwrap();
        let state_dir = dir.path().join("state");
        let staging_dir = dir.path().join("staging");
        let mut cfg = AndroidLinkConfig::default();
        cfg.tls_port = 0;
        cfg.discovery_port = 0;
        ensure_private_dir(&state_dir).unwrap();
        save_android_config(&state_dir, &cfg).unwrap();

        let cb = Arc::new(MockCallbacks::default());
        let started = StartedAndroidEngine::start(
            state_dir,
            staging_dir,
            "OnePlus Test",
            DeviceTier::Standard,
            vec![CAP_CLIPBOARD.into(), CAP_FILES.into()],
            cb.clone(),
        )
        .await
        .unwrap();

        let eng = &started.engine;

        // 1. Standard tier rejects on_root_exec with 403 CapabilityUnsupported.
        let dummy_peer = TrustedPeer {
            device_id: "peer-1".into(),
            device_name: "Nadi PC".into(),
            platform: Platform::Nadi,
            tier: DeviceTier::Desktop,
            capabilities: vec![CAP_CLIPBOARD.into()],
            pubkey_b64: "AAAA".into(),
            cert_sha256_hex: "00".into(),
            paired_at_ms: 1,
            last_known_ip: Some("127.0.0.1".into()),
            tls_port: 45887,
            clipboard_enabled: true,
            allow_root_shell: false,
        };

        let root_err = eng
            .on_root_exec(
                &dummy_peer,
                RootExecRequest {
                    command: "id".into(),
                    timeout_secs: 5,
                },
            )
            .await
            .unwrap_err();
        assert_eq!(root_err.code, ErrorCode::CapabilityUnsupported);

        // 2. Enabling Root tier + allow_root_shell executes callback cleanly.
        eng.set_tier_and_capabilities(
            DeviceTier::Root,
            vec![CAP_CLIPBOARD.into(), CAP_FILES.into(), CAP_ROOT_SHELL.into()],
            true,
        )
        .unwrap();
        let ok_res = eng
            .on_root_exec(
                &dummy_peer,
                RootExecRequest {
                    command: "id".into(),
                    timeout_secs: 5,
                },
            )
            .await
            .unwrap();
        assert_eq!(ok_res.stdout, "ran:id");

        // 3. Incoming clipboard buffers into pending_remote_clipboard without applying silently.
        let clip_msg = ClipboardMessage::new_text("peer-1", 1, "hello from nadi").unwrap();
        let validated = clip_msg.validate_and_decode().unwrap();
        let push_resp = eng
            .on_clipboard_push(&dummy_peer, clip_msg, validated)
            .await
            .unwrap();
        assert!(push_resp.ok);
        assert!(!push_resp.applied);
        assert_eq!(cb.clips.lock().unwrap().len(), 1);
        let buffered_json = eng.pending_remote_clipboard_json();
        assert!(buffered_json.contains("hello from nadi"));

        eng.shutdown();
    }
}
