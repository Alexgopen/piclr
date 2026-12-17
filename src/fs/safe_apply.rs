use std::collections::HashSet;
use std::ffi::{CString, OsStr};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Component, Path, PathBuf};

use serde::{Deserialize, Serialize};
use tokio::task;
use walkdir::WalkDir;

use crate::domain::{
    DecisionSide, DestinationDirectoryIdentity, DestinationIdentity, DirectoryIdentity,
    FileIdentity, ImageEntry,
};

use super::{
    directory_identity_from_file, hash_reader, identity_for_metadata, validate_relative_path,
};

const JOURNAL_VERSION: u32 = 2;

#[derive(Clone, Debug)]
pub struct PlannedFile {
    pub image_id: String,
    pub relative_path: PathBuf,
    pub identity: FileIdentity,
    pub sha256: String,
    pub side: DecisionSide,
    pub liked: bool,
}

#[derive(Clone, Debug)]
pub struct ApplyPlan {
    pub source: PathBuf,
    pub source_identity: DirectoryIdentity,
    pub source_directories: Vec<DirectoryIdentity>,
    pub target: PathBuf,
    pub destination_identity: Option<DestinationIdentity>,
    pub files: Vec<PlannedFile>,
    pub summary: ApplySummary,
}

#[derive(Clone, Debug, Serialize)]
pub struct ApplySummary {
    pub source: String,
    pub target: String,
    pub left: usize,
    pub right: usize,
    pub liked: usize,
    pub unclassified: usize,
    pub bytes: u64,
}

#[derive(Clone, Debug, Serialize)]
pub struct ApplyOutcome {
    pub success: bool,
    pub moved: usize,
    pub total: usize,
    pub journal_id: Option<String>,
    pub error: Option<String>,
    #[serde(skip)]
    pub moved_image_ids: Vec<String>,
    #[serde(skip)]
    pub destination_identity: Option<DestinationIdentity>,
}

#[derive(Clone, Debug, Serialize)]
pub struct JournalSummary {
    pub id: String,
    pub status: String,
    pub moved: usize,
    pub total: usize,
    pub target: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
struct OperationJournal {
    version: u32,
    id: String,
    source_path: String,
    source_identity: DirectoryIdentity,
    source_directories: Vec<DirectoryIdentity>,
    target_path: String,
    target_identity: Option<DirectoryIdentity>,
    status: String,
    moves: Vec<JournalMove>,
    directories: Vec<JournalDirectory>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
struct JournalMove {
    image_id: String,
    relative_components: Vec<String>,
    side: DecisionSide,
    #[serde(default)]
    liked: bool,
    identity: FileIdentity,
    sha256: String,
    completed: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
struct JournalDirectory {
    components: Vec<String>,
    identity: DirectoryIdentity,
}

pub async fn build_apply_plan(
    source: Option<PathBuf>,
    source_identity: Option<DirectoryIdentity>,
    target: Option<PathBuf>,
    images: Vec<ImageEntry>,
) -> Result<ApplyPlan, Vec<String>> {
    build_apply_plan_with_destination(source, source_identity, target, images, None).await
}

pub async fn build_apply_plan_with_destination(
    source: Option<PathBuf>,
    source_identity: Option<DirectoryIdentity>,
    target: Option<PathBuf>,
    images: Vec<ImageEntry>,
    destination_identity: Option<DestinationIdentity>,
) -> Result<ApplyPlan, Vec<String>> {
    task::spawn_blocking(move || {
        build_apply_plan_blocking(
            source,
            source_identity,
            target,
            images,
            destination_identity,
        )
    })
    .await
    .map_err(|error| vec![format!("preflight task failed: {error}")])?
}

fn build_apply_plan_blocking(
    source: Option<PathBuf>,
    source_identity: Option<DirectoryIdentity>,
    target: Option<PathBuf>,
    images: Vec<ImageEntry>,
    destination_identity: Option<DestinationIdentity>,
) -> Result<ApplyPlan, Vec<String>> {
    let mut errors = Vec::new();
    let source = match source {
        Some(source) => source,
        None => return Err(vec!["Choose a source directory first.".into()]),
    };
    let source_identity = match source_identity {
        Some(identity) => identity,
        None => {
            return Err(vec![
                "The source directory identity is unavailable. Rescan it.".into(),
            ]);
        }
    };
    let target = match target {
        Some(target) => target,
        None => return Err(vec!["Choose a new target directory first.".into()]),
    };

    let source_metadata = match fs::symlink_metadata(&source) {
        Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => metadata,
        Ok(_) => return Err(vec!["The source is no longer a real directory.".into()]),
        Err(error) => return Err(vec![format!("Cannot inspect source directory: {error}")]),
    };
    let actual_source = super::directory_identity(&source_metadata);
    if actual_source != source_identity {
        errors.push(
            "The source directory was replaced since it was selected. Select it again.".into(),
        );
    }
    let source_directories = match collect_source_directory_identities(&source, &source_identity) {
        Ok(directories) => directories,
        Err(error) => {
            errors.push(error);
            Vec::new()
        }
    };

    let target = match normalize_target(&target) {
        Ok(target) => target,
        Err(error) => return Err(vec![error]),
    };
    if target == source || source.starts_with(&target) {
        errors
            .push("The target cannot be the source directory or an ancestor of the source.".into());
    }
    match fs::symlink_metadata(&target) {
        Ok(metadata) => match &destination_identity {
            None => errors.push("That folder already exists. Choose a new folder name.".into()),
            Some(_) if metadata.file_type().is_symlink() || !metadata.is_dir() => {
                errors.push("The recorded target is no longer a real directory.".into());
            }
            Some(expected) if super::directory_identity(&metadata) != expected.root => {
                errors.push("The selected save folder changed after the first batch.".into());
            }
            Some(_) => {}
        },
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            if destination_identity.is_some() {
                errors.push("The recorded target directory is missing.".into());
            }
        }
        Err(error) => errors.push(format!("Cannot inspect target path: {error}")),
    }

    if let Some(owner) = &destination_identity {
        if !owner
            .directories
            .iter()
            .any(|directory| directory.relative_path == Path::new("left"))
            || !owner
                .directories
                .iter()
                .any(|directory| directory.relative_path == Path::new("right"))
        {
            errors.push("The recorded destination buckets are incomplete.".into());
        }
        match open_directory(&target) {
            Ok(target_fd) => {
                for directory in &owner.directories {
                    if let Err(error) = validate_relative_path(&directory.relative_path) {
                        errors.push(format!("Invalid recorded destination directory: {error}"));
                        continue;
                    }
                    match open_directory_relative(
                        &target_fd,
                        &directory.relative_path,
                        &journal_directories(owner),
                    ) {
                        Ok(fd)
                            if directory_identity_from_file(&fd).ok()
                                == Some(directory.identity.clone()) => {}
                        Ok(_) => errors.push(format!(
                            "Destination folder {} was replaced.",
                            directory.relative_path.display()
                        )),
                        Err(error) => errors.push(format!(
                            "Cannot validate destination folder {}: {error}",
                            directory.relative_path.display()
                        )),
                    }
                }
            }
            Err(error) => errors.push(format!(
                "Cannot open the recorded target directory: {error}"
            )),
        }
    }

    let Some(parent) = target.parent() else {
        return Err(vec![
            "Target must be inside an existing parent directory.".into(),
        ]);
    };
    #[cfg(target_os = "linux")]
    let mut target_mount_id = None;
    match open_directory(parent) {
        Ok(parent_dir) => {
            if let Err(error) = check_parent_writable(&parent_dir) {
                errors.push(format!("Target parent is not writable: {error}"));
            }
            #[cfg(target_os = "linux")]
            match directory_is_at_or_beneath_any(&parent_dir, &source_directories) {
                Ok(true) => {}
                Ok(false) if target.starts_with(&source) => {
                    errors.push("Cannot verify the in-source target parent against the selected source tree.".into());
                }
                Ok(false) => {}
                Err(error) => errors.push(format!("Cannot verify target containment: {error}")),
            }
            match directory_identity_from_file(&parent_dir) {
                Ok(parent_identity) =>
                {
                    #[cfg(unix)]
                    if parent_identity.device != source_identity.device {
                        errors.push("Cross-filesystem moves are disabled. Put the new target on the source filesystem.".into());
                    }
                }
                Err(error) => errors.push(format!("Cannot verify target filesystem: {error}")),
            }
            #[cfg(target_os = "linux")]
            match descriptor_mount_id(&parent_dir) {
                Ok(id) => target_mount_id = Some(id),
                Err(error) => errors.push(format!("Cannot verify target mount: {error}")),
            }
        }
        Err(error) => errors.push(format!(
            "Target parent must be an existing directory with no symlink components: {error}"
        )),
    }

