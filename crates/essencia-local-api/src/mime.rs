//! Blob-hash validation and magic-byte MIME sniffing (ADR-0105).

use essencia_core::crypto::is_valid_blob_hash as core_valid_blob_hash;

/// True when `hash` is a canonical blob hash: exactly 64 lowercase
/// hex characters. Delegates to the core gate so the local API and
/// the sync/blob layers can never disagree on what is joinable onto
/// the blob directory (path separators, `..`, uppercase, and short
/// strings are all rejected).
pub fn is_valid_blob_hash(hash: &str) -> bool {
    core_valid_blob_hash(hash)
}

/// Magic-byte MIME sniff for the workspace blob formats: PNG, JPEG,
/// WebP (`RIFF....WEBP`), WAV (`RIFF....WAVE`), Ogg (`OggS`), and
/// MP4/M4A (`....ftyp`). Unknown content is `application/octet-stream`.
pub fn sniff_mime(bytes: &[u8]) -> &'static str {
    if bytes.starts_with(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]) {
        "image/png"
    } else if bytes.starts_with(&[0xFF, 0xD8, 0xFF]) {
        "image/jpeg"
    } else if bytes.len() >= 12 && bytes[..4] == *b"RIFF" && bytes[8..12] == *b"WEBP" {
        "image/webp"
    } else if bytes.len() >= 12 && bytes[..4] == *b"RIFF" && bytes[8..12] == *b"WAVE" {
        "audio/wav"
    } else if bytes.starts_with(b"OggS") {
        "audio/ogg"
    } else if bytes.len() >= 12 && bytes[4..8] == *b"ftyp" {
        "audio/mp4"
    } else {
        "application/octet-stream"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hash_gate_matches_the_core_rule() {
        assert!(is_valid_blob_hash(&"a".repeat(64)));
        assert!(is_valid_blob_hash(&"0123456789abcdef".repeat(4)));
        assert!(!is_valid_blob_hash(&"A".repeat(64)), "uppercase rejected");
        assert!(!is_valid_blob_hash(&"a".repeat(63)), "short rejected");
        assert!(!is_valid_blob_hash("../etc/passwd"), "traversal rejected");
        assert!(!is_valid_blob_hash(&"g".repeat(64)), "non-hex rejected");
    }

    #[test]
    fn sniff_covers_every_documented_format() {
        let mut png = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
        png.extend_from_slice(&[0u8; 16]);
        assert_eq!(sniff_mime(&png), "image/png");
        assert_eq!(sniff_mime(&[0xFF, 0xD8, 0xFF, 0xE0]), "image/jpeg");
        let mut webp = b"RIFF....WEBP".to_vec();
        webp.extend_from_slice(&[0u8; 8]);
        assert_eq!(sniff_mime(&webp), "image/webp");
        let mut wav = b"RIFF....WAVE".to_vec();
        wav.extend_from_slice(&[0u8; 8]);
        assert_eq!(sniff_mime(&wav), "audio/wav");
        assert_eq!(sniff_mime(b"OggS........"), "audio/ogg");
        let mut mp4 = b"....ftypisom".to_vec();
        mp4.extend_from_slice(&[0u8; 8]);
        assert_eq!(sniff_mime(&mp4), "audio/mp4");
        assert_eq!(sniff_mime(b""), "application/octet-stream");
        assert_eq!(sniff_mime(b"not a blob"), "application/octet-stream");
    }
}
