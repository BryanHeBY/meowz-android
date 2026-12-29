use std::{env, fs, path::PathBuf};

fn main() {
    if env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        println!("cargo:rustc-link-lib=c++abi");
    }

    // The meowz path dependency inherits its version from this workspace.
    let manifest =
        PathBuf::from(env::var_os("CARGO_MANIFEST_DIR").unwrap()).join("../../MeowZ/Cargo.toml");
    println!("cargo:rerun-if-changed={}", manifest.display());
    let workspace = fs::read_to_string(manifest).expect("read the MeowZ workspace manifest");
    let version = workspace
        .lines()
        .map(str::trim)
        .skip_while(|line| *line != "[workspace.package]")
        .skip(1)
        .take_while(|line| !line.starts_with('['))
        .find_map(|line| {
            let (key, value) = line.split_once('=')?;
            if key.trim() != "version" {
                return None;
            }
            let (version, _) = value.trim_start().strip_prefix('"')?.split_once('"')?;
            Some(version)
        })
        .expect("read the MeowZ workspace package version");
    println!("cargo:rustc-env=MEOWZ_ENGINE_VERSION={version}");
}