    let mut left = 0usize;
    let mut right = 0usize;
    let mut liked = 0usize;
    let mut bytes = 0u64;
    let mut files = Vec::new();
    let mut destinations = HashSet::new();
    for image in &images {
        let Some(side) = image.decision else {
            continue;
        };
        if let Err(error) = validate_relative_path(&image.relative_path) {
            errors.push(format!("{}: {error}", image.relative_path.display()));
            continue;
        }
        let Some(expected_hash) = image.content_sha256.clone() else {
            errors.push(format!(
                "{} has not loaded successfully yet. Review it, then retry.",
                image.relative_path.display()
            ));
            continue;
        };
        let destination = destination_relative(side, image.liked, &image.relative_path);
        if !destinations.insert(destination.clone()) {
            errors.push(format!(
                "Multiple staged images would use the same destination: {}",
                destination.display()
            ));
            continue;
        }
        if let Some(owner) = &destination_identity {
            match check_existing_destination(&target, &destination, owner) {
                Ok(false) => {}
                Ok(true) => {
                    errors.push(format!(
                        "A destination already exists for {}. No files will be overwritten.",
                        image.relative_path.display()
                    ));
                    continue;
                }
                Err(error) => {
                    errors.push(format!(
                        "Cannot safely inspect destination for {}: {error}",
                        image.relative_path.display()
                    ));
                    continue;
                }
            }
        }
        match verify_indexed_file(
            &source,
            &image.relative_path,
            &image.identity,
            Some(&expected_hash),
        ) {
            Ok(()) => {}
            Err(error) => {
                errors.push(format!("{}: {error}", image.relative_path.display()));
                continue;
            }
        }
        if let Err(error) = check_source_parent_writable(&source, &image.relative_path) {
            errors.push(format!(
                "{}: source directory is not writable: {error}",
                image.relative_path.display()
            ));
            continue;
        }
        #[cfg(target_os = "linux")]
        match open_relative_file(&source, &image.relative_path)
            .and_then(|file| descriptor_mount_id(&file))
        {
            Ok(mount_id) if Some(mount_id) == target_mount_id => {}
            Ok(_) => {
                errors.push(format!(
                    "{} is on a different filesystem mount from the new target.",
                    image.relative_path.display()
                ));
                continue;
            }
            Err(error) => {
                errors.push(format!(
                    "{}: cannot verify filesystem mount: {error}",
                    image.relative_path.display()
                ));
                continue;
            }
        }
        #[cfg(unix)]
        if image.identity.device != source_identity.device {
            errors.push(format!(
                "{} is on a mounted filesystem boundary and cannot be moved safely.",
                image.relative_path.display()
            ));
            continue;
        }
        bytes = match bytes.checked_add(image.identity.size) {
            Some(total) => total,
            None => {
                errors.push("The total staged size is too large to represent.".into());
                continue;
            }
        };
        match side {
            DecisionSide::Left => left += 1,
            DecisionSide::Right => right += 1,
        }
        if image.liked {
            liked += 1;
        }
        files.push(PlannedFile {
            image_id: image.id.clone(),
            relative_path: image.relative_path.clone(),
            identity: image.identity.clone(),
            sha256: expected_hash,
            side,
            liked: image.liked,
        });
    }
    if files.is_empty() {
        errors.push("Swipe at least one image left or right before saving.".into());
    }
    #[cfg(not(target_os = "linux"))]
    errors.push("Saving is currently available only on Linux.".into());

    if !errors.is_empty() {
        return Err(errors);
    }

    Ok(ApplyPlan {
        source: source.clone(),
        source_identity,
        source_directories,
        target: target.clone(),
        destination_identity,
        summary: ApplySummary {
            source: source.to_string_lossy().into_owned(),
            target: target.to_string_lossy().into_owned(),
            left,
            right,
            liked,
            unclassified: images.len().saturating_sub(left + right),
            bytes,
        },
        files,
    })
}

fn journal_directories(owner: &DestinationIdentity) -> Vec<JournalDirectory> {
    owner
        .directories
        .iter()
        .map(|directory| JournalDirectory {
            components: encode_components(&directory.relative_path),
            identity: directory.identity.clone(),
        })
        .collect()
}

#[cfg(unix)]
fn check_existing_destination(
    target: &Path,
    relative: &Path,
    owner: &DestinationIdentity,
) -> io::Result<bool> {
    let target_fd = open_directory(target)?;
    if directory_identity_from_file(&target_fd)? != owner.root {
        return Err(io::Error::other(
            "recorded target directory identity changed",
        ));
    }
    let records = journal_directories(owner);
    let parent_path = relative.parent().unwrap_or(Path::new(""));
    let parent = match open_directory_relative(&target_fd, parent_path, &records) {
        Ok(parent) => parent,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(error),
    };
    let name = c_string(
        relative
            .file_name()
            .ok_or_else(|| io::Error::other("destination filename missing"))?,
    )?;
    let mut metadata = std::mem::MaybeUninit::<libc::stat>::uninit();
    let result = unsafe {
        libc::fstatat(
            parent.as_raw_fd(),
            name.as_ptr(),
            metadata.as_mut_ptr(),
            libc::AT_SYMLINK_NOFOLLOW,
        )
    };
    if result == 0 {
        Ok(true)
    } else {
        let error = io::Error::last_os_error();
        if error.kind() == io::ErrorKind::NotFound {
            Ok(false)
        } else {
            Err(error)
        }
    }
}

#[cfg(not(unix))]
fn check_existing_destination(
    _target: &Path,
    _relative: &Path,
    _owner: &DestinationIdentity,
) -> io::Result<bool> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "safe saving is currently supported on Linux only",
    ))
}

pub async fn run_apply_plan(plan: ApplyPlan, journal_dir: PathBuf) -> ApplyOutcome {
    task::spawn_blocking(move || run_apply_plan_blocking(plan, journal_dir))
        .await
        .unwrap_or_else(|error| ApplyOutcome {
            success: false,
            moved: 0,
            total: 0,
            journal_id: None,
            error: Some(format!("save task failed: {error}")),
            moved_image_ids: Vec::new(),
            destination_identity: None,
        })
}

#[cfg(unix)]
fn run_apply_plan_blocking(plan: ApplyPlan, journal_dir: PathBuf) -> ApplyOutcome {
    run_apply_plan_blocking_with(plan, journal_dir, |_| Ok(()))
}

#[cfg(unix)]
fn run_apply_plan_blocking_with(
    plan: ApplyPlan,
    journal_dir: PathBuf,
    mut before_move: impl FnMut(usize) -> io::Result<()>,
) -> ApplyOutcome {
    let id = uuid::Uuid::new_v4().simple().to_string();
    if let Err(error) = ensure_journal_dir(&journal_dir) {
        return failure(
            0,
            plan.files.len(),
            None,
            format!("Cannot create the private operation journal directory: {error}"),
        );
    }
    let mut journal = OperationJournal {
        version: JOURNAL_VERSION,
        id: id.clone(),
        source_path: encode_path(&plan.source),
        source_identity: plan.source_identity.clone(),
        source_directories: plan.source_directories.clone(),
        target_path: encode_path(&plan.target),
        target_identity: plan
            .destination_identity
            .as_ref()
            .map(|identity| identity.root.clone()),
        status: "applying".into(),
        moves: plan
            .files
            .iter()
            .map(|file| JournalMove {
                image_id: file.image_id.clone(),
                relative_components: encode_components(&file.relative_path),
                side: file.side,
                liked: file.liked,
                identity: file.identity.clone(),
                sha256: file.sha256.clone(),
                completed: false,
            })
            .collect(),
        directories: plan
            .destination_identity
            .as_ref()
            .map(journal_directories)
            .unwrap_or_default(),
    };
    let journal_path = journal_dir.join(format!("{id}.json"));
    if let Err(error) = create_journal(&journal_path, &journal) {
        return failure(
            0,
            plan.files.len(),
            Some(id),
            format!("Cannot establish the operation journal: {error}"),
        );
    }

    let result = (|| -> io::Result<usize> {
        let source_fd = open_directory(&plan.source)?;
        if directory_identity_from_file(&source_fd)? != plan.source_identity {
            return Err(io::Error::other(
                "source directory identity changed after preflight",
            ));
        }
        let target_parent_path = plan
            .target
            .parent()
            .ok_or_else(|| io::Error::other("target parent is missing"))?;
        let target_name = c_string(
            plan.target
                .file_name()
                .ok_or_else(|| io::Error::other("target name is missing"))?,
        )?;
        let target_parent_fd = open_directory(target_parent_path)?;
        check_parent_writable(&target_parent_fd)?;
        #[cfg(target_os = "linux")]
        if plan.target.starts_with(&plan.source)
            && !directory_is_at_or_beneath_any(&target_parent_fd, &plan.source_directories)?
        {
            return Err(io::Error::other(
                "in-source target parent no longer resolves within the source tree",
            ));
        }
        #[cfg(target_os = "linux")]
        {
            let target_mount_id = descriptor_mount_id(&target_parent_fd)?;
            for file in &plan.files {
                let source_file = open_relative_file(&plan.source, &file.relative_path)?;
                if descriptor_mount_id(&source_file)? != target_mount_id {
                    return Err(io::Error::other(
                        "a staged source file is on a different filesystem mount",
                    ));
                }
            }
        }
        let target_fd = if let Some(expected) = &plan.destination_identity {
            let directory = open_directory_at(target_parent_fd.as_raw_fd(), &target_name)?;
            if directory_identity_from_file(&directory)? != expected.root {
                return Err(io::Error::other(
                    "recorded target directory identity changed after preflight",
                ));
            }
            directory
        } else {
            mkdir_exclusive(target_parent_fd.as_raw_fd(), &target_name)?;
            let directory = open_directory_at(target_parent_fd.as_raw_fd(), &target_name)?;
            journal.target_identity = Some(directory_identity_from_file(&directory)?);
            sync_directory(&target_parent_fd)?;
            write_journal(&journal_path, &journal)?;
            directory
        };
        #[cfg(target_os = "linux")]
        {
            let target_identity = directory_identity_from_file(&target_fd)?;
            if target_identity == plan.source_identity
                || directory_is_at_or_beneath_any(
                    &source_fd,
                    std::slice::from_ref(&target_identity),
                )?
            {
                return Err(io::Error::other(
                    "target must not contain the source directory",
                ));
            }
        }

        create_new_destination_dirs(&target_fd, &plan.files, &mut journal, &journal_path)?;

        let mut moved = 0usize;
        for (index, file) in plan.files.iter().enumerate() {
            before_move(index)?;
            move_one(
                &source_fd,
                &target_fd,
                file,
                &journal,
                &journal.moves[index],
            )?;
            journal.moves[index].completed = true;
            moved += 1;
        }
        journal.status = "completed".into();
        write_journal(&journal_path, &journal)?;
        Ok(moved)
    })();

    match result {
        Ok(moved) => ApplyOutcome {
            success: true,
            moved,
            total: plan.files.len(),
            journal_id: Some(id),
            error: None,
            moved_image_ids: completed_image_ids(&journal),
            destination_identity: destination_identity_from_journal(&journal),
        },
        Err(error) => {
            if journal.target_identity.is_some() {
                let _ = reconcile_completed_moves(&plan.source, &plan.target, &mut journal);
            }
            journal.status = "failed".into();
            let _ = write_journal(&journal_path, &journal);
            let moved = actual_moved_count(&journal)
                .unwrap_or_else(|| journal.moves.iter().filter(|entry| entry.completed).count());
            ApplyOutcome {
                success: false,
                moved,
                total: plan.files.len(),
                journal_id: Some(id),
                error: Some(error.to_string()),
                moved_image_ids: completed_image_ids(&journal),
                destination_identity: destination_identity_from_journal(&journal),
            }
        }
    }
}

