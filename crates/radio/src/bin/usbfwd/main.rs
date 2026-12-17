//! usbfwd: the WinUSB radio relay WirDrop's Windows engine talks to (see win.rs). Windows only;
//! on Linux and Android the radio crate is driven directly (see hopbench).
#[cfg(windows)]
mod win;

fn main() {
    #[cfg(windows)]
    win::main();
    #[cfg(not(windows))]
    {
        eprintln!("usbfwd runs on Windows only");
        std::process::exit(1);
    }
}
