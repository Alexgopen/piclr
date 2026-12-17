use std::path::PathBuf;
use std::sync::Arc;

use tokio::sync::{Mutex, RwLock};

use crate::domain::AppState;

#[derive(Clone)]
pub struct AppContext {
    pub state: Arc<RwLock<AppState>>,
    pub journal_dir: PathBuf,
    pub apply_lock: Arc<Mutex<()>>,
}

impl AppContext {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(AppState::default())),
            journal_dir: crate::fs::journal_directory(),
            apply_lock: Arc::new(Mutex::new(())),
        }
    }
}

impl Default for AppContext {
    fn default() -> Self {
        Self::new()
    }
}