#[cfg(not(unix))]
fn run_apply_plan_blocking(plan: ApplyPlan, _journal_dir: PathBuf) -> ApplyOutcome {
    failure(
        0,
        plan.files.len(),
        None,
        "Safe saving is currently supported on Unix platforms only.".into(),
    )
}

pub async fn list_recovery(journal_dir: PathBuf) -> Vec<JournalSummary> {
    task::spawn_blocking(move || list_recovery_blocking(&journal_dir))
        .await
        .unwrap_or_default()
}

pub(super) fn known_managed_targets(
    journal_dir: &Path,
    source: &Path,
    source_identity: &DirectoryIdentity,
) -> Vec<PathBuf> {
    let Ok(entries) = fs::read_dir(journal_dir) else {
        return Vec::new();
    };
    let mut targets = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().is_none_or(|extension| extension != "json") {
            continue;
        }
        let Ok(metadata) = fs::symlink_metadata(&path) else {
            continue;
        };
        if metadata.file_type().is_symlink() || !metadata.is_file() {
            continue;
        }
        let Ok(journal) = read_journal(&path) else {
            continue;
        };
        if journal.version != JOURNAL_VERSION || journal.source_identity != *source_identity {
            continue;
        }
        let Ok(recorded_source) = decode_path(&journal.source_path) else {
            continue;
        };
        if recorded_source != source {
            continue;
        }
        let Some(expected_target) = journal.target_identity else {
            continue;
        };
        let Ok(target) = decode_path(&journal.target_path) else {
            continue;
        };
        if target == source || !target.starts_with(source) {
            continue;
        }
        let Ok(target_metadata) = fs::symlink_metadata(&target) else {
            continue;
        };
        if target_metadata.file_type().is_symlink()
            || !target_metadata.is_dir()
            || super::directory_identity(&target_metadata) != expected_target
        {
            continue;
        }
        targets.push(target);
    }
    targets.sort();
    targets.dedup();
    targets
}

fn list_recovery_blocking(journal_dir: &Path) -> Vec<JournalSummary> {
    let Ok(entries) = fs::read_dir(journal_dir) else {
        return Vec::new();
    };
    let mut result = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().is_none_or(|extension| extension != "json") {
            continue;
        }
        let Ok(metadata) = fs::symlink_metadata(&path) else {
            continue;
        };
        if metadata.file_type().is_symlink() || !metadata.is_file() {
            continue;
        }
        let Ok(journal) = read_journal(&path) else {
            continue;
        };
        if journal.version != JOURNAL_VERSION
            || journal.status == "completed"
            || journal.target_identity.is_none()
        {
            continue;
        }
        let Ok(target) = decode_path(&journal.target_path) else {
            continue;
        };
        let moved = actual_moved_count(&journal)
            .unwrap_or_else(|| journal.moves.iter().filter(|entry| entry.completed).count());
        result.push(JournalSummary {
            id: journal.id,
            status: journal.status,
            moved,
            total: journal.moves.len(),
            target: target.to_string_lossy().into_owned(),
        });
    }
    result.sort_by(|left, right| left.id.cmp(&right.id));
    result
}

pub async fn resume_operation(journal_dir: PathBuf, id: String) -> ApplyOutcome {
    let recovery_id = id.clone();
    task::spawn_blocking(move || resume_operation_blocking(&journal_dir, &id))
        .await
        .unwrap_or_else(|error| {
            failure(
                0,
                0,
                Some(recovery_id),
                format!("recovery task failed: {error}"),
            )
        })
}

#[cfg(unix)]
fn resume_operation_blocking(journal_dir: &Path, id: &str) -> ApplyOutcome {
    if id.len() != 32 || !id.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return failure(0, 0, None, "Invalid recovery operation identifier".into());
    }
    let path = journal_dir.join(format!("{id}.json"));
    let mut journal = match read_journal(&path) {
        Ok(journal)
            if journal.version == JOURNAL_VERSION
                && journal.id == id
                && journal.status != "completed" =>
        {
            journal
        }
        Ok(_) => {
            return failure(
                0,
                0,
                Some(id.to_string()),
                "This journal is not a resumable operation".into(),
            );
        }
        Err(error) => {
            return failure(
                0,
                0,
                Some(id.to_string()),
                format!("Cannot read recovery journal: {error}"),
            );
        }
    };
    let total = journal.moves.len();
    let source_path = match decode_path(&journal.source_path) {
        Ok(path) => path,
        Err(error) => return failure(0, total, Some(id.to_string()), error),
    };
    let target_path = match decode_path(&journal.target_path) {
        Ok(path) => path,
        Err(error) => return failure(0, total, Some(id.to_string()), error),
    };
    let Some(expected_target_identity) = journal.target_identity.clone() else {
        return failure(
            0,
            total,
            Some(id.to_string()),
            "The target directory was not recorded after creation; recovery will not reuse it."
                .into(),
        );
    };
    if target_path == source_path || source_path.starts_with(&target_path) {
        return failure(
            0,
            total,
            Some(id.to_string()),
            "Recorded target contains the source directory; recovery stopped.".into(),
        );
    }

    let result = (|| -> io::Result<usize> {
        let source_fd = open_directory(&source_path)?;
        if directory_identity_from_file(&source_fd)? != journal.source_identity {
            return Err(io::Error::other(
                "source directory identity changed; recovery stopped",
            ));
        }
        let target_parent = target_path
            .parent()
            .ok_or_else(|| io::Error::other("target parent is missing"))?;
        let target_parent_fd = open_directory(target_parent)?;
        #[cfg(target_os = "linux")]
        if target_path.starts_with(&source_path)
            && !directory_is_at_or_beneath_any(&target_parent_fd, &journal.source_directories)?
        {
            return Err(io::Error::other(
                "recorded in-source target parent no longer belongs to the source tree",
            ));
        }
        let target_fd = open_directory(&target_path)?;
        if directory_identity_from_file(&target_fd)? != expected_target_identity {
            return Err(io::Error::other(
                "target directory identity changed; recovery stopped",
            ));
        }
        if expected_target_identity == journal.source_identity
            || directory_is_at_or_beneath_any(
                &source_fd,
                std::slice::from_ref(&expected_target_identity),
            )?
        {
            return Err(io::Error::other(
                "recorded target contains the source directory; recovery stopped",
            ));
        }
        #[cfg(target_os = "linux")]
        if target_path.starts_with(&source_path)
            && !directory_is_at_or_beneath_any(&target_fd, &journal.source_directories)?
        {
            return Err(io::Error::other(
                "recorded in-source target no longer belongs to the source tree",
            ));
        }
        complete_missing_destination_dirs(&target_fd, &path, &mut journal)?;
        verify_recorded_directories(&target_fd, &journal.directories)?;

        for index in 0..journal.moves.len() {
            let entry = journal.moves[index].clone();
            let relative = decode_components(&entry.relative_components)?;
            let destination = destination_relative(entry.side, entry.liked, &relative);
            let source_state =
                inspect_entry(&source_fd, &relative, &entry.identity, &entry.sha256)?;
            let destination_state =
                inspect_entry(&target_fd, &destination, &entry.identity, &entry.sha256)?;
            match (entry.completed, source_state, destination_state) {
                (true, None, Some(())) => {}
                (true, _, _) => {
                    return Err(io::Error::other(
                        "a completed journal move no longer matches the filesystem",
                    ));
                }
                (false, Some(()), None) => {}
                (false, None, Some(())) => {
                    // The process may have stopped after renameat2 but before the journal update.
                    journal.moves[index].completed = true;
                }
                (false, Some(()), Some(())) => {
                    return Err(io::Error::other(
                        "both source and destination exist; recovery will not guess",
                    ));
                }
                (false, None, None) => {
                    return Err(io::Error::other("both source and destination are missing"));
                }
            }
        }
        write_journal(&path, &journal)?;

        let mut moved = journal.moves.iter().filter(|entry| entry.completed).count();
        for index in 0..journal.moves.len() {
            if journal.moves[index].completed {
                continue;
            }
            let relative = decode_components(&journal.moves[index].relative_components)?;
            let file = PlannedFile {
                image_id: journal.moves[index].image_id.clone(),
                relative_path: relative,
                identity: journal.moves[index].identity.clone(),
                sha256: journal.moves[index].sha256.clone(),
                side: journal.moves[index].side,
                liked: journal.moves[index].liked,
            };
            move_one(
                &source_fd,
                &target_fd,
                &file,
                &journal,
                &journal.moves[index],
            )?;
            journal.moves[index].completed = true;
            moved += 1;
        }
        journal.status = "completed".into();
        write_journal(&path, &journal)?;
        Ok(moved)
    })();

    match result {
        Ok(moved) => ApplyOutcome {
            success: true,
            moved,
            total,
            journal_id: Some(id.into()),
            error: None,
            moved_image_ids: completed_image_ids(&journal),
            destination_identity: destination_identity_from_journal(&journal),
        },
        Err(error) => {
            journal.status = "failed".into();
            let _ = write_journal(&path, &journal);
            let moved = actual_moved_count(&journal)
                .unwrap_or_else(|| journal.moves.iter().filter(|entry| entry.completed).count());
            ApplyOutcome {
                success: false,
                moved,
                total,
                journal_id: Some(id.into()),
                error: Some(error.to_string()),
                moved_image_ids: completed_image_ids(&journal),
                destination_identity: destination_identity_from_journal(&journal),
            }
        }
    }
}

#[cfg(not(unix))]
fn resume_operation_blocking(_journal_dir: &Path, id: &str) -> ApplyOutcome {
    failure(
        0,
        0,
        Some(id.to_string()),
        "Safe recovery is currently supported on Unix platforms only.".into(),
    )
}

