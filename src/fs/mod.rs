mod safe_apply;

use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{self, Read};
use std::path::{Component, Path, PathBuf};

use sha2::{Digest, Sha256};
use walkdir::WalkDir;

use crate::domain::{DirectoryIdentity, FileIdentity, ImageEntry};

pub(crate) use safe_apply::read_indexed_image;
pub use safe_apply::{
    ApplyOutcome, ApplyPlan, ApplySummary, JournalSummary, build_apply_plan,
    build_apply_plan_with_destination, list_recovery, resume_operation, run_apply_plan,
};

pub const MAX_IMAGE_BYTES: u64 = 32 * 1024 * 1024;

pub async fn scan_images(
    root: &Path,
) -> Result<(PathBuf, DirectoryIdentity, Vec<ImageEntry>), String> {
    scan_images_with_journal_dir(root, journal_directory()).await
}

pub(crate) async fn scan_images_with_journal_dir(
    root: &Path,
    journal_dir: PathBuf,
) -> Result<(PathBuf, DirectoryIdentity, Vec<ImageEntry>), String> {
    let root = root.to_path_buf();
    tokio::task::spawn_blocking(move || scan_images_blocking(&root, &journal_dir))
        .await
        .map_err(|error| format!("directory scan task failed: {error}"))?
}

fn scan_images_blocking(
    root: &Path,
    journal_dir: &Path,
) -> Result<(PathBuf, DirectoryIdentity, Vec<ImageEntry>), String> {
    let root_metadata = fs::symlink_metadata(root)
        .map_err(|error| format!("cannot inspect source directory: {error}"))?;
    if root_metadata.file_type().is_symlink() || !root_metadata.is_dir() {
        return Err("the selected source must be a real directory, not a symlink".into());
    }
    let root = root
        .canonicalize()
        .map_err(|error| format!("cannot resolve source directory: {error}"))?;
    let root_metadata = fs::symlink_metadata(&root)
        .map_err(|error| format!("cannot inspect resolved source directory: {error}"))?;
    let root_identity = directory_identity(&root_metadata);
    let excluded_targets = safe_apply::known_managed_targets(journal_dir, &root, &root_identity);

    let mut images = Vec::new();
    let mut seen = HashSet::new();
    for item in WalkDir::new(&root)
        .follow_links(false)
        .into_iter()
        .filter_entry(|entry| {
            !excluded_targets
                .iter()
                .any(|target| entry.path() == target || entry.path().starts_with(target))
        })
    {
        let item = item.map_err(|error| format!("could not scan source tree: {error}"))?;
        if item.path() == root {
            continue;
        }
        let file_type = item.file_type();
        if file_type.is_symlink() {
            return Err(format!(
                "source tree contains a symlink: {}",
                item.path().display()
            ));
        }
        if !file_type.is_dir() && !file_type.is_file() {
            return Err(format!(
                "source tree contains a non-regular entry: {}",
                item.path().display()
            ));
        }
        if !file_type.is_file() || !is_supported_image_path(item.path()) {
            continue;
        }

        let metadata = fs::symlink_metadata(item.path())
            .map_err(|error| format!("cannot inspect image {}: {error}", item.path().display()))?;
        if metadata.file_type().is_symlink() || !metadata.is_file() {
            return Err(format!(
                "image is not a regular file: {}",
                item.path().display()
            ));
        }
        let relative_path = item
            .path()
            .strip_prefix(&root)
            .map_err(|_| "scanned image escaped its source root".to_string())?
            .to_path_buf();
        validate_relative_path(&relative_path)?;
        let identity = file_identity(&metadata);
        let id = uuid::Uuid::new_v4().simple().to_string();
        if !seen.insert(relative_path.clone()) {
            return Err(format!(
                "duplicate relative image path: {}",
                relative_path.display()
            ));
        }
        images.push(ImageEntry {
            id,
            relative_path,
            identity,
            content_sha256: None,
            decision: None,
            liked: false,
        });
    }

    images.sort_by(|left, right| left.relative_path.cmp(&right.relative_path));
    Ok((root, root_identity, images))
}

pub fn is_supported_image_path(path: &Path) -> bool {
    matches!(
        path.extension()
            .and_then(|extension| extension.to_str())
            .map(str::to_ascii_lowercase)
            .as_deref(),
        Some("jpg" | "jpeg" | "png" | "gif" | "webp" | "bmp")
    )
}

pub fn media_type(path: &Path) -> &'static str {
    match path
        .extension()
        .and_then(|extension| extension.to_str())
        .map(str::to_ascii_lowercase)
        .as_deref()
    {
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("gif") => "image/gif",
        Some("webp") => "image/webp",
        Some("bmp") => "image/bmp",
        _ => "application/octet-stream",
    }
}

pub fn validate_relative_path(path: &Path) -> Result<(), String> {
    if path.as_os_str().is_empty()
        || path
            .components()
            .any(|component| !matches!(component, Component::Normal(_)))
    {
        return Err("image path contains an unsafe component".into());
    }
    Ok(())
}

