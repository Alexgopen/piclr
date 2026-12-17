![PICLR icon](icons/icon.png)

# PICLR

PICLR is a local desktop app for sorting photos into **Left** and **Right**. Choices stay staged until you press **Save**. Nothing is deleted, edited, or re-encoded.

## Build and launch

PICLR uses only the Java standard library. Build with a JDK 17 or newer; run with a Java 17 or newer runtime. The build does not use Maven, Gradle, Rust, external assets, or network downloads.

On Linux and macOS:

```bash
./build.sh
java -jar dist/PICLR.jar
```

Or, if `make` is available:

```bash
make
make run
make test
```

On Windows, run `build.bat`, then double-click `PICLR.bat`. The JAR is `dist/PICLR.jar`; it can also be launched with `java -jar dist/PICLR.jar`.

For click-to-launch, use `PICLR.desktop` on Linux, `PICLR.command` on macOS, or `PICLR.bat` on Windows. These launchers find the JAR beside themselves, so the whole project folder can be copied or moved. Linux may ask you to trust a copied desktop file before opening it. The Linux desktop launcher uses the system Python 3 only to resolve its own relocated path; the JAR itself needs only Java.

The JAR includes the app icon and sets the native window/taskbar icon. On Linux, PICLR also refreshes a hidden user-level desktop registration and icon under the XDG data directory at launch. It makes no system-wide changes. The JAR does not bundle a Java runtime, so the destination computer needs Java 17 or newer installed.

## Using PICLR

- **Source** opens a folder picker. PICLR scans it recursively.
- **Target** lets you choose a parent folder and name the new folder. PICLR creates it only after you confirm Save.
- Drag a photo left or right, or use the left and right arrow keys, to stage a choice. The app advances automatically.
- Tap the heart to mark a photo as liked. Liked photos go into `left/liked/` or `right/liked/`.
- `↑` and `↓` move backward and forward. `Ctrl+Z` undoes; `Ctrl+Shift+Z` redoes.
- Double-click a photo to inspect it larger.
- **Save** shows the selected list and operation summary. Confirm there to start the move batch. You can keep reviewing while a batch runs.

Unclassified photos stay in Source. The new Target contains `left/` and `right/`; source subfolders are preserved beneath each bucket. A Target can be inside Source.

## File safety and recovery

- A new sorting session refuses any Target that already exists. PICLR never merges with an existing folder or overwrites a destination file. Further batches may use only the Target folders created during that same running session.
- Source and destination paths are checked for symbolic links and overlap. Source files are rechecked against their file identity and SHA-256 content hash before moving. Destination and bucket directories are created exclusively during Save.
- Unicode names, spaces, and punctuation are preserved. A POSIX filename that Java cannot round-trip safely is refused so recovery never records a different path.
- Source and Target must be on the same file system, and that file system must support hard links. PICLR creates the destination link exclusively, verifies its identity and SHA-256, then removes the source name. This preserves the original file and metadata without replacing a destination. Unsupported hard links and cross-device moves are refused.
- Each batch has a durable journal in the user's normal state directory (`$XDG_STATE_HOME/piclr/journals`, `~/Library/Application Support/PICLR/state/journals`, or `%LOCALAPPDATA%\PICLR\state\journals`). If a save is interrupted, PICLR offers to resume after checking the source and destination contents. It does not automatically roll files back.
- The link and source-removal steps are journaled separately, so recovery can finish safely if the app stops between them. PICLR revalidates paths immediately before each operation. A same-user process racing the final path checks remains a platform limitation. The journal cannot protect against hardware failure, file-system corruption, or malicious external changes.

PICLR supports JPEG, PNG, GIF, and BMP using the Java runtime's raster decoders. WebP and active formats such as SVG and HTML are not supported. Compressed files above 32 MiB and decoded images above 96 MiB are refused. The app uses two background workers, preloads up to eight upcoming photos, keeps two previous photos, and limits its decoded-image cache to about 256 MiB.

## Checks

`make test` compiles and runs regression checks using synthetic images in temporary folders. They cover recursive discovery, symlink rejection, staged non-mutation, moves inside Source, file hashes, unclassified files, existing Target refusal, concurrent Target creation, changed source files, and recovery across the move/journal checkpoint gap.

## License

MIT. See [LICENSE](LICENSE).
