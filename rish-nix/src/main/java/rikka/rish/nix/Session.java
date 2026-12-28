/*
 * Copyright (c) 2026 Bingchen Gong
 * SPDX-License-Identifier: MIT
 *
 * One privileged command, end to end: create the host, pump the three streams,
 * cross both barriers, return the real exit status.  Reimplemented from
 * RikkaApps/Shizuku-API's rish/src/main/java/rikka/rish/RishTerminal.java (MIT).
 *
 * This class never calls System.exit and touches no process-global state, so it is
 * the seam a future privileged-side daemon would cut along.
 *
 * Both pipe and pty mode.  The pty is allocated by the SERVER when the tty mask is
 * non-zero; the client holds ordinary pipes either way, which is why the barrier
 * logic below is identical in both modes.  Scripts should force pipe mode: a pty
 * is not byte-transparent (see Client.ttyMask).
 *
 * The two fixes, both of which are upstream one-liners in RishTerminal:
 *
 *  1. stdout/stderr are pumped from their OWN pipes.  Upstream line 90 reads
 *       start(tty, getFd(stdin,1), getFd(stdout,0), getFd(stdout,0))
 *     passing the stdout read end as the stderr argument too, so two native
 *     threads race on one pipe and each chunk lands on fd 1 or fd 2 by coin flip
 *     (measured: 6/10 into a pipe, with the other 4/10 appearing on the terminal),
 *     while the real stderr pipe is never read at all (measured: remote stderr
 *     0/10).  Output was never lost upstream — it was misrouted.
 *
 *  2. The exit status is fetched with a real reply Parcel (see Protocol.call) and
 *     then polled past RishHost's EXIT_CODE_UNSET sentinel, because the server
 *     sets it from a thread it never joins.
 */
package rikka.rish.nix;

import android.os.DeadObjectException;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;

public final class Session {

    /** Bounds the status wait, but only while the server reports no live host. */
    private static final long STATUS_DEADLINE_MS = 5_000;
    /** Bounds the drain once the remote is known to have been reaped. */
    private static final long DRAIN_GRACE_MS = 2_000;
    /** First probe delay, and the tight cadence for noticing the pumps finish. */
    private static final long POLL_MIN_MS = 2;
    private static final long POLL_STEP_MS = 10;
    /** Cap on the backed-off getExitCode probe; see joinBounded. */
    private static final long PROBE_MAX_MS = 1_000;

    /** "ran, but the real status could not be obtained" */
    public static final int STATUS_UNAVAILABLE = 124;
    /** "ran, but we could not write its output — so the output is truncated" */
    public static final int STATUS_WRITE_FAILED = 119;

    private static final FileDescriptor[] OURS = {
            FileDescriptor.in, FileDescriptor.out, FileDescriptor.err};

    private final Protocol protocol;

    /** What the server says the remote's end by, if it does: see {@link #run}. */
    private ParcelFileDescriptor pidfd;

    public Session(Protocol protocol) {
        this.protocol = protocol;
    }

    /**
     * Runs argv privileged, wired to our own std fds. Returns its real status.
     *
     * @param tty mask of which of OUR std fds are terminals (0 = pure pipe mode).
     *            Non-zero makes the server allocate a pty for the remote shell.
     *            When ATTY_ERR is set the server gives the child the pty for stderr
     *            too, so there is no separate stderr pipe and everything the remote
     *            writes is merged by the terminal — exactly as a real tty behaves.
     */
    public int run(String[] argv, String[] env, String dir, byte tty) throws Exception {
        // A pipe of ours the command can have as it is, with nobody between it and the
        // other end: it sees the end of its input, and a reader that is gone is a SIGPIPE
        // to it.  A file or our terminal it cannot do as much with (SELinux lets the shell
        // user use a file of an app's and not open it, and not touch its terminal), so
        // for those there are pipes and pumps as before, and for all of them with a
        // server that does not know this or will not have what we give it.
        byte direct = tty == 0 && !opensAgain(argv) ? pipes() : 0;
        if (direct != 0) {
            try {
                return run(argv, env, dir, tty, direct);
            } catch (NotDirect e) {
                Client.debug("no direct descriptors: " + e.getMessage());
            }
        }
        return run(argv, env, dir, tty, (byte) 0);
    }

    private static final class NotDirect extends Exception {
        NotDirect(String why) {
            super(why);
        }
    }

