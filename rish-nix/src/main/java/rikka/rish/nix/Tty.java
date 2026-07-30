/*
 * Copyright (c) 2026 Bingchen Gong
 * SPDX-License-Identifier: MIT
 *
 * Our own terminal: the tty mask, raw mode, and window size.  Backed by
 * librish-nix.so (src/main/cpp/rish_tty.c), loaded from an absolute path supplied
 * by the wrapper via -Drish.nativeLib.
 *
 * System.load with an absolute path rather than System.loadLibrary: our dex is on
 * the system classloader (via -Djava.class.path), whose library search path is
 * /system/lib64 and friends, so a name lookup would never find a Nix store path.
 * An absolute path also fails with the path in the message instead of a bare
 * UnsatisfiedLinkError.
 *
 * If the library is missing or will not load we degrade to pipe mode rather than
 * failing: correct exit codes and stream routing do not depend on any of this, and
 * a scripted caller would rather have a working pipe than an error about ioctls.
 */
package rikka.rish.nix;

final class Tty {

    /** RishConstants.ATTY_*; the server reads the same bits from the parcel. */
    static final byte ATTY_IN = 1;
    static final byte ATTY_OUT = 1 << 1;
    static final byte ATTY_ERR = 1 << 2;
    static final byte ATTY_ALL = ATTY_IN | ATTY_OUT | ATTY_ERR;

    private static boolean available;

    private Tty() {
    }

    /** @return true if the native tty helpers are usable. */
    static boolean load() {
        String path = System.getProperty("rish.nativeLib");
        if (path == null || path.isEmpty()) {
            Client.debug("rish.nativeLib is unset; pty support disabled");
            return false;
        }
        try {
            System.load(path);
            available = true;
        } catch (Throwable t) {
            Client.debug("could not load " + path + ": " + t);
            available = false;
        }
        return available;
    }

    static boolean available() {
        return available;
    }

    /**
     * Which of our own std fds are terminals.  Decides whether the SERVER
     * allocates a pty, and whether we must put our own terminal into raw mode.
     */
    static byte currentMask() {
        return available ? mask() : 0;
    }

    static native byte mask();

    /** @return the tty fd now in raw mode, or -1 if there is no terminal. */
    static native int rawMode(byte tty);

    /**
     * Restore the saved terminal modes.  Safe to call unconditionally — Session's
     * finally does, so that a throw between rawMode and teardown cannot leave the
     * user's terminal raw.  The availability check is here rather than at the call
     * site because invoking a native method at all is what fails when the library
     * never loaded: without it this throws UnsatisfiedLinkError out of a finally
     * block and turns a working command into exit 123.
     */
    static void restore() {
        if (available) {
            nativeRestore();
        }
    }

    private static native void nativeRestore();

    /** TIOCGWINSZ packed into a long, in the layout the server unpacks. */
    static native long winSize(byte tty);

    /** Blocks until SIGWINCH, then returns the new packed size. */
    static native long awaitWinch(byte tty);
}
