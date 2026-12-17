# macOS build status

The Tauri interface may be built on macOS when Rust, Xcode Command Line Tools, and the local dependencies in `Cargo.lock` are available. Build with:

```bash
cargo build --offline --locked --features tauri
```

Safe image relocation is intentionally disabled outside Linux because the current Apply path relies on Linux `renameat2(RENAME_NOREPLACE)` and Linux directory-relative behavior. macOS runtime behavior has not been validated. No network assets are fetched by PICLR's build script; Cargo may require registry access during initial dependency acquisition if crates are not cached.