    /** Which of our descriptors are pipes, sockets or devices, by the bits of the tty mask. */
    private static byte pipes() throws ErrnoException {
        byte mask = 0;
        for (int i = 0; i < OURS.length; i++) {
            int mode = Os.fstat(OURS[i]).st_mode;
            if (OsConstants.S_ISFIFO(mode) || OsConstants.S_ISSOCK(mode)
                    || OsConstants.S_ISCHR(mode) && !Os.isatty(OURS[i])) {
                mask |= 1 << i;
            }
        }
        return mask;
    }

    /**
     * Whether the command names one of its streams, which opens it a second time.  A pipe
     * may be opened by whoever made it, and ours is not the shell user's.
     */
    private static boolean opensAgain(String[] argv) {
        for (String word : argv) {
            if (word.contains("/dev/std") || word.contains("/dev/fd/") || word.contains("/proc/self/fd/")) {
                return true;
            }
        }
        return false;
    }

    private int run(String[] argv, String[] env, String dir, byte tty, byte direct) throws Exception {
        // The mask arrives already normalised by Client.sanitise, so it is one of
        // 0, 2, 3, 6, 7 and this derivation is safe.
        final boolean separateStderr = (tty & Tty.ATTY_ERR) == 0;

        // Everything from here is inside ONE try/finally.  Two reasons, both bugs
        // that were live before:
        //
        //  * raw mode used to be entered before this try, while restore() lived in a
        //    LATER one, so a throw from the createHost transact left the user's
        //    terminal raw (needing `stty sane`).  The likeliest such throw is the
        //    server's own "Unable to open ptmx", which by construction only happens
        //    when we are raw.
        //  * the six pipe fds leaked on every failure path.  System.exit reclaims
        //    them today, but this class advertises itself as the seam a privileged
        //    daemon would cut along, and there a denied createHost per invocation
        //    would exhaust fds.
        FileDescriptor[] stdin = null;
        FileDescriptor[] stdout = null;
        FileDescriptor[] stderr = null;
        int ttyFd = -1;
        try {
            stdin = (direct & Tty.ATTY_IN) != 0 ? null : Os.pipe();
            stdout = (direct & Tty.ATTY_OUT) != 0 ? null : Os.pipe();
            stderr = !separateStderr || (direct & Tty.ATTY_ERR) != 0 ? null : Os.pipe();

            // Raw mode only when we actually forward this terminal's input: that is
            // the sole case where the REMOTE line discipline does the echoing, so
            // ours must stand down.  Gating on "mask is non-zero" instead used to
            // clear ISIG on the terminal for masks 2 and 6 — where nothing reads it —
            // so `echo x | rish -c 'sleep 60'` became uninterruptible.
            if ((tty & Tty.ATTY_IN) != 0) {
                ttyFd = Tty.rawMode(tty);
            }
            return runLocked(argv, env, dir, tty, direct, separateStderr, stdin, stdout, stderr);
        } finally {
            // restore() is idempotent and a no-op when rawMode never succeeded.
            Tty.restore();
            closeQuietly(stdin == null ? null : stdin[1]);
            closeQuietly(stdout == null ? null : stdout[0]);
            if (stderr != null) {
                closeQuietly(stderr[0]);
            }
        }
    }

