/*
 * Copyright (c) 2026 Bingchen Gong
 * SPDX-License-Identifier: MIT
 *
 * Entry point, run by app_process outside any app:
 *
 *   app_process -Djava.class.path=<dex> /system/bin --nice-name=rish \
 *       rikka.rish.nix.Main [-c CMD | ARGS...]
 *
 * The binder-acquisition dance (broadcast rikka.shizuku.intent.action.REQUEST_BINDER
 * to the Shizuku manager and take the reply on a local Binder) is derived from
 * rikka.shizuku.shell.ShizukuShellLoader in RikkaApps/Shizuku, which is
 * Apache-2.0 rather than MIT.  Changes from that original: the hidden framework
 * calls go through reflection instead of compile-time stubs; the delegation into
 * the installed manager APK's moe.shizuku.manager.shell.Shell is removed (that is
 * the whole point — the buggy client lives there); and the unconditional
 * System.exit(0) after Looper.loop() is gone.
 *
 * Reflection rather than stubs for ServiceManager/IActivityManager is a deliberate
 * trade: IActivityManager.broadcastIntent's arity moves between platform versions,
 * and a reflective lookup turns that from a compile error against the wrong
 * android.jar into a runtime check with a precise message.  Hidden-API
 * enforcement does not apply here because this is not an app process — the same
 * reason upstream's direct calls work.
 *
 * This is the only class that calls System.exit.  Exit codes 120..124 are ours;
 * anything else is the payload's real status.  rish-run already treats 124 as
 * "ran, no status" and 125 as its own staging error, so they do not collide.
 */
package rikka.rish.nix;

import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

import java.io.FileDescriptor;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;

public final class Main {

    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String ACTION_REQUEST_BINDER = "rikka.shizuku.intent.action.REQUEST_BINDER";
    private static final String EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";

    private static final long BINDER_TIMEOUT_MS = 5_000;

    /** Shizuku server major versions this client's pinned protocol was verified against. */
    private static final int[] ACCEPTED_SERVER_VERSIONS = { 13 };

    static final int EXIT_UNAVAILABLE = 120; // Shizuku not running
    static final int EXIT_DENIED = 121;      // permission not granted
    static final int EXIT_PROTOCOL = 122;    // server speaks a different protocol
    static final int EXIT_INTERNAL = 123;    // our own bug / bad arguments

    public static void main(String[] args) {
        int status;
        try {
            status = run(args);
        } catch (Protocol.ProtocolMismatch e) {
            status = fail(EXIT_PROTOCOL, e.getMessage());
        } catch (SecurityException e) {
            status = fail(EXIT_DENIED, "permission denied by Shizuku: " + e.getMessage());
        } catch (Unavailable e) {
            status = fail(EXIT_UNAVAILABLE, e.getMessage());
        } catch (Throwable t) {
            status = fail(EXIT_INTERNAL, describe(t));
        }
        System.exit(status);
    }

    private static int run(String[] args) throws Exception {
        String packageName = System.getenv("RISH_APPLICATION_ID");
        if (packageName == null || packageName.isEmpty()) {
            throw new IllegalStateException(
                    "RISH_APPLICATION_ID is not set; it must name the package Shizuku "
                            + "authorised (the wrapper normally sets it)");
        }

        IBinder binder = requestBinder();
        if (binder == null || !binder.pingBinder()) {
            throw new Unavailable(
                    "Shizuku server is not running, or the connection between "
                            + packageName + " and the Shizuku app is blocked. Start Shizuku, "
                            + "and disable battery optimisation for both apps.");
        }

        Protocol protocol = new Protocol(binder);

        // Attach FIRST.  The server's enforceCallingPermission() gates almost
        // everything on an attached (uid, pid) client record — even getVersion
        // ("Permission Denial: getVersion from pid=N is not an attached client"),
        // so any probe before this point fails.
        Protocol.AppBinder app = new Protocol.AppBinder();
        protocol.attachApplication(app, packageName);
        debug("attached as " + packageName);

        int version = protocol.getVersion();
        debug("server version " + version);
        if (!accepted(version)) {
            throw new Protocol.ProtocolMismatch(
                    "unsupported Shizuku server version " + version
                            + " (this client pinned " + describeAccepted() + ")");
        }

        if (!protocol.checkSelfPermission()) {
            throw new SecurityException(
                    "Shizuku has not authorised " + packageName
                            + "; grant it in the Shizuku app");
        }

        // Everything past the first non-flag argument belongs to the remote shell,
        // so our own flags must be recognised only at the front.
        byte forced = -1;
        int skip = 0;
        while (skip < args.length) {
            if ("--no-tty".equals(args[skip])) {
                forced = 0;
                skip++;
            } else if ("--tty".equals(args[skip])) {
                forced = Tty.ATTY_ALL;
                skip++;
            } else {
                break;
            }
        }
        String[] rest = skip == 0 ? args : java.util.Arrays.copyOfRange(args, skip, args.length);

        Tty.load();
        byte tty = ttyMask(forced);
        debug("tty mask=" + tty + " (native " + (Tty.available() ? "loaded" : "unavailable") + ")");

        String[] argv = toArgv(rest);
        debug("argv=" + java.util.Arrays.toString(argv));

        // Always send a NON-EMPTY env, even though the server discards it unless
        // RISH_PRESERVE_ENV=1.  Sending String[0] makes the server's native
        // argv/env marshalling produce a shell that reads garbage as its script
        // (observed: mksh parsing its own .rodata), so the empty case is evidently
        // not handled there.  Upstream always sends the full environment, which is
        // why it never hits this.
        String[] env = environ();

        return new Session(protocol).run(argv, env, System.getenv("HOME") == null
                ? "/" : System.getenv("HOME"), tty);
    }

