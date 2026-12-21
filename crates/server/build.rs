use std::fs;
use std::path::Path;

fn main() {
    // Ensure web/dist exists so `rust-embed` succeeds even before `npm run build`.
    let dist = Path::new("../../web/dist");
    if !dist.exists() {
        let _ = fs::create_dir_all(dist);
    }
    println!("cargo:rerun-if-changed=../../web/dist");
}
