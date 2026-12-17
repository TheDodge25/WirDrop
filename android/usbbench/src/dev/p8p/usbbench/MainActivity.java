package dev.p8p.usbbench;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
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
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Test app for WirDrop on Android with a USB Wi-Fi adapter.
 *
 * - Hop test: hopbench (the radio crate's receive-only hop timer).
 * - Receive AirDrop: the whole stack. wirdrop-cli (packaged as libwirdrop.so) runs the AWDL link
 *   and an AirDrop receiver on a TCP/IP stack inside the process, and starts usbfwd
 *   (libusbfwd.so), the adapter's driver, which takes the adapter's usbfs fd from its stdin.
 *   Requests are accepted automatically; files go to Android/data/dev.p8p.usbbench/files/AirDrop/.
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

    private enum Job { HOPS, HOPS_SPIN, AIRDROP }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView log;
    private ScrollView scroll;
    private EditText args;
    private Button run;
    private Button runSpin;
    private Button receive;
    private Button receive44;
    private EditText airdropOpts;
    private volatile int channel = 149;
    private Button stop;
    private volatile boolean running;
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
        receive.setOnClickListener(v -> {
            channel = 149;
            begin(Job.AIRDROP);
        });
        // Test: sit on 44 (80 MHz, 36-48), where an iPhone or iPad spends the slots it gives its
        // Wi-Fi network, instead of 149.
        receive44 = new Button(this);
        receive44.setText("Receive AirDrop on channel 44 (speed test)");
        receive44.setOnClickListener(v -> {
            channel = 44;
            begin(Job.AIRDROP);
        });
        airdropOpts = new EditText(this);
        airdropOpts.setHint("extra AirDrop options (optional)");
        airdropOpts.setTextSize(13);
        stop = new Button(this);
        stop.setText("Stop receiving");
        stop.setEnabled(false);
        stop.setOnClickListener(v -> stopReceiving());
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
        root.addView(receive44);
        root.addView(stop);
        root.addView(airdropOpts);
        root.addView(args);
        root.addView(run);
        root.addView(runSpin);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        registerReceiver(permission, new IntentFilter(ACTION_PERMISSION), Context.RECEIVER_NOT_EXPORTED);
        UsbDevice d = find();
        say(d == null ? "Plug in the adapter (USB-C OTG), then tap a button."
                : "Adapter found: " + String.format(Locale.ROOT, "%04x:%04x", d.getVendorId(), d.getProductId()));
    }

    @Override
    protected void onDestroy() {
        stopReceiving();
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

    private void stopReceiving() {
        if (running && job == Job.AIRDROP) {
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

    private List<String> command() {
        String lib = getApplicationInfo().nativeLibraryDir;
        List<String> cmd = new ArrayList<>();
        if (job == Job.AIRDROP) {
            File save = new File(getExternalFilesDir(null), "AirDrop");
            cmd.addAll(Arrays.asList(lib + "/libwirdrop.so", "receive", "--accept-all", "--fd-stdin",
                    "--usbfwd", lib + "/libusbfwd.so",
                    "--state", new File(getFilesDir(), "state").getAbsolutePath(),
                    "--save", save.getAbsolutePath(),
                    "--name", Build.MODEL,
                    "--stop-file", stopFile().getAbsolutePath(),
                    "--channel", Integer.toString(channel)));
            String extra = airdropOpts.getText().toString().trim();
            if (!extra.isEmpty()) cmd.addAll(Arrays.asList(extra.split("\\s+")));
        } else {
            cmd.add(lib + "/libhopbench.so");
            cmd.addAll(Arrays.asList(args.getText().toString().trim().split("\\s+")));
            if (job == Job.HOPS_SPIN) cmd.add("--spin");
            cmd.add("--fd");
            cmd.add("0");
        }
        return cmd;
    }

    private void runJob(UsbDevice d) {
        UsbManager m = getSystemService(UsbManager.class);
        UsbDeviceConnection conn = m.openDevice(d);
        if (conn == null) {
            say("Couldn't open the adapter.");
            setRunning(false);
            return;
        }
        boolean airdrop = job == Job.AIRDROP;
        if (airdrop) {
            stopFile().delete();
            ui.post(() -> getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File out = new File(getExternalFilesDir(null), (airdrop ? "airdrop-" : "hopbench-") + stamp + ".txt");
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
                    pb.environment().put("RUST_LOG", "info");
                    p = pb.start();
                } finally {
                    Os.dup2(devnull, 0);
                    Os.close(devnull);
                }
            }
            if (airdrop) say("Starting the radio and AirDrop (a few seconds)...");
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    w.write(line + "\n");
                    w.flush();
                    say(line);
                }
            }
            String end = "exit " + p.waitFor();
            w.write(end + "\n");
            say(end + ". Log saved to " + out.getAbsolutePath());
        } catch (Exception e) {
            say("error: " + e);
            if (p != null) p.destroy();
        } finally {
            conn.close();
            if (airdrop) ui.post(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            setRunning(false);
        }
    }

    private void setRunning(boolean r) {
        running = r;
        boolean airdrop = job == Job.AIRDROP;
        ui.post(() -> {
            run.setEnabled(!r);
            runSpin.setEnabled(!r);
            receive.setEnabled(!r);
            receive44.setEnabled(!r);
            stop.setEnabled(r && airdrop);
        });
    }

    private void say(String s) {
        ui.post(() -> {
            log.append(s + "\n");
            scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }
}
