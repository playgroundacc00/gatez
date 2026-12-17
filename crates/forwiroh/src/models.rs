//! Owned response types. Unknown response fields are accepted; policy extensions
//! survive round trips instead of silently losing permissions.
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;

fn default_restricted() -> bool {
    true
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct PeerPolicy {
    /// Fail closed, matching `store::Policy`: only an explicit
    /// `"restricted": false` means unrestricted access.
    #[serde(default = "default_restricted")]
    pub restricted: bool,
    #[serde(default)]
    pub services: BTreeMap<String, String>,
    #[serde(default)]
    pub socks_networks: Vec<String>,
    #[serde(default)]
    pub socks_ports: Vec<u16>,
    #[serde(default)]
    pub reverse_ports: Vec<u16>,
    #[serde(default)]
    pub vpn: Option<VpnPolicy>,
    #[serde(flatten)]
    additional: BTreeMap<String, Value>,
}
impl Default for PeerPolicy {
    fn default() -> Self {
        Self {
            restricted: true,
            services: BTreeMap::new(),
            socks_networks: Vec::new(),
            socks_ports: Vec::new(),
            reverse_ports: Vec::new(),
            vpn: None,
            additional: BTreeMap::new(),
        }
    }
}
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct VpnPolicy {
    pub routes: Vec<String>,
    pub local_ip: String,
    pub peer_ip: String,
    #[serde(default)]
    pub tun: String,
    #[serde(flatten)]
    additional: BTreeMap<String, Value>,
}
#[derive(Clone, Debug, Deserialize)]
#[non_exhaustive]
pub struct PolicySnapshot {
    pub policy: PeerPolicy,
    pub revision: String,
    pub policy_schema_version: u32,
}
#[derive(Clone, Debug, Deserialize)]
#[non_exhaustive]
pub struct Peer {
    pub id: String,
    pub name: String,
    pub device: String,
    pub connected: bool,
    pub path: Option<String>,
    pub key_exchange_group: Option<String>,
    pub policy: PeerPolicy,
    pub policy_revision: Option<String>,
}
#[derive(Clone, Debug, Deserialize)]
#[non_exhaustive]
pub struct Tunnel {
    pub id: crate::TunnelId,
    pub peer: String,
    pub kind: String,
    pub detail: String,
    pub session_id: Option<crate::VpnSessionId>,
}
#[derive(Clone, Debug, Deserialize)]
#[non_exhaustive]
pub struct Status {
    pub id: String,
    pub name: String,
    pub version: String,
    #[serde(default)]
    pub peers: Vec<Peer>,
    #[serde(default)]
    pub tunnels: Vec<Tunnel>,
}
#[derive(Clone, Debug, Deserialize)]
#[non_exhaustive]
pub struct Invitation {
    pub id: String,
    pub uri: String,
    pub expires: u64,
}
#[derive(Clone, Debug, Deserialize)]
#[non_exhaustive]
pub struct PairingRequest {
    pub id: String,
    pub peer: String,
    pub name: String,
    pub device: String,
    /// Proposed access on this device. Older cores can omit it.
    pub access: Option<String>,
}
#[derive(Clone, Debug, Deserialize)]
#[non_exhaustive]
pub struct Event {
    pub event: String,
    #[serde(flatten)]
    pub fields: BTreeMap<String, Value>,
}
