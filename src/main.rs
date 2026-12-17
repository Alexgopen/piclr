use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;

use piclr::app::AppContext;
use piclr::fs::scan_images;
use piclr::web::{ServerSession, router};

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    #[cfg(all(feature = "tauri", target_os = "linux"))]
    piclr::tauri_shell::bootstrap_desktop_integration();

    let source = std::env::args_os().nth(1).map(PathBuf::from);
    let ctx = AppContext::new();
    if let Some(path) = source {
        match scan_images(&path).await {
            Ok((root, source_identity, images)) => {
                let mut state = ctx.state.write().await;
                state.source = Some(root);
                state.source_identity = Some(source_identity);
                state.images = images;
                state.total_images = state.images.len();
                state.status = "Source loaded. Your choices stay staged until you save.".into();
            }
            Err(error) => {
                eprintln!("Could not open source directory: {error}");
            }
        }
    }

    let listener =
        tokio::net::TcpListener::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0)).await?;
    let address = listener.local_addr()?;
    let session = ServerSession::new(address)?;
    let app = router(ctx, session.clone());
    let url = session.bootstrap_url(address);

    #[cfg(feature = "tauri")]
    {
        let server = tokio::spawn(async move { axum::serve(listener, app).await });
        let result = piclr::tauri_shell::launch(url);
        server.abort();
        result?;
        return Ok(());
    }

    #[cfg(not(feature = "tauri"))]
    {
        println!("Open PICLR at {url}");
        axum::serve(listener, app)
            .with_graceful_shutdown(async {
                let _ = tokio::signal::ctrl_c().await;
            })
            .await?;
        Ok(())
    }
}
