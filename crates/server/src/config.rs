use std::net::SocketAddr;
use std::path::PathBuf;

#[derive(Debug, Clone)]
pub struct Config {
    pub bind_addr: SocketAddr,
    pub data_dir: PathBuf,
    pub default_music_dir: Option<PathBuf>,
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

        Ok(Self {
            bind_addr,
            data_dir,
            default_music_dir,
        })
    }

    pub fn db_path(&self) -> PathBuf {
        self.data_dir.join("onritsu.db")
    }

    pub fn cache_dir(&self) -> PathBuf {
        self.data_dir.join("cache")
    }
}
