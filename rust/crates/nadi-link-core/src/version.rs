//! Version constants for Link to Nadi OS (`nadi-link`).

/// Unified Nadi OS / Veyra component version string (falls back to crate SemVer).
pub const VERSION_NAME: &str = match option_env!("NADI_UNIFIED_VERSION") {
    Some(v) => v,
    None => env!("CARGO_PKG_VERSION"),
};

/// Display string shown in UI / diagnostics.
pub const VERSION_DISPLAY: &str = match option_env!("NADI_UNIFIED_VERSION") {
    Some(v) => v,
    None => env!("CARGO_PKG_VERSION"),
};

/// Combined label.
pub const VERSION_FULL_LABEL: &str = VERSION_NAME;
