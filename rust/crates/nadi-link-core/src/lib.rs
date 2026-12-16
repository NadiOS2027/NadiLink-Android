// SPDX-License-Identifier: MIT
//! Core protocol, cryptography, discovery, persistence, clipboard codec, QR pairing,
//! and streaming mTLS shared across Nadi OS (`nadi-link`), Linux, and Android.

pub mod checksum;
pub mod clipboard_model;
pub mod crypto;
pub mod discovery;
pub mod error;
pub mod limits;
pub mod mtls_http;
pub mod protocol;
pub mod qr;
pub mod store;
pub mod transfer;
pub mod version;
