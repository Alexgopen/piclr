## Purpose
Define integrity, containment, and recovery guarantees for image relocation.

## Requirements

### Requirement: Indexed regular-file access
The system MUST index only supported raster image files beneath the chosen source directory. It MUST reject symlinks and non-regular entries and MUST serve images by opaque indexed identifier after revalidating source containment and file identity.

#### Scenario: Symlink in source tree
- **WHEN** a symlink is encountered during recursive discovery
- **THEN** scanning stops with an error and does not follow the link

### Requirement: No-overwrite same-filesystem moves
On Linux, Apply MUST use directory-relative operations, verify device/inode/size/mtime and reviewed content hash, and move each file atomically without replacing an existing destination. Cross-filesystem moves MUST be refused.

#### Scenario: Destination collision
- **WHEN** a destination appears after preflight
- **THEN** the atomic move fails and the source and existing destination remain available

### Requirement: Durable operation journal
Before filesystem mutation, the system MUST persist a journal identifying the source, new target, file identities, planned paths, and operation status. It MUST record progress durably and reconcile a move completed before its journal update when recovery is explicitly requested.

#### Scenario: Interrupted Apply
- **WHEN** a journal describes a partial operation
- **THEN** recovery revalidates source, target, destination directories, and file identities before resuming, and never performs automatic rollback

### Requirement: Neutral actions only
The system MUST provide no permanent-delete, trash, keep/reject, arbitrary rename, metadata-edit, merge, or post-Apply undo action.
