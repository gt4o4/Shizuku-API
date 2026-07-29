/*
 * Copyright (c) 2026 Bingchen Gong
 * SPDX-License-Identifier: MIT
 *
 * The only native code this client needs: termios and window size on OUR OWN
 * controlling terminal.  Everything else — pipes, pumps, the exit-status
 * transaction — is Java.
 *
 * The pty itself is allocated SERVER-side (rikka_rish_RishHost.cpp opens /dev/ptmx
 * and dup2s the slave into the forked shell).  The client only ever holds ordinary
 * pipes, in both pty and pipe mode, so nothing here touches a pts master.  What
 * the client must still do is put its own tty into raw mode, so keystrokes reach
 * the remote line discipline instead of being cooked locally, and report window
 * size changes.
 *
 * Deliberately C, not C++, and linked against libc only: upstream needs
 * org.lsposed.libcxx (via Gradle prefab) because its pts.cpp uses std::function
 * and std::make_shared for the pumps.  Those pumps live in Java here, so there is
 * nothing left that wants libc++, and dropping it removes a Maven dependency and
 * a Gradle-only build feature.
 *
 * Derived from rikka/rish/src/main/cpp/{pts.cpp,rikka_rish_RishTerminal.cpp} in
 * RikkaApps/Shizuku-API (MIT): make_tty_raw/restore_fd and the tty-fd selection
 * rule are upstream's.  SIGWINCH handling is not: upstream installs a handler that
 * unlocks a pthread_mutex_t it does not own, which is undefined behaviour, and
 * blocks the signal on one thread only.  Here it is blocked process-wide and
 * consumed with sigwaitinfo(), which has defined semantics.
 */
#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <string.h>
#include <sys/ioctl.h>
#include <termios.h>
#include <unistd.h>

/* RishConstants.ATTY_*; the server reads the same bits out of the createHost parcel. */
#define ATTY_IN 1
#define ATTY_OUT (1 << 1)
#define ATTY_ERR (1 << 2)

static struct termios g_saved;
static int g_saved_fd = -1;

/*
 * Upstream's rule, kept exactly: the controlling terminal is whichever of our own
 * std fds is actually a tty, preferring stdin.  With no tty at all there is
 * nothing to put in raw mode.
 */
static int tty_fd_for(jbyte tty) {
    if (tty & ATTY_IN) {
        return STDIN_FILENO;
    }
    if (tty & ATTY_OUT) {
        return STDOUT_FILENO;
    }
    if (tty & ATTY_ERR) {
        return STDERR_FILENO;
    }
    return -1;
}

static jbyte pack_winsize(int fd, jlong *out) {
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    if (ioctl(fd, TIOCGWINSZ, &ws) == -1) {
        return 0;
    }
    /* winsize is four unsigned shorts; the server unpacks the same 8 bytes. */
    memset(out, 0, sizeof(*out));
    memcpy(out, &ws, sizeof(ws) < sizeof(*out) ? sizeof(ws) : sizeof(*out));
    return 1;
}

static jbyte nativeMask(JNIEnv *env, jclass klass) {
    (void) env;
    (void) klass;
    jbyte m = 0;
    if (isatty(STDIN_FILENO)) {
        m |= ATTY_IN;
    }
    if (isatty(STDOUT_FILENO)) {
        m |= ATTY_OUT;
    }
    if (isatty(STDERR_FILENO)) {
        m |= ATTY_ERR;
    }
    return m;
}

static jint nativeRawMode(JNIEnv *env, jclass klass, jbyte tty) {
    (void) env;
    (void) klass;
    int fd = tty_fd_for(tty);
    if (fd < 0) {
        return -1;
    }
    if (tcgetattr(fd, &g_saved) != 0) {
        return -1;
    }
    struct termios raw = g_saved;
    cfmakeraw(&raw);
    if (tcsetattr(fd, TCSANOW, &raw) != 0) {
        return -1;
    }
    g_saved_fd = fd;
    return fd;
}

static void nativeRestore(JNIEnv *env, jclass klass) {
    (void) env;
    (void) klass;
    if (g_saved_fd >= 0) {
        tcsetattr(g_saved_fd, TCSANOW, &g_saved);
        g_saved_fd = -1;
    }
}

static jlong nativeWinSize(JNIEnv *env, jclass klass, jbyte tty) {
    (void) env;
    (void) klass;
    int fd = tty_fd_for(tty);
    jlong packed = 0;
    if (fd < 0) {
        return 0;
    }
    if (!pack_winsize(fd, &packed)) {
        return 0;
    }
    return packed;
}

/*
 * Blocks until the terminal is resized, then returns the new size.  SIGWINCH is
 * blocked process-wide (every thread inherits the mask from the one that calls
 * this first) so that sigwaitinfo is its only consumer and no default disposition
 * can kill us.
 */
static jlong nativeAwaitWinch(JNIEnv *env, jclass klass, jbyte tty) {
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGWINCH);
    pthread_sigmask(SIG_BLOCK, &set, NULL);

    int sig;
    do {
        sig = sigwaitinfo(&set, NULL);
    } while (sig < 0);

    return nativeWinSize(env, klass, tty);
}

static const JNINativeMethod kMethods[] = {
        {"mask",       "()B",  (void *) nativeMask},
        {"rawMode",    "(B)I", (void *) nativeRawMode},
        {"restore",    "()V",  (void *) nativeRestore},
        {"winSize",    "(B)J", (void *) nativeWinSize},
        {"awaitWinch", "(B)J", (void *) nativeAwaitWinch},
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    /*
     * Only OUR class is looked up.  Upstream's librish.so FindClasses both
     * RishHost and RishTerminal and fails the whole load if either is missing,
     * which is what makes it awkward to reuse from a different client.
     */
    jclass klass = (*env)->FindClass(env, "rikka/rish/nix/Tty");
    if (klass == NULL) {
        return JNI_ERR;
    }
    if ((*env)->RegisterNatives(env, klass, kMethods,
                                sizeof(kMethods) / sizeof(kMethods[0])) != JNI_OK) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
