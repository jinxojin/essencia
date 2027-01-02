//! Production LAN binding: mDNS discovery for direct iroh peers
//! (ADR-0004, feature `lan-discovery`).
//!
//! `bind_endpoint_lan` binds a `Minimal`-preset endpoint whose address
//! lookup is fed by `_essencia-sync._tcp` announcements: TXT carries only
//! public addressing (`device`, `node`, `addrs`), and resolved A/AAAA
//! records are unioned with the TXT socket addresses. Discovery is a
//! hint, never authority — a spoofed record at worst causes a dial that
//! then fails paired-endpoint authentication in the session (ADR-0003).
//!
//! `bind_endpoint_lan_with_relay(..., allow_relay = true)` additionally
//! binds the `presets::N0` preset (n0 relay + DNS/Pkarr discovery +
//! hole-punching) so peers on a VPN or 5G cellular can reach each other
//! by `EndpointId`, while the same mDNS `MemoryLookup` is attached so
//! local Wi-Fi peers still resolve directly. Relay is opt-in only
//! (`SyncPrefs.allow_relay`, default `false`); payloads stay AEAD-sealed
//! and peers stay pinned by `node_id` regardless of path.
//!
//! Lifetime is the caller's: dropping [`LanDiscovery`] shuts the daemon
//! down and aborts the browse task. Bind it for a sync session on
//! battery-powered devices; never as a hidden always-on service.

use std::collections::BTreeSet;
use std::net::{IpAddr, SocketAddr};

use essencia_core::ids::DeviceId;
use iroh::EndpointId;
use iroh::SecretKey;
use iroh::address_lookup::memory::MemoryLookup;
use iroh::address_lookup::{EndpointData, EndpointInfo};
use iroh::endpoint::Endpoint;
use iroh::endpoint::presets::{Minimal, N0};
use mdns_sd::{ResolvedService, ServiceDaemon, ServiceEvent, ServiceInfo};

use crate::iroh_transport::{ALPN, IrohError, PAIR_ALPN, memory_lookup};

/// mDNS service type for Essencia sync peers (mdns-sd 0.22 requires the
/// full `._tcp.local.` suffix on both register and browse).
pub const SERVICE_TYPE: &str = "_essencia-sync._tcp.local.";
/// Cap on addresses taken from one announcement (spoof/bloat guard).
const MAX_ADDRS: usize = 16;

/// A bound endpoint plus its running LAN discovery. Drop to stop.
pub struct LanDiscovery {
    daemon: ServiceDaemon,
    task: Option<tokio::task::JoinHandle<()>>,
}

impl Drop for LanDiscovery {
    fn drop(&mut self) {
        let _ = self.daemon.shutdown();
        if let Some(task) = self.task.take() {
            task.abort();
        }
    }
}

/// Binds an endpoint that discovers LAN peers via mDNS. Dial peers
/// afterwards with the usual `sync_now(&endpoint, peer_id, …)`.
///
/// With `secret = Some(..)` the endpoint id is derived from that secret
/// key, so it stays stable across rebinds and process restarts (the
/// persisted-secret flow of ADR-0006 §5: shells bind per session but
/// pair by node id). `None` keeps today's random-per-bind identity.
pub async fn bind_endpoint_lan(
    device: &DeviceId,
    secret: Option<SecretKey>,
) -> Result<(Endpoint, LanDiscovery), IrohError> {
    bind_endpoint_lan_with_relay(device, secret, false).await
}

