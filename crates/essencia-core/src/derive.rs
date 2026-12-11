//! Deterministic shared derivations (ADR-0008 Phase A3, handoff D2).
//!
//! The auto-related capture ranker and the smart-collection rule interpreter
//! move here from the desktop app layer so desktop and mobile share one
//! source of truth. The functions operate on small borrowed view structs
//! ([`RelatedCandidate`], [`SmartRuleSubject`]) with zero allocation beyond
//! the returned `Vec`, so neither platform's capture type needs to leak into
//! the other's layer graph. Convenience wrappers over
//! [`crate::domain::Capture`] serve mobile directly.
//!
//! Semantics are frozen to the desktop behaviour they were extracted from:
//!
//! * `tag:<name>` / `#<name>` rules match captures carrying that tag label,
//!   case-insensitively (both the tag and the trimmed rule name are
//!   lowercased before comparison).
//! * `voice` / `audio` rules match voice captures plus any capture with a
//!   recorded audio path or a synced audio asset.
//! * `image` rules match captures embedding an image asset.
//! * `web` rules match web captures plus captures whose related ids resolve
//!   to a web capture (desktop only; the mobile domain record carries no
//!   related ids, so its subject reports none).
//! * Auto-related ranking: shared-tag count descending, capture id ascending
//!   as tie-break, capped at [`MAX_AUTO_RELATED_CAPTURES`].

use crate::domain::{Capture, CaptureKind};
use crate::ids::EntityId;

/// Upper bound on auto-linked related captures per AI pass.
pub const MAX_AUTO_RELATED_CAPTURES: usize = 3;

/// Borrowed view of one candidate capture for [`auto_related_captures`].
#[derive(Debug)]
pub struct RelatedCandidate<'a> {
    /// Capture id.
    pub id: &'a str,
    /// Normalized tags of the candidate.
    pub tags: &'a [String],
}

/// Deterministic auto-link ranking: candidates other than `self_id` that
/// share at least one tag with `tags`, sorted by shared-tag count descending
/// and tie-broken by ascending capture id, capped at
/// [`MAX_AUTO_RELATED_CAPTURES`].
pub fn auto_related_captures(
    self_id: &str,
    tags: &[String],
    candidates: &[RelatedCandidate<'_>],
) -> Vec<String> {
    if tags.is_empty() {
        return Vec::new();
    }
    let mut scored: Vec<(usize, &str)> = candidates
        .iter()
        .filter(|c| c.id != self_id)
        .map(|c| {
            let shared = tags
                .iter()
                .filter(|tag| c.tags.iter().any(|other| other == *tag))
                .count();
            (shared, c.id)
        })
        .filter(|(shared, _)| *shared > 0)
        .collect();
    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(b.1)));
    scored
        .into_iter()
        .take(MAX_AUTO_RELATED_CAPTURES)
        .map(|(_, id)| id.to_owned())
        .collect()
}

/// Same ranking over [`crate::domain::Capture`] records (mobile path).
pub fn auto_related_captures_for(
    self_id: &EntityId,
    tags: &[String],
    captures: &[Capture],
) -> Vec<String> {
    let candidates: Vec<RelatedCandidate<'_>> = captures
        .iter()
        .map(|c| RelatedCandidate {
            id: c.id.as_str(),
            tags: &c.tags,
        })
        .collect();
    auto_related_captures(self_id.as_str(), tags, &candidates)
}

/// Borrowed view of one capture for [`smart_rule_matches`]. Flags let each
/// platform map its own capture type without exporting a shared kind enum
/// into the caller's layer.
#[derive(Debug)]
pub struct SmartRuleSubject<'a> {
    /// Normalized tags (lowercase upstream).
    pub tags: &'a [String],
    /// `true` for voice-kind captures.
    pub is_voice: bool,
    /// `true` when recorded audio exists (path or synced asset).
    pub has_audio: bool,
    /// `true` when an image asset is embedded.
    pub has_image: bool,
    /// `true` for web-kind captures.
    pub is_web: bool,
    /// Related capture ids (desktop only; empty on mobile).
    pub related_ids: &'a [String],
}

