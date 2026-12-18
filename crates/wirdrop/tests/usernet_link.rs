//! Two in-app stacks (src/usernet.rs, with vendor/smoltcp) joined by a simulated AWDL link: the
//! peer on our channel 6 ms of every 16, about 14 MB/s while it is, and a run of 25 segments lost
//! now and then, as the iPad's SACK blocks showed when the phone sent a 20 MB video. TCP has to
//! mend each loss within a few round trips, not wait out a retransmission timeout.
#![cfg(not(windows))]

use std::net::{Ipv6Addr, SocketAddr, SocketAddrV6};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};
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
    // A retransmission timeout is at least 300 ms; mending in round trips takes tens.
    assert!(longest < Duration::from_millis(250), "waited {} ms for data", longest.as_millis());
}
