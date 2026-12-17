![PICLR icon](icons/icon.png)

# PICLR

PICLR is a local image sorting tool. Swipe images left or right to stage a choice, optionally tap the heart to mark a favorite, then press **Save** when you are ready. Sorting never changes files until you confirm Save.

## Linux Mint 22.x: run PICLR

PICLR targets Linux and requires Rust 1.92 or newer to build. The release binary uses the system GTK 3 and WebKitGTK 4.1 runtime libraries. Install the build libraries and native directory chooser dependencies:

```bash
sudo apt install build-essential pkg-config libgtk-3-dev libwebkit2gtk-4.1-dev \
  libayatana-appindicator3-dev librsvg2-dev libxdo-dev
```

From the project directory, build the release executable for the branch you currently have checked out:

```bash
make
```

To build and immediately open that version, run:

```bash
make run
```

After `make` completes, double-click `PICLR.desktop` in this directory to run `target/release/piclr` directly. The launcher uses the desktop entry's `%k` location to find its directory, handles both local file paths and `file:` URIs, and passes no arguments. It requires `/usr/bin/python3` (present on Linux Mint 22.x) and does not invoke Cargo. After switching branches, run `make` before double-clicking the launcher so the executable matches the checked-out source. Keep `PICLR.desktop`, `target/release/piclr`, and this project's bundled files together when copying or moving the directory. No project path is embedded in the launcher.

On Linux, launch installs the bundled icon and a hidden user-level desktop entry under the XDG data directory. The entry is refreshed to point at the current project location, so copied and relocated projects can match their PICLR window to the taskbar icon. Nemo may ask you to mark a copied `.desktop` launcher as trusted before first launch; this is a file-manager trust prompt, not an installation step.

The main screen has three controls: **Source** opens the image-folder picker, **Target** opens a save-location picker where you choose the parent and new folder name, and **Save** reviews and saves your staged choices. The target can be inside the source; PICLR creates it only when you confirm Save.

Rust and the Tauri development libraries are needed for the build. Crates must already be cached locally for the offline build. PICLR's build scripts do not download assets, and normal application operation does not contact the internet. The compiled Linux executable is dynamically linked to GTK/WebKit and standard Linux libraries, so another machine needs compatible runtime libraries installed; the app's page and icon assets are embedded in the executable.

The Tauri shell permits navigation only to its bundled local page and the exact loopback host and port for the current launch. Its remote capability grants only the native source directory picker command.

## Sorting

- Swipe left to stage Left; swipe right to stage Right. The image animates out and the next image is shown.
- Tap the heart at the lower right before swiping to place the image under `left/liked/` or `right/liked/`.
- `↑`: previous image
- `↓`: next image
- `Ctrl+Z`: undo a staged classification
- `Ctrl+Shift+Z`: redo a staged classification
- Double-click the image to inspect it at full size.

Save shows a summary and lets you review the staged image list before confirmation. A batch moves in the background; you can keep sorting while it finishes, then press Save again for another batch in the same target. Closing the app before Save leaves source files unchanged.

## Filesystem safety

- The source is scanned recursively. Staged destinations preserve relative subdirectories under `left/` and `right/`. Liked images go under the chosen side's `liked/` subdirectory, preserving their source-relative paths below it.
- The target must be new for the first batch, and its parent directory must already exist without symlink path components. The target may be inside the source tree, but it cannot be the source or contain the source. PICLR atomically creates the target and both new bucket directories during Save. Existing targets are refused for a new session. Further batches can use only the destination directories recorded as created by that same session.
- Saving on Linux uses directory-relative operations and `renameat2(RENAME_NOREPLACE)`. Existing files are never overwritten. Preflight compares filesystem device and mount IDs, rejects aliases and unsafe ancestry, and refuses cross-mount moves. When a target inside the source has been created and journaled, PICLR excludes that verified target from later scans.
- The application records device/inode/size/mtime and a SHA-256 content hash for reviewed images. It rechecks those before saving.
- Linux image reads use `O_NOATIME`; if the current user cannot open a file with that flag, PICLR refuses to classify it instead of falling back to a read that may update access time. The same-filesystem rename preserves the inode and contents; the filesystem may update its system-managed change time when its location changes.
- A durable journal is written under `$XDG_STATE_HOME/piclr/journals/`, or `$HOME/.local/state/piclr/journals/`. Each batch records its source, target, planned moves, and progress. If saving stops partway through file moves, PICLR preserves completed destinations and remaining sources, reports the actual state, and offers an explicit recovery action. It does not automatically roll files back. A crash while the first target or bucket directories are being established can leave an empty or partial target before its identity is journaled; no image move begins until those identities are recorded, but that setup-only target may require manual review and a different target path.
- The journal handles ordinary process interruption and the rename/checkpoint gap. It does not protect against arbitrary hardware failure, filesystem corruption, or an external process modifying the source or target during a save.
- Undo and redo work only on staged classifications. There is no delete, trash, keep, rename, metadata edit, or undo after saving.

## Supported images and limits

PICLR serves indexed JPEG, PNG, GIF, WebP, and BMP files only. SVG, HTML, and other active-content formats are excluded. Images larger than 32 MiB are not loaded. Browser decoding uses two background workers, prioritizes the current image, preloads eight upcoming images by default, keeps up to two previous images, and maintains an estimated 256 MiB cache budget. Double-click an image to inspect the original at its decoded pixel dimensions in a scrollable view.

The decoded-memory estimate is checked after the browser decoder reports dimensions. The browser may allocate memory while decoding before that check. A dedicated bounded raster decoder is not currently bundled, so unusually crafted images remain a resource-exhaustion limitation.

The optional Tauri dependency graph includes `reqwest` transitively. PICLR does not call it; application networking is limited to its authenticated loopback UI. No network-based dependency vulnerability audit was run.

Saving is enabled only on Linux, where the implementation uses atomic no-overwrite rename. Other platforms may build the interface, but safe relocation is intentionally unavailable there. Filesystem directory handles and a final identity recheck narrow path races; another process with the same user permissions could still race a source filename between that check and the kernel rename. Do not save while another process is modifying the selected source tree.

Linux preflight reads mount IDs from `/proc/self/fdinfo`; if procfs mount IDs are unavailable, Save refuses to proceed.

## Checks

Run the regression suite with locally cached dependencies:

```bash
cargo test --offline --locked
node --check assets/app.js
```

The Rust tests use isolated temporary directories and synthetic files. They cover staging, review during background batches, recursive discovery, symlink and ancestry checks, target isolation and races, content and metadata preservation, hard links, partial failure, non-UTF-8 names, recovery across the move/journal update gap, and HTTP session/Origin checks.

## License

MIT. See [LICENSE](LICENSE).
