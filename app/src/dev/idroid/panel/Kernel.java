// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first. Its
 * processes are children of the app's process and share its identity and sandbox. So is
 * the GPU's host (Gpu), started before them where the device has a GPU for it.
 */
final class Kernel {
    private static final String TAG = "iDroid";
    private static final long PANEL_GONE_MS = 5000;  // for a killed system's panel link to close
    /**
     * The port of the running system's panel link; the speaker's is the one after it.
     * PanelLink.PORT, unless another program had that pair when the system was booted (#114).
     */
    static volatile int panelPort = PanelLink.PORT;
    private static Process process;  // the first ikernel process (launchd), if this app process started it

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    /** The directory of the device the app is now (Device): files/ for the phone. */
    static File home(Context c) {
        return Device.current(c).home(c);
    }

    /** Is the firmware's root file system in place (scripts/demo.sh puts it there)? */
    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    /** Boots iOS unless it is running already (from this or an earlier app process). */
    static synchronized State boot(Context c) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        if (process != null && process.isAlive()) return State.RUNNING;
        panelPort = savedPort(c);  // of a system an earlier app process booted
        if (panelAnswers()) return State.RUNNING;
        killAll();  // what is left of a boot that no longer serves the panel
        File home = home(c);
        panelPort = freePorts();
        savePort(c, panelPort);
        HomeReady.forget(c);  // the new system says again when its Home Screen is up
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        cmd.add("--battery-socket");
        cmd.add(BatteryLink.socketPath(c).getPath());
        GuestFiles.install(c, new File(home, "root"));  // the speaker's driver, the app installer, an 8-bit framebuffer
        // Hardware rendering, where the GPU's host starts.
        boolean phone = Device.current(c) == Device.PHONE;
        java.util.List<String> gpu = Gpu.start(c, home);
        cmd.addAll(gpu);
        if (phone && gpu.isEmpty()) {
            // Drawn on the CPU, going Home from an app can abort backboardd ("found !=
            // slist->end ()", push_surface, ogl-context.cpp, under
            // CA::OGL::AsynchronousNode::retain_surface), and SpringBoard starts again. It
            // depends on timing: a Pixel 6 whose shared cache traps on few PAC instructions
            // aborts every time, the same phone kept busy does not. Without Core Animation's
            // asynchronous layers the path is not taken. Like the GPU's options this is a
            // --guest-env: one of ikernel's 16, not given to the programs --only leaves out,
            // and replaced by a later one of the same name in ikernel.args.
            cmd.add("--guest-env");
            cmd.add("CA_DISABLE_ASYNCHRONOUS=1");
        }
        if (panelPort != PanelLink.PORT) {
            cmd.add("--panel-port");
            cmd.add(String.valueOf(panelPort));
        }
        cmd.addAll(lines(new File(home, "ikernel.args")));
        java.util.List<String> program = lines(new File(home, "ikernel.run"));
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        try {
            process = new ProcessBuilder(cmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "ikernel.log"))
                    .start();
            Log.i(TAG, "booted: " + ikernel);
            return State.RUNNING;
        } catch (IOException e) {
            Log.e(TAG, "cannot start ikernel", e);
            return State.FAILED;
        }
    }

    /**
     * For debugging, two files beside the root, absent normally, one argument per line:
     * ikernel.args, options for ikernel (tracing and the like), and ikernel.run, a guest
     * program and its arguments to run instead of launchd (a test, in the app's sandbox).
     * (A third, gpu-host.args, is the GPU's host's: Gpu.)
     */
    static java.util.List<String> lines(File f) {
        java.util.List<String> args = new java.util.ArrayList<>();
        if (!f.exists()) return args;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    /**
     * Makes the app another device: the one that runs is powered off and the choice is kept,
     * both under boot's lock, so a boot asked for meanwhile (an activity that came back while
     * the switch ran) waits and then starts the new device, never the old one again, and
     * never takes the old one's last moments for the new one running.
     */
    static synchronized void switchTo(Context c, Device d) {
        killAll();
        process = null;
        // The processes are ending, not ended: until the old system's panel link is gone a
        // boot would take it for a running system of the new device and start nothing.
        long deadline = android.os.SystemClock.uptimeMillis() + PANEL_GONE_MS;
        while (panelAnswers() && android.os.SystemClock.uptimeMillis() < deadline)
            android.os.SystemClock.sleep(50);
        Device.select(c, d);
    }

    /** Powers the phone off: ends every guest process. */
    static synchronized void shutdown() {
        killAll();
        process = null;
    }

    /**
     * Does a system serve the panel link? A connection alone does not say so: another
     * program may listen on the port (a Frida server's default is 27042, #114), and taken
     * for a running system it left the screen black with nothing booted. A panel sends its
     * power state, 'IDPW', to a client at once (kernel/hostlink.cpp, serve_client).
     */
    private static boolean panelAnswers() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", panelPort), 300);
            s.setSoTimeout(1000);
            byte[] magic = new byte[4];
            new java.io.DataInputStream(s.getInputStream()).readFully(magic);
            return java.nio.ByteBuffer.wrap(magic).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt()
                    == PanelLink.POWER;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The port for a boot's panel link: PanelLink.PORT where it and the one after it (the
     * speaker's) can be bound, else the first such pair after them. The system killAll just
     * ended may hold its sockets a moment longer, so the usual pair is given a second.
     */
    private static int freePorts() {
        long deadline = android.os.SystemClock.uptimeMillis() + 1000;
        while (!canBind(PanelLink.PORT) || !canBind(PanelLink.PORT + 1)) {
            if (android.os.SystemClock.uptimeMillis() < deadline) {
                android.os.SystemClock.sleep(50);
                continue;
            }
            for (int port = PanelLink.PORT + 2; port < PanelLink.PORT + 34; port += 2) {
                if (canBind(port) && canBind(port + 1)) {
                    Log.w(TAG, "another program has port " + PanelLink.PORT + ": the panel link on " + port);
                    return port;
                }
            }
            break;  // none: as before, and ikernel.log says that it cannot listen
        }
        return PanelLink.PORT;
    }

    private static boolean canBind(int port) {
        try (java.net.ServerSocket s = new java.net.ServerSocket()) {
            s.setReuseAddress(true);  // as ikernel binds it (SO_REUSEADDR)
            s.bind(new InetSocketAddress("127.0.0.1", port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The port the device's running system was booted with: kept for a later app process. */
    private static File portFile(Context c) {
        return new File(home(c), "panel.port");
    }

    private static int savedPort(Context c) {
        java.util.List<String> saved = lines(portFile(c));
        try {
            int port = saved.isEmpty() ? PanelLink.PORT : Integer.parseInt(saved.get(0));
            return port > 0 && port < 65535 ? port : PanelLink.PORT;
        } catch (NumberFormatException e) {
            return PanelLink.PORT;
        }
    }

    private static void savePort(Context c, int port) {
        File f = portFile(c);
        if (port == PanelLink.PORT) {
            f.delete();
            return;
        }
        try (java.io.FileWriter w = new java.io.FileWriter(f)) {
            w.write(port + "\n");
        } catch (IOException e) {
            Log.w(TAG, "cannot keep the panel link's port", e);
        }
    }

    /**
     * Every guest process is an ikernel process of this app (others are not visible in
     * /proc); the GPU's host and its helpers go with them.
     */
    /**
     * Ends what a boot left: iOS's processes at once, then the GPU's host with SIGTERM, which it
     * takes as a quiesce, writing its pipeline cache, so the next boot does not compile again what
     * this one did (seconds of stalls on a driver whose creates are slow). A host that has not
     * ended in HOST_EXIT_MS is killed. Not on the main thread: boot's callers run it on their own.
     */
    private static void killAll() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        java.util.List<Integer> hosts = new java.util.ArrayList<>();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe.endsWith("/libikernel.so")) {
                    android.os.Process.killProcess(pid);
                } else if (exe.endsWith("/" + Gpu.HOST)) {
                    hosts.add(pid);
                } else {
                    for (String program : Gpu.PROGRAMS)
                        if (exe.endsWith("/" + program)) android.os.Process.killProcess(pid);
                }
            } catch (ErrnoException x) {
                // not ours, or gone
            }
        }
        for (int pid : hosts) {
            try {
                Os.kill(pid, android.system.OsConstants.SIGTERM);
            } catch (ErrnoException x) {
                // gone
            }
        }
        long deadline = android.os.SystemClock.uptimeMillis() + HOST_EXIT_MS;
        for (int pid : hosts) {
            while (new File("/proc/" + pid).exists() && android.os.SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (new File("/proc/" + pid).exists()) android.os.Process.killProcess(pid);
        }
    }

    /**
     * How long the GPU's host may take to write its caches and end (killAll): past its own quiesce
     * deadline (2.5 s, gpu-host.cpp's exit_on_sigterm), so that a quiesce that takes its whole
     * time still reaches the last write.
     */
    private static final long HOST_EXIT_MS = 3000;
}