    /**
     * Our argv is passed through verbatim, exactly as upstream's Rish.start does.
     *
     * Do NOT prepend the shell: the SERVER supplies /system/bin/sh as argv[0] and
     * appends what we send.  Sending "/system/bin/sh" ourselves yields
     * `sh /system/bin/sh -c ...`, which makes the shell read the sh *binary* as a
     * script — it parses mksh's .rodata and emits a stream of "can't create ...",
     * "syntax error" and stray string-table fragments.  That failure looks like fd
     * corruption and is not; it is just an extra argv[0].
     */
    private static String[] toArgv(String[] args) {
        return args;
    }

    /**
     * Which of our std fds are terminals, and hence whether the server allocates a
     * pty.  `--no-tty` / `RISH_TTY=0` force pipes, which scripts should prefer:
     * even a correct pty is not byte-transparent (ONLCR turns \n into \r\n, input
     * is echoed back into the output stream, ^C becomes SIGINT), so
     * `rish -c 'screencap -p' > x.png` from an interactive terminal would corrupt
     * the PNG in pty mode no matter how correct the pumps are.
     */
    private static byte ttyMask(byte forced) {
        if (forced >= 0) {
            return forced;
        }
        String env = System.getenv("RISH_TTY");
        if ("0".equals(env)) {
            return 0;
        }
        if ("1".equals(env)) {
            return Tty.ATTY_ALL;
        }
        return Tty.currentMask();
    }

    private static String[] environ() {
        java.util.Map<String, String> m = System.getenv();
        String[] out = new String[m.size()];
        int i = 0;
        for (java.util.Map.Entry<String, String> e : m.entrySet()) {
            out[i++] = e.getKey() + "=" + e.getValue();
        }
        return out;
    }

