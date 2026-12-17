# Linux desktop build

PICLR's primary target is Linux Mint 22.x on local filesystems. The desktop build uses Tauri and a loopback-only HTTP server with a per-launch ticket and same-origin session cookie.

## Requirements

- Rust 1.92 or newer
- GTK 3 and WebKitGTK 4.1 development packages
- `pkg-config`, a C compiler, and the standard Tauri Linux dependencies

For Debian-family systems:

```bash
sudo apt install build-essential pkg-config libgtk-3-dev libwebkit2gtk-4.1-dev \
  libayatana-appindicator3-dev librsvg2-dev libxdo-dev
```

Initial Rust toolchain and Cargo crate acquisition may require network access if not cached. Builds do not fetch frontend assets. Once crates and system dependencies are installed, build the portable release executable with locked offline dependencies:

```bash
CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$(pwd)=." cargo build --release --offline --locked --features tauri
```

Launch by double-clicking `PICLR.desktop` in the project directory. It starts `target/release/piclr` directly, with no arguments. **Source** opens a folder picker, **Target** opens a save-location picker for a new folder name, and **Save** reviews and moves staged images. Copy or move the complete project directory to relocate the launcher and executable together.

## Validation

```bash
cargo fmt --check
cargo check --offline --locked --features tauri
cargo test --offline --locked --features tauri
```

Manual validation should use a disposable source tree with synthetic raster files. Confirm that staging and closing do not change files; Save creates a new target with `left/` and `right/`, including side-specific `liked/` folders when hearted images are saved; an existing target is refused; and a deliberately interrupted batch can be resumed from its journal.

The Linux move implementation uses `renameat2(RENAME_NOREPLACE)` and rejects cross-filesystem moves. macOS and Windows builds may provide the interface, but safe relocation is disabled outside Linux. Runtime behavior on those platforms has not been validated.
