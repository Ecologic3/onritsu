use std::net::SocketAddr;
use std::path::PathBuf;

pub const DEFAULT_TRANSCODE_CACHE_MB: u64 = 1024;

#[derive(Debug, Clone)]
pub struct Config {
    pub bind_addr: SocketAddr,
    pub data_dir: PathBuf,
    pub default_music_dir: Option<PathBuf>,
    pub public_url: Option<String>,
    pub transcode_cache_mb: u64,
}

impl Config {
    pub fn from_env() -> anyhow::Result<Self> {
        let bind_raw = std::env::var("ONRITSU_BIND").unwrap_or_else(|_| "127.0.0.1:8080".into());
        let bind_addr: SocketAddr = bind_raw.parse()?;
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
            .filter(|s| s.starts_with("http://") || s.starts_with("https://"));
        let transcode_cache_mb = std::env::var("ONRITSU_TRANSCODE_CACHE_MB")
            .ok()
            .and_then(|s| s.trim().parse::<u64>().ok())
            .map(|mb| mb.max(64))
            .unwrap_or(DEFAULT_TRANSCODE_CACHE_MB);

        Ok(Self {
            bind_addr,
            data_dir,
            default_music_dir,
            public_url,
            transcode_cache_mb,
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

    pub fn callback_base_url(&self) -> String {
        if let Some(ref url) = self.public_url {
            return url.clone();
        }
        let ip = self.bind_addr.ip();
        let port = self.bind_addr.port();
        if ip.is_unspecified() {
            format!("http://127.0.0.1:{port}")
        } else if ip.is_ipv6() {
            format!("http://[{ip}]:{port}")
        } else {
            format!("http://{ip}:{port}")
        }
    }
}
