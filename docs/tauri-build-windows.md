# Windows build status

The Tauri interface may be built on Windows when the MSVC toolchain, WebView2, and locally available dependencies are installed. Build with:

```powershell
cargo build --offline --locked --features tauri
```

Safe image loading and relocation are currently unsupported on Windows. The filesystem implementation uses Unix directory-relative APIs, and Apply relies on Linux `renameat2(RENAME_NOREPLACE)`. Windows support has not been validated. Cargo may require registry access during initial dependency acquisition if crates are not cached; PICLR does not fetch frontend assets at build time.