    private int runLocked(String[] argv, String[] env, String dir, byte tty, byte direct,
                          boolean separateStderr,
                          FileDescriptor[] stdin, FileDescriptor[] stdout,
                          FileDescriptor[] stderr) throws Exception {
        try {
            boolean created = protocol.call(direct == 0 ? Protocol.TX_CREATE_HOST : Protocol.TX_CREATE_DIRECT_HOST, d -> {
                d.writeByte(tty);
                if (direct != 0) {
                    d.writeByte(direct);
                }
                d.writeFileDescriptor(stdin == null ? OURS[0] : stdin[0]);    // remote stdin  (read end)
                d.writeFileDescriptor(stdout == null ? OURS[1] : stdout[1]);  // remote stdout (write end)
                if (separateStderr) {
                    d.writeFileDescriptor(stderr == null ? OURS[2] : stderr[1]);
                }
                d.writeStringArray(argv);
                d.writeStringArray(env == null ? new String[0] : env);
                d.writeString(dir == null ? "/" : dir);
            }, reply -> {
                pidfd = direct == 0 ? null : reply.readTypedObject(ParcelFileDescriptor.CREATOR);
                return true;
            }, direct == 0 ? null : false);
            if (!created) {
                throw new NotDirect("the server does not know them");
            }
        } catch (DeadObjectException e) {
            // Also the answer to a descriptor that the server may not have.
            if (direct == 0 || !protocol.isAlive()) {
                throw e;
            }
            throw new NotDirect("one was refused");
        } finally {
            // The server holds its own dups now; keeping these open would prevent
            // us from ever seeing EOF.
            closeQuietly(stdin == null ? null : stdin[0]);
            closeQuietly(stdout == null ? null : stdout[1]);
            closeQuietly(stderr == null ? null : stderr[1]);
        }

        // Window size is reported whenever a pty exists — NOT only when we went raw.
        // These used to share one guard, so masks 2 and 6 (a remote pty rendering
        // into a terminal, with our stdin a pipe) silently got a 0x0 pty.  winSize
        // and awaitWinch pick the tty fd themselves, so they work for those masks.
        if (tty != 0 && Tty.available()) {
            sendWinSize(tty);
            startWinchWatcher(tty);
        }

        // In pty mode the remote's stderr comes back merged on the pty, so it must go
        // to fd 1.  Writing merged pty output to fd 2 is upstream's "output arrives on
        // stderr" behaviour.
        Pump outPump = stdout == null ? null : new Pump("rish-stdout", stdout[0], FileDescriptor.out);
        Pump errPump = stderr == null ? null : new Pump("rish-stderr", stderr[0], FileDescriptor.err);
        if (outPump != null) {
            outPump.start();
        }
        if (errPump != null) {
            errPump.start();
        }
        if (stdin != null) {
            Pump.stdinForwarder(FileDescriptor.in, stdin[1]).start();
        }

        // With a direct output its end says nothing about the remote's.
        if (pidfd != null) {
            awaitEnd(pidfd);
        }

        // BARRIER 1 (data): run the output streams to EOF, then join.  EOF is the
        // only event causally after the remote's bytes have traversed the server's
        // copy loop; the join is what puts it after our own write(2).
        boolean drained = joinBounded(outPump, errPump);

        // BARRIER 2 (status): the server's reaper is unjoined, poll the sentinel.
        int status = awaitStatus();

        if (!drained) {
            // A remote grandchild still holds the write end.  Report the real status
            // anyway rather than hanging or lying with 0.
            warn("output stream still open after remote exit; some output may be missing");
        }

        // A pump that DIED rather than reaching EOF means our own write failed, so
        // the output is truncated.  Reporting the remote's status here would be the
        // exact bug this client exists to prevent: `rish -c 'cat big' > /dev/full`
        // used to exit 0 with silently truncated output, where plain `cat` exits 1.
        // EPIPE is carved out because it is the benign, intended case (`| head -1`):
        // the reader went away, the server SIGKILLs the remote, and the remote's
        // status is the right answer.
        IOException lost = firstRealFailure(outPump, errPump);
        if (lost != null) {
            warn("could not write the remote's output: " + lost.getMessage()
                    + " (" + (outPump == null ? 0 : outPump.bytes()) + " bytes copied to stdout"
                    + (errPump == null ? "" : ", " + errPump.bytes() + " on stderr") + ")");
            return STATUS_WRITE_FAILED;
        }
        return status;
    }

    /** The first non-EPIPE pump failure, or null if both ended cleanly or on EPIPE. */
    private static IOException firstRealFailure(Pump out, Pump err) {
        for (Pump p : new Pump[] { out, err }) {
            if (p != null && !p.brokenPipe() && p.error() != null) {
                return p.error();
            }
        }
        return null;
    }

    private void sendWinSize(byte tty) {
        try {
            long packed = Tty.winSize(tty);
            if (packed != 0) {
                protocol.setWindowSize(packed);
            }
        } catch (Exception e) {
            // A missing window size is cosmetic; never fail the command over it.
            Client.debug("setWindowSize failed: " + e);
        }
    }

