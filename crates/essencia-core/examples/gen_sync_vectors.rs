//! Regenerates `tests/fixtures/sync-vectors-v1.json` (golden vectors shared
//! with the desktop repo's sibling-gated parity test).
//!
//! Run: `cargo run -p essencia-core --example gen_sync_vectors`
//! All keys/ids/nonces are fixed test constants — never use them anywhere
//! else. The fixture has no live secrets.

use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use essencia_core::crypto::{DeviceIdentity, SealedEnvelope, VaultKey, content_hash, event_aad};
use essencia_core::diarization::{
    AttributedSegment, EMBEDDING_DIM, encode_embedding, l2_normalize,
};
use essencia_core::domain::{
    AiStamp, Capture, CaptureLink, Collection, CollectionKind, SpaceEvent, SyncStamp,
    SyncedSpeakerProfile, Task, TaskStatus,
};
use essencia_core::engine::SyncEngine;
use essencia_core::hlc::Hlc;
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::pairing::PairingPayload;
use essencia_core::store::Database;
use essencia_core::sync::{EntityKind, Op, SyncEvent, incoming_wins_self_slot};
use serde_json::{Value, json};

fn phone() -> DeviceId {
    DeviceId::parse("1111111111111111").unwrap()
}
fn desktop() -> DeviceId {
    DeviceId::parse("2222222222222222").unwrap()
}
fn vault() -> VaultKey {
    VaultKey::from_bytes([7u8; 32])
}
fn wrong_vault() -> VaultKey {
    VaultKey::from_bytes([9u8; 32])
}
fn stamp(wall_ms: u64, counter: u32, device: DeviceId) -> SyncStamp {
    SyncStamp {
        hlc: Hlc::new(wall_ms, counter),
        device,
        deleted: false,
    }
}
fn ai_stamp(wall_ms: u64, counter: u32, device: DeviceId) -> AiStamp {
    AiStamp {
        hlc: Hlc::new(wall_ms, counter),
        device,
    }
}

