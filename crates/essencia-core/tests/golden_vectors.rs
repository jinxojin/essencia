//! Golden sync vectors (`fixtures/sync-vectors-v1.json`), shared with the
//! desktop repo's sibling-gated parity test.
//!
//! Regenerate with `cargo run -p essencia-core --example gen_sync_vectors`.
//! The fixture is self-contained: fixed test keys (not secrets), expected
//! fingerprints, sealed envelopes with fixed nonces, tamper cases that
//! must fail, and a dual-stamp conflict matrix with expected merges.

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{
    Capture, Collection, SpaceEvent, SyncStamp, SyncedSpeakerProfile, Task,
};
use essencia_core::pairing::PairingPayload;
use essencia_core::sync::{SyncEvent, incoming_wins_self_slot};
use serde_json::Value;

fn fixture() -> Value {
    serde_json::from_str(include_str!("fixtures/sync-vectors-v1.json"))
        .expect("golden fixture parses")
}

#[test]
fn pairing_vector_matches_fixed_qr_and_fingerprint() {
    let fx = fixture();
    let pairing = &fx["pairing"];
    let decoded = PairingPayload::decode(pairing["ess1"].as_str().unwrap()).unwrap();
    assert_eq!(
        decoded.fingerprint(),
        pairing["expected_fingerprint"].as_str().unwrap()
    );
    assert_eq!(
        decoded.device_id.to_string(),
        pairing["device_id"].as_str().unwrap()
    );
    assert_eq!(decoded.label, pairing["label"].as_str().unwrap());
    assert_eq!(
        decoded.x25519_public,
        pairing["x25519_public_b64"].as_str().unwrap()
    );
    assert_eq!(
        decoded.vault_key,
        pairing["vault_key_b64"].as_str().unwrap()
    );
    assert_eq!(decoded.node_id.as_deref(), pairing["node_id"].as_str());
}

#[test]
fn sealed_vectors_open_exactly_and_tampering_fails() {
    let fx = fixture();
    let sealed = fx["sealed"].as_array().unwrap();
    assert!(sealed.len() >= 7, "fixture keeps its sealed cases");
    for case in sealed {
        let name = case["name"].as_str().unwrap();
        let vault = VaultKey::from_base64(case["vault_key_b64"].as_str().unwrap()).unwrap();
        let event: SyncEvent = serde_json::from_value(case["event"].clone()).unwrap();
        let expect_error = case["expect_error"].as_bool().unwrap();

        let opened: Result<Value, _> = match case["entity"].as_str().unwrap() {
            "capture" => event
                .open::<Capture>(&vault)
                .map(|v| serde_json::to_value(v).unwrap()),
            "task" => event
                .open::<Task>(&vault)
                .map(|v| serde_json::to_value(v).unwrap()),
            "space_event" => event
                .open::<SpaceEvent>(&vault)
                .map(|v| serde_json::to_value(v).unwrap()),
            "collection" => event
                .open::<Collection>(&vault)
                .map(|v| serde_json::to_value(v).unwrap()),
            "speaker_profile" => event
                .open::<SyncedSpeakerProfile>(&vault)
                .map(|v| serde_json::to_value(v).unwrap()),
            other => panic!("unknown entity kind in fixture: {other}"),
        };

        if expect_error {
            assert!(
                opened.is_err(),
                "{name}: tampered/wrong-key envelope must fail"
            );
        } else {
            let opened = opened.unwrap_or_else(|_| panic!("{name}: valid envelope must open"));
            assert_eq!(
                opened, case["expected"],
                "{name}: decrypted record mismatch"
            );
        }
    }
}

#[test]
fn speaker_self_race_vectors_tie_break_deterministically() {
    let fx = fixture();
    let races = fx["speaker_self_race"]
        .as_array()
        .expect("speaker_self_race array");
    assert!(races.len() >= 4, "fixture keeps speaker_self_race cases");
    for case in races {
        let name = case["name"].as_str().unwrap();
        let first_id = case["first"]["id"].as_str().unwrap();
        let first_stamp: SyncStamp =
            serde_json::from_value(case["first"]["stamp"].clone()).unwrap();
        let second_id = case["second"]["id"].as_str().unwrap();
        let second_stamp: SyncStamp =
            serde_json::from_value(case["second"]["stamp"].clone()).unwrap();
        let expected_winner = case["expected_winner_id"].as_str().unwrap();
        let actual_winner =
            if incoming_wins_self_slot(Some((&first_stamp, first_id)), &second_stamp, second_id) {
                second_id
            } else {
                first_id
            };
        assert_eq!(
            actual_winner, expected_winner,
            "{name}: self-slot winner mismatch"
        );
    }
}

/// The conflict matrix expectations (ADR-0005): per-group merges, tag
/// deletion, user-group links, trash-vs-tombstone. Requires the store.
#[cfg(feature = "store")]
#[test]
fn matrix_vectors_merge_as_specified() {
    use essencia_core::engine::SyncEngine;
    use essencia_core::ids::DeviceId;
    use essencia_core::store::Database;

    let fx = fixture();
    let vault = VaultKey::from_base64(fx["vault_key_b64"].as_str().unwrap()).unwrap();
    let engine_device = DeviceId::parse("2222222222222222").unwrap();
    let matrix = fx["matrix"].as_array().unwrap();
    assert!(matrix.len() >= 6, "fixture keeps its matrix cases");

    for case in matrix {
        let name = case["name"].as_str().unwrap();
        let local: Capture = serde_json::from_value(case["local"].clone()).unwrap();
        let incoming: Capture = serde_json::from_value(case["incoming"].clone()).unwrap();
        let mut db = Database::open_in_memory().unwrap();
        db.upsert_capture(&local).unwrap();
        let mut engine = SyncEngine::load(&mut db, engine_device.clone(), vault.clone()).unwrap();
        let event = if case["incoming_ai_only"].as_bool().unwrap() {
            SyncEvent::capture_ai_upsert(&vault, &incoming).unwrap()
        } else {
            SyncEvent::capture_upsert(&vault, &incoming).unwrap()
        };
        engine.apply(&mut db, &event).unwrap();

        if case["expected_present"].as_bool().unwrap() {
            let actual = db.capture(&local.id).unwrap().expect("capture present");
            assert_eq!(
                serde_json::to_value(&actual).unwrap(),
                case["expected"],
                "{name}: merged record mismatch"
            );
        } else {
            assert!(
                db.capture(&local.id).unwrap().is_none(),
                "{name}: must be tombstoned"
            );
            let raw = db.capture_raw(&local.id).unwrap().expect("tombstone stub");
            assert_eq!(
                serde_json::to_value(&raw).unwrap(),
                case["expected"],
                "{name}: tombstone stub mismatch"
            );
        }
    }
}