/// Like [`bind_endpoint_lan`], but with opt-in relay: when `allow_relay`
/// is true the endpoint uses `presets::N0` (n0 relay + DNS/Pkarr
/// discovery + NAT hole-punching) for VPN / 5G reachability by
/// `EndpointId`; when false it keeps the LAN-only `presets::Minimal`
/// binding. Both paths attach the same mDNS `MemoryLookup`, so local
/// Wi-Fi discovery works either way.
pub async fn bind_endpoint_lan_with_relay(
    device: &DeviceId,
    secret: Option<SecretKey>,
    allow_relay: bool,
) -> Result<(Endpoint, LanDiscovery), IrohError> {
    let lookup = memory_lookup();
    let mut builder = if allow_relay {
        Endpoint::builder(N0)
    } else {
        Endpoint::builder(Minimal)
    }
    .address_lookup(lookup.clone())
    .alpns(vec![ALPN.to_vec(), PAIR_ALPN.to_vec()]);
    if let Some(secret) = secret {
        builder = builder.secret_key(secret);
    }
    let endpoint = builder.bind().await?;

    let daemon =
        ServiceDaemon::new().map_err(|e| IrohError::LanDiscovery(format!("daemon: {e}")))?;

    let sockets: Vec<SocketAddr> = endpoint.bound_sockets().into_iter().collect();
    let port = sockets.first().map(|s| s.port()).unwrap_or(9);
    let txt_addrs: Vec<String> = sockets
        .iter()
        .filter(|s| !s.ip().is_unspecified())
        .take(MAX_ADDRS)
        .map(|s| s.to_string())
        .collect();
    let txt_addrs = txt_addrs.join(",");
    let instance = device.to_string();
    let host = format!("essencia-{instance}.local.");
    let node = endpoint.id().to_string();
    let properties = [
        ("device", instance.as_str()),
        ("node", node.as_str()),
        ("addrs", txt_addrs.as_str()),
    ];
    let info = ServiceInfo::new(
        SERVICE_TYPE,
        &instance,
        &host,
        &[] as &[IpAddr],
        port,
        &properties[..],
    )
    .map_err(|e| IrohError::LanDiscovery(format!("service info: {e}")))?
    .enable_addr_auto();
    daemon
        .register(info)
        .map_err(|e| IrohError::LanDiscovery(format!("register: {e}")))?;

    let receiver = daemon
        .browse(SERVICE_TYPE)
        .map_err(|e| IrohError::LanDiscovery(format!("browse: {e}")))?;
    let task = tokio::task::spawn_blocking(move || {
        while let Ok(event) = receiver.recv() {
            if let ServiceEvent::ServiceResolved(resolved) = event
                && let Some((endpoint_id, addrs)) = parse_resolved(&resolved)
            {
                lookup.add_endpoint_info(EndpointInfo::from_parts(
                    endpoint_id,
                    EndpointData::from(addrs),
                ));
            }
        }
    });

    Ok((
        endpoint,
        LanDiscovery {
            daemon,
            task: Some(task),
        },
    ))
}

/// Parses one resolved announcement into `(EndpointId, socket addrs)`.
/// Unions TXT `addrs` with resolved A/AAAA + port. Strict shapes only:
/// malformed records return `None` and are dropped, never partially used
/// beyond the address set.
fn parse_resolved(resolved: &ResolvedService) -> Option<(EndpointId, BTreeSet<SocketAddr>)> {
    let device = resolved.txt_properties.get_property_val_str("device")?;
    // Shape-check the device id even though lookup keys on EndpointId:
    // a record without a well-formed device claim is not one of ours.
    DeviceId::parse(device).ok()?;
    let node = resolved.txt_properties.get_property_val_str("node")?;
    let endpoint_id: EndpointId = node.parse().ok()?;

    let mut addrs: BTreeSet<SocketAddr> = BTreeSet::new();
    if let Some(txt) = resolved.txt_properties.get_property_val_str("addrs") {
        // Filter before capping: junk entries must not crowd valid
        // addresses out of the cap. Stop once the cap is full so a
        // bloated record still costs bounded work.
        for part in txt.split(',') {
            if addrs.len() >= MAX_ADDRS {
                break;
            }
            if let Ok(addr) = part.trim().parse::<SocketAddr>()
                && !addr.ip().is_unspecified()
                && addr.port() != 0
            {
                addrs.insert(addr);
            }
        }
    }
    if resolved.port != 0 {
        for ip in resolved.addresses.iter().map(|scoped| scoped.to_ip_addr()) {
            if !ip.is_unspecified() && addrs.len() < MAX_ADDRS {
                addrs.insert(SocketAddr::new(ip, resolved.port));
            }
        }
    }
    if addrs.is_empty() {
        return None;
    }
    Some((endpoint_id, addrs))
}

/// The shared lookup type used by the LAN binding (see `bind_endpoint_lan`).
pub type LanLookup = MemoryLookup;

