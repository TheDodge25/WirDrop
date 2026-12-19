//! wirdrop-cli: wirdrop 라이브러리로 보내고 받습니다. 관리자 권한으로 실행하세요 (Wintun, 방화벽
//! 규칙).
//!
//! Android (and Linux): AirDrop runs on a TCP/IP stack inside the process, so no root, VPN or
//! firewall rule. An app that holds USB permission puts the adapter's usbfs fd on our stdin and
//! passes --fd-stdin; usbfwd inherits it. Give --usbfwd, --state and --save, and --accept-all
//! (stdin is the adapter then, not a terminal).
//!
//!     wirdrop-cli receive [--save DIR] [--accept-all]
//!     wirdrop-cli send FILE... [--to NAME | --pick-file PATH] [--wait SECS] [--wake-external]
//!     wirdrop-cli send --files-socket NAME ...
//!
//! --pick-file PATH: don't send to the first receiver found. List each one as it is found, as a
//! line `receiver<TAB>ID<TAB>NAME<TAB>MODEL<TAB>VERIFIED` (`receiver-lost<TAB>ID` when it leaves),
//! and send to the one whose ID the app writes into PATH (written whole, then renamed into place).
//! The wait (--wait) still ends the search if nothing is picked by then.
//! --files-socket NAME (Android, Linux): the app hands us the files to send already open, on the
//! abstract Unix socket NAME (see wirdrop::handoff), instead of copying them to paths first.
//! --wake-external: the app sends the AirDrop BLE wake advert itself (Android has no BLE here).
//! --air-in-flight N (Android, Linux): frames on their way to the radio at most before our data
//! waits (LinkConfig::air_in_flight; default 128, 0 = no limit, as before 0.7.8).
//! --no-follow-far (Android, Linux): don't follow the peer into the other 80 MHz (as before 0.8).
//!
//! 옵션: --name NAME (기본: 컴퓨터 이름), --usbfwd PATH, --wintun PATH, --state DIR, --apple-id
//! DIR|none, --channel N, --no-tx-ampdu (상대에게 Block Ack 세션과 A-MPDU 안 씀), --rx-stbc (STBC
//! 수신 알림), --beamformee (상대가 우리 쪽으로 빔포밍), --data-vht NSS/MCS|off (유니캐스트 데이터
//! 속도, 기본 1/5; off는 54 Mbit/s 레거시), --stop-file PATH (이 파일이 생기면 멈춤).
use std::io;
use std::path::PathBuf;
use std::time::{Duration, Instant};

use tokio::sync::mpsc;
#[cfg(windows)]
use wirdrop::FirewallRules;
use wirdrop::airdrop::{self, Offer, Payload, ReceiverEvent, SendEvent};
use wirdrop::{Discovered, Discovery, Identity, Link, LinkConfig, Profile, State};

/// The unicast data rate without --data-vht (NSS/MCS): one stream, 64-QAM 2/3, across the whole
/// channel (234 Mbit/s at 80 MHz), with usbfwd's slower steps for peers heard weakly.
///
/// At 1/2 (87.8 Mbit/s) the phone sent about 7 MB/s with every A-MPDU acknowledged and the air the
/// limit (phone27, phone28 logs). At 2/5 (two streams, 468 Mbit/s) the same video went in 12.8 to
/// 14.3 s, but each time the first send after a pause stalled: the iPad, back on its sparse idle
/// schedule, acknowledged none of the first 127 A-MPDU frames and failed 20 single frames, while
/// at 1/2 no frame failed in three runs (phone29, phone30). At 1/5 (one stream, 234 Mbit/s) all
/// three sends went through, the first after a pause included, at about 18 MB/s once flowing
/// (phone31). At 1/7 (64-QAM 5/6, 292.5 Mbit/s) both sends stalled at 0% with 103 of 249 and 68
/// of 286 A-MPDUs failed at the same signal strength (phone32). An idle receiver may listen on one
/// chain, which a one-stream rate still reaches.
const DATA_VHT: &str = "1/5";

