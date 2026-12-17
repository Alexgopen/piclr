## Purpose
Define PICLR's staged left/right image classification workflow.

## Requirements

### Requirement: Non-destructive staged classification
The system MUST keep each indexed image unclassified, Left, or Right in application state until the user explicitly applies a validated plan. Changing a decision MUST replace the prior value. Undo and redo MUST affect staged decisions only.

#### Scenario: Classify and advance
- **WHEN** the user chooses Left or Right for the current image
- **THEN** PICLR stages exactly one decision and advances without changing the filesystem

#### Scenario: Review and revise
- **WHEN** the user revisits an image and chooses the other side
- **THEN** the staged value is replaced and undo can restore the previous value

### Requirement: New isolated destination
For the first batch, Apply MUST require a target path that does not exist. It MAY be inside the source tree, but MUST NOT equal the source or contain it. PICLR MUST create the target and new `left/` and `right/` directories. Later batches in the same session may use only the directory identities recorded when PICLR created that target. Recursive source scans MUST exclude that verified managed target. PICLR MUST preserve relative paths, refuse collisions and cross-filesystem moves, and leave unclassified images at their source locations.

#### Scenario: Apply staged decisions
- **WHEN** preflight succeeds and the user explicitly confirms Apply
- **THEN** classified images move into the matching new bucket while unclassified images remain in place

#### Scenario: Existing target is refused
- **WHEN** the target exists or another process creates it before execution
- **THEN** PICLR refuses to reuse it and leaves source files unchanged

#### Scenario: Target is inside the source tree
- **WHEN** the user chooses a new target directory beneath the source
- **THEN** PICLR creates it during Apply and excludes that verified directory from future scans in the same sorting session

#### Scenario: Apply a partial batch
- **WHEN** the user applies some staged images while other images remain to review
- **THEN** the applied files move in the background and the user can continue reviewing the remaining images

### Requirement: Intentional review before Apply
The interface MUST show source, target, Left/Right/unclassified counts, and bytes before the user confirms Apply. Apply MUST NOT be triggered by ordinary navigation or classification shortcuts.

#### Scenario: Invalid plan
- **WHEN** any preflight check fails
- **THEN** Apply is disabled and validation errors are shown