/// Build a subject from a [`crate::domain::Capture`]. The mobile domain
/// record carries no related ids, so `related_ids` stays empty and the
/// related-web clause never fires there.
pub fn smart_rule_subject(capture: &Capture) -> SmartRuleSubject<'_> {
    SmartRuleSubject {
        tags: &capture.tags,
        is_voice: capture.kind == CaptureKind::Voice,
        has_audio: capture.audio_path.is_some() || capture.audio_asset.is_some(),
        has_image: capture.image_asset.is_some(),
        is_web: capture.kind == CaptureKind::Web,
        related_ids: &[],
    }
}

/// Deterministic interpreter for the smart-collection rules:
/// * a `tag:<name>` or `#<name>` rule matches captures carrying that tag
///   label (case-insensitive),
/// * a `voice` / `audio` rule matches voice captures plus any capture with
///   recorded audio (path or synced asset),
/// * an `image` rule matches captures embedding a sample image asset,
/// * a `web` rule matches web captures plus curated captures related to one,
///   where `web_ids` lists the ids of every web capture in the workspace.
pub fn smart_rule_matches(rule: &str, subject: &SmartRuleSubject<'_>, web_ids: &[&str]) -> bool {
    let rule = rule.trim();
    let tag_name = rule
        .strip_prefix("tag:")
        .or_else(|| rule.strip_prefix('#'))
        .map(str::trim);
    if let Some(name) = tag_name {
        let name = name.to_lowercase();
        return subject.tags.iter().any(|tag| tag.to_lowercase() == name);
    }
    if rule.contains("voice") || rule.contains("audio") {
        return subject.is_voice || subject.has_audio;
    }
    if rule.contains("image") {
        return subject.has_image;
    }
    if rule.contains("web") {
        if subject.is_web {
            return true;
        }
        return subject
            .related_ids
            .iter()
            .any(|rid| web_ids.contains(&rid.as_str()));
    }
    false
}