fn encrypt_with(vault: &VaultKey, aad: &[u8], nonce_byte: u8, plaintext: &[u8]) -> SealedEnvelope {
    let nonce = [nonce_byte; 12];
    let cipher = ChaCha20Poly1305::new_from_slice(vault.as_bytes()).unwrap();
    let ciphertext = cipher
        .encrypt(
            &Nonce::from(nonce),
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .unwrap();
    SealedEnvelope {
        v: 1,
        nonce,
        ciphertext,
    }
}

// Generator-only helper; the long parameter list is the fixture shape.
#[allow(clippy::too_many_arguments)]
fn sealed_event(
    vault: &VaultKey,
    device: DeviceId,
    event_id: &str,
    kind: EntityKind,
    entity_id: String,
    hlc: Hlc,
    ai: Option<(Hlc, DeviceId)>,
    plaintext_record: &Value,
    nonce_byte: u8,
    aad_device: &DeviceId,
) -> Value {
    let event_id = EntityId::parse(event_id).unwrap();
    let aad = event_aad(aad_device, &event_id);
    let plaintext = serde_json::to_vec(plaintext_record).unwrap();
    let envelope = encrypt_with(vault, &aad, nonce_byte, &plaintext);
    let (ai_hlc, ai_device) = match ai {
        Some((h, d)) => (Some(h), Some(d)),
        None => (None, None),
    };
    let event = SyncEvent {
        event_id,
        entity_kind: kind,
        entity_id,
        op: Op::Upsert,
        hlc,
        ai_hlc,
        ai_device,
        device_id: device,
        payload: envelope,
        created_at: None,
    };
    serde_json::to_value(&event).unwrap()
}

fn base_capture(id: &str) -> Capture {
    let mut capture = Capture::note("Golden", "body", SyncStamp::legacy());
    capture.id = EntityId::parse(id).unwrap();
    capture
}

fn matrix_case(
    name: &str,
    vault: &VaultKey,
    local: Capture,
    incoming: Capture,
    incoming_ai_only: bool,
) -> Value {
    let mut db = Database::open_in_memory().unwrap();
    db.upsert_capture(&local).unwrap();
    let mut engine = SyncEngine::load(&mut db, desktop(), vault.clone()).unwrap();
    let event = if incoming_ai_only {
        SyncEvent::capture_ai_upsert(vault, &incoming).unwrap()
    } else {
        SyncEvent::capture_upsert(vault, &incoming).unwrap()
    };
    engine.apply(&mut db, &event).unwrap();
    let present = db.capture(&local.id).unwrap().is_some();
    let expected = db
        .capture_raw(&local.id)
        .unwrap()
        .map(|c| serde_json::to_value(&c).unwrap());
    json!({
        "name": name,
        "incoming_ai_only": incoming_ai_only,
        "local": serde_json::to_value(&local).unwrap(),
        "incoming": serde_json::to_value(&incoming).unwrap(),
        "expected_present": present,
        "expected": expected,
    })
}

fn main() {
    let vault = vault();
    let audio_hash = content_hash(b"voice-bytes");
    let mut sealed: Vec<Value> = Vec::new();

    // --- Pairing -----------------------------------------------------------
    let identity = DeviceIdentity::from_secret([3u8; 32]);
    let payload = PairingPayload::new(
        "Pixel 8",
        phone(),
        &identity,
        &vault,
        Some("node-fixed".to_string()),
        None,
    );
    let pairing = json!({
        "ess1": payload.encode().unwrap(),
        "expected_fingerprint": payload.fingerprint(),
        "device_id": phone().to_string(),
        "label": "Pixel 8",
        "x25519_public_b64": identity.public_base64(),
        "vault_key_b64": vault.to_base64(),
        "node_id": "node-fixed",
    });

    // --- Sealed entity cases ----------------------------------------------
    let mut capture = base_capture("01890a5d-0000-7000-8000-0000000000c1");
    capture.body = "golden body".to_string();
    capture.tags = vec!["golden".to_string()];
    capture.links = vec![CaptureLink {
        url: "https://example.com/golden".to_string(),
        title: "Golden".to_string(),
        domain: "example.com".to_string(),
    }];
    capture.audio_asset = Some(audio_hash.clone());
    capture.audio_path = Some("/home/desktop/voice.wav".to_string());
    capture.stamp = stamp(1_700_000_100_001, 1, phone());
    capture.ai_stamp = ai_stamp(1_700_000_100_002, 0, desktop());
    // Wire plaintext strips the local locator (D9): expected shows None.
    let mut capture_wire = capture.clone();
    capture_wire.audio_path = None;
    let capture_value = serde_json::to_value(&capture_wire).unwrap();
    let capture_event = sealed_event(
        &vault,
        phone(),
        "01890a5d-0000-7000-8000-0000000000e1",
        EntityKind::Capture,
        capture.id.to_string(),
        capture.stamp.hlc,
        Some((capture.ai_stamp.hlc, desktop())),
        &capture_value,
        0x11,
        &phone(),
    );
    sealed.push(json!({
        "name": "capture", "entity": "capture", "expect_error": false,
        "vault_key_b64": vault.to_base64(), "event": capture_event,
        "expected": capture_value, "audio_path_stripped": true,
    }));

    let task = Task {
        id: EntityId::parse("01890a5d-0000-7000-8000-0000000000c2").unwrap(),
        source_id: "local".to_string(),
        title: "golden task".to_string(),
        due_at: Some("2026-12-11T09:00:00".to_string()),
        due_label: "tomorrow".to_string(),
        status: TaskStatus::Upcoming,
        capture_id: Some(capture.id.clone()),
        stamp: stamp(1_700_000_100_003, 0, desktop()),
    };
    sealed.push(json!({
        "name": "task", "entity": "task", "expect_error": false,
        "vault_key_b64": vault.to_base64(),
        "event": sealed_event(&vault, desktop(), "01890a5d-0000-7000-8000-0000000000e2",
            EntityKind::Task, task.id.to_string(), task.stamp.hlc, None,
            &serde_json::to_value(&task).unwrap(), 0x22, &desktop()),
        "expected": serde_json::to_value(&task).unwrap(),
    }));

    let space_event = SpaceEvent {
        id: EntityId::parse("01890a5d-0000-7000-8000-0000000000c3").unwrap(),
        source_id: "local".to_string(),
        title: "golden event".to_string(),
        time_label: "tomorrow 9:00".to_string(),
        location: "studio".to_string(),
        stamp: stamp(1_700_000_100_004, 0, phone()),
    };
    sealed.push(json!({
        "name": "space_event", "entity": "space_event", "expect_error": false,
        "vault_key_b64": vault.to_base64(),
        "event": sealed_event(&vault, phone(), "01890a5d-0000-7000-8000-0000000000e3",
            EntityKind::SpaceEvent, space_event.id.to_string(), space_event.stamp.hlc, None,
            &serde_json::to_value(&space_event).unwrap(), 0x33, &phone()),
        "expected": serde_json::to_value(&space_event).unwrap(),
    }));

    let collection = Collection {
        id: EntityId::parse("01890a5d-0000-7000-8000-0000000000c4").unwrap(),
        source_id: "local".to_string(),
        name: "Golden".to_string(),
        kind: CollectionKind::Manual,
        rule: None,
        stamp: stamp(1_700_000_100_005, 0, desktop()),
    };
    sealed.push(json!({
        "name": "collection", "entity": "collection", "expect_error": false,
        "vault_key_b64": vault.to_base64(),
        "event": sealed_event(&vault, desktop(), "01890a5d-0000-7000-8000-0000000000e4",
            EntityKind::Collection, collection.id.to_string(), collection.stamp.hlc, None,
            &serde_json::to_value(&collection).unwrap(), 0x44, &desktop()),
        "expected": serde_json::to_value(&collection).unwrap(),
    }));

    // --- Tamper cases (all must fail to open) ------------------------------
    // Wrong key: same capture event, wrong vault.
    sealed.push(json!({
        "name": "tamper_wrong_key", "entity": "capture", "expect_error": true,
        "vault_key_b64": wrong_vault().to_base64(),
        "event": sealed[0]["event"], "expected": null,
    }));
    // Tampered nonce: flip a nonce byte in a copy of the capture envelope.
    let mut tampered_nonce_event: Value = sealed[0]["event"].clone();
    {
        let nonce_b64 = tampered_nonce_event["payload"]["nonce"]
            .as_str()
            .unwrap()
            .to_string();
        let mut nonce = {
            use base64::Engine;
            base64::engine::general_purpose::URL_SAFE_NO_PAD
                .decode(&nonce_b64)
                .unwrap()
        };
        nonce[0] ^= 0xFF;
        use base64::Engine;
        tampered_nonce_event["payload"]["nonce"] =
            json!(base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(&nonce));
    }
    sealed.push(json!({
        "name": "tamper_nonce", "entity": "capture", "expect_error": true,
        "vault_key_b64": vault.to_base64(),
        "event": tampered_nonce_event, "expected": null,
    }));
    // Wrong AAD: ciphertext sealed under the desktop's AAD, event claims phone.
    sealed.push(json!({
        "name": "tamper_wrong_aad", "entity": "capture", "expect_error": true,
        "vault_key_b64": vault.to_base64(),
        "event": sealed_event(&vault, phone(), "01890a5d-0000-7000-8000-0000000000e1",
            EntityKind::Capture, capture.id.to_string(), capture.stamp.hlc,
            Some((capture.ai_stamp.hlc, desktop())), &capture_value, 0x11, &desktop()),
        "expected": null,
    }));

    // --- Dual-stamp conflict matrix ----------------------------------------
    let link = |url: &str, title: &str| CaptureLink {
        url: url.to_string(),
        title: title.to_string(),
        domain: "example.com".to_string(),
    };
    let t0 = 1_700_000_200_000u64;

    // Case 1: local = phone edit (newer user stamp, legacy AI), incoming =
    // desktop enrichment (base user stamp, newer AI stamp).
    let mut local1 = base_capture("01890a5d-0000-7000-8000-0000000000d1");
    local1.body = "phone edit".to_string();
    local1.links = vec![link("https://example.com/phone", "Phone")];
    local1.audio_asset = Some(audio_hash.clone());
    local1.audio_path = Some("/phone/voice.wav".to_string());
    local1.stamp = stamp(t0 + 10, 0, phone());
    let mut incoming1 = local1.clone();
    incoming1.body = "stale body".to_string();
    incoming1.links = vec![link("https://example.com/desktop", "Desktop")];
    incoming1.summary = "AI summary".to_string();
    incoming1.transcript = Some("the transcript".to_string());
    incoming1.audio_path = Some("/home/desktop/voice.wav".to_string());
    incoming1.stamp = stamp(t0, 0, phone());
    incoming1.ai_stamp = ai_stamp(t0 + 20, 0, desktop());
    let case1 = matrix_case(
        "user_vs_ai__ai_event_arrives_after_user_edit",
        &vault,
        local1,
        incoming1,
        true,
    );

    // Case 2 (reverse order): local = enriched desktop copy, incoming =
    // phone user edit (pre-enrichment copy, legacy AI stamp).
    let mut local2 = base_capture("01890a5d-0000-7000-8000-0000000000d2");
    local2.body = "stale body".to_string();
    local2.summary = "AI summary".to_string();
    local2.transcript = Some("the transcript".to_string());
    local2.audio_asset = Some(audio_hash.clone());
    local2.audio_path = Some("/home/desktop/voice.wav".to_string());
    local2.stamp = stamp(t0, 0, phone());
    local2.ai_stamp = ai_stamp(t0 + 20, 0, desktop());
    let mut incoming2 = local2.clone();
    incoming2.body = "phone edit".to_string();
    incoming2.summary = String::new();
    incoming2.transcript = None;
    incoming2.links = vec![link("https://example.com/phone", "Phone")];
    incoming2.audio_path = Some("/phone/voice.wav".to_string());
    incoming2.stamp = stamp(t0 + 10, 0, phone());
    incoming2.ai_stamp = AiStamp::legacy();
    let case2 = matrix_case(
        "user_vs_ai__user_event_arrives_after_enrichment",
        &vault,
        local2,
        incoming2,
        false,
    );

    // Case 3: tag deletion must stick (no union resurrection).
    let mut local3 = base_capture("01890a5d-0000-7000-8000-0000000000d3");
    local3.tags = vec!["a".to_string(), "b".to_string()];
    local3.stamp = stamp(t0 + 10, 0, phone());
    let mut incoming3 = local3.clone();
    incoming3.tags = vec!["a".to_string()];
    incoming3.stamp = stamp(t0 + 11, 0, phone());
    let case3 = matrix_case(
        "tag_deletion_no_resurrection",
        &vault,
        local3,
        incoming3,
        false,
    );

    // Case 4: user links survive an AI-only event carrying other links.
    let mut local4 = base_capture("01890a5d-0000-7000-8000-0000000000d4");
    local4.links = vec![link("https://example.com/user", "User")];
    local4.stamp = stamp(t0 + 10, 0, phone());
    let mut incoming4 = local4.clone();
    incoming4.links = vec![link("https://example.com/ai", "AI")];
    incoming4.summary = "enriched".to_string();
    incoming4.ai_stamp = ai_stamp(t0 + 20, 0, desktop());
    let case4 = matrix_case(
        "links_user_group_survives_enrichment",
        &vault,
        local4,
        incoming4,
        true,
    );

    // Case 5: trash is a synced field, not a tombstone.
    let mut local5 = base_capture("01890a5d-0000-7000-8000-0000000000d5");
    local5.stamp = stamp(t0, 0, phone());
    let mut incoming5 = local5.clone();
    incoming5.trashed_at = Some("2026-12-10T10:00:00".to_string());
    incoming5.stamp = stamp(t0 + 10, 0, phone());
    let case5 = matrix_case(
        "trash_field_not_tombstone",
        &vault,
        local5,
        incoming5,
        false,
    );

    // Case 6: tombstone delete.
    let mut local6 = base_capture("01890a5d-0000-7000-8000-0000000000d6");
    local6.stamp = stamp(t0, 0, phone());
    let mut incoming6 = local6.clone();
    incoming6.stamp = SyncStamp {
        hlc: Hlc::new(t0 + 10, 0),
        device: phone(),
        deleted: true,
    };
    let case6 = matrix_case("tombstone_delete", &vault, local6, incoming6, false);

    // --- New v0.9 Voice ID & Tape Segment golden vectors (appended) --------
    let mut unit_vec = vec![0.0_f32; EMBEDDING_DIM];
    unit_vec[0] = 1.0;
    unit_vec[1] = 0.5;
    let unit_vec = l2_normalize(&unit_vec).unwrap();
    let unit_bytes = encode_embedding(&unit_vec).unwrap();

    let speaker = SyncedSpeakerProfile {
        id: EntityId::parse("01890a5d-0000-7000-8000-0000000000f1").unwrap(),
        display_name: "Alice".to_string(),
        is_self: true,
        embedding_b64: SyncedSpeakerProfile::encode_embedding_b64(&unit_bytes),
        sample_count: 2,
        updated_at: "2026-12-30T10:00:00".to_string(),
        stamp: stamp(1_700_000_100_010, 0, phone()),
    };
    let speaker_value = serde_json::to_value(&speaker).unwrap();
    sealed.push(json!({
        "name": "speaker_profile", "entity": "speaker_profile", "expect_error": false,
        "vault_key_b64": vault.to_base64(),
        "event": sealed_event(&vault, phone(), "01890a5d-0000-7000-8000-0000000000e5",
            EntityKind::SpeakerProfile, speaker.id.to_string(), speaker.stamp.hlc, None,
            &speaker_value, 0x55, &phone()),
        "expected": speaker_value,
    }));

    let speaker_tombstone = SyncedSpeakerProfile {
        id: EntityId::parse("01890a5d-0000-7000-8000-0000000000f2").unwrap(),
        display_name: "Bob".to_string(),
        is_self: false,
        embedding_b64: String::new(),
        sample_count: 1,
        updated_at: "2026-12-30T10:05:00".to_string(),
        stamp: SyncStamp {
            hlc: Hlc::new(1_700_000_100_011, 0),
            device: desktop(),
            deleted: true,
        },
    };
    let speaker_tombstone_value = serde_json::to_value(&speaker_tombstone).unwrap();
    let tombstone_event_id = EntityId::parse("01890a5d-0000-7000-8000-0000000000e6").unwrap();
    let tombstone_aad = event_aad(&desktop(), &tombstone_event_id);
    let tombstone_envelope = encrypt_with(
        &vault,
        &tombstone_aad,
        0x66,
        &serde_json::to_vec(&speaker_tombstone_value).unwrap(),
    );
    let tombstone_event = SyncEvent {
        event_id: tombstone_event_id,
        entity_kind: EntityKind::SpeakerProfile,
        entity_id: speaker_tombstone.id.to_string(),
        op: Op::Delete,
        hlc: speaker_tombstone.stamp.hlc,
        ai_hlc: None,
        ai_device: None,
        device_id: desktop(),
        payload: tombstone_envelope,
        created_at: None,
    };
    sealed.push(json!({
        "name": "speaker_profile_tombstone", "entity": "speaker_profile", "expect_error": false,
        "vault_key_b64": vault.to_base64(),
        "event": serde_json::to_value(&tombstone_event).unwrap(),
        "expected": speaker_tombstone_value,
    }));

    let golden_segments = vec![
        AttributedSegment {
            seq: 0,
            start_ms: 0,
            end_ms: 2_500,
            cluster_id: 0,
            speaker_profile_id: Some(speaker.id.to_string()),
            speaker_label: "Alice".to_string(),
            text: "Hello world.".to_string(),
        },
        AttributedSegment {
            seq: 1,
            start_ms: 2_600,
            end_ms: 4_800,
            cluster_id: 1,
            speaker_profile_id: None,
            speaker_label: "Speaker 2".to_string(),
            text: "Good morning.".to_string(),
        },
    ];
    let mut tape_capture = base_capture("01890a5d-0000-7000-8000-0000000000c5");
    tape_capture.tags = vec!["tape".to_string()];
    tape_capture.transcript = Some("Alice: Hello world.\nSpeaker 2: Good morning.".to_string());
    tape_capture.tape_segments = Some(golden_segments.clone());
    tape_capture.stamp = stamp(1_700_000_100_012, 0, phone());
    tape_capture.ai_stamp = ai_stamp(1_700_000_100_013, 0, desktop());
    let tape_capture_value = serde_json::to_value(&tape_capture).unwrap();
    sealed.push(json!({
        "name": "capture_with_tape_segments", "entity": "capture", "expect_error": false,
        "vault_key_b64": vault.to_base64(),
        "event": sealed_event(&vault, phone(), "01890a5d-0000-7000-8000-0000000000e7",
            EntityKind::Capture, tape_capture.id.to_string(), tape_capture.stamp.hlc,
            Some((tape_capture.ai_stamp.hlc, desktop())), &tape_capture_value, 0x77, &phone()),
        "expected": tape_capture_value,
    }));

    // Matrix cases for tape_segments AI-group merge (appended; IDs omitted in
    // speaker_profile_id so they stay FK-safe in isolated matrix databases).
    let matrix_segments = vec![AttributedSegment {
        seq: 0,
        start_ms: 0,
        end_ms: 2_000,
        cluster_id: 0,
        speaker_profile_id: None,
        speaker_label: "Speaker 1".to_string(),
        text: "Check the roadmap.".to_string(),
    }];

    // Case 7: AI event with tape_segments arrives after concurrent user title/tag edit.
    let mut local7 = base_capture("01890a5d-0000-7000-8000-0000000000d7");
    local7.title = "Edited Tape Title".to_string();
    local7.tags = vec!["tape".to_string(), "work".to_string()];
    local7.stamp = stamp(t0 + 10, 0, phone());
    let mut incoming7 = local7.clone();
    incoming7.title = "Stale Title".to_string();
    incoming7.tags = vec!["tape".to_string()];
    incoming7.transcript = Some("Speaker 1: Check the roadmap.".to_string());
    incoming7.tape_segments = Some(matrix_segments.clone());
    incoming7.stamp = stamp(t0, 0, phone());
    incoming7.ai_stamp = ai_stamp(t0 + 20, 0, desktop());
    let case7 = matrix_case(
        "tape_segments_ai_group_vs_user_edit__ai_after_user",
        &vault,
        local7,
        incoming7,
        true,
    );

    // Case 8 (reverse): user edit with tape_segments: None arrives after AI enrichment.
    let mut local8 = base_capture("01890a5d-0000-7000-8000-0000000000d8");
    local8.title = "Stale Title".to_string();
    local8.tags = vec!["tape".to_string()];
    local8.transcript = Some("Speaker 1: Check the roadmap.".to_string());
    local8.tape_segments = Some(matrix_segments.clone());
    local8.stamp = stamp(t0, 0, phone());
    local8.ai_stamp = ai_stamp(t0 + 20, 0, desktop());
    let mut incoming8 = local8.clone();
    incoming8.title = "Edited Tape Title".to_string();
    incoming8.tags = vec!["tape".to_string(), "work".to_string()];
    incoming8.transcript = None;
    incoming8.tape_segments = None;
    incoming8.stamp = stamp(t0 + 10, 0, phone());
    incoming8.ai_stamp = AiStamp::legacy();
    let case8 = matrix_case(
        "tape_segments_ai_group_vs_user_edit__user_after_ai",
        &vault,
        local8,
        incoming8,
        false,
    );

    // Case 9: legacy AI update (tape_segments: None) with newer ai_stamp preserves local turns.
    let mut local9 = base_capture("01890a5d-0000-7000-8000-0000000000d9");
    local9.tags = vec!["tape".to_string()];
    local9.transcript = Some("Speaker 1: Check the roadmap.".to_string());
    local9.tape_segments = Some(matrix_segments.clone());
    local9.stamp = stamp(t0, 0, phone());
    local9.ai_stamp = ai_stamp(t0 + 10, 0, phone());
    let mut incoming9 = local9.clone();
    incoming9.summary = "Updated summary".to_string();
    incoming9.tape_segments = None;
    incoming9.ai_stamp = ai_stamp(t0 + 20, 0, desktop());
    let case9 = matrix_case(
        "tape_segments_legacy_none_preserves_local",
        &vault,
        local9,
        incoming9,
        true,
    );

    let self_race_case = |name: &str,
                          first_id: &str,
                          first_stamp: SyncStamp,
                          second_id: &str,
                          second_stamp: SyncStamp| {
        let winner =
            if incoming_wins_self_slot(Some((&first_stamp, first_id)), &second_stamp, second_id) {
                second_id
            } else {
                first_id
            };
        json!({
            "name": name,
            "first": { "id": first_id, "stamp": serde_json::to_value(&first_stamp).unwrap() },
            "second": { "id": second_id, "stamp": serde_json::to_value(&second_stamp).unwrap() },
            "expected_winner_id": winner,
        })
    };
    let speaker_self_race = vec![
        self_race_case(
            "same_hlc_higher_device_wins__low_then_high",
            "01890a5d-0000-7000-8000-0000000000a1",
            stamp(t0 + 50, 0, phone()),
            "01890a5d-0000-7000-8000-0000000000a2",
            stamp(t0 + 50, 0, desktop()),
        ),
        self_race_case(
            "same_hlc_higher_device_wins__high_then_low",
            "01890a5d-0000-7000-8000-0000000000a2",
            stamp(t0 + 50, 0, desktop()),
            "01890a5d-0000-7000-8000-0000000000a1",
            stamp(t0 + 50, 0, phone()),
        ),
        self_race_case(
            "newer_hlc_wins_regardless_of_device",
            "01890a5d-0000-7000-8000-0000000000a1",
            stamp(t0 + 60, 0, phone()),
            "01890a5d-0000-7000-8000-0000000000a2",
            stamp(t0 + 50, 0, desktop()),
        ),
        self_race_case(
            "same_hlc_same_device_higher_id_wins",
            "01890a5d-0000-7000-8000-0000000000a1",
            stamp(t0 + 70, 0, phone()),
            "01890a5d-0000-7000-8000-0000000000a9",
            stamp(t0 + 70, 0, phone()),
        ),
    ];

    let fixture = json!({
        "version": 1,
        "comment": "Golden sync vectors v1. Fixed test keys are NOT secrets; never reuse. Regenerate: cargo run -p essencia-core --example gen_sync_vectors",
        "vault_key_b64": vault.to_base64(),
        "audio_asset_example": audio_hash,
        "pairing": pairing,
        "sealed": sealed,
        "matrix": [case1, case2, case3, case4, case5, case6, case7, case8, case9],
        "speaker_self_race": speaker_self_race,
    });

    let out = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests/fixtures/sync-vectors-v1.json");
    std::fs::write(&out, serde_json::to_string_pretty(&fixture).unwrap() + "\n").unwrap();
    println!("wrote {}", out.display());
}
