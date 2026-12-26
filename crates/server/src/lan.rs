//! Lets the app find the server in the local network, so that nobody has to type an address.

use crate::config::Config;
use mdns_sd::{IfKind, ServiceDaemon, ServiceInfo};
use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::time::Duration;

const SERVICE: &str = "_onritsu._tcp.local.";
/// The address changes when the machine joins another network.
const LOOK_EVERY: Duration = Duration::from_secs(20);
/// Networks that no phone is in: containers, virtual machines and VPNs.
const VIRTUAL: [&str; 17] = [
    "docker", "br-", "veth", "virbr", "vnet", "vmnet", "vboxnet", "virtualbox", "vethernet", "vmware", "tun", "tap", "wg",
    "tailscale", "zt", "podman", "cni",
];

/// Where phones in the same network reach the server. `None` when only this machine does, and in a
/// container, which does not know the address of its host.
pub fn url(config: &Config) -> Option<String> {
    if let Some(url) = &config.public_url {
        return Some(url.clone());
    }
    let bound = config.bind_addr.ip();
    let ip = if bound.is_unspecified() { address()? } else { bound };
    (!ip.is_loopback()).then(|| format!("http://{}", std::net::SocketAddr::new(ip, config.bind_addr.port())))
}

fn address() -> Option<IpAddr> {
    if ["/.dockerenv", "/run/.containerenv"].iter().any(|file| std::path::Path::new(file).exists()) {
        return None;
    }
    let found: Vec<(String, Ipv4Addr)> = if_addrs::get_if_addrs()
        .ok()?
        .into_iter()
        .filter_map(|i| match i.ip() {
            IpAddr::V4(ip) => Some((i.name, ip)),
            IpAddr::V6(_) => None,
        })
        .collect();
    choose(&found, route()).map(IpAddr::V4)
}

/// The address this machine uses for the internet. Nothing is sent.
fn route() -> Option<Ipv4Addr> {
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
    socket.connect((Ipv4Addr::new(192, 0, 2, 1), 9)).ok()?;
    match socket.local_addr().ok()?.ip() {
        IpAddr::V4(ip) => Some(ip),
        IpAddr::V6(_) => None,
    }
}

/// With a VPN the way to the internet is not the one phones come from.
fn choose(found: &[(String, Ipv4Addr)], route: Option<Ipv4Addr>) -> Option<Ipv4Addr> {
    let real = || {
        found.iter().filter(|(name, ip)| {
            let name = name.to_lowercase();
            ip.is_private() && !VIRTUAL.iter().any(|v| name.starts_with(v))
        })
    };
    real().find(|(_, ip)| Some(*ip) == route).or_else(|| real().next()).map(|(_, ip)| *ip)
}

/// Announces the server for as long as it runs.
pub fn announce(config: &Config, server_id: &str) {
    if !config.discovery || url(config).is_none() {
        return;
    }
    let (config, server_id) = (config.clone(), server_id.to_string());
    std::thread::spawn(move || {
        let mut announced: Option<(String, ServiceDaemon)> = None;
        let mut last_error = String::new();
        loop {
            let now = url(&config);
            if now.as_ref() != announced.as_ref().map(|(url, _)| url) {
                if let Some((_, old)) = announced.take() {
                    let _ = old.shutdown();
                }
                // Tried again with the next look: at login the network may not be there yet.
                announced = now.and_then(|url| match start(&config, &server_id, &url) {
                    Ok(daemon) => Some((url, daemon)),
                    Err(err) => {
                        // In a container it stays like this, so it is said once.
                        let err = err.to_string();
                        if err != last_error {
                            tracing::warn!("Not announced in the local network: {err}");
                            last_error = err;
                        }
                        None
                    }
                });
            }
            std::thread::sleep(LOOK_EVERY);
        }
    });
}

fn start(config: &Config, server_id: &str, url: &str) -> anyhow::Result<ServiceDaemon> {
    let ip = if config.bind_addr.ip().is_unspecified() { address() } else { Some(config.bind_addr.ip()) };
    let ip = ip.ok_or_else(|| anyhow::anyhow!("no address in a local network"))?;
    let daemon = ServiceDaemon::new()?;
    daemon.disable_interface(IfKind::All)?;
    daemon.enable_interface(IfKind::Addr(ip))?;
    let host = format!("onritsu-{}.local.", server_id.get(..8).unwrap_or(server_id));
    let texts = [("id", server_id), ("url", url)];
    daemon.register(ServiceInfo::new(SERVICE, &machine_name(), &host, ip, config.bind_addr.port(), &texts[..])?)?;
    Ok(daemon)
}

fn machine_name() -> String {
    let name = std::env::var("COMPUTERNAME").ok().or_else(|| std::fs::read_to_string("/proc/sys/kernel/hostname").ok());
    // Longer than 63 bytes is not allowed.
    let name: String = name.unwrap_or_default().trim().chars().take(15).collect();
    if name.is_empty() { "Onritsu".to_string() } else { name }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn list(items: &[(&str, [u8; 4])]) -> Vec<(String, Ipv4Addr)> {
        items.iter().map(|(name, ip)| (name.to_string(), Ipv4Addr::from(*ip))).collect()
    }

    #[test]
    fn phones_get_the_address_of_the_real_network() {
        let home = Ipv4Addr::new(192, 168, 1, 5);
        let found = list(&[
            ("lo", [127, 0, 0, 1]),
            ("docker0", [172, 17, 0, 1]),
            ("enp3s0", [10, 0, 0, 2]),
            ("wlan0", [192, 168, 1, 5]),
            ("tailscale0", [100, 64, 0, 9]),
            ("wg0", [10, 8, 0, 2]),
        ]);
        assert_eq!(choose(&found, Some(home)), Some(home));
        // A VPN takes all of the traffic.
        assert_eq!(choose(&found, Some(Ipv4Addr::new(10, 8, 0, 2))), Some(Ipv4Addr::new(10, 0, 0, 2)));
        assert_eq!(choose(&found[..2], Some(Ipv4Addr::new(172, 17, 0, 1))), None);
        let windows = list(&[("vEthernet (WSL)", [172, 20, 0, 1]), ("WLAN", [192, 168, 1, 5])]);
        assert_eq!(choose(&windows, None), Some(home));
    }

    #[test]
    fn the_address_follows_the_settings() {
        let (_dir, state) = crate::tests::test_state();
        let mut config = state.config;
        assert_eq!(url(&config), None);
        config.bind_addr = "192.168.7.7:6674".parse().unwrap();
        assert_eq!(url(&config).as_deref(), Some("http://192.168.7.7:6674"));
        config.public_url = Some("https://music.example.com".into());
        assert_eq!(url(&config).as_deref(), Some("https://music.example.com"));
    }
}
