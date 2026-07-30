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
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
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

/*
 * The server unpacks this with `*((winsize *) &size)` under its own
 * static_assert, so the two sizes must agree exactly.  Assert it rather than
 * clamping with a min(): a clamp would silently truncate on a platform where they
 * diverge, turning a build error into a garbage window size at runtime.
 */
_Static_assert(sizeof(jlong) == sizeof(struct winsize),
               "winsize must pack exactly into a jlong");

static jbyte pack_winsize(int fd, jlong *out) {
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    if (ioctl(fd, TIOCGWINSZ, &ws) == -1) {
        return 0;
    }
    memcpy(out, &ws, sizeof(ws));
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

/*
 * tcsetattr from a process that is not in the terminal's foreground process group
 * makes the kernel send SIGTTOU to our whole group, whose default action is STOP.
 * `rish -c 'sleep 1' &` from a job-control shell would therefore appear to hang
 * (jobs shows "Stopped").  Ignore SIGTTOU across the call and restore the previous
 * disposition afterwards.
 */
static int set_termios_quietly(int fd, const struct termios *t) {
    struct sigaction ign, prev;
    memset(&ign, 0, sizeof(ign));
    ign.sa_handler = SIG_IGN;
    int have_prev = sigaction(SIGTTOU, &ign, &prev) == 0;
    int rc = tcsetattr(fd, TCSANOW, t);
    if (have_prev) {
        sigaction(SIGTTOU, &prev, NULL);
    }
    return rc;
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
    if (set_termios_quietly(fd, &raw) != 0) {
        return -1;
    }
    g_saved_fd = fd;
    return fd;
}

static void nativeRestore(JNIEnv *env, jclass klass) {
    (void) env;
    (void) klass;
    if (g_saved_fd >= 0) {
        /* A failed restore leaves the terminal raw, which is the most user-visible
         * failure this file can produce, so it is worth a word on stderr. */
        if (set_termios_quietly(g_saved_fd, &g_saved) != 0) {
            static const char msg[] = "rish: could not restore terminal modes\n";
            ssize_t ignored = write(STDERR_FILENO, msg, sizeof(msg) - 1);
            (void) ignored;
        }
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
 * SIGWINCH wakeup, via a self-pipe.
 *
 * The previous implementation could never fire, and it is worth recording why
 * because the mistake is subtle.  It called pthread_sigmask(SIG_BLOCK) on the
 * watcher thread and then sigwaitinfo()'d — but pthread_sigmask is per-thread and
 * masks are inherited only by threads created afterwards, so no other thread
 * blocked SIGWINCH.  Crucially, NO handler was installed either: the disposition
 * stayed SIG_DFL, and SIGWINCH is in the kernel's implicit-ignore set, so the
 * signal was discarded at send time (the check is made against the thread-group
 * leader, which did not block it) and never became pending for sigwaitinfo to
 * dequeue.  Confirmed empirically: resizing a pty mid-session left the remote at
 * its original size.  It did NOT kill the client — ignore, not terminate, is the
 * default — so the bug was silence rather than death.
 *
 * Installing a handler is what makes the signal deliverable at all, so this
 * deliberately does NOT block SIGWINCH anywhere: with a handler-based scheme,
 * blocking it everywhere would queue it forever and never post.  The handler does
 * nothing but write one byte, which is async-signal-safe — unlike upstream's
 * approach of unlocking a pthread_mutex_t it does not own.
 */
static int g_winch_pipe[2] = { -1, -1 };

static void winch_handler(int sig) {
    (void) sig;
    if (g_winch_pipe[1] >= 0) {
        const char b = 'w';
        ssize_t ignored = write(g_winch_pipe[1], &b, 1);
        (void) ignored; /* a full pipe already means a pending wakeup */
    }
}

/* Called once from JNI_OnLoad, on whichever thread loaded us (the main thread). */
static void winch_init(void) {
    if (pipe(g_winch_pipe) != 0) {
        g_winch_pipe[0] = g_winch_pipe[1] = -1;
        return;
    }
    for (int i = 0; i < 2; i++) {
        int fl = fcntl(g_winch_pipe[i], F_GETFD);
        if (fl >= 0) {
            fcntl(g_winch_pipe[i], F_SETFD, fl | FD_CLOEXEC);
        }
    }
    /* The write end must never block the handler. */
    int fl = fcntl(g_winch_pipe[1], F_GETFL);
    if (fl >= 0) {
        fcntl(g_winch_pipe[1], F_SETFL, fl | O_NONBLOCK);
    }

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = winch_handler;
    sigemptyset(&sa.sa_mask);
    /* SA_RESTART so this cannot break blocking calls in unrelated ART threads. */
    sa.sa_flags = SA_RESTART;
    sigaction(SIGWINCH, &sa, NULL);
}

/** Blocks until the terminal is resized, then returns the new size. */
static jlong nativeAwaitWinch(JNIEnv *env, jclass klass, jbyte tty) {
    if (g_winch_pipe[0] < 0) {
        return 0; /* no wakeup channel; the caller stops watching */
    }
    for (;;) {
        char b;
        ssize_t n = read(g_winch_pipe[0], &b, 1);
        if (n > 0) {
            return nativeWinSize(env, klass, tty);
        }
        if (n == 0) {
            return 0; /* write end closed */
        }
        if (errno == EINTR) {
            continue; /* our own handler can interrupt this read */
        }
        return 0; /* a persistent error must not become a hot spin */
    }
}

static const JNINativeMethod kMethods[] = {
        {"mask",         "()B",  (void *) nativeMask},
        {"rawMode",      "(B)I", (void *) nativeRawMode},
        {"nativeRestore", "()V", (void *) nativeRestore},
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
        /* Returning from JNI_OnLoad with a pending exception violates the JNI
         * contract; under -Xcheck:jni ART aborts the VM instead of letting
         * System.load fail cleanly, which Tty.load() is written to cope with. */
        (*env)->ExceptionClear(env);
        return JNI_ERR;
    }
    if ((*env)->RegisterNatives(env, klass, kMethods,
                                sizeof(kMethods) / sizeof(kMethods[0])) != JNI_OK) {
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, klass);
        return JNI_ERR;
    }
    (*env)->DeleteLocalRef(env, klass);

    /* Install the SIGWINCH handler here: JNI_OnLoad runs on the thread that called
     * System.load, i.e. our main thread, before any pump or watcher exists. */
    winch_init();
    return JNI_VERSION_1_6;
}