#[cfg(unix)]
fn create_new_destination_dirs(
    target_fd: &File,
    files: &[PlannedFile],
    journal: &mut OperationJournal,
    journal_path: &Path,
) -> io::Result<()> {
    for directory in expected_destination_directories(files) {
        let components = encode_components(&directory);
        if let Some(record) = journal
            .directories
            .iter()
            .find(|record| record.components == components)
        {
            let existing = open_directory_relative(target_fd, &directory, &journal.directories)?;
            if directory_identity_from_file(&existing)? != record.identity {
                return Err(io::Error::other(
                    "a recorded destination directory was replaced",
                ));
            }
            continue;
        }
        let parent_path = directory.parent().unwrap_or(Path::new(""));
        let name = directory
            .file_name()
            .ok_or_else(|| io::Error::other("destination directory name missing"))?;
        let parent = open_directory_relative(target_fd, parent_path, &journal.directories)?;
        let name = c_string(name)?;
        match open_directory_at(parent.as_raw_fd(), &name) {
            Ok(_) => {
                return Err(io::Error::other(
                    "an unrecorded destination directory already exists",
                ));
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error),
        }
        mkdir_exclusive(parent.as_raw_fd(), &name)?;
        let child = open_directory_at(parent.as_raw_fd(), &name)?;
        let identity = directory_identity_from_file(&child)?;
        sync_directory(&parent)?;
        journal.directories.push(JournalDirectory {
            components,
            identity,
        });
        write_journal(journal_path, journal)?;
    }
    Ok(())
}

fn expected_destination_directories(files: &[PlannedFile]) -> Vec<PathBuf> {
    let mut dirs = HashSet::new();
    dirs.insert(PathBuf::from("left"));
    dirs.insert(PathBuf::from("right"));
    for file in files {
        let destination = destination_relative(file.side, file.liked, &file.relative_path);
        let mut parent = PathBuf::new();
        for component in destination.parent().unwrap_or(Path::new("")).components() {
            if let Component::Normal(name) = component {
                parent.push(name);
                dirs.insert(parent.clone());
            }
        }
    }
    let mut ordered: Vec<PathBuf> = dirs.into_iter().collect();
    ordered.sort_by_key(|path| (path.components().count(), path.clone()));
    ordered
}

#[cfg(unix)]
fn complete_missing_destination_dirs(
    target_fd: &File,
    journal_path: &Path,
    journal: &mut OperationJournal,
) -> io::Result<()> {
    let files: Vec<_> = journal
        .moves
        .iter()
        .map(|entry| {
            Ok(PlannedFile {
                image_id: entry.image_id.clone(),
                relative_path: decode_components(&entry.relative_components)?,
                identity: entry.identity.clone(),
                sha256: entry.sha256.clone(),
                side: entry.side,
                liked: entry.liked,
            })
        })
        .collect::<io::Result<_>>()?;
    for directory in expected_destination_directories(&files) {
        let components = encode_components(&directory);
        if journal
            .directories
            .iter()
            .any(|record| record.components == components)
        {
            continue;
        }
        let parent_path = directory.parent().unwrap_or(Path::new(""));
        let name = c_string(
            directory
                .file_name()
                .ok_or_else(|| io::Error::other("destination directory name missing"))?,
        )?;
        let parent = open_directory_relative(target_fd, parent_path, &journal.directories)?;
        match open_directory_at(parent.as_raw_fd(), &name) {
            Ok(_) => {
                return Err(io::Error::other(
                    "an unjournaled destination directory exists; recovery will not reuse it",
                ));
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error),
        }
        mkdir_exclusive(parent.as_raw_fd(), &name)?;
        let child = open_directory_at(parent.as_raw_fd(), &name)?;
        let identity = directory_identity_from_file(&child)?;
        sync_directory(&parent)?;
        journal.directories.push(JournalDirectory {
            components,
            identity,
        });
    }
    write_journal(journal_path, journal)?;
    Ok(())
}

#[cfg(unix)]
fn verify_recorded_directories(
    target_fd: &File,
    directories: &[JournalDirectory],
) -> io::Result<()> {
    for record in directories {
        let path = decode_components(&record.components)?;
        let directory = open_directory_relative(target_fd, &path, directories)?;
        if directory_identity_from_file(&directory)? != record.identity {
            return Err(io::Error::other(
                "a destination directory was replaced; recovery stopped",
            ));
        }
    }
    Ok(())
}

#[cfg(unix)]
fn move_one(
    source_fd: &File,
    target_fd: &File,
    file: &PlannedFile,
    journal: &OperationJournal,
    _journal_move: &JournalMove,
) -> io::Result<()> {
    let destination = destination_relative(file.side, file.liked, &file.relative_path);
    let (source_parent, source_name) = open_parent_relative(source_fd, &file.relative_path)?;
    let source = open_regular_at(source_parent.as_raw_fd(), &source_name)?;
    verify_open_file(&source, &file.identity, &file.sha256)?;
    let destination_parent = open_directory_relative(
        target_fd,
        destination.parent().unwrap_or(Path::new("")),
        &journal.directories,
    )?;
    #[cfg(target_os = "linux")]
    if descriptor_mount_id(&source_parent)? != descriptor_mount_id(&destination_parent)? {
        return Err(io::Error::other(
            "source and destination are on different filesystem mounts",
        ));
    }
    match open_regular_at(
        destination_parent.as_raw_fd(),
        &c_string(destination.file_name().unwrap())?,
    ) {
        Ok(_) => {
            return Err(io::Error::new(
                io::ErrorKind::AlreadyExists,
                "destination already exists",
            ));
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    verify_identity_at(source_parent.as_raw_fd(), &source_name, &file.identity)?;
    source.sync_all()?;
    rename_no_replace(
        source_parent.as_raw_fd(),
        &source_name,
        destination_parent.as_raw_fd(),
        &c_string(destination.file_name().unwrap())?,
    )?;
    sync_directory(&source_parent)?;
    sync_directory(&destination_parent)?;
    let moved = open_regular_at(
        destination_parent.as_raw_fd(),
        &c_string(destination.file_name().unwrap())?,
    )?;
    verify_open_file(&moved, &file.identity, &file.sha256)
}

fn destination_relative(side: DecisionSide, liked: bool, relative: &Path) -> PathBuf {
    let bucket = match side {
        DecisionSide::Left => "left",
        DecisionSide::Right => "right",
    };
    if liked {
        Path::new(bucket).join("liked").join(relative)
    } else {
        Path::new(bucket).join(relative)
    }
}

fn verify_indexed_file(
    root: &Path,
    relative: &Path,
    expected: &FileIdentity,
    hash: Option<&str>,
) -> Result<(), String> {
    let file = open_relative_file(root, relative).map_err(|error| error.to_string())?;
    let metadata = file.metadata().map_err(|error| error.to_string())?;
    if identity_for_metadata(&metadata) != *expected {
        return Err("file identity changed since indexing; review it again".into());
    }
    if metadata.len() > super::MAX_IMAGE_BYTES {
        return Err("image exceeds the configured 32 MiB loading limit".into());
    }
    if let Some(expected_hash) = hash {
        let actual = hash_reader(file).map_err(|error| error.to_string())?;
        if actual != expected_hash {
            return Err("file contents changed since the image was reviewed".into());
        }
    }
    Ok(())
}

#[cfg(unix)]
fn check_source_parent_writable(root: &Path, relative: &Path) -> io::Result<()> {
    let root_fd = open_directory(root)?;
    let (parent, _) = open_parent_relative(&root_fd, relative)?;
    check_parent_writable(&parent)
}

#[cfg(not(unix))]
fn check_source_parent_writable(_root: &Path, _relative: &Path) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "safe saving is currently supported on Linux only",
    ))
}

#[cfg(unix)]
pub(crate) fn read_indexed_image(
    root: &Path,
    root_identity: &DirectoryIdentity,
    relative: &Path,
    expected: &FileIdentity,
    expected_hash: Option<&str>,
) -> io::Result<(Vec<u8>, String)> {
    let root_fd = open_directory(root)?;
    if directory_identity_from_file(&root_fd)? != *root_identity {
        return Err(io::Error::other("source directory identity changed"));
    }
    let (parent, name) = open_parent_relative(&root_fd, relative)?;
    let file = open_regular_at(parent.as_raw_fd(), &name)?;
    let metadata = file.metadata()?;
    if identity_for_metadata(&metadata) != *expected {
        return Err(io::Error::other("image identity changed since indexing"));
    }
    if metadata.len() > super::MAX_IMAGE_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "image exceeds the 32 MiB loading limit",
        ));
    }
    let mut bytes = Vec::with_capacity(metadata.len() as usize);
    file.take(super::MAX_IMAGE_BYTES + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 > super::MAX_IMAGE_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "image exceeds the 32 MiB loading limit",
        ));
    }
    let hash = hash_reader(bytes.as_slice())?;
    if expected_hash.is_some_and(|expected| expected != hash) {
        return Err(io::Error::other("image contents changed since first load"));
    }
    Ok((bytes, hash))
}

#[cfg(not(unix))]
pub(crate) fn read_indexed_image(
    _root: &Path,
    _root_identity: &DirectoryIdentity,
    _relative: &Path,
    _expected: &FileIdentity,
    _expected_hash: Option<&str>,
) -> io::Result<(Vec<u8>, String)> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "safe image serving is currently supported on Unix platforms only",
    ))
}

#[cfg(unix)]
fn inspect_entry(
    root_fd: &File,
    relative: &Path,
    expected: &FileIdentity,
    expected_hash: &str,
) -> io::Result<Option<()>> {
    let (parent, name) = open_parent_relative(root_fd, relative)?;
    match open_regular_at(parent.as_raw_fd(), &name) {
        Ok(file) => {
            verify_open_file(&file, expected, expected_hash)?;
            Ok(Some(()))
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

#[cfg(unix)]
fn inspect_identity(
    root_fd: &File,
    relative: &Path,
    expected: &FileIdentity,
) -> io::Result<Option<()>> {
    let (parent, name) = open_parent_relative(root_fd, relative)?;
    match open_regular_at(parent.as_raw_fd(), &name) {
        Ok(file) => {
            if identity_for_metadata(&file.metadata()?) != *expected {
                return Err(io::Error::other("file identity changed"));
            }
            Ok(Some(()))
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

#[cfg(not(unix))]
fn inspect_entry(
    _root_fd: &File,
    _relative: &Path,
    _expected: &FileIdentity,
    _expected_hash: &str,
) -> io::Result<Option<()>> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "safe recovery is currently supported on Unix platforms only",
    ))
}

#[cfg(not(unix))]
fn inspect_identity(
    _root_fd: &File,
    _relative: &Path,
    _expected: &FileIdentity,
) -> io::Result<Option<()>> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "safe recovery is currently supported on Unix platforms only",
    ))
}

