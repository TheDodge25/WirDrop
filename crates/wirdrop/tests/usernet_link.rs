//! Two in-app stacks (src/usernet.rs, with vendor/smoltcp) joined by a simulated AWDL link: the
//! peer on our channel 6 ms of every 16, about 14 MB/s while it is, and a run of 25 segments lost
//! now and then, as the iPad's SACK blocks showed when the phone sent a 20 MB video. TCP has to
//! mend the losses and keep most of the link's speed (smoltcp 0.14 as released waited a second
//! for each, and resent everything after it).
//!
//! The link takes from a stack only what it can send, so packets wait in usernet's queue to the
//! node: up to 4096, about 400 ms here. Resends that wait behind them too outlast the
//! retransmission timeout, which then resends everything unacknowledged: 4.2 to 4.7 MB/s, with
//! a wait for data of 410 to 430 ms.
//!
//! Here, sending resends ahead of that queue with loss recovery that trusts them to overtake
//! (smoltcp's `set_resends_overtake`) made 5.1 to 5.3 MB/s with no wait over 31 ms in most
//! runs. On the phone it was slower (0.7.6: about 5 MB/s against 6.9), because the phone's deep
//! queue is elsewhere: the node takes packets whenever it has room for 128 and hands them to
//! usbfwd through a 16 MB socket buffer, so a resend still waits about a second. This model
//! leaves that queue out; it holds until the queue is where the stack can see it.
#![cfg(not(windows))]

use std::net::{Ipv6Addr, SocketAddr, SocketAddrV6};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::time::{Duration, Instant};

use owly_airdrop::driver::net::Net;
use owly_awdl::driver::Netif;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::MissedTickBehavior;
use wirdrop::usernet::UserNetif;

const BYTES: usize = 16 << 20;
/// Packets moved each way per millisecond while the peer is on our channel.
const PER_MS: usize = 10;
/// After this many data packets from the sender, the next `RUN` are lost.
const EVERY: u64 = 1500;
const RUN: u64 = 25;

fn stack(mac: [u8; 6]) -> (Arc<tokio_smoltcp::Net>, Ipv6Addr, UserNetif) {
    let (net, addr, netif) = wirdrop::usernet::start(mac, 1450);
    let Net::User(net) = net else {
        unreachable!("usernet gives a user stack")
    };
    (net, addr, netif)
}

