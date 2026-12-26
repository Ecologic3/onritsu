use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::path::PathBuf;
use std::str::FromStr;

pub const DEFAULT_TRANSCODE_CACHE_MB: u64 = 1024;

/// One entry of `ONRITSU_TRUSTED_PROXIES`: a single address or a CIDR block.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ProxyNet {
    addr: IpAddr,
    prefix: u32,
}

impl ProxyNet {
    pub fn contains(&self, ip: IpAddr) -> bool {
        match (self.addr, ip.to_canonical()) {
            (IpAddr::V4(net), IpAddr::V4(ip)) => {
                (net.to_bits() ^ ip.to_bits()).leading_zeros() >= self.prefix
            }
            (IpAddr::V6(net), IpAddr::V6(ip)) => {
                (net.to_bits() ^ ip.to_bits()).leading_zeros() >= self.prefix
            }
            _ => false,
        }
    }
}

impl FromStr for ProxyNet {
    type Err = anyhow::Error;

    fn from_str(raw: &str) -> Result<Self, Self::Err> {
        let (addr, prefix) = match raw.split_once('/') {
            Some((addr, prefix)) => (addr, Some(prefix)),
            None => (raw, None),
        };
        let addr: IpAddr = addr
            .trim()
            .parse()
            .map_err(|_| anyhow::anyhow!("'{raw}' is not an IP address or CIDR block"))?;
        let max = if addr.is_ipv4() { 32 } else { 128 };
        let prefix = match prefix {
            Some(p) => p
                .trim()
                .parse::<u32>()
                .ok()
                .filter(|p| *p <= max)
                .ok_or_else(|| anyhow::anyhow!("'{raw}' has an invalid prefix length"))?,
            None => max,
        };
        Ok(Self { addr, prefix })
    }
}

pub fn loopback_proxies() -> Vec<ProxyNet> {
    vec![
        ProxyNet {
            addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
            prefix: 8,
        },
        ProxyNet {
            addr: IpAddr::V6(Ipv6Addr::LOCALHOST),
            prefix: 128,
        },
    ]
}

fn parse_trusted_proxies(raw: &str) -> anyhow::Result<Vec<ProxyNet>> {
    raw.split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::parse)
        .collect()
}

fn parse_bind(raw: &str) -> anyhow::Result<SocketAddr> {
    raw.trim().parse().map_err(|_| anyhow::anyhow!("ONRITSU_BIND: '{raw}' is not an IP address with a port"))
}

fn parse_cache_mb(raw: &str) -> Option<u64> {
    let mb = raw.trim().parse::<u64>().ok();
    if mb.is_none() {
        tracing::warn!("ONRITSU_TRANSCODE_CACHE_MB '{raw}' ignored: it must be a whole number");
    }
    mb.map(|mb| mb.max(64))
}

/// An importer that comes with the installation, so that nobody has to register it.
#[derive(Debug, Clone)]
pub struct PresetImporter {
    pub url: String,
    pub name: String,
    pub secret: Option<String>,
}

#[derive(Debug, Clone)]
pub struct Config {
    pub bind_addr: SocketAddr,
    pub data_dir: PathBuf,
    pub default_music_dir: Option<PathBuf>,
    pub public_url: Option<String>,
    pub transcode_cache_mb: u64,
    pub trusted_proxies: Vec<ProxyNet>,
    /// Only matters in official builds, see [`crate::update`].
    pub auto_update: bool,
    pub importer: Option<PresetImporter>,
    /// Whether the server announces itself in the local network, see [`crate::lan`].
    pub discovery: bool,
    /// Whether only this machine may create the first account.
    pub local_setup: bool,
}

fn text_var(name: &str) -> Option<String> {
    std::env::var(name).ok().map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
}

fn switch_var(name: &str, default: bool) -> bool {
    text_var(name).map_or(default, |s| {
        let off = ["false", "0", "no", "off"].contains(&s.to_lowercase().as_str());
        !off
    })
}

impl Config {
    pub fn from_env() -> anyhow::Result<Self> {
        let bind_addr = parse_bind(&std::env::var("ONRITSU_BIND").unwrap_or_else(|_| "127.0.0.1:8080".into()))?;
        let data_dir = PathBuf::from(
            std::env::var("ONRITSU_DATA_DIR").unwrap_or_else(|_| "./data".into()),
        );
        let default_music_dir = std::env::var("ONRITSU_MUSIC_DIR")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from);
        let public_url = std::env::var("ONRITSU_PUBLIC_URL")
            .ok()
            .map(|s| s.trim().trim_end_matches('/').to_string())
            .filter(|s| !s.is_empty())
            .filter(|s| {
                let valid = s.starts_with("http://") || s.starts_with("https://");
                if !valid {
                    tracing::warn!("ONRITSU_PUBLIC_URL '{s}' ignored: it must start with http:// or https://");
                }
                valid
            });
        let transcode_cache_mb = std::env::var("ONRITSU_TRANSCODE_CACHE_MB")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .and_then(|s| parse_cache_mb(&s))
            .unwrap_or(DEFAULT_TRANSCODE_CACHE_MB);
        let trusted_proxies = match std::env::var("ONRITSU_TRUSTED_PROXIES") {
            Ok(raw) if !raw.trim().is_empty() => parse_trusted_proxies(&raw)
                .map_err(|e| anyhow::anyhow!("ONRITSU_TRUSTED_PROXIES: {e}"))?,
            _ => loopback_proxies(),
        };
        let importer = text_var("ONRITSU_IMPORTER_URL")
            .map(|url| {
                let is_url = url.starts_with("http://") || url.starts_with("https://");
                anyhow::ensure!(is_url, "ONRITSU_IMPORTER_URL: '{url}' must start with http:// or https://");
                Ok(PresetImporter {
                    url: url.trim_end_matches('/').to_string(),
                    name: text_var("ONRITSU_IMPORTER_NAME").unwrap_or_else(|| "Importer".into()),
                    secret: text_var("ONRITSU_IMPORTER_SECRET"),
                })
            })
            .transpose()?;