    /** Forwards SIGWINCH to the remote pty for as long as the command runs. */
    private void startWinchWatcher(byte tty) {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    long packed = Tty.awaitWinch(tty);
                    if (packed != 0) {
                        protocol.setWindowSize(packed);
                    }
                } catch (Throwable e) {
                    return;
                }
            }
        }, "rish-winch");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Joins both output pumps.  Unbounded while the remote is demonstrably alive
     * and writing; bounded by DRAIN_GRACE_MS once the status is available, which
     * only happens after the remote has been reaped.
     */
    private boolean joinBounded(Pump out, Pump err) throws Exception {
        long deadline = 0;
        long probeEvery = POLL_STEP_MS;
        long nextProbe = System.nanoTime();
        while (true) {
            if ((out == null || !out.isAlive()) && (err == null || !err.isAlive())) {
                if (out != null) {
                    out.join();
                }
                if (err != null) {
                    err.join();
                }
                return true;
            }
            if (deadline == 0) {
                // The probe is a synchronous binder transaction and the server logs
                // one line per call, so it must NOT run on the tight loop that
                // notices the pumps finishing: at 10 ms, `rish -c 'sleep 3600'` cost
                // ~360k transactions and ~100 logcat lines/second out of the
                // privileged server.  Backing the *loop* off instead would add that
                // latency to the teardown of every command, so the two are decoupled:
                // join(short) keeps teardown instant, the probe backs off to a cap.
                if (System.nanoTime() - nextProbe >= 0) {
                    if (safeExitCode() != Protocol.EXIT_CODE_UNSET) {
                        // Remote reaped: anything it ever wrote is already in kernel
                        // buffers or the server's in-flight copy — milliseconds away.
                        deadline = System.nanoTime() + DRAIN_GRACE_MS * 1_000_000L;
                    } else {
                        probeEvery = Math.min(probeEvery * 2, PROBE_MAX_MS);
                        nextProbe = System.nanoTime() + probeEvery * 1_000_000L;
                    }
                }
            } else if (System.nanoTime() - deadline > 0) {
                return false;
            }
            // join with a timeout rather than sleeping: this returns the instant a
            // pump ends, so the probe cadence above costs no teardown latency.
            if (out != null) {
                out.join(POLL_STEP_MS);
            }
            if (err != null && (out == null || !out.isAlive())) {
                err.join(POLL_STEP_MS);
            }
        }
    }

    /**
     * Wait for the real exit status.
     *
     * The deadline exists only to bound a server that will never answer; it must NOT
     * bound a remote that is simply still running.  Pipe EOF is not remote exit: a
     * payload that redirects its own streams (`exec >/dev/null 2>&1; sleep 30`, a
     * daemonising helper, `logcat -f`) closes both pipes immediately, so the data
     * barrier clears while the command has barely started.  With a flat five-second
     * cap that returned 124 while the payload ran on — a wrong status AND a detached
     * privileged process.  So the deadline is refreshed for as long as the server
     * still reports a live host.
     */
    private int awaitStatus() throws Exception {
        long deadline = System.nanoTime() + STATUS_DEADLINE_MS * 1_000_000L;
        long probeEvery = POLL_MIN_MS;
        Thread.sleep(POLL_MIN_MS);
        while (true) {
            int v = protocol.getExitCode();
            if (v != Protocol.EXIT_CODE_UNSET) {
                if (v < 0) {
                    // No host registered for our pid, or waitpid failed.  Also what a
                    // restarted server returns, since its HOSTS map has no entry for us.
                    warn("server reported no exit status for this session");
                    return STATUS_UNAVAILABLE;
                }
                // WEXITSTATUS is already 0-255.  Upstream's server maps a SIGNALLED
                // remote to 0, so that `kill -9` inside the payload looks like success;
                // ours says 128 + the signal, as a shell does.
                return v & 0xff;
            }
            if (System.nanoTime() - deadline > 0) {
                if (hostAlive()) {
                    // Still running with both pipes closed: keep waiting rather than
                    // inventing a status for a command that has not finished.
                    deadline = System.nanoTime() + STATUS_DEADLINE_MS * 1_000_000L;
                } else {
                    warn("timed out waiting for the remote exit status");
                    return STATUS_UNAVAILABLE;
                }
            }
            probeEvery = Math.min(probeEvery * 2, PROBE_MAX_MS);
            Thread.sleep(probeEvery);
        }
    }

    /** Does the server still have a live host for us? Distinguishes M1 from a hang. */
    private boolean hostAlive() {
        try {
            // A registered-but-unreaped host answers with the sentinel; -1 means the
            // host is gone. A dead binder throws, which is not "alive" either.
            return protocol.getExitCode() == Protocol.EXIT_CODE_UNSET;
        } catch (Exception e) {
            return false;
        }
    }

    private int safeExitCode() {
        try {
            return protocol.getExitCode();
        } catch (Exception e) {
            return Protocol.EXIT_CODE_UNSET;
        }
    }

    private static void awaitEnd(ParcelFileDescriptor pidfd) throws IOException {
        StructPollfd ended = new StructPollfd();
        ended.fd = pidfd.getFileDescriptor();
        ended.events = (short) OsConstants.POLLIN;
        for (boolean again = true; again; ) {
            try {
                Os.poll(new StructPollfd[] {ended}, -1);
                again = false;
            } catch (ErrnoException e) {
                again = e.errno == OsConstants.EINTR;
            }
        }
        pidfd.close();
    }

    private static void closeQuietly(FileDescriptor fd) {
        if (fd == null) {
            return;
        }
        try {
            Os.close(fd);
        } catch (ErrnoException ignored) {
            // best effort
        }
    }

    private static void warn(String message) {
        Client.note(message);
    }
}
