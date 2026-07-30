/*
 * Copyright (c) 2026 Bingchen Gong
 * SPDX-License-Identifier: MIT
 *
 * A joinable byte pump.  This exists in Java, rather than in the native
 * transfer_async() upstream uses, for one reason: a Java Thread can be joined,
 * and the join is what makes the data barrier real.
 *
 * Upstream's stdout pump lives in a detached pthread and the process exits via
 * System.exit() -> _exit(2) as soon as the exit status is known, discarding
 * anything that had been read into a buffer but not yet written.  Here the caller
 * runs each pump to EOF and then joins it, so every byte has reached a write(2)
 * before the process can exit.
 *
 * Binary safety: raw FileOutputStream on a FileDescriptor, never a Writer and
 * never System.out.  No charset, no buffering, one write per chunk, so a PNG
 * from `screencap -p` survives byte-exact and there is nothing left to flush.
 */
package rikka.rish.nix;

import android.system.ErrnoException;
import android.system.Os;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

final class Pump extends Thread {

    private static final int BUF = 8192;

    private final FileDescriptor in;
    private final OutputStream out;

    private volatile long bytes;
    private volatile boolean brokenPipe;
    private volatile IOException error;

    /**
     * @param in    fd to drain until EOF; closed when this thread ends
     * @param outFd destination; not closed, since it is one of our own std fds
     */
    Pump(String name, FileDescriptor in, FileDescriptor outFd) {
        super(name);
        this.in = in;
        this.out = new FileOutputStream(outFd);
        setDaemon(true);
    }

    /** Bytes successfully written. Reported in the truncation diagnostic. */
    long bytes() {
        return bytes;
    }

    /**
     * True when the destination went away (EPIPE) — the benign `| head -1` case,
     * where the remote's own status is the right answer. Distinguished from every
     * other write failure precisely because {@link #error()} must not be ignored:
     * see Session's use of firstRealFailure.
     */
    boolean brokenPipe() {
        return brokenPipe;
    }

    /** The failure that ended this pump early, or null if it reached EOF. */
    IOException error() {
        return error;
    }

    @Override
    public void run() {
        byte[] buf = new byte[BUF];
        try {
            while (true) {
                int n;
                try {
                    n = Os.read(in, buf, 0, buf.length);
                } catch (ErrnoException e) {
                    if (e.errno == android.system.OsConstants.EINTR) {
                        continue;
                    }
                    throw new IOException(e);
                }
                if (n <= 0) {
                    break; // EOF
                }
                try {
                    out.write(buf, 0, n);
                    bytes += n;
                } catch (IOException e) {
                    // Record it either way, and let the caller decide.  EPIPE is the
                    // benign case — `rish ... | head -1` closes our stdout, the server
                    // notices its own failing write and reaps the remote, so the
                    // remote's status is the right answer.  ANY OTHER failure (ENOSPC,
                    // EDQUOT, EFBIG, a closed fd) means we are silently truncating the
                    // remote's output, which must not be reported as success.
                    error = e;
                    brokenPipe = isBrokenPipe(e);
                    break;
                }
            }
        } catch (IOException e) {
            error = e;
        } finally {
            try {
                Os.close(in);
            } catch (ErrnoException ignored) {
                // best effort
            }
        }
    }

    /** EPIPE, however the platform chose to wrap it. */
    private static boolean isBrokenPipe(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ErrnoException
                    && ((ErrnoException) t).errno == android.system.OsConstants.EPIPE) {
                return true;
            }
            String m = t.getMessage();
            if (m != null && m.toLowerCase(java.util.Locale.ROOT).contains("broken pipe")) {
                return true;
            }
        }
        return false;
    }

    /** Feeds our stdin to the remote, closing the remote's stdin on EOF. */
    static Thread stdinForwarder(FileDescriptor localIn, FileDescriptor remoteWrite) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[BUF];
            try {
                while (true) {
                    int n;
                    try {
                        n = Os.read(localIn, buf, 0, buf.length);
                    } catch (ErrnoException e) {
                        if (e.errno == android.system.OsConstants.EINTR) {
                            continue;
                        }
                        break;
                    }
                    if (n <= 0) {
                        break;
                    }
                    // Loop until the whole chunk is written.  Breaking out early on a
                    // short write would silently drop the tail and leave the remote's
                    // input stream misaligned — corruption, not truncation.  Os.write
                    // throws rather than returning 0, so a genuine failure exits via
                    // the catch below.
                    int off = 0;
                    while (off < n) {
                        off += Os.write(remoteWrite, buf, off, n - off);
                    }
                }
            } catch (Throwable ignored) {
                // The remote went away; nothing useful to do.
            } finally {
                // Essential for `echo cmd | rish`: the remote shell needs EOF on
                // stdin or it waits forever.
                try {
                    Os.close(remoteWrite);
                } catch (ErrnoException ignored) {
                    // best effort
                }
            }
        }, "rish-stdin");
        // Never joined: a read(0) on an idle terminal blocks forever, so this must
        // not be able to hold the process open.
        t.setDaemon(true);
        return t;
    }
}