/// Same interpreter over [`crate::domain::Capture`] records (mobile path);
/// `all` provides the web-kind ids for the related-web clause.
pub fn smart_rule_matches_capture(rule: &str, capture: &Capture, all: &[Capture]) -> bool {
    let web_ids: Vec<&str> = all
        .iter()
        .filter(|c| c.kind == CaptureKind::Web)
        .map(|c| c.id.as_str())
        .collect();
    smart_rule_matches(rule, &smart_rule_subject(capture), &web_ids)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::{Capture, CaptureKind, SyncStamp};
    use crate::ids::EntityId;

    fn tags(raw: &[&str]) -> Vec<String> {
        raw.iter().map(|s| s.to_string()).collect()
    }

    fn domain_capture(kind: CaptureKind, id: &str) -> Capture {
        let mut capture = Capture::note("t", "b", SyncStamp::legacy());
        capture.id = EntityId::parse(id).unwrap();
        capture.kind = kind;
        capture
    }

    #[test]
    fn empty_tags_yield_no_related() {
        let other = tags(&["x"]);
        let candidates = [RelatedCandidate {
            id: "a",
            tags: &other,
        }];
        assert_eq!(
            auto_related_captures("me", &[], &candidates),
            Vec::<String>::new()
        );
    }

    #[test]
    fn self_and_zero_share_are_excluded() {
        let mine = tags(&["coffee"]);
        let other = tags(&["other"]);
        let candidates = [
            RelatedCandidate {
                id: "self",
                tags: &mine,
            },
            RelatedCandidate {
                id: "b",
                tags: &other,
            },
        ];
        assert_eq!(
            auto_related_captures("self", &mine, &candidates),
            Vec::<String>::new()
        );
    }

    #[test]
    fn ranks_by_shared_count_desc_then_id_asc_and_caps_at_three() {
        let mine = tags(&["a", "b", "c"]);
        let three = tags(&["a", "b", "c"]);
        let two_hi = tags(&["a", "b"]);
        let two_lo = tags(&["b", "c"]);
        let one = tags(&["c"]);
        let candidates = [
            RelatedCandidate {
                id: "zebra",
                tags: &two_hi,
            },
            RelatedCandidate {
                id: "alpha",
                tags: &two_lo,
            },
            RelatedCandidate {
                id: "mid",
                tags: &three,
            },
            RelatedCandidate {
                id: "solo",
                tags: &one,
            },
        ];
        assert_eq!(
            auto_related_captures("me", &mine, &candidates),
            vec!["mid".to_owned(), "alpha".to_owned(), "zebra".to_owned()],
            "shared-desc, id-asc tie-break, cap 3 drops 'solo'"
        );
    }

    #[test]
    fn domain_wrapper_matches_borrowed_ranking() {
        let mine = tags(&["a", "b"]);
        let mut shared = Capture::note("s", "s", SyncStamp::legacy());
        shared.id = EntityId::parse("00000000-0000-7000-8000-000000000002").unwrap();
        shared.tags = tags(&["a", "b"]);
        let mut me = Capture::note("m", "m", SyncStamp::legacy());
        me.id = EntityId::parse("00000000-0000-7000-8000-000000000001").unwrap();
        me.tags = mine.clone();
        assert_eq!(
            auto_related_captures_for(&me.id, &mine, &[me.clone(), shared.clone()]),
            vec![shared.id.as_str().to_owned()]
        );
    }

    #[test]
    fn tag_rules_match_case_insensitive_with_prefixes() {
        let mine = tags(&["coffee", "desk"]);
        let subject = SmartRuleSubject {
            tags: &mine,
            is_voice: false,
            has_audio: false,
            has_image: false,
            is_web: false,
            related_ids: &[],
        };
        assert!(smart_rule_matches("tag:COFFEE", &subject, &[]));
        assert!(smart_rule_matches("#coffee", &subject, &[]));
        assert!(smart_rule_matches("tag: coffee ", &subject, &[]));
        assert!(!smart_rule_matches("tag:tea", &subject, &[]));
    }

    #[test]
    fn voice_audio_image_web_rules() {
        let no_tags: Vec<String> = Vec::new();
        let plain = SmartRuleSubject {
            tags: &no_tags,
            is_voice: false,
            has_audio: false,
            has_image: false,
            is_web: false,
            related_ids: &[],
        };
        let voice = SmartRuleSubject {
            is_voice: true,
            ..plain
        };
        let audio_only = SmartRuleSubject {
            has_audio: true,
            ..plain
        };
        let image = SmartRuleSubject {
            has_image: true,
            ..plain
        };
        let web = SmartRuleSubject {
            is_web: true,
            ..plain
        };
        assert!(smart_rule_matches("voice", &voice, &[]));
        assert!(smart_rule_matches("audio", &audio_only, &[]));
        assert!(smart_rule_matches("voice", &audio_only, &[]));
        assert!(!smart_rule_matches("voice", &image, &[]));
        assert!(smart_rule_matches("image", &image, &[]));
        assert!(!smart_rule_matches("image", &voice, &[]));
        assert!(smart_rule_matches("web", &web, &[]));
        assert!(!smart_rule_matches("web", &voice, &[]));
        assert!(!smart_rule_matches("nonsense", &web, &[]));
    }

    #[test]
    fn web_rule_matches_captures_related_to_a_web_capture() {
        let no_tags: Vec<String> = Vec::new();
        let related = tags(&["rel-1"]);
        let subject = SmartRuleSubject {
            tags: &no_tags,
            is_voice: false,
            has_audio: false,
            has_image: false,
            is_web: false,
            related_ids: &related,
        };
        assert!(smart_rule_matches("web", &subject, &["rel-1"]));
        assert!(!smart_rule_matches("web", &subject, &["other"]));
    }

    #[test]
    fn domain_subject_flags_including_synced_audio_asset() {
        let voice = domain_capture(CaptureKind::Voice, "00000000-0000-7000-8000-00000000000a");
        assert!(smart_rule_matches_capture("voice", &voice, &[]));

        let mut note = Capture::note("n", "n", SyncStamp::legacy());
        note.audio_asset = Some("sha3:abc".to_owned());
        assert!(smart_rule_matches_capture("audio", &note, &[]));

        let mut shot = domain_capture(
            CaptureKind::Screenshot,
            "00000000-0000-7000-8000-00000000000b",
        );
        shot.image_asset = Some("blob".to_owned());
        assert!(smart_rule_matches_capture("image", &shot, &[]));

        let web = domain_capture(CaptureKind::Web, "00000000-0000-7000-8000-00000000000c");
        assert!(smart_rule_matches_capture(
            "web",
            &web,
            std::slice::from_ref(&web)
        ));
        assert!(!smart_rule_matches_capture("web", &note, &[web]));
    }
}