        Ok(Self {
            bind_addr,
            data_dir,
            default_music_dir,
            public_url,
            transcode_cache_mb,
            trusted_proxies,
            auto_update: switch_var("ONRITSU_AUTO_UPDATE", true),
            importer,
            discovery: switch_var("ONRITSU_DISCOVERY", true),
            local_setup: switch_var("ONRITSU_LOCAL_SETUP", false),
        })
    }

    pub fn db_path(&self) -> PathBuf {
        self.data_dir.join("onritsu.db")
    }

    pub fn cache_dir(&self) -> PathBuf {
        self.data_dir.join("cache")
    }

    pub fn transcode_cache_max_bytes(&self) -> u64 {
        self.transcode_cache_mb.saturating_mul(1024 * 1024)
    }

    pub fn is_trusted_proxy(&self, ip: IpAddr) -> bool {
        self.trusted_proxies.iter().any(|net| net.contains(ip))
    }

    /// Base URL a sidecar can call back on. `None` when bound to all interfaces without a public
    /// URL: no address of this host is known to be reachable then.
    pub fn callback_base_url(&self) -> Option<String> {
        if let Some(ref url) = self.public_url {
            return Some(url.clone());
        }
        if self.bind_addr.ip().is_unspecified() {
            return None;
        }
        Some(format!("http://{}", self.bind_addr))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ip(raw: &str) -> IpAddr {
        raw.parse().unwrap()
    }

    #[test]
    fn trusted_proxy_entries_match_addresses_and_cidr_blocks() {
        let nets = parse_trusted_proxies("10.0.0.5, 172.16.0.0/12,fd00::/8,").unwrap();
        assert_eq!(nets.len(), 3);
        let trusted = |raw: &str| nets.iter().any(|n| n.contains(ip(raw)));
        assert!(trusted("10.0.0.5"));
        assert!(!trusted("10.0.0.6"));
        assert!(trusted("172.31.255.254"));
        assert!(!trusted("172.32.0.1"));
        assert!(trusted("fd12:3456::1"));
        assert!(!trusted("2001:db8::1"));
        // Dual-stack sockets report IPv4 peers as mapped addresses.
        assert!(trusted("::ffff:10.0.0.5"));
        assert!(!trusted("127.0.0.1"));
        assert!("0.0.0.0/0".parse::<ProxyNet>().unwrap().contains(ip("203.0.113.9")));
    }

    #[test]
    fn invalid_trusted_proxies_are_rejected() {
        for raw in ["proxy.local", "10.0.0.0/33", "::1/129", "10.0.0.0/-1", "10.0.0.0/"] {
            assert!(parse_trusted_proxies(raw).is_err(), "{raw}");
        }
    }

    #[test]
    fn wrong_addresses_and_sizes_are_named() {
        assert_eq!(parse_bind(" 0.0.0.0:8080 ").unwrap().port(), 8080);
        for raw in ["localhost:8080", "127.0.0.1", "8080", ""] {
            let err = parse_bind(raw).unwrap_err().to_string();
            assert!(err.contains("ONRITSU_BIND") && err.contains(&format!("'{raw}'")), "{err}");
        }
        assert_eq!((parse_cache_mb("2048"), parse_cache_mb(" 5 ")), (Some(2048), Some(64)));
        for raw in ["2 GB", "-1", "1.5"] {
            assert_eq!(parse_cache_mb(raw), None, "{raw}");
        }
    }

    #[test]
    fn loopback_is_trusted_by_default() {
        let nets = loopback_proxies();
        assert!(nets.iter().any(|n| n.contains(ip("127.0.0.1"))));
        assert!(nets.iter().any(|n| n.contains(ip("::1"))));
        assert!(!nets.iter().any(|n| n.contains(ip("192.168.1.10"))));
    }

    #[test]
    fn callback_base_url_never_guesses_loopback() {
        let mut config = Config {
            bind_addr: "0.0.0.0:8080".parse().unwrap(),
            data_dir: PathBuf::from("."),
            default_music_dir: None,
            public_url: None,
            transcode_cache_mb: 64,
            trusted_proxies: loopback_proxies(),
            auto_update: true,
            importer: None,
            discovery: false,
            local_setup: false,
        };
        assert_eq!(config.callback_base_url(), None);
        config.bind_addr = "192.168.1.5:8080".parse().unwrap();
        assert_eq!(config.callback_base_url().unwrap(), "http://192.168.1.5:8080");
        config.bind_addr = "[fd00::1]:8080".parse().unwrap();
        assert_eq!(config.callback_base_url().unwrap(), "http://[fd00::1]:8080");
        config.public_url = Some("https://music.example.com".into());
        assert_eq!(config.callback_base_url().unwrap(), "https://music.example.com");
    }
}