    /**
     * Broadcasts REQUEST_BINDER to the Shizuku manager and waits for it to hand the
     * service binder back through a local Binder.  A Looper is prepared because
     * that is the context upstream proves works for receiving the reply in a bare
     * app_process; it is quit as soon as the binder arrives, so the timeout handler
     * can always fire.
     */
    private static IBinder requestBinder() throws Exception {
        // A plain Looper, not prepareMainLooper(): the main looper refuses quit()
        // ("Main thread not allowed to quit"), and we must be able to stop looping
        // both on the reply and on the timeout.  Binder transactions arrive on
        // binder threads regardless, so nothing depends on this being "the main" one.
        Looper.prepare();
        final Looper looper = Looper.myLooper();

        AtomicReference<IBinder> result = new AtomicReference<>();
        AtomicReference<Boolean> replied = new AtomicReference<>(Boolean.FALSE);

        // Reply format, from upstream's receiverBinder: code 1, a strong binder,
        // then the manager APK's sourceDir.  No interface token.  A null binder is
        // the manager telling us the privileged server is not running.
        Binder receiver = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                debug("receiver got transaction " + code);
                if (code != 1) {
                    return false;
                }
                replied.set(Boolean.TRUE);
                result.set(data.readStrongBinder());
                data.readString(); // sourceDir: only needed to load the manager's
                                   // own client classes, which is exactly what we
                                   // are replacing.
                looper.quit();
                return true;
            }
        };

        Bundle inner = new Bundle();
        inner.putBinder("binder", receiver);

        debug("broadcasting " + ACTION_REQUEST_BINDER + " to " + SHIZUKU_PACKAGE);
        broadcast(inner);
        debug("broadcast returned; waiting for the reply binder");

        new Handler(looper).postDelayed(looper::quit, BINDER_TIMEOUT_MS);
        Looper.loop();
        debug("loop finished; replied=" + replied.get() + " binder=" + result.get());

        if (Boolean.TRUE.equals(replied.get()) && result.get() == null) {
            throw new Unavailable("Shizuku server is not running");
        }
        return result.get();
    }

    /**
     * IActivityManager.broadcastIntent, located reflectively.  The parameter list
     * has grown over platform versions; everything we need is null/default, so the
     * call is built from the discovered signature rather than a hardcoded one.
     */
    private static void broadcast(Bundle inner) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder amBinder = (IBinder) sm.getMethod("getService", String.class)
                .invoke(null, "activity");
        if (amBinder == null) {
            throw new Unavailable("activity service is unavailable");
        }

        Class<?> amStub = Class.forName("android.app.IActivityManager$Stub");
        Object am = amStub.getMethod("asInterface", IBinder.class).invoke(null, amBinder);

        // The Intent is built reflectively for the same reason as broadcastIntent:
        // nothing here should be pinned to the android.jar we happened to compile
        // against.  FLAG_INCLUDE_STOPPED_PACKAGES (0x20) matters — without it a
        // Shizuku app in the stopped state never sees the broadcast.
        Class<?> intentClass = Class.forName("android.content.Intent");
        Object intent = intentClass.getConstructor(String.class).newInstance(ACTION_REQUEST_BINDER);
        intentClass.getMethod("setPackage", String.class).invoke(intent, SHIZUKU_PACKAGE);
        intentClass.getMethod("addFlags", int.class).invoke(intent, 0x00000020);
        intentClass.getMethod("putExtra", String.class, Bundle.class).invoke(intent, "data", inner);

        Method broadcastIntent = null;
        for (Method m : am.getClass().getMethods()) {
            if (m.getName().equals("broadcastIntent") && m.getParameterTypes().length == 13) {
                broadcastIntent = m;
                break;
            }
        }
        if (broadcastIntent == null) {
            StringBuilder seen = new StringBuilder();
            for (Method m : am.getClass().getMethods()) {
                if (m.getName().equals("broadcastIntent")) {
                    seen.append(' ').append(m.getParameterTypes().length);
                }
            }
            throw new Protocol.ProtocolMismatch(
                    "IActivityManager.broadcastIntent has no 13-parameter form on this "
                            + "platform (found arities:" + (seen.length() == 0 ? " none" : seen)
                            + "); this client is pinned to the SDK 31 signature");
        }

        // Positional, matching the SDK 31 declaration:
        //   caller, intent, resolvedType, resultTo, resultCode, resultData, map,
        //   requiredPermissions, appOp, bOptions, serialized, sticky, userId
        // appOp must be -1 (OP_NONE); 0 is a real app-op and would be checked.
        broadcastIntent.invoke(am,
                null, intent, null, null, 0, null, null,
                null, -1, null, true, false, 0);
    }

    private static boolean accepted(int version) {
        for (int v : ACCEPTED_SERVER_VERSIONS) {
            if (v == version) {
                return true;
            }
        }
        return false;
    }

    private static String describeAccepted() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ACCEPTED_SERVER_VERSIONS.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(ACCEPTED_SERVER_VERSIONS[i]);
        }
        return sb.toString();
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getName());
        if (t.getMessage() != null) {
            sb.append(": ").append(t.getMessage());
        }
        for (StackTraceElement e : t.getStackTrace()) {
            sb.append("\n  at ").append(e);
        }
        return sb.toString();
    }

    /** Diagnostics on stderr under RISH_DEBUG=1; avoids a liblog dependency. */
    static void debug(String message) {
        if (!"1".equals(System.getenv("RISH_DEBUG"))) {
            return;
        }
        try {
            byte[] b = ("rish[debug]: " + message + "\n").getBytes("UTF-8");
            android.system.Os.write(FileDescriptor.err, b, 0, b.length);
        } catch (Throwable ignored) {
            // diagnostics must never be fatal
        }
    }

    private static int fail(int code, String message) {
        try {
            byte[] b = ("rish: " + message + "\n").getBytes("UTF-8");
            android.system.Os.write(FileDescriptor.err, b, 0, b.length);
        } catch (Throwable ignored) {
            // nothing useful left to do
        }
        return code;
    }

    static final class Unavailable extends Exception {
        Unavailable(String message) {
            super(message);
        }
    }
}