fn verify_open_file(file: &File, expected: &FileIdentity, expected_hash: &str) -> io::Result<()> {
    let metadata = file.metadata()?;
    if !metadata.is_file() || identity_for_metadata(&metadata) != *expected {
        return Err(io::Error::other("file identity changed; operation stopped"));
    }
    let actual_hash = hash_reader(file.try_clone()?)?;
    if actual_hash != expected_hash {
        return Err(io::Error::other("file contents changed; operation stopped"));
    }
    Ok(())
}

#[cfg(unix)]
fn check_parent_writable(directory: &File) -> io::Result<()> {
    let dot = CString::new(".").unwrap();
    let result = unsafe {
        libc::faccessat(
            directory.as_raw_fd(),
            dot.as_ptr(),
            libc::W_OK | libc::X_OK,
            libc::AT_EACCESS,
        )
    };
    if result == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

#[cfg(target_os = "linux")]
fn descriptor_mount_id(directory: &File) -> io::Result<u64> {
    let path = format!("/proc/self/fdinfo/{}", directory.as_raw_fd());
    let contents = fs::read_to_string(path)?;
    let value = contents
        .lines()
        .find_map(|line| line.strip_prefix("mnt_id:").map(str::trim))
        .ok_or_else(|| {
            io::Error::new(io::ErrorKind::Unsupported, "kernel mount ID is unavailable")
        })?;
    value.parse().map_err(|error| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            format!("invalid kernel mount ID: {error}"),
        )
    })
}

#[cfg(target_os = "linux")]
fn directory_is_at_or_beneath_any(
    directory: &File,
    ancestors: &[DirectoryIdentity],
) -> io::Result<bool> {
    let ancestor_set: HashSet<_> = ancestors.iter().cloned().collect();
    let parent_name = c_string(OsStr::new(".."))?;
    let mut current = directory.try_clone()?;
    loop {
        let identity = directory_identity_from_file(&current)?;
        if ancestor_set.contains(&identity) {
            return Ok(true);
        }
        let parent = open_directory_at(current.as_raw_fd(), &parent_name)?;
        if directory_identity_from_file(&parent)? == identity {
            return Ok(false);
        }
        current = parent;
    }
}

fn collect_source_directory_identities(
    source: &Path,
    expected_root: &DirectoryIdentity,
) -> Result<Vec<DirectoryIdentity>, String> {
    let mut directories = Vec::new();
    for entry in WalkDir::new(source).follow_links(false) {
        let entry = entry.map_err(|error| format!("Cannot revalidate source tree: {error}"))?;
        let file_type = entry.file_type();
        if file_type.is_symlink() {
            return Err(format!(
                "Source tree contains a symlink: {}",
                entry.path().display()
            ));
        }
        let metadata = fs::symlink_metadata(entry.path())
            .map_err(|error| format!("Cannot revalidate {}: {error}", entry.path().display()))?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "Source tree contains a symlink: {}",
                entry.path().display()
            ));
        }
        if metadata.is_dir() {
            directories.push(super::directory_identity(&metadata));
        } else if !metadata.is_file() {
            return Err(format!(
                "Source tree contains a non-regular entry: {}",
                entry.path().display()
            ));
        }
    }
    if !directories.contains(expected_root) {
        return Err("Source directory identity changed while its tree was revalidated.".into());
    }
    directories.sort_by_key(|identity| (identity.device, identity.inode));
    directories.dedup();
    Ok(directories)
}

#[cfg(not(unix))]
fn check_parent_writable(_directory: &File) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "saving files is currently supported only on Linux",
    ))
}

fn normalize_target(path: &Path) -> Result<PathBuf, String> {
    let absolute = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()
            .map_err(|error| format!("Cannot resolve target path: {error}"))?
            .join(path)
    };
    if absolute.components().any(|component| {
        matches!(
            component,
            Component::ParentDir | Component::CurDir | Component::Prefix(_)
        )
    }) {
        return Err("Target path must not contain '.', '..', or platform prefixes.".into());
    }
    Ok(absolute)
}

#[cfg(unix)]
fn ensure_journal_dir(path: &Path) -> io::Result<()> {
    let path = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()?.join(path)
    };
    let root = CString::new("/").unwrap();
    let fd = unsafe {
        libc::open(
            root.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut current = unsafe { File::from_raw_fd(fd) };
    for component in path.components() {
        let name = match component {
            Component::RootDir => continue,
            Component::Normal(name) => c_string(name)?,
            _ => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "journal path contains an unsafe component",
                ));
            }
        };
        current = match open_directory_at(current.as_raw_fd(), &name) {
            Ok(directory) => directory,
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                match mkdir_exclusive(current.as_raw_fd(), &name) {
                    Ok(()) => sync_directory(&current)?,
                    Err(create_error) if create_error.kind() == io::ErrorKind::AlreadyExists => {}
                    Err(create_error) => return Err(create_error),
                }
                open_directory_at(current.as_raw_fd(), &name)?
            }
            Err(error) => return Err(error),
        };
    }
    if unsafe { libc::fchmod(current.as_raw_fd(), 0o700) } != 0 {
        return Err(io::Error::last_os_error());
    }
    current.sync_all()
}

#[cfg(not(unix))]
fn ensure_journal_dir(path: &Path) -> io::Result<()> {
    fs::create_dir_all(path)?;
    let metadata = fs::symlink_metadata(path)?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(io::Error::other("journal path is not a real directory"));
    }
    Ok(())
}

fn create_journal(path: &Path, journal: &OperationJournal) -> io::Result<()> {
    let mut file = OpenOptions::new().write(true).create_new(true).open(path)?;
    file.write_all(&serde_json::to_vec(journal).map_err(io::Error::other)?)?;
    file.sync_all()?;
    if let Some(parent) = path.parent() {
        File::open(parent)?.sync_all()?;
    }
    Ok(())
}