struct Args {
    cmd: String,
    files: Vec<PathBuf>,
    /// The abstract socket the app hands us open files on.
    files_socket: Option<String>,
    name: String,
    usbfwd: PathBuf,
    wintun: PathBuf,
    state: PathBuf,
    apple_id: Option<PathBuf>,
    channel: u8,
    save: PathBuf,
    accept_all: bool,
    to: Option<String>,
    /// The app picks the receiver: its ID appears in this file (see the module docs).
    pick_file: Option<PathBuf>,
    wait: u64,
    stop_file: Option<PathBuf>,
    /// usbfwd takes the adapter's usbfs fd from our stdin (Android).
    fd_stdin: bool,
    tx_ampdu: bool,
    /// Move our channel to where the peer sending to us spends its slots (Tuning::roam).
    roam: bool,
    /// Follow the peer into the other 80 MHz too (Tuning::follow_far), where the default allows.
    follow_far: bool,
    rx_stbc: bool,
    beamformee: bool,
    data_vht: Option<String>,
    /// The app sends the BLE wake advert itself (Android): don't try to, and knock as if we did.
    wake_external: bool,
    air_in_flight: Option<u64>,
}

fn bad(msg: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg.into())
}

/// 있는 첫 후보, 없으면 첫 후보.
fn pick(candidates: &[Option<PathBuf>]) -> PathBuf {
    let c: Vec<&PathBuf> = candidates.iter().flatten().collect();
    c.iter().find(|p| p.is_file()).or(c.first()).map(|p| p.to_path_buf()).unwrap_or_default()
}

fn parse() -> io::Result<Args> {
    let beside = |f: &str| std::env::current_exe().ok().map(|e| e.with_file_name(f));
    let mut a = Args {
        cmd: String::new(),
        files: Vec::new(),
        files_socket: None,
        name: std::env::var("COMPUTERNAME").unwrap_or_else(|_| if cfg!(windows) { "Windows PC" } else { "Android" }.into()),
        usbfwd: pick(&[beside(if cfg!(windows) { "usbfwd.exe" } else { "usbfwd" })]),
        wintun: pick(&[beside("wintun.dll")]),
        state: State::default_dir().unwrap_or_default(),
        apple_id: wirdrop::default_apple_id_dir(),
        channel: 149,
        save: std::env::var_os("USERPROFILE")
            .map(|p| PathBuf::from(p).join(r"Downloads\AirDrop"))
            .unwrap_or_default(),
        accept_all: false,
        to: None,
        pick_file: None,
        wait: 60,
        stop_file: None,
        fd_stdin: false,
        tx_ampdu: true,
        roam: true,
        follow_far: true,
        rx_stbc: false,
        beamformee: false,
        data_vht: None,
        wake_external: false,
        air_in_flight: None,
    };
    let mut it = std::env::args().skip(1);
    while let Some(arg) = it.next() {
        let mut value = || it.next().ok_or_else(|| bad(format!("{arg} needs a value")));
        match arg.as_str() {
            "--name" => a.name = value()?,
            "--usbfwd" => a.usbfwd = value()?.into(),
            "--wintun" => a.wintun = value()?.into(),
            "--state" => a.state = value()?.into(),
            "--apple-id" => {
                let v = value()?;
                a.apple_id = (v != "none").then(|| v.into());
            }
            "--channel" => a.channel = value()?.parse().map_err(|_| bad("--channel N"))?,
            "--save" => a.save = value()?.into(),
            "--accept-all" => a.accept_all = true,
            "--to" => a.to = Some(value()?),
            "--pick-file" => a.pick_file = Some(value()?.into()),
            "--wait" => a.wait = value()?.parse().map_err(|_| bad("--wait SECS"))?,
            "--stop-file" => a.stop_file = Some(value()?.into()),
            "--fd-stdin" => a.fd_stdin = true,
            "--no-roam" => a.roam = false,
            "--no-follow-far" => a.follow_far = false,
            "--tx-ampdu" => a.tx_ampdu = true,
            "--no-tx-ampdu" => a.tx_ampdu = false,
            "--rx-stbc" => a.rx_stbc = true,
            "--beamformee" => a.beamformee = true,
            "--data-vht" => a.data_vht = Some(value()?),
            "--wake-external" => a.wake_external = true,
            "--files-socket" => a.files_socket = Some(value()?),
            "--air-in-flight" => a.air_in_flight = Some(value()?.parse().map_err(|_| bad("--air-in-flight N"))?),
            s if s.starts_with("--") => return Err(bad(format!("unknown option {s}"))),
            s if a.cmd.is_empty() => a.cmd = s.to_string(),
            s => a.files.push(s.into()),
        }
    }
    if a.state.as_os_str().is_empty() {
        return Err(bad("give --state DIR (no LOCALAPPDATA here)"));
    }
    if a.save.as_os_str().is_empty() {
        return Err(bad("give --save DIR"));
    }
    if a.fd_stdin && a.cmd == "receive" && !a.accept_all {
        return Err(bad("--fd-stdin needs --accept-all: stdin is the adapter, not a terminal"));
    }
    match a.cmd.as_str() {
        "receive" => {}
        "send" if !a.files.is_empty() || a.files_socket.is_some() => {}
        _ => {
            return Err(bad(
                "usage: wirdrop-cli receive [--save DIR] [--accept-all] | wirdrop-cli send FILE... [--to NAME | --pick-file PATH]",
            ));
        }
    }
    Ok(a)
}

