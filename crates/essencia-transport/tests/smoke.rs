#![cfg(feature = "iroh")]

use iroh::address_lookup::memory::MemoryLookup;
use iroh::endpoint::presets::Minimal;

/// Mirrors run_session's stream shape exactly: both sides open_bi, write a
/// first frame immediately, accept_bi, then read the peer stream. Pins down
/// whether symmetric open_bi works with iroh's QUIC stream allowances.
#[tokio::test]
async fn symmetric_open_bi_smoke() {
    let lookup = MemoryLookup::new();
    let mk = |alpns: Vec<Vec<u8>>| {
        let l = lookup.clone();
        iroh::Endpoint::builder(Minimal)
            .address_lookup(l)
            .alpns(alpns)
    };
    let a = mk(vec![b"probe/v1".to_vec()]).bind().await.unwrap();
    let b = mk(vec![b"probe/v1".to_vec()]).bind().await.unwrap();
    for ep in [&a, &b] {
        let addrs: std::collections::BTreeSet<_> = ep.bound_sockets().into_iter().collect();
        lookup.add_endpoint_info(iroh::address_lookup::EndpointInfo::from_parts(
            ep.id(),
            iroh::address_lookup::EndpointData::from(addrs),
        ));
    }

    // Same shape as run_session: open_bi -> immediate first write -> accept_bi,
    // then drain peer stream until Done, acks written back on accepted stream.
    async fn side(
        conn: iroh::endpoint::Connection,
        tag: &'static str,
    ) -> iroh::endpoint::Connection {
        let (mut send, mut ack_recv) = conn.open_bi().await.expect("open_bi");
        send.write_all(tag.as_bytes()).await.expect("hello write");
        send.write_all(b"done").await.expect("done write");
        send.finish().expect("send finish");
        eprintln!("{tag}: hello+done written and stream finished");
        let (mut ack_send, mut inbound) = conn.accept_bi().await.expect("accept_bi");
        eprintln!("{tag}: peer stream accepted");
        let mut buf = [0u8; 64];
        while inbound
            .read(&mut buf)
            .await
            .expect("inbound read")
            .is_some()
        {}
        eprintln!("{tag}: inbound EOF");
        ack_send.write_all(b"ack!").await.expect("ack write");
        ack_send.finish().expect("ack finish");
        while ack_recv.read(&mut buf).await.expect("ack read").is_some() {}
        eprintln!("{tag}: acks EOF");
        // Keep the Connection alive: dropping it closes the peer's pending
        // reads. The test drops both after join!.
        conn
    }

    let serve = async {
        let incoming = b.accept().await.expect("incoming");
        let conn = incoming.accept().expect("accept").await.expect("handshake");
        side(conn, "srv").await
    };
    let dial = async {
        let conn = a.connect(b.id(), b"probe/v1").await.expect("connect");
        side(conn, "cli").await
    };
    let (conn_b, conn_a) = tokio::time::timeout(std::time::Duration::from_secs(15), async {
        tokio::join!(serve, dial)
    })
    .await
    .expect("symmetric open_bi session stalled");
    drop(conn_a);
    drop(conn_b);
    a.close().await;
    b.close().await;
}
