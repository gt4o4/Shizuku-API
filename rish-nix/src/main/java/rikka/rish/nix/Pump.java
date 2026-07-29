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
    private final boolean closeInOnExit;

    private volatile long bytes;
    private volatile boolean brokenPipe;
    private volatile IOException error;

    /**
     * @param in    fd to drain until EOF
     * @param outFd destination; not closed, since it is one of our own std fds
     */
    Pump(String name, FileDescriptor in, FileDescriptor outFd, boolean closeInOnExit) {
        super(name);
        this.in = in;
        this.out = new FileOutputStream(outFd);
        this.closeInOnExit = closeInOnExit;
        setDaemon(true);
    }

    long bytes() {
        return bytes;
    }

    boolean brokenPipe() {
        return brokenPipe;
    }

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
                    // EIO on a pty master is that side's EOF, not a failure.
                    if (e.errno == android.system.OsConstants.EIO) {
                        break;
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
                    // `rish ... | head -1` closes our stdout.  Stop pumping and let
                    // the caller proceed to the status barrier; the server notices
                    // its own failing write and reaps the remote.
                    brokenPipe = true;
                    break;
                }
            }
        } catch (IOException e) {
            error = e;
        } finally {
            if (closeInOnExit) {
                try {
                    Os.close(in);
                } catch (ErrnoException ignored) {
                    // best effort
                }
            }
        }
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
                    int off = 0;
                    while (off < n) {
                        int w = Os.write(remoteWrite, buf, off, n - off);
                        if (w <= 0) {
                            break;
                        }
                        off += w;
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