#[tokio::main]
async fn main() -> io::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()))
        .with_ansi(false)
        .with_writer(std::io::stderr)
        .init();
    let args = parse()?;
    // Before the link: the app waits for us to take them.
    let open = open_files(&args)?;
    let state = State::open(&args.state)?;
    let identity = Identity::load(args.apple_id.as_deref(), state.dir())?;
    let profile = Profile::new(&args.name, state.service_id()?);
    #[cfg(windows)]
    let _firewall = FirewallRules::allow_current_exe(airdrop::PORT)?;
    #[cfg(windows)]
    let mut config = LinkConfig::usb(&args.name, state.awdl_mac()?, &args.usbfwd, &args.wintun);
    #[cfg(not(windows))]
    let mut config = LinkConfig::usb_in_app(&args.name, state.awdl_mac()?, &args.usbfwd);
    config.usbfwd.fd_on_stdin = args.fd_stdin;
    config.connections_file = Some(state.dir().join("tcp-connections.txt"));
    if let Some(n) = args.air_in_flight {
        config.air_in_flight = n;
    }
    config.channel = args.channel;
    config.tuning.tx_ampdu = args.tx_ampdu;
    config.tuning.roam = args.roam;
    config.tuning.follow_far &= args.follow_far;
    config.tuning.rx_stbc = args.rx_stbc;
    config.tuning.beamformee = args.beamformee;
    // Unicast data at a VHT rate across the whole 80 MHz, as the pure TCP ACKs already go. Left
    // unset, it went out as 54 Mbit/s legacy OFDM on the primary 20 MHz only, retried at that rate:
    // an iPad close by missed half our TLS and HTTP answers (9 of 18 sampled frames failed) while
    // it heard every ACK, and gave up on us; at VHT 1/2 it found us and took the file (phone10,
    // phone11 logs). `--data-vht off` brings the legacy rate back.
    config.usbfwd.data_vht = Some(args.data_vht.clone().unwrap_or_else(|| DATA_VHT.into()));
    let started = Instant::now();
    let mut link = tokio::task::spawn_blocking(move || Link::start(config))
        .await
        .map_err(io::Error::other)??;
    println!(
        "link up in {:.0} s: {} (Apple ID identity: {})",
        started.elapsed().as_secs_f64(),
        args.name,
        identity.is_apple_id()
    );
    let result = if args.cmd == "receive" {
        receive(&args, &mut link, &identity, &profile).await
    } else {
        send(&args, open, &mut link, &identity, &profile).await
    };
    if let Err(e) = &result {
        println!("error: {e}");
    }
    // Whatever happens below, end within a few seconds: after a stopped upload several senders
    // stayed running on the phone until Android force-stopped the app.
    let code = i32::from(result.is_err());
    std::thread::spawn(move || {
        std::thread::sleep(SHUTDOWN_LIMIT);
        println!("shutdown took over {} s; exiting", SHUTDOWN_LIMIT.as_secs());
        std::process::exit(code);
    });
    // Tell peers that our connections are over (a reset each) while the link can still carry it.
    let open = link.reset_connections(Duration::from_millis(500)).await;
    if open > 0 {
        println!("reset {open} open connection(s)");
    }
    tokio::task::spawn_blocking(move || link.stop()).await.map_err(io::Error::other)?;
    println!("link down");
    result
}

/// How long stopping may take before the process exits anyway.
const SHUTDOWN_LIMIT: Duration = Duration::from_secs(5);

fn stop_requested(args: &Args) -> bool {
    args.stop_file.as_deref().is_some_and(|p| p.exists())
}

/// The ID the app wrote into --pick-file, once it is there; the file is removed, so a pick that
/// names a receiver gone by then can be followed by another.
fn picked(args: &Args) -> Option<String> {
    let p = args.pick_file.as_deref()?;
    let id = std::fs::read_to_string(p).ok()?;
    let _ = std::fs::remove_file(p);
    Some(id.trim().to_string())
}

