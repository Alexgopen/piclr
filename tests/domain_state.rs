use std::path::PathBuf;

use piclr::domain::{AppState, DecisionSide, FileIdentity, ImageEntry};

fn image(id: &str) -> ImageEntry {
    ImageEntry {
        id: id.into(),
        relative_path: PathBuf::from(format!("{id}.jpg")),
        identity: FileIdentity {
            device: 1,
            inode: id.parse().unwrap_or(1),
            size: 5,
            modified_seconds: 1,
            modified_nanoseconds: 0,
        },
        content_sha256: None,
        decision: None,
        liked: false,
    }
}

#[test]
fn left_right_stage_and_advance_without_filesystem_state() {
    let mut state = AppState {
        images: vec![image("1"), image("2"), image("3")],
        ..AppState::default()
    };

    assert!(state.classify(DecisionSide::Left));
    assert!(state.classify(DecisionSide::Right));

    assert_eq!(state.images[0].decision, Some(DecisionSide::Left));
    assert_eq!(state.images[1].decision, Some(DecisionSide::Right));
    assert_eq!(state.images[2].decision, None);
    assert_eq!(state.counts(), (1, 1, 1));
    assert_eq!(state.cursor, 2);
    assert_eq!(state.target, None);
}

#[test]
fn changing_a_classification_replaces_it_and_undo_redo_restore_staged_state() {
    let mut state = AppState {
        images: vec![image("1"), image("2")],
        ..AppState::default()
    };
    state.classify(DecisionSide::Left);
    state.navigate("previous");
    state.classify(DecisionSide::Right);
    assert_eq!(state.images[0].decision, Some(DecisionSide::Right));

    assert!(state.undo_last());
    assert_eq!(state.images[0].decision, Some(DecisionSide::Left));
    assert!(state.redo_last());
    assert_eq!(state.images[0].decision, Some(DecisionSide::Right));
    assert_eq!(state.counts(), (0, 1, 1));
}

#[test]
fn new_decision_discards_redo_history() {
    let mut state = AppState {
        images: vec![image("1"), image("2")],
        ..AppState::default()
    };
    state.classify(DecisionSide::Left);
    state.undo_last();
    assert!(state.redo_last());
    state.undo_last();
    state.classify(DecisionSide::Right);
    assert!(!state.redo_last());
    assert_eq!(state.images[0].decision, Some(DecisionSide::Right));
}

#[test]
fn redo_advances_from_the_current_position_after_a_background_save_removes_earlier_images() {
    let mut state = AppState {
        images: vec![image("1"), image("2"), image("3"), image("4")],
        ..AppState::default()
    };
    state.classify(DecisionSide::Left);
    state.classify(DecisionSide::Right);
    assert!(state.undo_last());

    // The first image completed in the background and disappeared from the queue.
    state.images.retain(|entry| entry.id != "1");
    state.undo.retain(|change| change.image_id != "1");
    state.normalize_cursor();

    assert!(state.redo_last());
    assert_eq!(state.images[0].decision, Some(DecisionSide::Right));
    assert_eq!(state.current().map(|entry| entry.id.as_str()), Some("3"));
}

#[test]
fn liked_marker_is_staged_with_undo_redo_and_does_not_classify_by_itself() {
    let mut state = AppState {
        images: vec![image("1"), image("2")],
        ..AppState::default()
    };

    assert!(state.set_liked(true));
    assert!(state.images[0].liked);
    assert_eq!(state.images[0].decision, None);
    assert_eq!(state.cursor, 0);

    assert!(state.classify(DecisionSide::Right));
    assert_eq!(state.images[0].decision, Some(DecisionSide::Right));
    assert!(state.images[0].liked);
    assert_eq!(state.cursor, 1);

    assert!(state.undo_last());
    assert_eq!(state.images[0].decision, None);
    assert!(state.images[0].liked);
    assert_eq!(state.cursor, 0);

    assert!(state.undo_last());
    assert!(!state.images[0].liked);
    assert_eq!(state.cursor, 0);

    assert!(state.redo_last());
    assert!(state.images[0].liked);
    assert_eq!(state.cursor, 0);
    assert!(state.redo_last());
    assert_eq!(state.images[0].decision, Some(DecisionSide::Right));
    assert!(state.images[0].liked);
    assert_eq!(state.cursor, 1);
}

#[test]
fn staging_leaves_source_bytes_and_destination_unchanged() {
    let base = std::env::temp_dir().join(format!("piclr-staging-{}", uuid::Uuid::new_v4()));
    let source = base.join("source");
    let target = base.join("new-target");
    std::fs::create_dir_all(&source).unwrap();
    let original = b"synthetic original image bytes";
    std::fs::write(source.join("sample image.jpg"), original).unwrap();

    let mut state = AppState::default();
    let mut entry = image("1");
    entry.relative_path = PathBuf::from("sample image.jpg");
    entry.content_sha256 = Some("preloaded".into());
    state.images.push(entry);
    assert!(state.classify(DecisionSide::Left));
    assert_eq!(state.images[0].decision, Some(DecisionSide::Left));
    assert_eq!(
        std::fs::read(source.join("sample image.jpg")).unwrap(),
        original
    );
    assert!(!target.exists());

    state.undo_last();
    assert_eq!(
        std::fs::read(source.join("sample image.jpg")).unwrap(),
        original
    );
    assert!(!target.exists());
    std::fs::remove_dir_all(base).unwrap();
}

#[test]
fn background_apply_skips_moving_images_and_allows_review_to_continue() {
    let mut state = AppState {
        images: vec![image("1"), image("2"), image("3")],
        ..AppState::default()
    };
    state.images[0].decision = Some(DecisionSide::Left);
    state.in_flight.insert("1".into());
    state.applying = true;
    state.normalize_cursor();

    assert_eq!(state.current().map(|image| image.id.as_str()), Some("2"));
    assert!(state.classify(DecisionSide::Right));
    assert_eq!(state.images[1].decision, Some(DecisionSide::Right));
    assert_eq!(state.counts(), (1, 1, 1));
    assert!(state.undo_last());
    assert_eq!(state.images[1].decision, None);
    assert_eq!(state.current().map(|image| image.id.as_str()), Some("2"));
}
