## Purpose
Define PICLR's local-only runtime and loopback UI security boundary.

## Requirements

### Requirement: Bundled runtime assets
The build and runtime MUST NOT fetch application assets, fonts, scripts, styles, images, telemetry, updates, configuration, or APIs from the internet.

#### Scenario: Offline startup
- **WHEN** PICLR starts with no internet connection
- **THEN** its bundled interface and local image workflow remain available

### Requirement: Constrained loopback server
The optional web transport MUST bind only to IPv4 loopback on an ephemeral port, authorize the launch session, validate Host and mutating-request Origin, and stop with the application. It MUST NOT expose permissive CORS or arbitrary filesystem-path image serving.

#### Scenario: Unauthorized request
- **WHEN** a request lacks the session cookie or has an invalid Host or Origin
- **THEN** the server rejects it before dispatching an application action

### Requirement: Restrictive webview policy
The Tauri shell MUST use a restrictive content security policy and expose only the directory-picker IPC command required by the interface. Remote navigation and shell execution MUST remain unavailable.
