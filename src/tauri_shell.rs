use tauri::Manager;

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
            window.navigate(url.clone())?;
            window.set_focus()?;
            Ok(())
        })
        .run(tauri::generate_context!())
}
