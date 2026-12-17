# Desktop regression checklist

Use only an isolated synthetic source directory. Do not use a personal photo collection for fault or collision testing.

## Automated checks

- `cargo fmt --check`
- `cargo check --offline --locked --features tauri`
- `cargo test --offline --locked`
- `node --check assets/app.js`

## Manual workflow

- Launch with and without an initial source path, with network disconnected.
- Select a source and a target path that does not exist.
- Confirm the UI recursively lists raster images and displays the relative path, file size, and position.
- Rapidly classify with Left and Right; navigate backward, change a decision, and test undo/redo.
- Close before Save and confirm no source files or directories changed.
- Review staged decisions and the preflight summary.
- Save to a new same-filesystem target; verify both buckets are newly created, relative directories and names are preserved, and unclassified files remain in place.
- Try an existing empty target and a target symlink; confirm both are refused without mutation.
- Simulate an interrupted operation only in a disposable tree, then use the explicit recovery action.
- Confirm the app stops serving requests when its window closes.

If a crash occurs while creating the new target or bucket directories, before their identities are durably recorded, no image move has started. Treat any resulting empty or partial target as requiring manual review and choose another target for a new sorting session.
