package dev.p8p.usbbench;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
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
 * Runs hopbench (the radio crate's receive-only hop timer) against the USB Wi-Fi adapter.
 *
 * Android gives an app a usbfs file descriptor for a device once the user allows access. A child
 * process doesn't inherit an app's descriptors (ProcessBuilder closes all but 0-2), so the fd is
 * put on this process's stdin (normally /dev/null) just long enough to start hopbench with stdin
 * inherited, and hopbench is told to use fd 0. Output goes to the screen and to
 * Android/data/dev.p8p.usbbench/files/ for adb pull.
 */
public class MainActivity extends Activity {
    private static final String ACTION_PERMISSION = "dev.p8p.usbbench.USB_PERMISSION";
    private static final int[][] ADAPTERS = {{0x2357, 0x012e}};
    private static final String DEFAULT_ARGS = "--channels 44,149 --bw 80 --hops 100 --dwell-ms 50 --mode fast,lean,lean+xtal,lean+rxpsel,lean+igi,lean+cck,lean+xtal+rxpsel+igi+cck --prewake-ms 2 --dump";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView log;
    private ScrollView scroll;
    private EditText args;
    private Button run;
    private Button runSpin;
    private volatile boolean running;
    private volatile boolean noPrewake;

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
        root.setPadding(pad, pad * 3, pad, pad);
        args = new EditText(this);
        args.setText(DEFAULT_ARGS);
        args.setTextSize(13);
        run = new Button(this);
        run.setText("Run hop test (receive only)");
        run.setOnClickListener(v -> begin(false));
        runSpin = new Button(this);
        runSpin.setText("Run again without the early wake-up");
        runSpin.setOnClickListener(v -> begin(true));
        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(log);
        root.addView(args);
        root.addView(run);
        root.addView(runSpin);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        registerReceiver(permission, new IntentFilter(ACTION_PERMISSION), Context.RECEIVER_NOT_EXPORTED);
        UsbDevice d = find();
        say(d == null ? "Plug in the adapter (USB-C OTG), then tap Run."
                : "Adapter found: " + String.format(Locale.ROOT, "%04x:%04x", d.getVendorId(), d.getProductId()));
    }

    @Override
    protected void onDestroy() {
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

    private void begin(boolean withoutPrewake) {
        if (running) return;
        noPrewake = withoutPrewake;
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
        new Thread(() -> runBench(d), "hopbench").start();
    }

    private void runBench(UsbDevice d) {
        UsbManager m = getSystemService(UsbManager.class);
        UsbDeviceConnection conn = m.openDevice(d);
        if (conn == null) {
            say("Couldn't open the adapter.");
            setRunning(false);
            return;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File out = new File(getExternalFilesDir(null), "hopbench-" + stamp + ".txt");
        List<String> cmd = new ArrayList<>();
        cmd.add(getApplicationInfo().nativeLibraryDir + "/libhopbench.so");
        cmd.addAll(Arrays.asList(args.getText().toString().trim().split("\\s+")));
        if (noPrewake) {
            cmd.add("--prewake-ms");
            cmd.add("0");
        }
        cmd.add("--fd");
        cmd.add("0");
        say("$ hopbench " + String.join(" ", cmd.subList(1, cmd.size())));
        Process p = null;
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.fromFd(conn.getFileDescriptor());
             FileWriter w = new FileWriter(out)) {
            FileDescriptor devnull = Os.open("/dev/null", OsConstants.O_RDONLY, 0);
            synchronized (MainActivity.class) {
                Os.dup2(pfd.getFileDescriptor(), 0);
                try {
                    p = new ProcessBuilder(cmd)
                            .redirectInput(ProcessBuilder.Redirect.INHERIT)
                            .redirectErrorStream(true)
                            .start();
                } finally {
                    Os.dup2(devnull, 0);
                    Os.close(devnull);
                }
            }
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
            say(end + ". Saved to " + out.getAbsolutePath());
        } catch (Exception e) {
            say("error: " + e);
            if (p != null) p.destroy();
        } finally {
            conn.close();
            setRunning(false);
        }
    }

    private void setRunning(boolean r) {
        running = r;
        ui.post(() -> {
            run.setEnabled(!r);
            runSpin.setEnabled(!r);
        });
    }

    private void say(String s) {
        ui.post(() -> {
            log.append(s + "\n");
            scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }
}