#[cfg(test)]
mod tests {
    use super::*;

    fn resolved_with_txt(
        entries: &[(&str, &str)],
        addresses: std::collections::HashSet<mdns_sd::ScopedIp>,
        port: u16,
    ) -> ResolvedService {
        // ResolvedService is non-exhaustive and TxtProperties has no
        // public builder, so build via ServiceInfo (the crate's own
        // conversion) and override the pub address/port fields.
        let info = ServiceInfo::new(
            SERVICE_TYPE,
            "x",
            "essencia-x.local.",
            &[] as &[std::net::IpAddr],
            port,
            entries,
        )
        .unwrap();
        let mut resolved = info.as_resolved_service();
        resolved.addresses = addresses;
        resolved.port = port;
        resolved
    }

    #[tokio::test]
    async fn secret_key_makes_endpoint_id_stable_across_rebinds() {
        // ADR-0006 §5: shells bind per session but pair by node id, so the
        // persisted secret must reproduce the same EndpointId every bind.
        let device = DeviceId::generate();
        let secret = SecretKey::generate();

        let (endpoint, _disc) = bind_endpoint_lan(&device, Some(secret.clone()))
            .await
            .unwrap();
        let first = endpoint.id();
        assert_eq!(first.to_string(), secret.public().to_string());
        drop(endpoint);
        drop(_disc);

        let (endpoint, _disc) = bind_endpoint_lan(&device, Some(secret.clone()))
            .await
            .unwrap();
        assert_eq!(endpoint.id(), first);
        drop(endpoint);
        drop(_disc);

        let (endpoint, _disc) = bind_endpoint_lan(&device, Some(SecretKey::generate()))
            .await
            .unwrap();
        assert_ne!(endpoint.id(), first);
    }

    #[tokio::test]
    async fn relay_flag_binds_cleanly_with_stable_endpoint_id() {
        // Both presets share the dual-ALPN + mDNS lookup wiring in
        // `bind_endpoint_lan_with_relay`; relay on/off must bind cleanly
        // and keep the secret-derived EndpointId stable.
        let device = DeviceId::generate();
        let secret = SecretKey::generate();
        for allow_relay in [false, true] {
            let (endpoint, _disc) =
                bind_endpoint_lan_with_relay(&device, Some(secret.clone()), allow_relay)
                    .await
                    .unwrap();
            assert_eq!(endpoint.id().to_string(), secret.public().to_string());
            drop(endpoint);
            drop(_disc);
        }
        // The legacy wrapper is the LAN-only (`false`) path.
        let (endpoint, _disc) = bind_endpoint_lan(&device, Some(secret.clone()))
            .await
            .unwrap();
        assert_eq!(endpoint.id().to_string(), secret.public().to_string());
    }

    #[tokio::test]
    async fn parse_accepts_well_formed_announcement() {
        // A minted endpoint id gives us a real, parseable EndpointId.
        let endpoint = Endpoint::builder(Minimal).bind().await.unwrap();
        let node = endpoint.id().to_string();
        let device = DeviceId::generate();
        let resolved = resolved_with_txt(
            &[
                ("device", device.as_str()),
                ("node", &node),
                ("addrs", "192.0.2.10:4000, 192.0.2.11:4000"),
            ],
            Default::default(),
            9,
        );
        let (id, addrs) = parse_resolved(&resolved).unwrap();
        assert_eq!(id, endpoint.id());
        assert_eq!(addrs.len(), 2);
        assert!(addrs.contains(&"192.0.2.10:4000".parse().unwrap()));
    }

    #[tokio::test]
    async fn parse_unions_resolved_addresses_with_txt() {
        let endpoint = Endpoint::builder(Minimal).bind().await.unwrap();
        let node = endpoint.id().to_string();
        let device = DeviceId::generate();
        let mut addresses = std::collections::HashSet::new();
        addresses.insert(mdns_sd::ScopedIp::from(
            "198.51.100.7".parse::<std::net::IpAddr>().unwrap(),
        ));
        let resolved = resolved_with_txt(
            &[("device", device.as_str()), ("node", &node), ("addrs", "")],
            addresses,
            5000,
        );
        let (_, addrs) = parse_resolved(&resolved).unwrap();
        assert!(addrs.contains(&"198.51.100.7:5000".parse().unwrap()));
    }

