//! The link's host end where no network interface can be made (an Android app without a VPN):
//! a TCP/IP stack inside this process (vendor/tokio-smoltcp), fed IPv6 packets by the AWDL node.
//! AirDrop's sockets are made on it through owly-airdrop's `Net::User`.
//!
//! The node runs on its own thread and the stack on the app's tokio runtime; packets cross
//! between them on two channels. A full channel drops, as a full queue on an interface would.
use std::io;
use std::net::Ipv6Addr;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};

use futures::{Sink, Stream};
use owly_airdrop::driver::net::Net;
use owly_awdl::driver::Netif;
use owly_awdl::{Ipv6Packet, MacAddr};
use tokio::sync::mpsc;
use tokio_smoltcp::device::AsyncDevice;
use tokio_smoltcp::smoltcp::iface::Config as IfaceConfig;
use tokio_smoltcp::smoltcp::phy::{DeviceCapabilities, Medium};
use tokio_smoltcp::smoltcp::wire::{HardwareAddress, IpCidr};
use tokio_smoltcp::{BufferSize, NetConfig};

/// Packets queued each way between the node and the stack.
const QUEUE: usize = 4096;

/// Starts a stack with our link-local address (the AWDL MAC's modified EUI-64) and returns it as
/// owly-airdrop's Net, that address, and the node's end. Call it within a tokio runtime, which
/// runs the stack.
pub fn start(mac: [u8; 6], mtu: u32) -> (Net, Ipv6Addr, UserNetif) {
    let addr = MacAddr(mac).link_local();
    let (to_stack, stack_rx) = mpsc::channel(QUEUE);
    let (stack_tx, from_stack) = mpsc::channel(QUEUE);
    let mut caps = DeviceCapabilities::default();
    caps.medium = Medium::Ip;
    caps.max_transmission_unit = mtu as usize;
    let device = StackEnd {
        rx: stack_rx,
        tx: stack_tx,
        caps,
    };
    let mut cfg = NetConfig::new(IfaceConfig::new(HardwareAddress::Ip), IpCidr::new(addr.into(), 64), vec![]);
    // TCP windows big enough for tens of MB/s over a few ms of AWDL: smoltcp scales its window to
    // the receive buffer. Each socket, listening ones too, has its own.
    cfg.buffer_size = BufferSize {
        tcp_rx_size: 2 << 20,
        tcp_tx_size: 1 << 20,
        udp_rx_size: 64 << 10,
        udp_tx_size: 64 << 10,
        udp_rx_meta_size: 64,
        udp_tx_meta_size: 64,
        ..BufferSize::default()
    };
    let net = tokio_smoltcp::Net::new(device, cfg);
    tracing::info!("in-app IPv6 stack up: {addr}");
    (
        Net::User(Arc::new(net)),
        addr,
        UserNetif {
            from_stack,
            to_stack,
            dropped: 0,
        },
    )
}

/// The node's end: what the stack sends goes to the air, what peers send goes to the stack.
pub struct UserNetif {
    from_stack: mpsc::Receiver<Vec<u8>>,
    to_stack: mpsc::Sender<Vec<u8>>,
    dropped: u64,
}

impl Netif for UserNetif {
    async fn recv(&mut self) -> io::Result<Ipv6Packet> {
        loop {
            // Nothing awaits after the packet arrives, so dropping this future loses none.
            let data = self.from_stack.recv().await.ok_or_else(|| io::Error::other("the in-app stack stopped"))?;
            if let Some(p) = Ipv6Packet::from_ip(data) {
                return Ok(p);
            }
        }
    }

    fn try_recv(&mut self) -> Option<Ipv6Packet> {
        loop {
            let data = self.from_stack.try_recv().ok()?;
            if let Some(p) = Ipv6Packet::from_ip(data) {
                return Some(p);
            }
        }
    }

    fn deliver(&mut self, packet: Ipv6Packet) {
        if self.to_stack.try_send(packet.data).is_err() {
            self.dropped += 1;
            if self.dropped.is_power_of_two() {
                tracing::warn!("in-app stack behind: {} packets dropped", self.dropped);
            }
        }
    }
}

/// The stack's end, as tokio-smoltcp's device.
struct StackEnd {
    rx: mpsc::Receiver<Vec<u8>>,
    tx: mpsc::Sender<Vec<u8>>,
    caps: DeviceCapabilities,
}

impl Stream for StackEnd {
    type Item = io::Result<Vec<u8>>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        self.rx.poll_recv(cx).map(|p| p.map(Ok))
    }
}

impl Sink<Vec<u8>> for StackEnd {
    type Error = io::Error;

    fn poll_ready(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn start_send(self: Pin<&mut Self>, p: Vec<u8>) -> io::Result<()> {
        // The node behind: drop, as a full interface queue would; TCP resends.
        let _ = self.tx.try_send(p);
        Ok(())
    }

    fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn poll_close(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }
}

impl AsyncDevice for StackEnd {
    fn capabilities(&self) -> &DeviceCapabilities {
        &self.caps
    }
}
