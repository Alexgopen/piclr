#[cfg(target_os = "linux")]
use std::{
    error::Error,
    fs,
    os::unix::fs as unix_fs,
    path::{Path, PathBuf},
    process::Command,
};

use tauri::Manager;

#[cfg(target_os = "linux")]
pub fn bootstrap_desktop_integration() {
    if let Err(error) = install_desktop_integration() {
        eprintln!("PICLR desktop icon setup failed: {error}");
    }
}

#[cfg(target_os = "linux")]
fn install_desktop_integration() -> Result<(), Box<dyn Error>> {
    let data_home = std::env::var_os("XDG_DATA_HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
        .or_else(|| {
            std::env::var_os("HOME")
                .map(PathBuf::from)
                .map(|home| home.join(".local/share"))
        })
        .ok_or("cannot resolve the user data directory")?;

    let executable = std::env::current_exe()?;
    let project_root = executable
        .parent()
        .and_then(Path::parent)
        .and_then(Path::parent)
        .ok_or("cannot resolve the project directory from the executable")?;
    let project_desktop = project_root.join("PICLR.desktop").canonicalize()?;

    let icon_theme = data_home.join("icons/hicolor");
    let icon_dir = icon_theme.join("512x512/apps");
    fs::create_dir_all(&icon_dir)?;
    let icon_path = icon_dir.join("piclr.png");
    let icon_bytes = include_bytes!("../icons/icon.png");
    let icon_changed = fs::read(&icon_path).ok().as_deref() != Some(icon_bytes.as_slice());
    if icon_changed {
        fs::write(&icon_path, icon_bytes)?;
    }

    let mut theme_changed = icon_changed;
    let index_theme = icon_theme.join("index.theme");
    if !index_theme.exists() {
        fs::copy("/usr/share/icons/hicolor/index.theme", &index_theme)?;
        theme_changed = true;
    }
    if theme_changed {
        match Command::new("gtk-update-icon-cache")
            .arg("--force")
            .arg(&icon_theme)
            .status()
        {
            Ok(status) if status.success() => {}
            Ok(status) => eprintln!("PICLR icon cache refresh returned {status}"),
            Err(error) => eprintln!("PICLR could not refresh the icon cache: {error}"),
        }
    }

    let applications = data_home.join("applications");
    fs::create_dir_all(&applications)?;
    let entry = applications.join("com.piclr.desktop");
    if fs::read_link(&entry).ok().as_ref() != Some(&project_desktop) {
        let temporary_entry =
            applications.join(format!(".com.piclr.{}.desktop", std::process::id()));
        let _ = fs::remove_file(&temporary_entry);
        unix_fs::symlink(&project_desktop, &temporary_entry)?;
        fs::rename(temporary_entry, entry)?;
    }
    Ok(())
}

#[tauri::command]
fn pick_directory() -> Option<String> {
    rfd::FileDialog::new()
        .set_title("Choose the folder with your photos")
        .pick_folder()
        .map(|path| path.to_string_lossy().into_owned())
}

#[tauri::command]
fn pick_target() -> Option<String> {
    rfd::FileDialog::new()
        .set_title("Choose where to create the new folder")
        .set_file_name("Sorted")
        .save_file()
        .map(|path| path.to_string_lossy().into_owned())
}

pub fn launch(url: String) -> Result<(), tauri::Error> {
    let url = tauri::Url::parse(&url).map_err(|error| {
        std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("invalid local application URL: {error}"),
        )
    })?;
    if url.scheme() != "http"
        || url.host_str() != Some("127.0.0.1")
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "desktop UI must use the local IPv4 loopback server",
        )
        .into());
    }
    let port = url.port().ok_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::InvalidInput, "loopback URL has no port")
    })?;
    let navigation_policy = tauri::plugin::Builder::<tauri::Wry, ()>::new("piclr-local-navigation")
        .on_navigation(move |_, candidate| {
            let local_origin = candidate.username().is_empty()
                && candidate.password().is_none()
                && candidate.port().is_none();
            let bundled_app = local_origin
                && ((candidate.scheme() == "tauri" && candidate.host_str() == Some("localhost"))
                    || (candidate.scheme() == "http"
                        && candidate.host_str() == Some("tauri.localhost")));
            let launch_server = candidate.scheme() == "http"
                && candidate.host_str() == Some("127.0.0.1")
                && candidate.port() == Some(port);
            bundled_app || launch_server
        })
        .build();

    tauri::Builder::default()
        .plugin(navigation_policy)
        .invoke_handler(tauri::generate_handler![pick_directory, pick_target])
        .setup(move |app| {
            let window = app.get_webview_window("main").ok_or_else(|| {
                std::io::Error::new(std::io::ErrorKind::NotFound, "missing main window")
            })?;
            let icon = tauri::image::Image::new(include_bytes!("../icons/icon-64.rgba"), 64, 64);
            window.set_icon(icon)?;
            window.navigate(url.clone())?;
            window.set_focus()?;
            Ok(())
        })
        .run(tauri::generate_context!())
}