/// Tabs and line breaks out, so each field stays one field of one line.
fn one_line(s: &str) -> String {
    s.replace(['\t', '\r', '\n'], " ")
}

/// A receiver for the app to list: `receiver`, ID (its mDNS instance), name, model, verified.
fn receiver_line(t: &airdrop::Target) -> String {
    format!(
        "receiver\t{}\t{}\t{}\t{}",
        one_line(&t.service.instance),
        one_line(&t.name),
        one_line(t.model.as_deref().unwrap_or("")),
        t.verified
    )
}

fn offer_summary(offer: &Offer) -> (String, u64) {
    match offer {
        Offer::Files(files) => {
            let total = files.iter().filter_map(|f| f.size).sum();
            let names: Vec<&str> = files.iter().map(|f| f.name.as_str()).collect();
            (names.join(", "), total)
        }
        Offer::Urls(urls) => (urls.join(", "), 0),
    }
}

async fn receive(args: &Args, link: &mut Link, identity: &Identity, profile: &Profile) -> io::Result<()> {
    let (receiving, mut events) = airdrop::receive(link.interface(), identity, profile, &args.save).await?;
    println!(
        "ready: receiving as {} on {} into {}",
        profile.name,
        receiving.addr(),
        args.save.display()
    );
    let mut peers = link.peers();
    let mut transfers = std::collections::HashMap::new();
    let mut tick = tokio::time::interval(Duration::from_millis(500));
    loop {
        tokio::select! {
            event = events.recv() => match event {
                None => break,
                Some(ReceiverEvent::Request(request)) => {
                    let (names, total) = offer_summary(&request.ask.offer);
                    println!(
                        "request {}: {} ({}) offers {names}, {:.2} MB",
                        request.id,
                        request.ask.sender_computer_name,
                        request.ask.sender_model_name,
                        total as f64 / 1e6
                    );
                    let accept = args.accept_all || ask_yes_no().await;
                    transfers.insert(request.id, (Instant::now(), total));
                    if accept { request.accept() } else { request.decline() }
                }
                Some(ReceiverEvent::Received { id, paths }) => {
                    let (at, total) = transfers.remove(&id).unwrap_or((Instant::now(), 0));
                    let secs = at.elapsed().as_secs_f64();
                    println!(
                        "received {id}: {} file(s), {:.2} MB in {secs:.1} s ({:.1} Mbit/s)",
                        paths.len(),
                        total as f64 / 1e6,
                        total as f64 * 8.0 / 1e6 / secs.max(0.001)
                    );
                    for p in paths {
                        println!("  {}", p.display());
                    }
                }
                Some(ReceiverEvent::Failed { id, reason }) => println!("failed {id}: {reason}"),
                Some(ReceiverEvent::Progress { .. }) => {}
                Some(ReceiverEvent::Withdrawn { id }) => println!("withdrawn {id}"),
                Some(ReceiverEvent::Urls { id, urls }) => println!("urls {id}: {urls:?}"),
                Some(ReceiverEvent::Discovered { peer, .. }) => println!("discovered by {peer}"),
            },
            changed = peers.changed() => {
                if changed.is_err() { break; }
                let list: Vec<String> = peers.borrow().iter().map(|p| format!("{} ({:?} dBm)", p.name, p.rssi)).collect();
                println!("AWDL peers: [{}]", list.join(", "));
            }
            _ = tick.tick() => {
                if stop_requested(args) { break; }
                if let Some(why) = link.check() { return Err(io::Error::other(why)); }
            }
            _ = tokio::signal::ctrl_c() => break,
        }
    }
    Ok(())
}

async fn ask_yes_no() -> bool {
    println!("accept? [y/N]");
    tokio::task::spawn_blocking(|| {
        let mut line = String::new();
        std::io::stdin().read_line(&mut line).is_ok() && line.trim().eq_ignore_ascii_case("y")
    })
    .await
    .unwrap_or(false)
}

/// Files the app handed us open, under the names they arrive as.
type OpenFiles = Vec<(String, std::sync::Arc<std::fs::File>)>;