fn write_journal(path: &Path, journal: &OperationJournal) -> io::Result<()> {
    let parent = path
        .parent()
        .ok_or_else(|| io::Error::other("journal parent missing"))?;
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let temp = parent.join(format!(
        ".{}-{}-{}.tmp",
        journal.id,
        std::process::id(),
        stamp
    ));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&temp)?;
    let result = (|| {
        file.write_all(&serde_json::to_vec(journal).map_err(io::Error::other)?)?;
        file.sync_all()?;
        fs::rename(&temp, path)?;
        File::open(parent)?.sync_all()?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

fn read_journal(path: &Path) -> io::Result<OperationJournal> {
    let metadata = fs::symlink_metadata(path)?;
    if metadata.file_type().is_symlink() || !metadata.is_file() {
        return Err(io::Error::other("journal is not a regular file"));
    }
    let bytes = fs::read(path)?;
    serde_json::from_slice(&bytes).map_err(io::Error::other)
}

fn completed_image_ids(journal: &OperationJournal) -> Vec<String> {
    journal
        .moves
        .iter()
        .filter(|entry| entry.completed)
        .map(|entry| entry.image_id.clone())
        .collect()
}

fn destination_identity_from_journal(journal: &OperationJournal) -> Option<DestinationIdentity> {
    let root = journal.target_identity.clone()?;
    let directories: Option<Vec<_>> = journal
        .directories
        .iter()
        .map(|record| {
            Some(DestinationDirectoryIdentity {
                relative_path: decode_components(&record.components).ok()?,
                identity: record.identity.clone(),
            })
        })
        .collect();
    let directories = directories?;
    if !directories
        .iter()
        .any(|directory| directory.relative_path == Path::new("left"))
        || !directories
            .iter()
            .any(|directory| directory.relative_path == Path::new("right"))
    {
        return None;
    }
    Some(DestinationIdentity { root, directories })
}

fn failure(moved: usize, total: usize, journal_id: Option<String>, error: String) -> ApplyOutcome {
    ApplyOutcome {
        success: false,
        moved,
        total,
        journal_id,
        error: Some(error),
        moved_image_ids: Vec::new(),
        destination_identity: None,
    }
}

fn actual_moved_count(journal: &OperationJournal) -> Option<usize> {
    let source_path = decode_path(&journal.source_path).ok()?;
    let target_path = decode_path(&journal.target_path).ok()?;
    let source = open_directory(&source_path).ok()?;
    let target = open_directory(&target_path).ok()?;
    if directory_identity_from_file(&source).ok()? != journal.source_identity
        || directory_identity_from_file(&target).ok()? != journal.target_identity.clone()?
    {
        return None;
    }
    let mut moved = 0;
    for entry in &journal.moves {
        let relative = decode_components(&entry.relative_components).ok()?;
        let destination = destination_relative(entry.side, entry.liked, &relative);
        let source_exists = inspect_identity(&source, &relative, &entry.identity)
            .ok()?
            .is_some();
        let target_exists = inspect_identity(&target, &destination, &entry.identity)
            .ok()?
            .is_some();
        if !source_exists && target_exists {
            moved += 1;
        }
    }
    Some(moved)
}

#[cfg(unix)]
fn reconcile_completed_moves(
    source_path: &Path,
    target_path: &Path,
    journal: &mut OperationJournal,
) -> io::Result<usize> {
    let source = open_directory(source_path)?;
    let target = open_directory(target_path)?;
    if directory_identity_from_file(&source)? != journal.source_identity
        || directory_identity_from_file(&target)?
            != journal
                .target_identity
                .clone()
                .ok_or_else(|| io::Error::other("target identity is unavailable"))?
    {
        return Err(io::Error::other(
            "source or target directory identity changed",
        ));
    }
    for index in 0..journal.moves.len() {
        let completed = journal.moves[index].completed;
        let side = journal.moves[index].side;
        let identity = journal.moves[index].identity.clone();
        let components = journal.moves[index].relative_components.clone();
        let relative = decode_components(&components)?;
        let destination = destination_relative(side, journal.moves[index].liked, &relative);
        let source_exists = inspect_identity(&source, &relative, &identity)?.is_some();
        let target_exists = inspect_identity(&target, &destination, &identity)?.is_some();
        match (completed, source_exists, target_exists) {
            (true, false, true) => {}
            (false, true, false) => {}
            (false, false, true) => journal.moves[index].completed = true,
            _ => {
                return Err(io::Error::other(
                    "source and destination state is ambiguous while recording progress",
                ));
            }
        }
    }
    Ok(journal.moves.iter().filter(|entry| entry.completed).count())
}

#[cfg(unix)]
fn encode_path(path: &Path) -> String {
    use std::os::unix::ffi::OsStrExt;
    super::hex(path.as_os_str().as_bytes())
}

#[cfg(unix)]
fn decode_path(path: &str) -> Result<PathBuf, String> {
    use std::os::unix::ffi::OsStrExt;
    let bytes = decode_hex(path)?;
    Ok(PathBuf::from(OsStr::from_bytes(&bytes)))
}

#[cfg(unix)]
fn encode_components(path: &Path) -> Vec<String> {
    use std::os::unix::ffi::OsStrExt;
    path.components()
        .filter_map(|component| match component {
            Component::Normal(name) => Some(super::hex(name.as_bytes())),
            _ => None,
        })
        .collect()
}

#[cfg(unix)]
fn decode_components(components: &[String]) -> io::Result<PathBuf> {
    use std::os::unix::ffi::OsStringExt;
    let mut path = PathBuf::new();
    for component in components {
        let bytes = decode_hex(component).map_err(io::Error::other)?;
        if bytes.is_empty()
            || bytes.contains(&0)
            || bytes == b"."
            || bytes == b".."
            || bytes.contains(&b'/')
        {
            return Err(io::Error::other("unsafe path component in journal"));
        }
        path.push(std::ffi::OsString::from_vec(bytes));
    }
    if path.as_os_str().is_empty() {
        return Err(io::Error::other("empty path in journal"));
    }
    Ok(path)
}

#[cfg(not(unix))]
fn encode_path(path: &Path) -> String {
    super::hex(path.to_string_lossy().as_bytes())
}

#[cfg(not(unix))]
fn decode_path(path: &str) -> Result<PathBuf, String> {
    let bytes = decode_hex(path)?;
    String::from_utf8(bytes)
        .map(PathBuf::from)
        .map_err(|_| "journal path is not valid UTF-8".into())
}

#[cfg(not(unix))]
fn encode_components(path: &Path) -> Vec<String> {
    path.components()
        .filter_map(|component| match component {
            Component::Normal(name) => Some(super::hex(name.to_string_lossy().as_bytes())),
            _ => None,
        })
        .collect()
}

#[cfg(not(unix))]
fn decode_components(components: &[String]) -> io::Result<PathBuf> {
    let mut path = PathBuf::new();
    for component in components {
        let bytes = decode_hex(component).map_err(io::Error::other)?;
        let name = String::from_utf8(bytes).map_err(io::Error::other)?;
        if name.is_empty()
            || name == "."
            || name == ".."
            || name.contains('/')
            || name.contains('\\')
        {
            return Err(io::Error::other("unsafe path component in journal"));
        }
        path.push(name);
    }
    if path.as_os_str().is_empty() {
        return Err(io::Error::other("empty path in journal"));
    }
    Ok(path)
}

fn decode_hex(value: &str) -> Result<Vec<u8>, String> {
    if !value.len().is_multiple_of(2) {
        return Err("invalid hexadecimal path in journal".into());
    }
    let mut bytes = Vec::with_capacity(value.len() / 2);
    for pair in value.as_bytes().chunks_exact(2) {
        let high =
            hex_digit(pair[0]).ok_or_else(|| "invalid hexadecimal path in journal".to_string())?;
        let low =
            hex_digit(pair[1]).ok_or_else(|| "invalid hexadecimal path in journal".to_string())?;
        bytes.push((high << 4) | low);
    }
    Ok(bytes)
}

fn hex_digit(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

#[cfg(unix)]
use std::os::fd::{AsRawFd, FromRawFd};

#[cfg(unix)]
fn c_string(value: &OsStr) -> io::Result<CString> {
    use std::os::unix::ffi::OsStrExt;
    CString::new(value.as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "path contains NUL"))
}

#[cfg(unix)]
fn open_directory(path: &Path) -> io::Result<File> {
    let root = CString::new("/").unwrap();
    let root_fd = unsafe {
        libc::open(
            root.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };
    if root_fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut directory = unsafe { File::from_raw_fd(root_fd) };
    for component in path.components() {
        let name = match component {
            Component::RootDir => continue,
            Component::Normal(name) => c_string(name)?,
            _ => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "directory path contains an unsafe component",
                ));
            }
        };
        directory = open_directory_at(directory.as_raw_fd(), &name)?;
    }
    Ok(directory)
}

#[cfg(unix)]
fn open_directory_at(parent_fd: i32, name: &CString) -> io::Result<File> {
    let fd = unsafe {
        libc::openat(
            parent_fd,
            name.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { File::from_raw_fd(fd) })
}

#[cfg(unix)]
fn open_directory_relative(
    root_fd: &File,
    relative: &Path,
    records: &[JournalDirectory],
) -> io::Result<File> {
    let mut current = root_fd.try_clone()?;
    let mut path = PathBuf::new();
    for component in relative.components() {
        let Component::Normal(name) = component else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "unsafe destination directory path",
            ));
        };
        path.push(name);
        let name = c_string(name)?;
        current = open_directory_at(current.as_raw_fd(), &name)?;
        if let Some(record) = records
            .iter()
            .find(|record| decode_components(&record.components).ok().as_ref() == Some(&path))
        {
            if directory_identity_from_file(&current)? != record.identity {
                return Err(io::Error::other("destination directory identity changed"));
            }
        } else {
            return Err(io::Error::other(
                "destination directory is not present in the operation journal",
            ));
        }
    }
    Ok(current)
}

#[cfg(unix)]
fn open_parent_relative(root_fd: &File, relative: &Path) -> io::Result<(File, CString)> {
    let components: Vec<_> = relative.components().collect();
    if components.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "empty relative path",
        ));
    }
    let mut current = root_fd.try_clone()?;
    for component in &components[..components.len() - 1] {
        let Component::Normal(name) = component else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "unsafe relative path",
            ));
        };
        let name = c_string(name)?;
        current = open_directory_at(current.as_raw_fd(), &name)?;
    }
    let Component::Normal(name) = components[components.len() - 1] else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "unsafe relative path",
        ));
    };
    Ok((current, c_string(name)?))
}

#[cfg(unix)]
fn open_relative_file(root: &Path, relative: &Path) -> io::Result<File> {
    let root_fd = open_directory(root)?;
    let (parent, name) = open_parent_relative(&root_fd, relative)?;
    open_regular_at(parent.as_raw_fd(), &name)
}

#[cfg(unix)]
fn open_regular_at(parent_fd: i32, name: &CString) -> io::Result<File> {
    let mut flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK;
    #[cfg(target_os = "linux")]
    {
        flags |= libc::O_NOATIME;
    }
    let fd = unsafe { libc::openat(parent_fd, name.as_ptr(), flags) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let file = unsafe { File::from_raw_fd(fd) };
    if !file.metadata()?.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "indexed entry is not a regular file",
        ));
    }
    Ok(file)
}

#[cfg(unix)]
fn mkdir_exclusive(parent_fd: i32, name: &CString) -> io::Result<()> {
    let result = unsafe { libc::mkdirat(parent_fd, name.as_ptr(), 0o700) };
    if result == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

#[cfg(target_os = "linux")]
fn verify_identity_at(parent_fd: i32, name: &CString, expected: &FileIdentity) -> io::Result<()> {
    let mut stat = std::mem::MaybeUninit::<libc::stat>::uninit();
    let result = unsafe {
        libc::fstatat(
            parent_fd,
            name.as_ptr(),
            stat.as_mut_ptr(),
            libc::AT_SYMLINK_NOFOLLOW,
        )
    };
    if result != 0 {
        return Err(io::Error::last_os_error());
    }
    let stat = unsafe { stat.assume_init() };
    if (stat.st_mode & libc::S_IFMT) != libc::S_IFREG
        || stat.st_dev != expected.device
        || stat.st_ino != expected.inode
        || stat.st_size as u64 != expected.size
        || stat.st_mtime != expected.modified_seconds
        || stat.st_mtime_nsec != expected.modified_nanoseconds
    {
        return Err(io::Error::other(
            "source path changed immediately before the move",
        ));
    }
    Ok(())
}

#[cfg(all(unix, not(target_os = "linux")))]
fn verify_identity_at(
    _parent_fd: i32,
    _name: &CString,
    _expected: &FileIdentity,
) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "saving files is currently supported only on Linux",
    ))
}

#[cfg(target_os = "linux")]
fn rename_no_replace(
    source_fd: i32,
    source: &CString,
    target_fd: i32,
    target: &CString,
) -> io::Result<()> {
    const RENAME_NOREPLACE: u32 = 1;
    let result = unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            source_fd,
            source.as_ptr(),
            target_fd,
            target.as_ptr(),
            RENAME_NOREPLACE,
        )
    };
    if result == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

#[cfg(all(unix, not(target_os = "linux")))]
fn rename_no_replace(
    _source_fd: i32,
    _source: &CString,
    _target_fd: i32,
    _target: &CString,
) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "no-overwrite atomic moves are implemented only on Linux",
    ))
}

#[cfg(unix)]
fn sync_directory(directory: &File) -> io::Result<()> {
    directory.sync_all()
}

#[cfg(not(unix))]
fn open_directory(_path: &Path) -> io::Result<File> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "safe directory-relative operations are currently supported on Unix only",
    ))
}

