use std::fs;
use std::path::Path;

fn main() {
    // Ensure web/dist exists so `rust-embed` succeeds even before `npm run build`.
    let dist = Path::new("../../web/dist");
    if !dist.exists() {
        let _ = fs::create_dir_all(dist);
    }
    if !dist.join("index.html").is_file() {
        println!(
            "cargo:warning=web/dist/index.html not found; run `npm --prefix web run build` before packaging"
        );
    }
    println!("cargo:rerun-if-changed=../../web/dist");
}