/// The files the app handed us open (--files-socket), each listed with its size.
fn open_files(args: &Args) -> io::Result<Option<OpenFiles>> {
    let Some(socket) = &args.files_socket else {
        return Ok(None);
    };
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        let files = wirdrop::handoff::receive_files(socket)?;
        for (name, file) in &files {
            let size = file.metadata()?.len();
            println!("to send: {name} ({:.2} MB)", size as f64 / 1e6);
        }
        Ok(Some(files))
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = socket;
        Err(bad("--files-socket is for Android and Linux"))
    }
}

async fn send(args: &Args, open: Option<OpenFiles>, link: &mut Link, identity: &Identity, profile: &Profile) -> io::Result<()> {
    let mut discovery = Discovery::start(link.interface(), identity, profile, !args.wake_external).await?;
    if args.wake_external {
        discovery.set_external_wake(true);
    }
    // Phones the advert woke but that don't answer mDNS: /Discover to each AWDL peer.
    discovery.knock_peers(link.peers());
    println!("looking for receivers ({} s)", args.wait);
    let deadline = tokio::time::Instant::now() + Duration::from_secs(args.wait);
    // With --pick-file, the receivers found so far, by mDNS instance, for the app to pick from.
    let mut found: Vec<airdrop::Target> = Vec::new();
    if let Some(p) = &args.pick_file {
        let _ = std::fs::remove_file(p);
    }
    let target = loop {
        tokio::select! {
            event = discovery.next() => match event {
                Some(Discovered::Found(t)) => {
                    println!("found {} ({:?}, verified: {}) at {}", t.name, t.model, t.verified, t.addr);
                    if args.pick_file.is_some() {
                        println!("{}", receiver_line(&t));
                        found.retain(|f| f.service.instance != t.service.instance);
                        found.push(t.clone());
                    }
                    let auto = args.to.as_ref().map_or(args.pick_file.is_none(), |n| t.name.eq_ignore_ascii_case(n));
                    if auto {
                        break t;
                    }
                }
                Some(Discovered::Lost(instance)) => {
                    println!("lost {instance}");
                    if args.pick_file.is_some() && found.iter().any(|f| f.service.instance == instance) {
                        found.retain(|f| f.service.instance != instance);
                        println!("receiver-lost\t{}", one_line(&instance));
                    }
                }
                None => return Err(io::Error::other("browsing stopped")),
            },
            _ = tokio::time::sleep_until(deadline) => {
                return Err(io::Error::new(io::ErrorKind::TimedOut, "no receiver found"));
            }
            _ = tokio::time::sleep(Duration::from_millis(500)) => {
                if stop_requested(args) { return Ok(()); }
                if let Some(why) = link.check() { return Err(io::Error::other(why)); }
                if let Some(id) = picked(args) {
                    match found.iter().find(|f| one_line(&f.service.instance) == id) {
                        Some(t) => {
                            println!("sending to {}", t.name);
                            break t.clone();
                        }
                        None => println!("that receiver is no longer there; pick another"),
                    }
                }
            }
        }
    };
    let (tx, mut rx) = mpsc::unbounded_channel();
    let t0 = Instant::now();
    let printer = tokio::spawn(async move {
        let mut next = 0.0;
        while let Some(event) = rx.recv().await {
            match event {
                SendEvent::Asking => {}
                SendEvent::Accepted => println!("accepted after {:.1} s", t0.elapsed().as_secs_f64()),
                SendEvent::Progress(p) => {
                    let done = p.sent as f64 / p.total.max(1) as f64;
                    if done >= next {
                        println!(
                            "sent {:.0}% ({:.2} MB) at {:.1} s",
                            done * 100.0,
                            p.sent as f64 / 1e6,
                            t0.elapsed().as_secs_f64()
                        );
                        next = (done * 10.0).floor() / 10.0 + 0.1;
                    }
                }
            }
        }
    });
    let payload = match open {
        Some(files) => Payload::Open(files),
        None => Payload::Files(args.files.clone()),
    };
    let send = discovery.send(&target, &payload, Some(tx));
    tokio::pin!(send);
    // 멈춤 파일과 끊긴 링크도 올리기를 끝냅니다.
    let outcome = loop {
        tokio::select! {
            r = &mut send => break r?,
            _ = tokio::time::sleep(Duration::from_millis(500)) => {
                if stop_requested(args) {
                    println!("stopped during the upload");
                    return Ok(());
                }
                if let Some(why) = link.check() {
                    return Err(io::Error::other(why));
                }
            }
        }
    };
    let _ = printer.await;
    println!("outcome: {outcome:?} after {:.1} s", t0.elapsed().as_secs_f64());
    Ok(())
}