#[cfg(not(unix))]
fn open_relative_file(_root: &Path, _relative: &Path) -> io::Result<File> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "safe directory-relative operations are currently supported on Unix only",
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(label: &str) -> PathBuf {
        let id = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let path = std::env::temp_dir().join(format!("piclr-{label}-{}-{id}", std::process::id()));
        fs::create_dir(&path).unwrap();
        path
    }

    fn image(id: &str, relative: &str, side: DecisionSide, root: &Path) -> ImageEntry {
        let path = root.join(relative);
        let metadata = fs::metadata(&path).unwrap();
        let hash = super::hash_reader(File::open(&path).unwrap()).unwrap();
        ImageEntry {
            id: id.into(),
            relative_path: relative.into(),
            identity: identity_for_metadata(&metadata),
            content_sha256: Some(hash),
            decision: Some(side),
            liked: false,
        }
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn stages_and_moves_files_without_overwrite_and_preserves_hashes() {
        let base = temp_dir("apply");
        let source = base.join("source");
        let target = base.join("new-target");
        fs::create_dir(&source).unwrap();
        fs::create_dir(source.join("nested")).unwrap();
        fs::write(source.join("a.jpg"), b"synthetic jpeg A").unwrap();
        fs::write(source.join("nested/a.jpg"), b"synthetic jpeg B").unwrap();
        use std::os::unix::fs::{MetadataExt, PermissionsExt};
        fs::set_permissions(source.join("a.jpg"), fs::Permissions::from_mode(0o640)).unwrap();
        let original_metadata = fs::metadata(source.join("a.jpg")).unwrap();
        let original_inode = original_metadata.ino();
        let original_mtime = (original_metadata.mtime(), original_metadata.mtime_nsec());
        let original_mode = original_metadata.permissions().mode() & 0o7777;
        let before_a = super::hash_reader(File::open(source.join("a.jpg")).unwrap()).unwrap();
        let before_b =
            super::hash_reader(File::open(source.join("nested/a.jpg")).unwrap()).unwrap();
        let root_identity = super::super::directory_identity(&fs::metadata(&source).unwrap());
        let mut liked_image = image("1", "a.jpg", DecisionSide::Left, &source);
        liked_image.liked = true;
        let staged = vec![
            liked_image,
            image("2", "nested/a.jpg", DecisionSide::Right, &source),
        ];
        let old_access_time = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1);
        File::open(source.join("a.jpg"))
            .unwrap()
            .set_times(std::fs::FileTimes::new().set_accessed(old_access_time))
            .unwrap();
        assert!(
            !target.exists(),
            "staging must not create destination folders"
        );
        let plan = build_apply_plan(
            Some(source.clone()),
            Some(root_identity),
            Some(target.clone()),
            staged,
        )
        .await
        .unwrap();
        let outcome = run_apply_plan(plan, base.join("state/journals")).await;
        assert!(outcome.success, "{:?}", outcome.error);
        let moved_metadata = fs::metadata(target.join("left/liked/a.jpg")).unwrap();
        assert_eq!(moved_metadata.ino(), original_inode);
        assert_eq!(
            (moved_metadata.mtime(), moved_metadata.mtime_nsec()),
            original_mtime
        );
        assert_eq!(moved_metadata.atime(), 1);
        assert_eq!(moved_metadata.permissions().mode() & 0o7777, original_mode);
        assert_eq!(
            super::hash_reader(File::open(target.join("left/liked/a.jpg")).unwrap()).unwrap(),
            before_a
        );
        assert!(target.join("left/liked").is_dir());
        assert_eq!(
            super::hash_reader(File::open(target.join("right/nested/a.jpg")).unwrap()).unwrap(),
            before_b
        );
        assert!(!source.join("a.jpg").exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[tokio::test]
    async fn preflight_refuses_existing_target_and_never_merges() {
        let base = temp_dir("existing");
        let source = base.join("source");
        let target = base.join("target");
        fs::create_dir(&source).unwrap();
        fs::create_dir(&target).unwrap();
        fs::write(source.join("a.png"), b"synthetic png").unwrap();
        let staged = vec![image("1", "a.png", DecisionSide::Left, &source)];
        let result = build_apply_plan(
            Some(source.clone()),
            Some(super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )),
            Some(target.clone()),
            staged,
        )
        .await;
        assert!(result.is_err());
        assert!(target.is_dir());
        assert!(!target.join("left").exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[tokio::test]
    async fn preflight_rejects_a_source_changed_after_review() {
        let base = temp_dir("changed");
        let source = base.join("source");
        let target = base.join("target");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("a.jpg"), b"reviewed bytes").unwrap();
        let staged = vec![image("1", "a.jpg", DecisionSide::Left, &source)];
        fs::write(source.join("a.jpg"), b"replaced bytes").unwrap();
        let result = build_apply_plan(
            Some(source.clone()),
            Some(super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )),
            Some(target.clone()),
            staged,
        )
        .await;
        assert!(result.is_err());
        assert!(!target.exists());
        assert_eq!(fs::read(source.join("a.jpg")).unwrap(), b"replaced bytes");
        fs::remove_dir_all(base).unwrap();
    }

    #[tokio::test]
    async fn preflight_allows_a_new_target_inside_the_source() {
        let base = temp_dir("overlap");
        let source = base.join("source");
        let target = source.join("new-target");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("a.jpg"), b"synthetic image").unwrap();
        let result = build_apply_plan(
            Some(source.clone()),
            Some(super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )),
            Some(target.clone()),
            vec![image("1", "a.jpg", DecisionSide::Left, &source)],
        )
        .await;
        assert!(result.is_ok(), "{result:?}");
        assert!(!target.exists());
        assert_eq!(fs::read(source.join("a.jpg")).unwrap(), b"synthetic image");
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn nested_target_moves_files_and_is_excluded_from_later_source_scans() {
        let base = temp_dir("nested-target");
        let source = base.join("source");
        let target = source.join("Sorted");
        let journals = base.join("state/journals");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("move.jpg"), b"move this original").unwrap();
        fs::write(source.join("stay.jpg"), b"leave this original").unwrap();
        let (source, root_identity, _) =
            super::super::scan_images_with_journal_dir(&source, journals.clone())
                .await
                .unwrap();

        let plan = build_apply_plan(
            Some(source.clone()),
            Some(root_identity),
            Some(target.clone()),
            vec![image("move", "move.jpg", DecisionSide::Left, &source)],
        )
        .await
        .unwrap();
        let outcome = run_apply_plan(plan, journals.clone()).await;
        assert!(outcome.success, "{:?}", outcome.error);
        assert_eq!(
            fs::read(target.join("left/move.jpg")).unwrap(),
            b"move this original"
        );
        assert_eq!(
            fs::read(source.join("stay.jpg")).unwrap(),
            b"leave this original"
        );

        let (_, _, rescanned) = super::super::scan_images_with_journal_dir(&source, journals)
            .await
            .unwrap();
        assert_eq!(rescanned.len(), 1);
        assert_eq!(rescanned[0].relative_path, PathBuf::from("stay.jpg"));
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn later_batches_reuse_only_the_destination_created_by_this_session() {
        let base = temp_dir("partial-batches");
        let source = base.join("source");
        let target = source.join("Sorted");
        let journals = base.join("state/journals");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("one.jpg"), b"first original").unwrap();
        fs::write(source.join("two.jpg"), b"second original").unwrap();
        let root_identity = super::super::directory_identity(&fs::metadata(&source).unwrap());

        let first = build_apply_plan(
            Some(source.clone()),
            Some(root_identity.clone()),
            Some(target.clone()),
            vec![image("one", "one.jpg", DecisionSide::Left, &source)],
        )
        .await
        .unwrap();
        let first_outcome = run_apply_plan(first, journals.clone()).await;
        assert!(first_outcome.success, "{:?}", first_outcome.error);
        let destination_identity = first_outcome.destination_identity.unwrap();

        let second = build_apply_plan(
            Some(source.clone()),
            Some(root_identity.clone()),
            Some(target.clone()),
            vec![image("two", "two.jpg", DecisionSide::Right, &source)],
        )
        .await;
        assert!(
            second.is_err(),
            "a fresh plan must not adopt an existing target"
        );

        let second = build_apply_plan_with_destination(
            Some(source.clone()),
            Some(root_identity),
            Some(target.clone()),
            vec![image("two", "two.jpg", DecisionSide::Right, &source)],
            Some(destination_identity),
        )
        .await
        .unwrap();
        let second_outcome = run_apply_plan(second, journals).await;
        assert!(second_outcome.success, "{:?}", second_outcome.error);
        assert_eq!(
            fs::read(target.join("left/one.jpg")).unwrap(),
            b"first original"
        );
        assert_eq!(
            fs::read(target.join("right/two.jpg")).unwrap(),
            b"second original"
        );
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn directory_ancestry_check_detects_source_root_containment() {
        let base = temp_dir("ancestry");
        let source = base.join("source");
        fs::create_dir(&source).unwrap();
        fs::create_dir(source.join("nested")).unwrap();
        let identities = super::collect_source_directory_identities(
            &source,
            &super::super::directory_identity(&fs::metadata(&source).unwrap()),
        )
        .unwrap();
        let source_fd = open_directory(&source).unwrap();
        let nested_fd = open_directory(&source.join("nested")).unwrap();
        let sibling_parent_fd = open_directory(&base).unwrap();
        assert!(directory_is_at_or_beneath_any(&source_fd, &identities).unwrap());
        assert!(directory_is_at_or_beneath_any(&nested_fd, &identities).unwrap());
        assert!(!directory_is_at_or_beneath_any(&sibling_parent_fd, &identities).unwrap());
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn preflight_rejects_a_symlinked_target_parent() {
        use std::os::unix::fs::symlink;

        let base = temp_dir("target-symlink");
        let source = base.join("source");
        let outside = base.join("outside");
        let alias = base.join("alias");
        fs::create_dir(&source).unwrap();
        fs::create_dir(&outside).unwrap();
        fs::write(source.join("a.jpg"), b"synthetic image").unwrap();
        symlink(&outside, &alias).unwrap();
        let result = build_apply_plan(
            Some(source.clone()),
            Some(super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )),
            Some(alias.join("new-target")),
            vec![image("1", "a.jpg", DecisionSide::Left, &source)],
        )
        .await;
        assert!(result.is_err());
        assert_eq!(fs::read(source.join("a.jpg")).unwrap(), b"synthetic image");
        assert!(fs::read_dir(outside).unwrap().next().is_none());
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn concurrent_target_creation_is_refused_without_touching_either_side() {
        let base = temp_dir("concurrent-target");
        let source = base.join("source");
        let target = base.join("target");
        let journals = base.join("state/journals");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("a.jpg"), b"original").unwrap();
        let plan = build_apply_plan(
            Some(source.clone()),
            Some(super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )),
            Some(target.clone()),
            vec![image("1", "a.jpg", DecisionSide::Left, &source)],
        )
        .await
        .unwrap();
        fs::create_dir(&target).unwrap();
        fs::write(target.join("marker"), b"created by another process").unwrap();
        let outcome = run_apply_plan(plan, journals).await;
        assert!(!outcome.success);
        assert_eq!(fs::read(source.join("a.jpg")).unwrap(), b"original");
        assert_eq!(
            fs::read(target.join("marker")).unwrap(),
            b"created by another process"
        );
        assert!(!target.join("left").exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn failure_mid_batch_keeps_remaining_originals_and_reports_completed_moves() {
        let base = temp_dir("fault-injection");
        let source = base.join("source");
        let target = base.join("target");
        let journals = base.join("state/journals");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("a.jpg"), b"first original").unwrap();
        fs::write(source.join("b.jpg"), b"second original").unwrap();
        let plan = build_apply_plan(
            Some(source.clone()),
            Some(super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )),
            Some(target.clone()),
            vec![
                image("1", "a.jpg", DecisionSide::Left, &source),
                image("2", "b.jpg", DecisionSide::Right, &source),
            ],
        )
        .await
        .unwrap();
        let plan = run_apply_plan_blocking_with(plan, journals, |index| {
            if index == 1 {
                Err(io::Error::other("injected stop"))
            } else {
                Ok(())
            }
        });
        assert!(!plan.success);
        assert_eq!(plan.moved, 1);
        assert_eq!(
            fs::read(target.join("left/a.jpg")).unwrap(),
            b"first original"
        );
        assert_eq!(fs::read(source.join("b.jpg")).unwrap(), b"second original");
        assert!(!target.join("right/b.jpg").exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn non_utf8_filenames_are_journaled_and_moved_without_renaming() {
        use std::os::unix::ffi::OsStringExt;

        let base = temp_dir("non-utf8");
        let source = base.join("source");
        let target = base.join("target");
        let name = std::ffi::OsString::from_vec(b"camera-\xff image.jpg".to_vec());
        fs::create_dir(&source).unwrap();
        fs::write(source.join(&name), b"non utf8 original").unwrap();
        let (source, root_identity, mut images) = super::super::scan_images(&source).await.unwrap();
        images[0].decision = Some(DecisionSide::Left);
        images[0].content_sha256 =
            Some(super::hash_reader(File::open(source.join(&name)).unwrap()).unwrap());
        let relative = images[0].relative_path.clone();
        let plan = build_apply_plan(
            Some(source),
            Some(root_identity),
            Some(target.clone()),
            images,
        )
        .await
        .unwrap();
        let outcome = run_apply_plan(plan, base.join("state/journals")).await;
        assert!(outcome.success, "{:?}", outcome.error);
        assert_eq!(relative.file_name(), Some(name.as_os_str()));
        assert_eq!(
            fs::read(target.join("left").join(relative)).unwrap(),
            b"non utf8 original"
        );
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn hard_linked_images_keep_their_contents_and_inode_after_both_moves() {
        use std::os::unix::fs::MetadataExt;

        let base = temp_dir("hardlink");
        let source = base.join("source");
        let target = base.join("target");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("first.jpg"), b"shared inode bytes").unwrap();
        fs::hard_link(source.join("first.jpg"), source.join("second.jpg")).unwrap();
        let (source, root_identity, mut images) = super::super::scan_images(&source).await.unwrap();
        images[0].decision = Some(DecisionSide::Left);
        images[1].decision = Some(DecisionSide::Right);
        for entry in &mut images {
            entry.content_sha256 = Some(
                super::hash_reader(File::open(source.join(&entry.relative_path)).unwrap()).unwrap(),
            );
        }
        let plan = build_apply_plan(
            Some(source),
            Some(root_identity),
            Some(target.clone()),
            images,
        )
        .await
        .unwrap();
        let outcome = run_apply_plan(plan, base.join("state/journals")).await;
        assert!(outcome.success, "{:?}", outcome.error);
        let left = fs::metadata(target.join("left/first.jpg")).unwrap();
        let right = fs::metadata(target.join("right/second.jpg")).unwrap();
        assert_eq!(left.ino(), right.ino());
        assert_eq!(
            fs::read(target.join("left/first.jpg")).unwrap(),
            b"shared inode bytes"
        );
        assert_eq!(
            fs::read(target.join("right/second.jpg")).unwrap(),
            b"shared inode bytes"
        );
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn recovery_reconciles_a_move_completed_before_its_journal_update() {
        let base = temp_dir("recovery");
        let source = base.join("source");
        let target = base.join("target");
        let journals = base.join("state/journals");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("a.jpg"), b"first original").unwrap();
        fs::write(source.join("b.jpg"), b"second original").unwrap();
        fs::create_dir(&target).unwrap();
        fs::create_dir(target.join("left")).unwrap();
        fs::create_dir(target.join("right")).unwrap();
        fs::create_dir(target.join("left/liked")).unwrap();
        ensure_journal_dir(&journals).unwrap();

        let mut first = image("1", "a.jpg", DecisionSide::Left, &source);
        first.liked = true;
        let second = image("2", "b.jpg", DecisionSide::Right, &source);
        let target_identity = super::super::directory_identity(&fs::metadata(&target).unwrap());
        let journal = OperationJournal {
            version: JOURNAL_VERSION,
            id: "c".repeat(32),
            source_path: encode_path(&source),
            source_identity: super::super::directory_identity(&fs::metadata(&source).unwrap()),
            source_directories: vec![super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )],
            target_path: encode_path(&target),
            target_identity: Some(target_identity),
            status: "applying".into(),
            moves: [first, second]
                .into_iter()
                .map(|image| JournalMove {
                    image_id: image.id,
                    relative_components: encode_components(&image.relative_path),
                    side: image.decision.unwrap(),
                    liked: image.liked,
                    identity: image.identity,
                    sha256: image.content_sha256.unwrap(),
                    completed: false,
                })
                .collect(),
            directories: ["left", "right", "left/liked"]
                .into_iter()
                .map(|name| JournalDirectory {
                    components: encode_components(Path::new(name)),
                    identity: super::super::directory_identity(
                        &fs::metadata(target.join(name)).unwrap(),
                    ),
                })
                .collect(),
        };
        let journal_path = journals.join(format!("{}.json", journal.id));
        create_journal(&journal_path, &journal).unwrap();

        let source_fd = open_directory(&source).unwrap();
        let left_fd = open_directory(&target.join("left/liked")).unwrap();
        rename_no_replace(
            source_fd.as_raw_fd(),
            &c_string(OsStr::new("a.jpg")).unwrap(),
            left_fd.as_raw_fd(),
            &c_string(OsStr::new("a.jpg")).unwrap(),
        )
        .unwrap();

        let outcome = resume_operation_blocking(&journals, &journal.id);
        assert!(outcome.success, "{:?}", outcome.error);
        assert_eq!(outcome.moved, 2);
        assert_eq!(
            fs::read(target.join("left/liked/a.jpg")).unwrap(),
            b"first original"
        );
        assert_eq!(
            fs::read(target.join("right/b.jpg")).unwrap(),
            b"second original"
        );
        assert!(!source.join("a.jpg").exists());
        assert!(!source.join("b.jpg").exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn no_overwrite_race_is_rejected_by_exclusive_rename() {
        let base = temp_dir("collision");
        let source = base.join("source");
        let target = base.join("target");
        fs::create_dir(&source).unwrap();
        fs::create_dir(&target).unwrap();
        fs::write(source.join("source.jpg"), b"original").unwrap();
        fs::write(target.join("destination.jpg"), b"existing").unwrap();
        let source_fd = open_directory(&source).unwrap();
        let target_fd = open_directory(&target).unwrap();
        let source_name = c_string(OsStr::new("source.jpg")).unwrap();
        let destination_name = c_string(OsStr::new("destination.jpg")).unwrap();
        assert!(
            rename_no_replace(
                source_fd.as_raw_fd(),
                &source_name,
                target_fd.as_raw_fd(),
                &destination_name
            )
            .is_err()
        );
        assert_eq!(fs::read(source.join("source.jpg")).unwrap(), b"original");
        assert_eq!(
            fs::read(target.join("destination.jpg")).unwrap(),
            b"existing"
        );
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn destination_created_after_preflight_is_never_overwritten() {
        let base = temp_dir("apply-collision");
        let source = base.join("source");
        let target = base.join("target");
        let journals = base.join("state/journals");
        fs::create_dir(&source).unwrap();
        fs::write(source.join("a.jpg"), b"original source").unwrap();
        let plan = build_apply_plan(
            Some(source.clone()),
            Some(super::super::directory_identity(
                &fs::metadata(&source).unwrap(),
            )),
            Some(target.clone()),
            vec![image("1", "a.jpg", DecisionSide::Left, &source)],
        )
        .await
        .unwrap();
        let outcome = run_apply_plan_blocking_with(plan, journals, |_| {
            fs::write(target.join("left/a.jpg"), b"concurrent file")
        });
        assert!(!outcome.success);
        assert_eq!(outcome.moved, 0);
        assert_eq!(fs::read(source.join("a.jpg")).unwrap(), b"original source");
        assert_eq!(
            fs::read(target.join("left/a.jpg")).unwrap(),
            b"concurrent file"
        );
        fs::remove_dir_all(base).unwrap();
    }
}
