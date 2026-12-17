fn main() {
    println!("cargo:rerun-if-changed=tauri.conf.json");
    println!("cargo:rerun-if-changed=capabilities");

    #[cfg(feature = "tauri")]
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(
        tauri_build::AppManifest::new().commands(&["pick_directory", "pick_target"]),
    ))
    .expect("failed to configure the PICLR Tauri command permissions");
}
