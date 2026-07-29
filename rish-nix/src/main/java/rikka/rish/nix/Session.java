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
 * Pipe mode only for now (tty = 0), which is what scripting needs and what the
 * two upstream defects break.  A pty is allocated by the SERVER when the tty mask
 * is non-zero; the client always holds ordinary pipes either way, so adding pty
 * support later does not change the barrier logic below.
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

import android.system.ErrnoException;
import android.system.Os;

import java.io.FileDescriptor;

public final class Session {

    /** Bounds the status wait once both streams have hit EOF. */
    private static final long STATUS_DEADLINE_MS = 5_000;
    /** Bounds the drain once the remote is known to have been reaped. */
    private static final long DRAIN_GRACE_MS = 2_000;
    private static final long POLL_MIN_MS = 2;
    private static final long POLL_STEP_MS = 10;

    /** "ran, but the real status could not be obtained" */
    public static final int STATUS_UNAVAILABLE = 124;

    private final Protocol protocol;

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
        final boolean separateStderr = (tty & Tty.ATTY_ERR) == 0;

        FileDescriptor[] stdin = Os.pipe();
        FileDescriptor[] stdout = Os.pipe();
        FileDescriptor[] stderr = separateStderr ? Os.pipe() : null;

        int ttyFd = -1;
        if (tty != 0 && Tty.available()) {
            // Raw mode BEFORE the shell starts, so no keystroke is cooked locally.
            ttyFd = Tty.rawMode(tty);
        }

        try {
            protocol.callVoid(Protocol.TX_CREATE_HOST, d -> {
                d.writeByte(tty);
                d.writeFileDescriptor(stdin[0]);   // remote stdin  (read end)
                d.writeFileDescriptor(stdout[1]);  // remote stdout (write end)
                if (separateStderr) {
                    d.writeFileDescriptor(stderr[1]);
                }
                d.writeStringArray(argv);
                d.writeStringArray(env == null ? new String[0] : env);
                d.writeString(dir == null ? "/" : dir);
            });
        } finally {
            // The server holds its own dups now; keeping these open would prevent
            // us from ever seeing EOF.
            closeQuietly(stdin[0]);
            closeQuietly(stdout[1]);
            if (separateStderr) {
                closeQuietly(stderr[1]);
            }
        }

        try {
            if (ttyFd >= 0) {
                // The server sizes the pty from what we report, so send the current
                // size once up front rather than relying on a resize ever happening.
                sendWinSize(tty);
                startWinchWatcher(tty);
            }

            // In pty mode the remote's stderr comes back merged on the pty, so it
            // must go to fd 1.  Writing merged pty output to fd 2 is upstream's
            // "output arrives on stderr" behaviour.
            Pump outPump = new Pump("rish-stdout", stdout[0], FileDescriptor.out, true);
            Pump errPump = separateStderr
                    ? new Pump("rish-stderr", stderr[0], FileDescriptor.err, true)
                    : null;
            Thread inPump = Pump.stdinForwarder(FileDescriptor.in, stdin[1]);

            outPump.start();
            if (errPump != null) {
                errPump.start();
            }
            inPump.start();

            // BARRIER 1 (data): run the output streams to EOF, then join.  EOF is
            // the only event causally after the remote's bytes have traversed the
            // server's copy loop; the join is what puts it after our own write(2).
            boolean drained = joinBounded(outPump, errPump);

            // BARRIER 2 (status): the server's reaper is unjoined, poll the sentinel.
            int status = awaitStatus();

            if (!drained) {
                // A remote grandchild still holds the write end.  Report the real
                // status anyway rather than hanging or lying with 0.
                warn("output stream still open after remote exit; some output may be missing");
            }
            return status;
        } finally {
            if (ttyFd >= 0) {
                // Leaving the user's terminal in raw mode is the most visible
                // possible regression, so this is unconditional.
                Tty.restore();
            }
        }
    }

    private void sendWinSize(byte tty) {
        try {
            long packed = Tty.winSize(tty);
            if (packed != 0) {
                protocol.setWindowSize(packed);
            }
        } catch (Exception e) {
            // A missing window size is cosmetic; never fail the command over it.
            Main.debug("setWindowSize failed: " + e);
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
        while (true) {
            if (!out.isAlive() && (err == null || !err.isAlive())) {
                out.join();
                if (err != null) {
                    err.join();
                }
                return true;
            }
            if (deadline == 0) {
                int probe = safeExitCode();
                if (probe != Protocol.EXIT_CODE_UNSET) {
                    // Remote reaped: anything it ever wrote is already in kernel
                    // buffers or in the server's in-flight copy — milliseconds away.
                    deadline = System.nanoTime() + DRAIN_GRACE_MS * 1_000_000L;
                }
            } else if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(POLL_STEP_MS);
        }
    }

    private int awaitStatus() throws Exception {
        long deadline = System.nanoTime() + STATUS_DEADLINE_MS * 1_000_000L;
        Thread.sleep(POLL_MIN_MS);
        while (true) {
            int v = protocol.getExitCode();
            if (v != Protocol.EXIT_CODE_UNSET) {
                if (v < 0) {
                    // No host registered for our pid, or waitpid failed.
                    warn("server reported no exit status for this session");
                    return STATUS_UNAVAILABLE;
                }
                return v & 0xff;
            }
            if (System.nanoTime() > deadline) {
                warn("timed out waiting for the remote exit status");
                return STATUS_UNAVAILABLE;
            }
            Thread.sleep(POLL_STEP_MS);
        }
    }

    private int safeExitCode() {
        try {
            return protocol.getExitCode();
        } catch (Exception e) {
            return Protocol.EXIT_CODE_UNSET;
        }
    }

    private static void closeQuietly(FileDescriptor fd) {
        try {
            Os.close(fd);
        } catch (ErrnoException ignored) {
            // best effort
        }
    }

    private static void warn(String message) {
        try {
            byte[] b = ("rish: " + message + "\n").getBytes("UTF-8");
            Os.write(FileDescriptor.err, b, 0, b.length);
        } catch (Exception ignored) {
            // diagnostics must never be fatal
        }
    }
}