    #[test]
    fn parse_filters_txt_addrs_before_capping() {
        // Junk entries ahead of the cap must not starve valid addresses
        // that appear after them; the cap applies to what survives.
        let node = SecretKey::generate().public().to_string();
        let device = DeviceId::generate();
        // Short junk: one TXT property is capped at 255 bytes.
        let junk = vec!["x"; MAX_ADDRS].join(",");
        let txt = format!("{junk},192.0.2.10:4000");
        let resolved = resolved_with_txt(
            &[
                ("device", device.as_str()),
                ("node", &node),
                ("addrs", &txt),
            ],
            Default::default(),
            9,
        );
        let (_, addrs) = parse_resolved(&resolved).unwrap();
        assert_eq!(addrs.len(), 1);
        assert!(addrs.contains(&"192.0.2.10:4000".parse().unwrap()));

        // The cap still bounds the surviving set.
        let valid: Vec<String> = (0..MAX_ADDRS + 1)
            .map(|i| format!("10.0.0.{}:1", i + 1))
            .collect();
        let txt = format!("{junk},{}", valid.join(","));
        let resolved = resolved_with_txt(
            &[
                ("device", device.as_str()),
                ("node", &node),
                ("addrs", &txt),
            ],
            Default::default(),
            9,
        );
        let (_, addrs) = parse_resolved(&resolved).unwrap();
        assert_eq!(addrs.len(), MAX_ADDRS);
    }

    #[test]
    fn parse_rejects_port_zero_addresses() {
        let node = SecretKey::generate().public().to_string();
        let device = DeviceId::generate();
        // TXT address with port 0 is undiallable and dropped, without
        // rejecting the rest of the announcement.
        let resolved = resolved_with_txt(
            &[
                ("device", device.as_str()),
                ("node", &node),
                ("addrs", "192.0.2.10:0,192.0.2.11:4000"),
            ],
            Default::default(),
            9,
        );
        let (_, addrs) = parse_resolved(&resolved).unwrap();
        assert_eq!(addrs.len(), 1);
        assert!(addrs.contains(&"192.0.2.11:4000".parse().unwrap()));

        // Port-0-only TXT announcement yields nothing.
        let resolved = resolved_with_txt(
            &[
                ("device", device.as_str()),
                ("node", &node),
                ("addrs", "192.0.2.10:0"),
            ],
            Default::default(),
            9,
        );
        assert!(parse_resolved(&resolved).is_none());

        // Resolved A/AAAA records with port 0 are likewise dropped.
        let mut addresses = std::collections::HashSet::new();
        addresses.insert(mdns_sd::ScopedIp::from(
            "198.51.100.7".parse::<std::net::IpAddr>().unwrap(),
        ));
        let resolved = resolved_with_txt(
            &[("device", device.as_str()), ("node", &node), ("addrs", "")],
            addresses,
            0,
        );
        assert!(parse_resolved(&resolved).is_none());
    }

    #[test]
    fn parse_rejects_malformed_announcements() {
        let device = DeviceId::generate();
        // Bad device shape.
        let resolved = resolved_with_txt(
            &[
                ("device", "nope"),
                ("node", "whatever"),
                ("addrs", "192.0.2.1:1"),
            ],
            Default::default(),
            9,
        );
        assert!(parse_resolved(&resolved).is_none());
        // Good device, garbage node id.
        let resolved = resolved_with_txt(
            &[
                ("device", device.as_str()),
                ("node", "!!"),
                ("addrs", "192.0.2.1:1"),
            ],
            Default::default(),
            9,
        );
        assert!(parse_resolved(&resolved).is_none());
        // Good shapes, but every address is garbage/unspecified.
        let resolved = resolved_with_txt(
            &[
                ("device", device.as_str()),
                ("node", &"a".repeat(52)),
                ("addrs", "garbage,0.0.0.0:9"),
            ],
            Default::default(),
            9,
        );
        assert!(parse_resolved(&resolved).is_none());
    }
}