pub fn journal_directory() -> PathBuf {
    let state_root = std::env::var_os("XDG_STATE_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".local/state")))
        .unwrap_or_else(|| {
            std::env::temp_dir().join(format!("piclr-state-{}", std::process::id()))
        });
    state_root.join("piclr").join("journals")
}

pub(crate) fn identity_for_metadata(metadata: &fs::Metadata) -> FileIdentity {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        FileIdentity {
            device: metadata.dev(),
            inode: metadata.ino(),
            size: metadata.len(),
            modified_seconds: metadata.mtime(),
            modified_nanoseconds: metadata.mtime_nsec(),
        }
    }
    #[cfg(not(unix))]
    {
        let modified = metadata
            .modified()
            .ok()
            .and_then(|time| time.duration_since(std::time::UNIX_EPOCH).ok());
        FileIdentity {
            device: 0,
            inode: 0,
            size: metadata.len(),
            modified_seconds: modified.map(|time| time.as_secs() as i64).unwrap_or(0),
            modified_nanoseconds: modified.map(|time| time.subsec_nanos() as i64).unwrap_or(0),
        }
    }
}

fn file_identity(metadata: &fs::Metadata) -> FileIdentity {
    identity_for_metadata(metadata)
}

pub(crate) fn directory_identity(metadata: &fs::Metadata) -> DirectoryIdentity {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        DirectoryIdentity {
            device: metadata.dev(),
            inode: metadata.ino(),
        }
    }
    #[cfg(not(unix))]
    {
        let _ = metadata;
        DirectoryIdentity {
            device: 0,
            inode: 0,
        }
    }
}

pub(crate) fn directory_identity_from_file(file: &File) -> io::Result<DirectoryIdentity> {
    let metadata = file.metadata()?;
    if !metadata.is_dir() {
        return Err(io::Error::new(
            io::ErrorKind::NotADirectory,
            "expected a directory",
        ));
    }
    Ok(directory_identity(&metadata))
}

pub(crate) fn hash_reader(mut reader: impl Read) -> io::Result<String> {
    let mut hash = Sha256::new();
    let mut buffer = [0u8; 128 * 1024];
    loop {
        let read = reader.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        hash.update(&buffer[..read]);
    }
    Ok(hex(&hash.finalize()))
}

pub(crate) fn hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut result = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        result.push(HEX[(byte >> 4) as usize] as char);
        result.push(HEX[(byte & 0xf) as usize] as char);
    }
    result
}

#[cfg(test)]
mod tests {
    use super::{is_supported_image_path, scan_images, validate_relative_path};
    use std::path::Path;

    #[test]
    fn supported_formats_are_raster_only() {
        for path in ["a.jpg", "b.JPEG", "c.png", "d.gif", "e.webp", "f.bmp"] {
            assert!(is_supported_image_path(Path::new(path)));
        }
        for path in ["a.svg", "b.html", "c.heic"] {
            assert!(!is_supported_image_path(Path::new(path)));
        }
    }

    #[test]
    fn relative_paths_reject_traversal_and_absolute_paths() {
        assert!(validate_relative_path(Path::new("nested/image.jpg")).is_ok());
        assert!(validate_relative_path(Path::new("../outside.jpg")).is_err());
        assert!(validate_relative_path(Path::new("/outside.jpg")).is_err());
    }

    #[tokio::test]
    async fn recursive_scan_preserves_nested_paths_and_ignores_active_formats() {
        let root = std::env::temp_dir().join(format!("piclr-scan-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(root.join("nested")).unwrap();
        std::fs::write(root.join("nested/a photo.jpg"), b"synthetic raster").unwrap();
        std::fs::write(root.join("active.svg"), b"<svg/>").unwrap();
        let (resolved, _, images) = scan_images(&root).await.unwrap();
        assert_eq!(resolved, root.canonicalize().unwrap());
        assert_eq!(images.len(), 1);
        assert_eq!(images[0].relative_path, Path::new("nested/a photo.jpg"));
        std::fs::remove_dir_all(root).unwrap();
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn recursive_scan_rejects_nested_symlinks_and_keeps_non_utf8_names() {
        use std::os::unix::ffi::OsStringExt;

        let root = std::env::temp_dir().join(format!("piclr-symlink-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(root.join("nested")).unwrap();
        let name = std::ffi::OsString::from_vec(b"odd-\xff.jpg".to_vec());
        std::fs::write(root.join("nested").join(&name), b"synthetic image").unwrap();
        let (_, _, images) = scan_images(&root).await.unwrap();
        assert_eq!(images.len(), 1);
        assert_eq!(images[0].relative_path.file_name(), Some(name.as_os_str()));

        let outside = root
            .parent()
            .unwrap()
            .join(format!("piclr-outside-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir(&outside).unwrap();
        #[cfg(unix)]
        std::os::unix::fs::symlink(&outside, root.join("nested/link")).unwrap();
        assert!(scan_images(&root).await.is_err());
        std::fs::remove_dir_all(root).unwrap();
        std::fs::remove_dir_all(outside).unwrap();
    }
}
