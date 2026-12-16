//! Version constants for Link to Nadi OS (`nadi-link`).

/// Package semver string.
pub const VERSION_NAME: &str = env!("CARGO_PKG_VERSION");

/// Display string shown in UI / diagnostics.
pub const VERSION_DISPLAY: &str = "2.0 Nadi";

/// Combined label.
pub const VERSION_FULL_LABEL: &str = concat!("2.0 Nadi (", env!("CARGO_PKG_VERSION"), ")");