/// Moves packets between the two stacks as the AWDL node would: only while the peer is on our
/// channel, a few each millisecond, and taking from a stack only what it can send (so a stack
/// that sends faster waits, as it does for owly's queue).
async fn link(mut a: UserNetif, mut b: UserNetif, lost: Arc<AtomicU64>) {
    let start = Instant::now();
    let mut tick = tokio::time::interval(Duration::from_millis(1));
    tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
    let (mut data, mut dropping) = (0u64, 0u64);
    loop {
        tick.tick().await;
        if start.elapsed().as_millis() % 16 >= 6 {
            continue;
        }
        for _ in 0..PER_MS {
            let Some(p) = a.try_recv() else { break };
            if p.data.len() > 1000 {
                data += 1;
                if data.is_multiple_of(EVERY) {
                    dropping = RUN;
                }
                if dropping > 0 {
                    dropping -= 1;
                    lost.fetch_add(1, Relaxed);
                    continue;
                }
            }
            b.deliver(p);
        }
        for _ in 0..PER_MS {
            let Some(p) = b.try_recv() else { break };
            a.deliver(p);
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn tcp_mends_runs_of_lost_segments_in_round_trips() {
    let (net_a, _, netif_a) = stack([0x02, 0, 0, 0, 0, 0x0a]);
    let (net_b, addr_b, netif_b) = stack([0x02, 0, 0, 0, 0, 0x0b]);
    let lost = Arc::new(AtomicU64::new(0));
    tokio::spawn(link(netif_a, netif_b, lost.clone()));

    let to = SocketAddr::V6(SocketAddrV6::new(addr_b, 8770, 0, 0));
    let mut listener = net_b.tcp_bind(to).await.unwrap();
    let sender = tokio::spawn(async move {
        let mut s = net_a.tcp_connect(to).await.unwrap();
        let data: Vec<u8> = (0..BYTES).map(|i| (i % 251) as u8).collect();
        s.write_all(&data).await.unwrap();
        s.shutdown().await.unwrap();
        // Keep the stack and the connection until the receiver has it all.
        tokio::time::sleep(Duration::from_secs(60)).await;
        drop((s, net_a));
    });
    let (mut r, _) = listener.accept().await.unwrap();

    let start = Instant::now();
    let (mut got, mut last, mut longest) = (0usize, Instant::now(), Duration::ZERO);
    let mut buf = vec![0u8; 64 << 10];
    loop {
        let n = tokio::time::timeout(Duration::from_secs(30), r.read(&mut buf))
            .await
            .expect("stalled")
            .unwrap();
        if n == 0 {
            break;
        }
        for (k, &x) in buf[..n].iter().enumerate() {
            assert_eq!(x, ((got + k) % 251) as u8, "byte {}", got + k);
        }
        got += n;
        longest = longest.max(last.elapsed());
        last = Instant::now();
    }
    let secs = start.elapsed().as_secs_f64();
    sender.abort();
    let lost = lost.load(Relaxed);
    println!(
        "{} MB in {secs:.2} s ({:.1} MB/s), {lost} segments lost in runs of {RUN}, longest wait for data {} ms",
        BYTES >> 20,
        BYTES as f64 / secs / 1e6,
        longest.as_millis()
    );
    assert_eq!(got, BYTES);
    assert!(lost >= 5 * RUN, "the link lost too little to test anything ({lost})");
    // The link's limit is PER_MS packets of 1390 bytes for 6 ms of every 16: 5.2 MB/s.
    let limit = (PER_MS * 1390) as f64 * 1000.0 * 6.0 / 16.0;
    assert!(BYTES as f64 / secs > 0.6 * limit, "{:.1} MB/s", BYTES as f64 / secs / 1e6);
    assert!(longest < Duration::from_secs(1), "waited {} ms for data", longest.as_millis());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn aborting_tells_the_peer_at_once() {
    let (net_a, _, netif_a) = stack([0x02, 0, 0, 0, 0, 0x1a]);
    let (net_b, addr_b, netif_b) = stack([0x02, 0, 0, 0, 0, 0x1b]);
    tokio::spawn(link(netif_a, netif_b, Arc::default()));
    let to = SocketAddr::V6(SocketAddrV6::new(addr_b, 8771, 0, 0));
    let mut listener = net_b.tcp_bind(to).await.unwrap();
    let (a, b) = tokio::join!(net_a.tcp_connect(to), listener.accept());
    let mut a = a.unwrap();
    let (mut b, from) = b.unwrap();
    // Our end of a connection is a port in the ephemeral range, not 10001 in every run.
    assert!(from.port() >= 49152, "port {}", from.port());
    a.write_all(b"the start of an upload").await.unwrap();
    let mut buf = [0u8; 64];
    let n = b.read(&mut buf).await.unwrap();
    assert_eq!(&buf[..n], b"the start of an upload");

    assert_eq!(net_a.abort_tcp(), 1);
    let ended = tokio::time::timeout(Duration::from_secs(2), b.read(&mut buf)).await;
    assert!(matches!(ended, Ok(Ok(0)) | Ok(Err(_))), "the peer still thinks it's open: {ended:?}");
}

/// Stopping in the middle of an upload: the reset reaches the peer at once, not after the
/// hundreds of milliseconds of data still queued for the air (which the peer would only throw
/// away). Its sequence number is past the data the peer got, so the peer (smoltcp here, an
/// iPad on the phone) may first answer with an ACK, which the stack answers with an exact reset.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn resets_go_out_ahead_of_a_queued_upload() {
    let (net_a, _, netif_a) = stack([0x02, 0, 0, 0, 0, 0x2a]);
    let (net_b, addr_b, netif_b) = stack([0x02, 0, 0, 0, 0, 0x2b]);
    let resetter = netif_a.resetter();
    tokio::spawn(link(netif_a, netif_b, Arc::default()));
    let to = SocketAddr::V6(SocketAddrV6::new(addr_b, 8772, 0, 0));
    let mut listener = net_b.tcp_bind(to).await.unwrap();
    let (a, b) = tokio::join!(net_a.tcp_connect(to), listener.accept());
    let mut a = a.unwrap();
    let (mut b, _) = b.unwrap();
    tokio::spawn(async move {
        let _ = a.write_all(&vec![0x5a; BYTES]).await;
    });
    // Well into the upload, with the queue to the air as deep as it gets.
    let mut buf = vec![0u8; 1 << 16];
    let mut got = 0;
    while got < 4 << 20 {
        got += b.read(&mut buf).await.unwrap();
    }

    let stopped = Instant::now();
    assert_eq!(resetter.reset(&net_a).await, 1);
    let ended = loop {
        match tokio::time::timeout(Duration::from_secs(3), b.read(&mut buf)).await {
            Ok(Ok(0) | Err(_)) => break stopped.elapsed(),
            Ok(Ok(_)) => continue,
            Err(_) => panic!("the peer still thinks the upload is on"),
        }
    };
    println!("the peer saw the reset after {ended:?}; {} queued segments dropped", resetter.dropped());
    assert!(resetter.dropped() > 100, "only {} segments were queued", resetter.dropped());
    assert!(ended < Duration::from_millis(150), "the reset took {ended:?}");
}

/// Moves every packet both ways each millisecond, until `stop` is set; gives the ends back.
async fn plain_link(mut a: UserNetif, mut b: UserNetif, stop: Arc<AtomicBool>) -> (UserNetif, UserNetif) {
    let mut tick = tokio::time::interval(Duration::from_millis(1));
    while !stop.load(Relaxed) {
        tick.tick().await;
        while let Some(p) = a.try_recv() {
            b.deliver(p);
        }
        while let Some(p) = b.try_recv() {
            a.deliver(p);
        }
    }
    (a, b)
}

/// A run that crashes in the middle of an upload sends no reset, and the peer holds the
/// connection. The next run, at the same address, finds it in the list the last one kept and
/// probes it; the peer answers with the sequence number it expects, and the stack's reset at
/// exactly that number closes it.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_next_run_closes_what_a_crash_left_open() {
    const A: [u8; 6] = [0x02, 0, 0, 0, 0, 0x3a];
    let (net_a, addr_a, netif_a) = stack(A);
    let (net_b, addr_b, netif_b) = stack([0x02, 0, 0, 0, 0, 0x3b]);
    let stop = Arc::new(AtomicBool::new(false));
    let first = tokio::spawn(plain_link(netif_a, netif_b, stop.clone()));
    let to = SocketAddr::V6(SocketAddrV6::new(addr_b, 8773, 0, 0));
    let mut listener = net_b.tcp_bind(to).await.unwrap();
    let (a, b) = tokio::join!(net_a.tcp_connect(to), listener.accept());
    let (mut a, (mut b, _)) = (a.unwrap(), b.unwrap());
    a.write_all(b"the start of an upload").await.unwrap();
    let mut buf = [0u8; 64];
    let n = b.read(&mut buf).await.unwrap();
    assert_eq!(&buf[..n], b"the start of an upload");

    let path = std::env::temp_dir().join(format!("wirdrop-test-conns-{}.txt", std::process::id()));
    let _ = std::fs::remove_file(&path);
    let keeper = wirdrop::usernet::keep_connections(Arc::downgrade(&net_a), addr_a, path.clone(), vec![]);
    let open = wirdrop::usernet::connections(&net_a, addr_a);
    assert_eq!(open.len(), 1);
    let listed = async {
        while wirdrop::usernet::read_connections(&path) != open {
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
    };
    tokio::time::timeout(Duration::from_secs(3), listed)
        .await
        .expect("the list never had the connection");

    // The crash: nothing more from this run reaches the peer.
    keeper.abort();
    stop.store(true, Relaxed);
    let (dead, netif_b) = first.await.unwrap();
    drop((a, net_a, dead));

    let (net_a, again, netif_a) = stack(A);
    assert_eq!(again, addr_a);
    let resetter = netif_a.resetter();
    tokio::spawn(plain_link(netif_a, netif_b, Arc::default()));
    let held = tokio::time::timeout(Duration::from_millis(300), b.read(&mut buf)).await;
    assert!(held.is_err(), "the peer didn't hold the connection: {held:?}");

    let leftovers = wirdrop::usernet::read_connections(&path);
    let _ = std::fs::remove_file(&path);
    assert_eq!(leftovers, open);
    assert_eq!(resetter.probe(addr_a, &leftovers), 2);
    let ended = tokio::time::timeout(Duration::from_secs(2), b.read(&mut buf)).await;
    assert!(matches!(ended, Ok(Ok(0)) | Ok(Err(_))), "the peer still holds it: {ended:?}");
    drop(net_a);
}
