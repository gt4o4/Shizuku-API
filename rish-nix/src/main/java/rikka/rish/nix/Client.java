/*
 * Copyright (c) 2026 Bingchen Gong
 * SPDX-License-Identifier: MIT
 *
 * The rish client, entered from upstream's ShizukuShellLoader.
 *
 * The loader (rikka.shizuku.shell.ShizukuShellLoader, Apache-2.0, from the
 * gt4o4/Shizuku fork and compiled into the SAME dex as this class) owns the
 * bootstrap: it broadcasts rikka.shizuku.intent.action.REQUEST_BINDER to the
 * Shizuku manager, receives the service binder, and posts here.  Reusing it means
 * there is no second implementation of the handshake to maintain, and we inherit
 * upstream's Android 8.0/8.1 startActivity fallback.
 *
 * The signature below is upstream's moe.shizuku.manager.shell.Shell.main, which is
 * what the loader reflects into.  Matching it makes this a drop-in replacement for
 * the manager APK's client -- the one that always exits 0 and puts stdout on
 * stderr.
 *
 * THREE INVARIANTS, none of them obvious from the call site:
 *
 * 1. The FIRST thing we do is handler.removeCallbacksAndMessages(null).  The
 *    loader arms a postDelayed(abort, 5000) whose abort() calls System.exit(1)
 *    with the message "Request timeout ... disable all battery optimization
 *    features".  That timer exists to cover the pre-handoff window; by the time we
 *    are called the binder is already in hand, so it can only do harm.  It is
 *    currently defused only as a side effect of our blocking this thread -- which
 *    would make "block the main looper" a load-bearing but undocumented
 *    invariant, and would cap every privileged command at five seconds the moment
 *    anyone moved the session to a worker thread.  Killing the queue removes that
 *    landmine structurally.  It must be removeCallbacksAndMessages(null) because
 *    upstream's abort is an unnamed lambda we hold no reference to.
 *
 * 2. This method must never return.  The loader would fall back to Looper.loop(),
 *    which never returns either (prepareMainLooper forbids quit), so the command
 *    would hang.  Every path here therefore ends at the single System.exit below:
 *    there is no `return` statement, and catch (Throwable) covers Error too.
 *
 * 3. We run ON the live main looper thread and block it for the whole command.
 *    That is safe, and verified from source rather than assumed: the only inbound
 *    call during a session is the server's bindApplication callback into
 *    Protocol.AppBinder, and IShizukuApplication.aidl declares it `oneway`
 *    (ShizukuService.java calls it at the tail of attachApplication).  A oneway
 *    transaction carries no target thread, so the kernel queues it to the process
 *    work list and a binder pool thread dispatches it -- never the looper.  It
 *    therefore cannot be starved by us blocking here.
 */
package rikka.rish.nix;

import android.os.Handler;
import android.os.IBinder;

import java.io.FileDescriptor;

public final class Client {

    /** Shizuku server major versions this client's pinned protocol was verified against. */
    private static final int[] ACCEPTED_SERVER_VERSIONS = { 13 };

    static final int EXIT_UNAVAILABLE = 120; // binder gone
    static final int EXIT_DENIED = 121;      // permission not granted
    static final int EXIT_PROTOCOL = 122;    // server speaks a different protocol
    static final int EXIT_INTERNAL = 123;    // our own bug / bad arguments

    private Client() {
    }

    /**
     * Upstream's Shell.main signature.  {@code handler} is used only to disarm the
     * loader's timeout (invariant 1); everything else runs synchronously here.
     */
    public static void main(String[] args, String callingPackage, IBinder binder, Handler handler) {
        int status;
        try {
            // Invariant 1: before anything that can take time.
            if (handler != null) {
                handler.removeCallbacksAndMessages(null);
            }
            status = run(args, callingPackage, binder);
        } catch (Protocol.ProtocolMismatch e) {
            status = fail(EXIT_PROTOCOL, e.getMessage());
        } catch (SecurityException e) {
            status = fail(EXIT_DENIED, "permission denied by Shizuku: " + e.getMessage());
        } catch (Throwable t) {
            status = fail(EXIT_INTERNAL, describe(t));
        }
        // Invariant 2: the only exit, and the only way out of this method.
        System.exit(status);
    }

    private static int run(String[] args, String callingPackage, IBinder binder) throws Exception {
        if (binder == null || !binder.pingBinder()) {
            // A null binder is already reported by the loader as "Server is not
            // running"; this covers a binder that died since the handshake.
            return fail(EXIT_UNAVAILABLE, "the Shizuku binder is no longer alive");
        }

        Protocol protocol = new Protocol(binder);

        // Attach FIRST.  The server's enforceCallingPermission() gates almost
        // everything on an attached (uid, pid) client record — even getVersion
        // ("Permission Denial: getVersion from pid=N is not an attached client"),
        // so any probe before this point fails.
        Protocol.AppBinder app = new Protocol.AppBinder();
        protocol.attachApplication(app, callingPackage);
        debug("attached as " + callingPackage);

        int version = protocol.getVersion();
        debug("server version " + version);
        if (!accepted(version)) {
            throw new Protocol.ProtocolMismatch(
                    "unsupported Shizuku server version " + version
                            + " (this client pinned " + describeAccepted() + ")");
        }

        if (!protocol.checkSelfPermission()) {
            throw new SecurityException(
                    "Shizuku has not authorised " + callingPackage
                            + "; grant it in the Shizuku app");
        }

        // Everything past the first non-flag argument belongs to the remote shell,
        // so our own flags are recognised only at the front.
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
        write("rish[debug]: " + message + "\n");
    }

    private static int fail(int code, String message) {
        write("rish: " + message + "\n");
        return code;
    }

    private static void write(String s) {
        try {
            byte[] b = s.getBytes("UTF-8");
            android.system.Os.write(FileDescriptor.err, b, 0, b.length);
        } catch (Throwable ignored) {
            // diagnostics must never be fatal
        }
    }
}
