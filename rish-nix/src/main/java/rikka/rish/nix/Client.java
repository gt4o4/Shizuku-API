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
 *    calls during a session are the server's bindApplication callback into
 *    Protocol.AppBinder (ShizukuService.java calls it at the tail of
 *    attachApplication) and, when we had to ask for permission, its
 *    dispatchRequestPermissionResult.  IShizukuApplication.aidl declares both
 *    `oneway`.  A oneway transaction carries no target thread, so the kernel queues
 *    it to the process work list and a binder pool thread dispatches it -- never the
 *    looper.  They therefore cannot be starved by us blocking here, which is what
 *    lets requestPermission wait for its answer on this thread.
 */
package rikka.rish.nix;

import android.os.Handler;
import android.os.IBinder;

import java.io.FileDescriptor;

public final class Client {

    /**
     * Lowest server this client's pinned protocol was verified against.  A FLOOR, not
     * an exact set: the private rish protocol (transaction base 30000) is independent
     * of IShizukuService's version, so pinning {13} exactly would brick every
     * invocation the day Shizuku ships SERVER_VERSION 14, even though nothing relevant
     * changed.  A server too old to have the attach-v13 API still fails loudly.
     */
    private static final int MIN_SERVER_VERSION = 13;

    /** How long the user has to answer the Shizuku dialog before we give up. */
    private static final long PERMISSION_TIMEOUT_MS = 60_000;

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
        } catch (android.os.DeadObjectException e) {
            // The server went away mid-command.  This used to fall through to the
            // catch-all below and report 123 "our own bug" with a raw Java stack
            // trace, which is the wrong diagnosis in the one situation where an
            // operator most needs the right one.
            status = fail(EXIT_UNAVAILABLE,
                    "the Shizuku server went away mid-command (was it restarted?)");
        } catch (Throwable t) {
            status = fail(EXIT_INTERNAL, describe(t));
        }
        // Invariant 2: the only exit, and the only way out of this method.
        System.exit(status);
    }

    private static int run(String[] args, String callingPackage, IBinder binder) throws Exception {
        // The loader reports a null binder itself ("Server is not running") before it
        // ever posts to us, so only death between the handoff and here is reachable.
        if (!binder.pingBinder()) {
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

        // Permission BEFORE the version probe.  getVersion is gated on it as well, so
        // an attached but unauthorised client is refused there with the server's raw
        // "getVersion from pid=N requires permission", and a check placed after it is
        // never reached.  checkSelfPermission and requestPermission need only the
        // client record.
        if (!protocol.checkSelfPermission()) {
            requestPermission(protocol, app, callingPackage);
        }

        int version = protocol.getVersion();
        debug("server version " + version);
        if (version < MIN_SERVER_VERSION) {
            throw new Protocol.ProtocolMismatch(
                    "Shizuku server version " + version + " is older than the "
                            + MIN_SERVER_VERSION + " this client requires");
        }

        // Somebody else's program in this dex can go on from here, with the binder that
        // the loader and we have got for it: int run(String[] args, IBinder binder).
        String program = System.getProperty("rish.program");
        if (program != null) {
            return (Integer) Class.forName(program).getMethod("run", String[].class, IBinder.class)
                    .invoke(null, args, binder);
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

        // argv goes through VERBATIM, exactly as upstream's Rish.start does.  Do NOT
        // prepend the shell: the SERVER supplies /system/bin/sh as argv[0] and appends
        // what we send.  Sending "/system/bin/sh" ourselves yields
        // `sh /system/bin/sh -c ...`, which makes the shell read the sh *binary* as a
        // script — it parses mksh's .rodata and emits a stream of "can't create ...",
        // "syntax error" and stray string-table fragments.  That looks exactly like fd
        // corruption and is nothing of the kind; it is one extra argv[0].
        String[] argv = rest;
        debug("argv=" + java.util.Arrays.toString(argv));

        // Always send a NON-EMPTY env, even though the server discards it unless
        // RISH_PRESERVE_ENV=1.  Sending String[0] makes the server's native
        // argv/env marshalling produce a shell that reads garbage as its script
        // (observed: mksh parsing its own .rodata), so the empty case is evidently
        // not handled there.  Upstream always sends the full environment, which is
        // why it never hits this.
        String[] env = environ();

        // The INVOKING cwd, which is what upstream sends (`new File("").getAbsolutePath()`
        // resolves to user.dir).  We used to send $HOME, which the server can never
        // honour: it gates chdir on access(dir, X_OK) and uid 2000 cannot traverse
        // app-private storage, so the remote silently landed in the server's cwd and
        // `cd /sdcard && rish -c pwd` disagreed with upstream.  The gate still fails
        // for a cwd inside app-private storage, so make that visible rather than
        // pretending it worked.
        String dir = System.getProperty("user.dir");
        if (dir == null || dir.isEmpty()) {
            dir = "/";
        }
        debug("dir=" + dir + " (the server ignores it unless uid 2000 can traverse it)");

        return new Session(protocol).run(argv, env, dir, tty);
    }

    /**
     * Ask the user through the Shizuku app, as upstream's Shell.requestPermission does.
     *
     * The server keeps its own list of authorised uids and reads Android's runtime
     * permission into it only when it starts.  So `pm grant <package>
     * moe.shizuku.manager.permission.API_V23` against a running server changes
     * nothing here: `dumpsys package` shows the permission granted while attach finds
     * no entry and every gated call is refused.  "Allow all the time" in the dialog
     * updates the running server, its saved list and the runtime permission at once.
     *
     * The wait is bounded like every other wait in this client.  A dialog nobody
     * answers must not hang a script, and it stays on the phone after we give up: an
     * answer given later still authorises the next run.
     */
    private static void requestPermission(Protocol protocol, Protocol.AppBinder app,
                                          String callingPackage) throws Exception {
        if (protocol.shouldShowRequestPermissionRationale()) {
            // Refused for good: the server would answer "no" without showing anything.
            throw new SecurityException(
                    callingPackage + " is set to denied; allow it in the Shizuku app");
        }
        long seconds = PERMISSION_TIMEOUT_MS / 1000;
        note("Shizuku has not authorised " + callingPackage + " yet: allow it in the"
                + " dialog on the phone (waiting " + seconds + " s)");
        protocol.requestPermission();
        Boolean allowed = app.awaitPermissionResult(PERMISSION_TIMEOUT_MS);
        if (allowed == null) {
            throw new SecurityException(
                    "no answer for " + callingPackage + " within " + seconds + " s; allow"
                            + " it in the dialog on the phone, then run rish again");
        }
        if (!allowed) {
            // Not only "Deny": the server also answers no by itself when the Shizuku
            // app is missing from this user.
            throw new SecurityException("the request for " + callingPackage + " was refused");
        }
        debug("authorised by the user");
    }

    /**
     * Which of our std fds are terminals, and hence whether the server allocates a
     * pty.  `--no-tty` / `RISH_TTY=0` force pipes, which scripts should prefer:
     * even a correct pty is not byte-transparent (ONLCR turns \n into \r\n, input
     * is echoed back into the output stream, ^C becomes SIGINT), so
     * `rish -c 'screencap -p' > x.png` from an interactive terminal would corrupt
     * the PNG in pty mode no matter how correct the pumps are.
     *
     * The mask is NORMALISED here and nowhere else.  That placement is load-bearing:
     * Session derives `separateStderr` from it before writing the createHost parcel,
     * so normalising later would make the client write a stderr fd the server does
     * not read — the parcel would desynchronise and the server would read argv out
     * of the fd slot.
     */
    private static byte ttyMask(byte forced) {
        byte m;
        if (forced >= 0) {
            m = forced;
        } else {
            String env = System.getenv("RISH_TTY");
            if ("0".equals(env)) {
                return 0;
            }
            m = "1".equals(env) ? Tty.ATTY_ALL : Tty.currentMask();
        }
        return sanitise(m);
    }

    /**
     * Reduce a requested mask to one the server actually implements correctly.
     *
     * The server only behaves for masks 0, 2, 3, 6 and 7.  It opens a pty whenever
     * the mask is non-zero, but reads the master ONLY when ATTY_OUT is set
     * (rikka_rish_RishHost.cpp: `if (out_tty) transfer_async(ptmx, stdout_write)`),
     * and it allocates a separate stderr pipe only when ATTY_ERR is clear.  So masks
     * 1, 4 and 5 hand the child a pty nobody drains:
     *
     *   mask 4/5 (ERR without OUT) — remote stderr is written to the pts and
     *     discarded outright, and the child blocks once the master's unread buffer
     *     fills.  Reproduced: `rish -c 'ls /nonexistent' >file` from a terminal
     *     printed the error nowhere at all, on either stream.
     *   mask 1 (IN without OUT) — the pts echoes our forwarded input into the same
     *     unread master, so typing is invisible and input eventually stalls.
     *
     * Clearing the mask for those three is the identity on every mask that already
     * worked, so this cannot regress a working case.  Adding OUT instead would be
     * wrong: with ERR set the merged pty stream is routed to fd 1, which would put
     * ONLCR-mangled bytes into a redirected `screencap -p`.
     */
    private static byte sanitise(byte m) {
        if (m == 0) {
            return 0;
        }
        // A pty we cannot put our own terminal into raw mode for is worse than no
        // pty: the remote echoes while our line discipline also echoes, ^C kills us
        // instead of the remote, and the remote pty stays 0x0.  The auto-detect path
        // already implied this via Tty.currentMask(); a forced mask must not bypass it.
        if (!Tty.available()) {
            debug("no native tty helper; forcing pipe mode");
            return 0;
        }
        // Claiming ATTY_IN when stdin is not really a terminal makes the server wire
        // our stdin pipe into the pty master. Our forwarder closes that pipe on EOF,
        // which on this server did NOT kill the remote when tested — but the claim is
        // false either way, and a false claim is what the two bugs above are made of.
        if ((m & Tty.ATTY_IN) != 0 && (Tty.currentMask() & Tty.ATTY_IN) == 0) {
            m &= ~Tty.ATTY_IN;
            debug("stdin is not a terminal; cleared ATTY_IN");
        }
        if ((m & Tty.ATTY_OUT) == 0) {
            debug("mask " + m + " has no ATTY_OUT; the server would not drain the pty — forcing pipe mode");
            return 0;
        }
        return m;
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

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            // The cause chain matters: a wrapped ErrnoException carries the errno,
            // which is the whole diagnosis, and printing only the outermost frame
            // threw it away.
            sb.append(c == t ? "" : "\ncaused by ").append(c.getClass().getName());
            if (c.getMessage() != null) {
                sb.append(": ").append(c.getMessage());
            }
            if (c == t) {
                for (StackTraceElement e : c.getStackTrace()) {
                    sb.append("\n  at ").append(e);
                }
            }
            if (c.getCause() == c) {
                break;
            }
        }
        return sb.toString();
    }

    /** Diagnostics on stderr under RISH_DEBUG=1; avoids a liblog dependency. */
    static void debug(String message) {
        if ("1".equals(System.getenv("RISH_DEBUG"))) {
            write("rish[debug]: " + message + "\n");
        }
    }

    /** An unconditional diagnostic. Shared with Session so there is one writer. */
    static void note(String message) {
        write("rish: " + message + "\n");
    }

    private static int fail(int code, String message) {
        note(message);
        return code;
    }

    /**
     * Raw write to fd 2 — never System.err.  Diagnostics must not be buffered behind
     * the same PrintStream machinery the remote's output bypasses, and must never
     * throw out of a failure path.
     */
    private static void write(String s) {
        try {
            byte[] b = s.getBytes("UTF-8");
            android.system.Os.write(FileDescriptor.err, b, 0, b.length);
        } catch (Throwable ignored) {
            // diagnostics must never be fatal
        }
    }
}
