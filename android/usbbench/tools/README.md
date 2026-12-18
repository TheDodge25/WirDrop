# Testing the P8P AirDrop test app from a Windows PC

The app runs everything on the phone: the Wi-Fi adapter (TP-Link Archer T3U Nano) plugs into the
phone with a USB-C OTG adapter. The PC only installs the app and copies logs back, so it needs
nothing but these scripts and Google's adb. Nothing is built on the PC.

1. Put the four files in one folder and run, in PowerShell:

       powershell -ExecutionPolicy Bypass -File .\setup-laptop.ps1 -Root C:\mosey-p8p

   It downloads platform-tools (adb) from Google into C:\mosey-p8p and checks the phone answers.
2. Connect the phone: USB cable with USB debugging on, or Wireless debugging (setup-laptop.ps1
   prints the two adb commands). Accept "Allow debugging?" on the phone.
3. Put the APK (p8p-usbbench-<version>.apk) in C:\mosey-p8p\usbbench and run
   `install-app.ps1` (add `-Sha256 <hash>` to check it).
4. On the phone tap **Receive AirDrop** and keep that screen open. On the iPhone or iPad set
   AirDrop to Everyone for 10 Minutes and share a file to the phone.
5. Run `pull-logs.ps1`: logs and received files land in C:\mosey-p8p\dongle-route\logs.

For Claude to do steps 3 and 5 itself: install the Claude desktop app on this PC, turn on
Settings > Claude Code > Remote Control, and add the C:\mosey-p8p folder.
