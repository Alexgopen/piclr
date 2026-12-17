use std::collections::HashSet;
use std::path::PathBuf;

use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum DecisionSide {
    Left,
    Right,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
pub struct FileIdentity {
    pub device: u64,
    pub inode: u64,
    pub size: u64,
    pub modified_seconds: i64,
    pub modified_nanoseconds: i64,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq, Hash)]
pub struct DirectoryIdentity {
    pub device: u64,
    pub inode: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DestinationDirectoryIdentity {
    pub relative_path: PathBuf,
    pub identity: DirectoryIdentity,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DestinationIdentity {
    pub root: DirectoryIdentity,
    pub directories: Vec<DestinationDirectoryIdentity>,
}

#[derive(Clone, Debug)]
pub struct ImageEntry {
    pub id: String,
    pub relative_path: PathBuf,
    pub identity: FileIdentity,
    pub content_sha256: Option<String>,
    pub decision: Option<DecisionSide>,
    pub liked: bool,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct StagedValue {
    pub decision: Option<DecisionSide>,
    pub liked: bool,
}

#[derive(Clone, Debug)]
pub struct DecisionChange {
    pub image_id: String,
    pub previous: StagedValue,
    pub next: StagedValue,
    pub advance_after_redo: bool,
}

#[derive(Debug, Default)]
pub struct AppState {
    pub source: Option<PathBuf>,
    pub source_identity: Option<DirectoryIdentity>,
    pub target: Option<PathBuf>,
    pub images: Vec<ImageEntry>,
    pub cursor: usize,
    pub undo: Vec<DecisionChange>,
    pub redo: Vec<DecisionChange>,
    pub destination_identity: Option<DestinationIdentity>,
    pub in_flight: HashSet<String>,
    pub total_images: usize,
    pub applied_left: usize,
    pub applied_right: usize,
    pub status: String,
    pub applying: bool,
    pub apply_preparing: bool,
    pub apply_total: usize,
    pub finished: bool,
}

impl AppState {
    pub fn current(&self) -> Option<&ImageEntry> {
        let image = self.images.get(self.cursor)?;
        (!self.in_flight.contains(&image.id)).then_some(image)
    }

    pub fn counts(&self) -> (usize, usize, usize) {
        let mut left = self.applied_left;
        let mut right = self.applied_right;
        for image in &self.images {
            match image.decision {
                Some(DecisionSide::Left) => left += 1,
                Some(DecisionSide::Right) => right += 1,
                None => {}
            }
        }
        let unclassified = self
            .images
            .iter()
            .filter(|image| image.decision.is_none() && !self.in_flight.contains(&image.id))
            .count();
        (left, right, unclassified)
    }

    pub fn classify(&mut self, side: DecisionSide) -> bool {
        if self.apply_preparing || self.finished || self.current().is_none() {
            return false;
        }
        let next_index = self.next_reviewable_index(self.cursor.saturating_add(1));
        let advance_after_redo = next_index.is_some();
        let cursor_after = next_index.unwrap_or(self.cursor);
        let image = &mut self.images[self.cursor];
        let previous = StagedValue {
            decision: image.decision,
            liked: image.liked,
        };
        image.decision = Some(side);
        let next = StagedValue {
            decision: image.decision,
            liked: image.liked,
        };
        if previous != next {
            self.undo.push(DecisionChange {
                image_id: image.id.clone(),
                previous,
                next,
                advance_after_redo,
            });
            self.redo.clear();
        }
        self.cursor = cursor_after;
        true
    }

    pub fn set_liked(&mut self, liked: bool) -> bool {
        if self.apply_preparing || self.finished || self.current().is_none() {
            return false;
        }
        let image = &mut self.images[self.cursor];
        if image.liked == liked {
            return true;
        }
        let previous = StagedValue {
            decision: image.decision,
            liked: image.liked,
        };
        image.liked = liked;
        let next = StagedValue {
            decision: image.decision,
            liked: image.liked,
        };
        self.undo.push(DecisionChange {
            image_id: image.id.clone(),
            previous,
            next,
            advance_after_redo: false,
        });
        self.redo.clear();
        true
    }

    pub fn navigate(&mut self, direction: &str) -> bool {
        if self.apply_preparing || self.finished || self.current().is_none() {
            return false;
        }
        match direction {
            "previous" => {
                let Some(index) = self.previous_reviewable_index(self.cursor) else {
                    return false;
                };
                self.cursor = index;
            }
            "next" => {
                let Some(index) = self.next_reviewable_index(self.cursor.saturating_add(1)) else {
                    return false;
                };
                self.cursor = index;
            }
            _ => return false,
        }
        true
    }

    pub fn undo_last(&mut self) -> bool {
        if self.apply_preparing || self.finished {
            return false;
        }
        let change = loop {
            let Some(change) = self.undo.pop() else {
                return false;
            };
            if !self.in_flight.contains(&change.image_id) {
                break change;
            }
        };
        if let Some(index) = self
            .images
            .iter()
            .position(|image| image.id == change.image_id)
        {
            let image = &mut self.images[index];
            image.decision = change.previous.decision;
            image.liked = change.previous.liked;
            self.cursor = index;
        }
        self.redo.push(change);
        true
    }

    pub fn redo_last(&mut self) -> bool {
        if self.apply_preparing || self.finished {
            return false;
        }
        let change = loop {
            let Some(change) = self.redo.pop() else {
                return false;
            };
            if !self.in_flight.contains(&change.image_id) {
                break change;
            }
        };
        if let Some(index) = self
            .images
            .iter()
            .position(|image| image.id == change.image_id)
        {
            let image = &mut self.images[index];
            image.decision = change.next.decision;
            image.liked = change.next.liked;
            self.cursor = if change.advance_after_redo {
                self.next_reviewable_index(index.saturating_add(1))
                    .unwrap_or(index)
            } else {
                index
            };
        }
        self.undo.push(change);
        true
    }

    pub fn next_reviewable_index(&self, start: usize) -> Option<usize> {
        (start..self.images.len()).find(|index| !self.in_flight.contains(&self.images[*index].id))
    }

    pub fn previous_reviewable_index(&self, start: usize) -> Option<usize> {
        (0..start.min(self.images.len()))
            .rev()
            .find(|index| !self.in_flight.contains(&self.images[*index].id))
    }

    pub fn normalize_cursor(&mut self) {
        if let Some(index) = self.next_reviewable_index(self.cursor.min(self.images.len())) {
            self.cursor = index;
        } else if let Some(index) = self.previous_reviewable_index(self.images.len()) {
            self.cursor = index;
        } else {
            self.cursor = 0;
        }
    }
}
