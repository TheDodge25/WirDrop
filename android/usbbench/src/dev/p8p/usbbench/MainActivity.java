package dev.p8p.usbbench;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.text.TextUtils;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Test app for WirDrop on Android with a USB Wi-Fi adapter.
 *
 * - Hop test: hopbench (the radio crate's receive-only hop timer).
 * - Receive AirDrop: the whole stack. wirdrop-cli (packaged as libwirdrop.so) runs the AWDL link
 *   and an AirDrop receiver on a TCP/IP stack inside the process, and starts usbfwd
 *   (libusbfwd.so), the adapter's driver, which takes the adapter's usbfs fd from its stdin.
 *   Requests are accepted automatically; files go to Android/data/dev.p8p.usbbench/files/AirDrop/.
 * - Send: files picked here or shared to this app from any other (Android's share menu) go to the
 *   AirDrop receiver tapped in the list of those found (the engine's --pick-file), or to the one
 *   named with --to NAME in the options box. While it looks, this app sends the AirDrop BLE advert
 *   that wakes nearby Apple devices (the engine has no Bluetooth here).
 *
 * Android gives an app a usbfs file descriptor for a device once the user allows access. A child
 * process doesn't inherit an app's descriptors (ProcessBuilder closes all but 0-2), so the fd is
 * put on this process's stdin (normally /dev/null) just long enough to start the child with stdin
 * inherited, and the child is told to use fd 0. Output goes to the screen and to
 * Android/data/dev.p8p.usbbench/files/ for adb pull.
 */
public class MainActivity extends Activity {
    private static final String ACTION_PERMISSION = "dev.p8p.usbbench.USB_PERMISSION";
    private static final int[][] ADAPTERS = {{0x2357, 0x012e}};
    private static final String DEFAULT_ARGS = "--channels 44,149 --bw 80 --hops 100 --dwell-ms 50 --mode full,fast,lean,lean+xtal,lean+rxpsel,lean+igi,lean+cck --interleave --dump";

    private enum Job { HOPS, HOPS_SPIN, AIRDROP, SEND }

    private static final int PICK_FILES = 1;
    private static final int ASK_BLUETOOTH = 2;
    /** Apple's Bluetooth company ID, the key of the AirDrop advert's manufacturer data. */
    private static final int APPLE = 0x004c;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView log;
    private TextView hopLabel;
    private ScrollView scroll;
    private EditText args;
    private Button run;
    private Button runSpin;
    private Button receive;
    private EditText airdropOpts;
    private Button stop;
    private Button send;
    /** The receivers the engine has found, one button each, while a send waits for a pick. */
    private LinearLayout receivers;
    private TextView receiversLabel;
    /** The receivers' buttons by the engine's ID for them (UI thread only). */
    private final java.util.Map<String, Button> receiverButtons = new java.util.LinkedHashMap<>();
    /** The files of the next or current send, open: the engine takes them from us (handOver). */
    private final List<Outgoing> outgoing = new ArrayList<>();
    /** Lines in the log on screen, which keeps the last LOG_LINES (the file keeps them all). */
    private int logLines;
    private static final int LOG_LINES = 400;
    private BluetoothLeAdvertiser advertiser;
    private AdvertiseCallback advertising;
    private volatile boolean running;
    /**
     * The engine process now running, whichever window of the app started it. Sharing a file
     * from another app opens a new window, which knew nothing of a transfer the first one ran:
     * two engines then drove the one adapter.
     */
    private static Process current;
    private volatile Job job = Job.HOPS;

    private final BroadcastReceiver permission = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
            if (d != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                say("USB access allowed.");
                start(d);
            } else {
                say("USB access was not allowed.");
                setRunning(false);
            }
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        // targetSdk 35+ draws edge to edge: keep the buttons clear of the status bar, the camera
        // cutout and the navigation bar (and the keyboard, while the arguments box is edited).
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets s = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            v.setPadding(pad + s.left, pad + s.top, pad + s.right, pad + s.bottom);
            return WindowInsets.CONSUMED;
        });
        receive = new Button(this);
        receive.setText("Receive AirDrop (keep this screen open)");
        // Starts on 149 and moves to where the sender spends its time (its Wi-Fi network's
        // channel, when that's 36-48 or 149-161).
        receive.setOnClickListener(v -> begin(Job.AIRDROP));
        airdropOpts = new EditText(this);
        airdropOpts.setHint("AirDrop options (optional), e.g. --to \"iPad name\" or --no-roam");
        airdropOpts.setTextSize(13);
        send = new Button(this);
        send.setText("Send files to an Apple device...");
        send.setOnClickListener(v -> pickFiles());
        stop = new Button(this);
        stop.setText("Stop");
        stop.setEnabled(false);
        stop.setOnClickListener(v -> stopReceiving());
        receivers = new LinearLayout(this);
        receivers.setOrientation(LinearLayout.VERTICAL);
        receivers.setVisibility(android.view.View.GONE);
        receiversLabel = new TextView(this);
        receiversLabel.setTextSize(14);
        receivers.addView(receiversLabel);
        hopLabel = new TextView(this);
        hopLabel.setText("Hop test only (not used by Receive AirDrop):");
        hopLabel.setTextSize(12);
        args = new EditText(this);
        args.setText(DEFAULT_ARGS);
        args.setTextSize(13);
        run = new Button(this);
        run.setText("Run hop test (receive only)");
        run.setOnClickListener(v -> begin(Job.HOPS));
        runSpin = new Button(this);
        runSpin.setText("Run again, busy-waiting between hops (--spin)");
        runSpin.setOnClickListener(v -> begin(Job.HOPS_SPIN));
        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(log);
        root.addView(receive);
        root.addView(send);
        root.addView(stop);
        root.addView(receivers);
        root.addView(airdropOpts);
        root.addView(hopLabel);
        root.addView(args);
        root.addView(run);
        root.addView(runSpin);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        registerReceiver(permission, new IntentFilter(ACTION_PERMISSION), Context.RECEIVER_NOT_EXPORTED);
        UsbDevice d = find();
        say(d == null ? "Plug in the adapter (USB-C OTG), then tap a button."
                : "Adapter found: " + String.format(Locale.ROOT, "%04x:%04x", d.getVendorId(), d.getProductId()));
        shared(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        shared(i);
    }

    /** Files shared to us from another app's share menu: send them. */
    private void shared(Intent i) {
        if (i == null) return;
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(i.getAction())) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            ArrayList<Uri> us = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (us != null) uris.addAll(us);
        } else {
            return;
        }
        // Handled once: not again when the activity is recreated.
        i.setAction(Intent.ACTION_MAIN);
        if (uris.isEmpty()) {
            say("Only files can be sent for now, not text or links.");
            return;
        }
        sendUris(uris);
    }

    private void pickFiles() {
        if (running) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, PICK_FILES);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_FILES || res != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int k = 0; k < data.getClipData().getItemCount(); k++) uris.add(data.getClipData().getItemAt(k).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (!uris.isEmpty()) sendUris(uris);
    }

    /** A file to send: the name it arrives as, and the file, open for reading. */
    private static final class Outgoing {
        final String name;
        final ParcelFileDescriptor file;

        Outgoing(String name, ParcelFileDescriptor file) {
            this.name = name;
            this.file = file;
        }
    }

    /**
     * Opens the files and sends them. The engine reads them through what we opened, so nothing
     * is copied first (a 2.3 GB video took 10 s, with nothing on screen) unless a file isn't a
     * plain file (one streamed from the cloud, say).
     */
    private void sendUris(List<Uri> uris) {
        if (running) {
            say("Busy: stop first, then send.");
            return;
        }
        setRunning(true);
        new Thread(() -> {
            File dir = new File(getCacheDir(), "outgoing");
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) f.delete();
            List<Outgoing> files = new ArrayList<>();
            List<String> names = new ArrayList<>();
            try {
                for (Uri u : uris) {
                    String name = uniqueName(names, displayName(u));
                    names.add(name);
                    ParcelFileDescriptor f = getContentResolver().openFileDescriptor(u, "r");
                    if (f == null) throw new java.io.IOException("can't open " + u);
                    if (f.getStatSize() < 0) {
                        f.close();
                        f = copied(u, new File(dir, name));
                    }
                    files.add(new Outgoing(name, f));
                }
            } catch (Exception e) {
                closeAll(files);
                say("Couldn't read the files: " + e);
                setRunning(false);
                return;
            }
            ui.post(() -> {
                synchronized (outgoing) {
                    closeAll(outgoing);
                    outgoing.addAll(files);
                }
                setRunning(false);
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) {
                    begin(Job.SEND);
                } else {
                    say("Asking for Bluetooth (Nearby devices) access, to wake Apple devices...");
                    requestPermissions(new String[]{Manifest.permission.BLUETOOTH_ADVERTISE}, ASK_BLUETOOTH);
                }
            });
        }, "open").start();
    }

    /** Copies what u holds into f, saying how far it got, and opens the copy. */
    private ParcelFileDescriptor copied(Uri u, File f) throws java.io.IOException {
        f.getParentFile().mkdirs();
        say("Copying " + f.getName() + " first (it isn't a plain file)...");
        long done = 0, shown = 0;
        try (InputStream in = getContentResolver().openInputStream(u);
             OutputStream out = new FileOutputStream(f)) {
            if (in == null) throw new java.io.IOException("can't open " + u);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (done - shown >= 200_000_000L) {
                    shown = done;
                    say(String.format(Locale.ROOT, "  %.0f MB copied", done / 1e6));
                }
            }
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /** Closes and forgets the files in list. */
    private static void closeAll(List<Outgoing> list) {
        for (Outgoing o : list) {
            try {
                o.file.close();
            } catch (java.io.IOException ignored) {
            }
        }
        list.clear();
    }

    /**
     * Gives the engine the files to send, open, on the socket it connects to (see
     * wirdrop::handoff): "WDF1", the number of files, and each one's name, with their
     * descriptors attached. Only a process of ours may take them.
     */
    private void handOver(LocalServerSocket server, List<Outgoing> files, AtomicBoolean ended) {
        try (LocalSocket s = server.accept()) {
            // The job ended without the engine asking (and woke us up to say so).
            if (ended.get()) return;
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid()) {
                say("Something other than the engine asked for the files; not sending them.");
                return;
            }
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream d = new java.io.DataOutputStream(b);
            d.writeBytes("WDF1");
            d.writeInt(files.size());
            FileDescriptor[] fds = new FileDescriptor[files.size()];
            for (int k = 0; k < files.size(); k++) {
                byte[] name = files.get(k).name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                d.writeInt(name.length);
                d.write(name);
                fds[k] = files.get(k).file.getFileDescriptor();
            }
            s.setFileDescriptorsForSend(fds);
            // The descriptors travel with the message, which stays for the engine to read
            // after we close our end.
            OutputStream out = s.getOutputStream();
            out.write(b.toByteArray());
            out.flush();
        } catch (java.io.IOException e) {
            if (!ended.get()) say("Couldn't hand the files to the engine: " + e);
        }
    }

    /** Ends handOver if the engine never asked: wakes its accept, then closes the socket. */
    private static void endHandOver(LocalServerSocket server, String name, AtomicBoolean ended) {
        ended.set(true);
        try (LocalSocket wake = new LocalSocket()) {
            wake.connect(new LocalSocketAddress(name));
        } catch (java.io.IOException ignored) {
        }
        try {
            server.close();
        } catch (java.io.IOException ignored) {
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req != ASK_BLUETOOTH) return;
        if (grants.length == 0 || grants[0] != PackageManager.PERMISSION_GRANTED) {
            say("No Bluetooth access: only an Apple device whose AirDrop is already awake will be found.");
        }
        begin(Job.SEND);
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                String n = c.getString(0).replaceAll("[/\\\\\\x00]", "_").trim();
                if (!n.isEmpty() && !n.equals(".") && !n.equals("..")) return n;
            }
        } catch (Exception ignored) {
        }
        String last = u.getLastPathSegment();
        return last == null || last.isEmpty() ? "file" : last.replaceAll("[/\\\\\\x00:]", "_");
    }

    /** name, or "name (2)" and so on if taken already holds it. */
    private static String uniqueName(List<String> taken, String name) {
        if (!taken.contains(name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int k = 2; ; k++) {
            String n = base + " (" + k + ")" + ext;
            if (!taken.contains(n)) return n;
        }
    }

    /**
     * Starts the AirDrop BLE advert: Apple's manufacturer data, an AirDrop TLV (type 5, 18 bytes) with
     * a random 3-byte tag and zero contact hashes, which wakes Apple devices in "Everyone" mode
     * (owly-airdrop proto::ble). Every 100 ms, as Apple devices expect.
     */
    private void startWake() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) return;
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter a = bm == null ? null : bm.getAdapter();
        if (a == null || !a.isEnabled()) {
            say("Bluetooth is off: turn it on so Apple devices nearby wake up for AirDrop.");
            return;
        }
        advertiser = a.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            say("This phone can't send a Bluetooth advert right now.");
            return;
        }
        byte[] tag = new byte[3];
        new SecureRandom().nextBytes(tag);
        byte[] payload = {0x05, 0x12, 0x40, tag[0], tag[1], tag[2], 0, 0, 0, 0, 0x03, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .setTimeout(0)
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addManufacturerData(APPLE, payload)
                .build();
        advertising = new AdvertiseCallback() {
            @Override
            public void onStartSuccess(AdvertiseSettings s) {
                say("Bluetooth wake advert on: Apple devices nearby in Everyone mode should turn AirDrop on.");
            }

            @Override
            public void onStartFailure(int code) {
                say("Bluetooth wake advert failed (code " + code + ").");
                advertising = null;
            }
        };
        try {
            advertiser.startAdvertising(settings, data, advertising);
        } catch (SecurityException e) {
            say("Bluetooth wake advert not allowed: " + e.getMessage());
            advertising = null;
        }
    }

    private void stopWake() {
        try {
            if (advertiser != null && advertising != null) advertiser.stopAdvertising(advertising);
        } catch (SecurityException ignored) {
        }
        advertising = null;
    }

    @Override
    protected void onDestroy() {
        // A screen rebuilt for a change the manifest doesn't list carries on with the same engine.
        if (!isChangingConfigurations()) stopReceiving();
        stopWake();
        unregisterReceiver(permission);
        super.onDestroy();
    }

    private UsbDevice find() {
        UsbManager m = getSystemService(UsbManager.class);
        for (UsbDevice d : m.getDeviceList().values()) {
            for (int[] a : ADAPTERS) {
                if (d.getVendorId() == a[0] && d.getProductId() == a[1]) return d;
            }
        }
        return null;
    }

    private File stopFile() {
        return new File(getCacheDir(), "airdrop.stop");
    }

    /** Where a tapped receiver's ID goes for the engine (its --pick-file). */
    private File pickFile() {
        return new File(getCacheDir(), "airdrop.pick");
    }

    /** True when the options name the receiver (--to), so the engine doesn't wait for a pick. */
    private boolean picking() {
        return !splitOptions(airdropOpts.getText().toString()).contains("--to");
    }

    /** Shows the list, empty, while the engine looks. */
    private void showReceivers() {
        clearReceivers();
        receiversLabel.setText("Looking for Apple devices... tap one to send to it.");
        receivers.setVisibility(android.view.View.VISIBLE);
    }

    private void clearReceivers() {
        for (Button b : receiverButtons.values()) receivers.removeView(b);
        receiverButtons.clear();
        receivers.setVisibility(android.view.View.GONE);
    }

    /** A "receiver" line from the engine: ID, name, model, verified, tab-separated. */
    private void addReceiver(String[] f) {
        if (f.length < 3 || receivers.getVisibility() != android.view.View.VISIBLE) return;
        String id = f[1], name = f[2], model = f.length > 3 ? f[3] : "";
        Button b = receiverButtons.get(id);
        if (b == null) {
            b = new Button(this);
            b.setAllCaps(false);
            receiverButtons.put(id, b);
            receivers.addView(b);
            b.setOnClickListener(v -> pickReceiver(id, name));
        }
        b.setText(model.isEmpty() ? name : name + "  (" + model + ")");
    }

    private void removeReceiver(String id) {
        Button b = receiverButtons.remove(id);
        if (b != null) receivers.removeView(b);
    }

    /** Hands the engine the tapped receiver: written whole, then renamed into place. */
    private void pickReceiver(String id, String name) {
        File tmp = new File(getCacheDir(), "airdrop.pick.tmp");
        try (FileWriter w = new FileWriter(tmp)) {
            w.write(id + "\n");
        } catch (java.io.IOException e) {
            say("error: " + e);
            return;
        }
        if (!tmp.renameTo(pickFile())) {
            say("Couldn't pass the choice to the engine.");
            return;
        }
        for (Button b : receiverButtons.values()) b.setEnabled(false);
        receiversLabel.setText("Sending to " + name + "...");
    }

    /** The engine couldn't use the pick (that device left): let another be tapped. */
    private void pickAgain() {
        for (Button b : receiverButtons.values()) b.setEnabled(true);
        receiversLabel.setText("That device is gone. Tap another one.");
    }

    private void stopReceiving() {
        if (running && (job == Job.AIRDROP || job == Job.SEND)) {
            try {
                if (stopFile().createNewFile()) say("Stopping...");
            } catch (Exception e) {
                say("error: " + e);
            }
        }
    }

    private void begin(Job which) {
        if (running) return;
        job = which;
        UsbDevice d = find();
        if (d == null) {
            say("No adapter found. Plug it in and try again.");
            return;
        }
        setRunning(true);
        UsbManager m = getSystemService(UsbManager.class);
        if (m.hasPermission(d)) {
            start(d);
        } else {
            say("Asking for USB access...");
            Intent i = new Intent(ACTION_PERMISSION).setPackage(getPackageName());
            m.requestPermission(d, PendingIntent.getBroadcast(this, 0, i, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
    }

    private void start(UsbDevice d) {
        new Thread(() -> runJob(d), "job").start();
    }

    /** The abstract socket name the engine takes this send's files on (handOver). */
    private String filesSocket = "";

    private List<String> command() {
        String lib = getApplicationInfo().nativeLibraryDir;
        List<String> cmd = new ArrayList<>();
        if (job == Job.SEND) {
            cmd.addAll(Arrays.asList(lib + "/libwirdrop.so", "send", "--files-socket", filesSocket));
            // Picking from the list takes the person time: look for up to 5 minutes then.
            if (picking()) cmd.addAll(Arrays.asList("--pick-file", pickFile().getAbsolutePath()));
            cmd.addAll(Arrays.asList("--fd-stdin", "--wake-external", "--wait", picking() ? "300" : "90",
                    "--usbfwd", lib + "/libusbfwd.so",
                    "--state", new File(getFilesDir(), "state").getAbsolutePath(),
                    "--save", new File(getExternalFilesDir(null), "AirDrop").getAbsolutePath(),
                    "--name", Build.MODEL,
                    "--stop-file", stopFile().getAbsolutePath()));
            String extra = airdropOpts.getText().toString().trim();
            if (!extra.isEmpty()) cmd.addAll(splitOptions(extra));
        } else if (job == Job.AIRDROP) {
            File save = new File(getExternalFilesDir(null), "AirDrop");
            cmd.addAll(Arrays.asList(lib + "/libwirdrop.so", "receive", "--accept-all", "--fd-stdin",
                    "--usbfwd", lib + "/libusbfwd.so",
                    "--state", new File(getFilesDir(), "state").getAbsolutePath(),
                    "--save", save.getAbsolutePath(),
                    "--name", Build.MODEL,
                    "--stop-file", stopFile().getAbsolutePath()));
            String extra = airdropOpts.getText().toString().trim();
            if (!extra.isEmpty()) cmd.addAll(splitOptions(extra));
        } else {
            cmd.add(lib + "/libhopbench.so");
            cmd.addAll(Arrays.asList(args.getText().toString().trim().split("\\s+")));
            if (job == Job.HOPS_SPIN) cmd.add("--spin");
            cmd.add("--fd");
            cmd.add("0");
        }
        return cmd;
    }

    /** Splits options on spaces, keeping "quoted words" (a device name) together. */
    private static List<String> splitOptions(String s) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([^\"]*)\"|(\\S+)").matcher(s);
        while (m.find()) out.add(m.group(1) != null ? m.group(1) : m.group(2));
        return out;
    }

    /** Stops an engine another window left running, and waits for it to let go of the adapter. */
    private void stopPrevious() {
        Process old;
        synchronized (MainActivity.class) {
            old = current;
        }
        if (old == null || !old.isAlive()) return;
        say("Stopping the transfer that is still running first...");
        try {
            stopFile().createNewFile();
            // It ends by itself within seconds of the stop file (5 s at most for its shutdown).
            if (!old.waitFor(10, TimeUnit.SECONDS)) {
                old.destroyForcibly();
                old.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            say("error: " + e);
        }
    }

    private void runJob(UsbDevice d) {
        stopPrevious();
        UsbManager m = getSystemService(UsbManager.class);
        UsbDeviceConnection conn = m.openDevice(d);
        if (conn == null) {
            say("Couldn't open the adapter.");
            setRunning(false);
            return;
        }
        boolean airdrop = job == Job.AIRDROP || job == Job.SEND;
        boolean sending = job == Job.SEND;
        LocalServerSocket server = null;
        AtomicBoolean handOverEnded = new AtomicBoolean();
        if (sending) {
            List<Outgoing> files;
            synchronized (outgoing) {
                files = new ArrayList<>(outgoing);
            }
            if (files.isEmpty()) {
                say("Nothing to send: pick the files again.");
                conn.close();
                setRunning(false);
                return;
            }
            byte[] tag = new byte[16];
            new SecureRandom().nextBytes(tag);
            StringBuilder name = new StringBuilder("wirdrop-files-");
            for (byte t : tag) name.append(String.format(Locale.ROOT, "%02x", t));
            filesSocket = name.toString();
            try {
                server = new LocalServerSocket(filesSocket);
            } catch (java.io.IOException e) {
                say("error: " + e);
                conn.close();
                setRunning(false);
                return;
            }
            LocalServerSocket sv = server;
            new Thread(() -> handOver(sv, files, handOverEnded), "handoff").start();
        }
        boolean listing = sending && picking();
        if (sending) {
            pickFile().delete();
            if (listing) ui.post(this::showReceivers);
        }
        if (airdrop) {
            stopFile().delete();
            ui.post(() -> getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File out = new File(getExternalFilesDir(null), (sending ? "send-" : airdrop ? "airdrop-" : "hopbench-") + stamp + ".txt");
        List<String> cmd = command();
        String cmdLine = "$ " + new File(cmd.get(0)).getName() + " " + String.join(" ", cmd.subList(1, cmd.size()));
        say(cmdLine);
        Process p = null;
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.fromFd(conn.getFileDescriptor());
             FileWriter w = new FileWriter(out)) {
            w.write(cmdLine + "\n");
            FileDescriptor devnull = Os.open("/dev/null", OsConstants.O_RDONLY, 0);
            synchronized (MainActivity.class) {
                Os.dup2(pfd.getFileDescriptor(), 0);
                try {
                    ProcessBuilder pb = new ProcessBuilder(cmd)
                            .redirectInput(ProcessBuilder.Redirect.INHERIT)
                            .redirectErrorStream(true);
                    // The engine's stop file and temporary files go in our cache, not /data/local/tmp.
                    pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
                    // Each AirDrop connection and request, to see why a send from an iPhone fails.
                    pb.environment().put("RUST_LOG", "info,owly_airdrop::driver::receiver=debug,wirdrop::usernet=debug");
                    p = pb.start();
                    current = p;
                } finally {
                    Os.dup2(devnull, 0);
                    Os.close(devnull);
                }
            }
            if (sending) ui.post(this::startWake);
            if (airdrop) say("Starting the radio and AirDrop (a few seconds)...");
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    w.write(line + "\n");
                    w.flush();
                    if (listing && line.startsWith("receiver\t")) {
                        String[] f = line.split("\t", -1);
                        ui.post(() -> addReceiver(f));
                        continue;
                    }
                    if (listing && line.startsWith("receiver-lost\t")) {
                        String id = line.substring("receiver-lost\t".length());
                        ui.post(() -> removeReceiver(id));
                        continue;
                    }
                    if (listing && line.startsWith("that receiver is no longer there")) ui.post(this::pickAgain);
                    // Packet traces go to the file only: on screen they slowed it down.
                    if (!line.contains(" DEBUG ")) say(line);
                }
            }
            String end = "exit " + p.waitFor();
            w.write(end + "\n");
            say(end + ". Log saved to " + out.getAbsolutePath());
        } catch (Exception e) {
            say("error: " + e);
            if (p != null) p.destroy();
        } finally {
            synchronized (MainActivity.class) {
                if (current == p) current = null;
            }
            conn.close();
            if (server != null) {
                endHandOver(server, filesSocket, handOverEnded);
                synchronized (outgoing) {
                    closeAll(outgoing);
                }
            }
            if (sending) ui.post(this::stopWake);
            if (sending) ui.post(this::clearReceivers);
            if (airdrop) ui.post(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            setRunning(false);
        }
    }

    private void setRunning(boolean r) {
        running = r;
        boolean airdrop = job == Job.AIRDROP || job == Job.SEND;
        ui.post(() -> {
            run.setEnabled(!r);
            runSpin.setEnabled(!r);
            receive.setEnabled(!r);
            send.setEnabled(!r);
            stop.setEnabled(r && airdrop);
        });
    }

    private void say(String s) {
        ui.post(() -> {
            log.append(s + "\n");
            // Every line redraws all of it, so keep the last LOG_LINES.
            if (++logLines > LOG_LINES + LOG_LINES / 4) {
                CharSequence t = log.getText();
                int cut = 0;
                for (int k = 0; k < logLines - LOG_LINES; k++) cut = TextUtils.indexOf(t, '\n', cut) + 1;
                log.setText(t.subSequence(cut, t.length()));
                logLines = LOG_LINES;
            }
            scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }
}
