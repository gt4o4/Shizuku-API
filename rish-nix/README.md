# rish-nix — a replacement `rish` client

A drop-in replacement for the client half of Shizuku's `rish`, fixing two defects
that make upstream unusable for scripting. Built as a bare `.dex` and run by
`app_process`; no Gradle, no AAR, no APK.

Measured on a HUAWEI GRL-AL10, Android 12 (SDK 31), user build, no root, against
the Shizuku 13.6.0 server (the current latest release):

| check | upstream `rish` | `rish-nix` |
|---|---|---|
| `exit 0/1/7/42/127` | `0` for every one | exact |
| `echo MARKER` into a pipe, 20 trials | 12/20 | **20/20** |
| remote stderr reaching our stderr, 10 trials | **0/10** | **10/10** |
| stdout / stderr kept apart | crossed | correct |
| `screencap -p` PNG | — | header + bytes intact |
| 2 MB transfer, repeated | — | 2 074 948 bytes, identical md5 |
| pty: remote `tty` | `/dev/pts/N` | `/dev/pts/N` (parity) |
| pty: resize mid-session | ignored | remote `stty size` follows |
| local write fails | remote's status (0) | **119** + byte count |
| payload redirects its own streams | — | its real status, not a 5 s timeout |

## Why upstream fails

Both defects are one-line client bugs in `rish/src/main/java/rikka/rish/RishTerminal.java`,
which is loaded from the **installed Shizuku APK** — which is why replacing only
the loader dex cannot fix them, and why this module carries its own client.

**Exit status is always 0** — `requestExitCode()` calls
`transact(code, data, null, 0)`, passing `null` as the reply Parcel, and then reads
`reply.readInt()` from a *different*, freshly-obtained, empty Parcel. Reading past
the end of an empty Parcel yields `0`, so every command reports success.

**Output is misrouted, not lost** — `start()` reads:

```java
ttyFd = start(tty, getFd(stdin, 1), getFd(stdout, 0), getFd(stdout, 0));
//                                  stdout            ^ the stderr argument
```

The stdout pipe's read end is passed as *both* the stdout and the stderr
argument, so two native pump threads `read()` the same pipe and each chunk lands
on fd 1 or fd 2 by coin flip. A real `stderr` pipe *is* created and handed to the
server, but its read end is never read — so remote stderr is discarded entirely
(measured 0/10), and a remote command writing more than one pipe buffer to stderr
blocks forever.

Neither is a flush race, which is why adding a trailing `sleep` does not help.

## What this client does differently

- **One `transact()` choke point** (`Protocol.call`) that always passes a real
  reply Parcel, so the exit-status bug is unrepresentable.
- **Polls past `RishHost`'s `Integer.MAX_VALUE` sentinel.** The server sets its
  exit code from a thread it never joins, so a naive read gets the sentinel and
  `System.exit()` would report 255.
- **Three separate pipes, pumped in Java**, each from its own named field. Java
  threads can be *joined*, and the join is the real fix for truncation: every byte
  reaches a `write(2)` before the process may exit.
- **No pipe at all where the command can have ours.** Without a terminal, whichever of
  our three descriptors is a pipe, a socket or a device goes to the command as it is
  (transaction 3, `createDirectHost`, of the server in this fork's branch `shizuku`):
  it sees the end of its input, a reader that is gone is a SIGPIPE to it (status 141,
  as in any shell), a loop around `rish` keeps its own input, and nothing is copied.
  The server answers with a pidfd, which says when the command has ended. A file and
  our terminal are still pumped: the shell user may use an app's file but not open it
  (`/dev/stdin`), and may not have its terminal at all. A command line that names
  `/dev/stdin`, `/dev/stdout`, `/dev/stderr` or `/dev/fd/N` gets pipes of the server's
  for all three, since a pipe can be opened again by whoever made it only. A server
  that does not know the transaction gets the old one.
- **Two independent barriers**: drain both output streams to EOF and join the
  pumps (data), then await the status (status). Neither alone is sufficient — EOF
  without a join still races `System.exit`, and the status says nothing about
  bytes still in flight. Both are deadline-bounded so a remote grandchild holding
  the pipe open cannot hang us.
- **Raw `FileOutputStream` on `FileDescriptor.out`/`.err`**, never `System.out`
  and never a `Writer`, so output is binary-safe and there is nothing buffered
  left to flush.

## Traps found the hard way

**Do not prepend the shell to argv.** The server supplies `/system/bin/sh` as
`argv[0]` and appends what you send, exactly as upstream's `Rish.start` passes
`main`'s args through verbatim. Sending `/system/bin/sh` yourself produces
`sh /system/bin/sh -c …`, so the shell reads the `sh` *binary* as a script and
emits a torrent of `can't create …`, `syntax error`, and fragments of mksh's
`.rodata`. It looks exactly like fd corruption and is nothing of the kind.

**Attach before anything else.** The server's `enforceCallingPermission()` gates
almost every transaction on an attached `(uid, pid)` client record — including
`getVersion`, which fails with *"Permission Denial: getVersion from pid=N is not
an attached client"*. `attachApplication` (code 18) must be the first call.

**Then permission, before the version probe.** `getVersion` is gated on the client
being *authorised*, not merely attached, and the server keeps its own list of
authorised uids, which it fills from Android's runtime permission only when it
starts. After `pm grant <package> moe.shizuku.manager.permission.API_V23` against
a running server, `dumpsys package` shows the permission granted while every gated
call still fails with *"Permission Denial: getVersion from pid=N requires
permission"*. `checkSelfPermission` and `requestPermission` need only the client
record, so the client checks first and, when refused, has the server open the
Shizuku app's dialog and waits up to 60 s for the answer (exit 121 otherwise).
"Allow all the time" updates the running server, its saved list and the runtime
permission at once; the dialog outlives a client that gave up, and answering it
later still authorises the next run. The dialog is the only way in short of
restarting the server: the Shizuku app lists an unauthorised app only if its
manifest carries `moe.shizuku.client.V3_SUPPORT`, which a terminal app does not.

**`-Drish.program=CLASS` hands over to somebody else's program** in the same dex, after
attach and permission: `static int run(String[] args, IBinder binder)`. The loader and
this client are then its way to Shizuku's binder.

**The env is sent in full, but the server discards it** unless the array contains
`RISH_PRESERVE_ENV=1` — it scans for exactly that, then sets `env = null` for a
non-root server. So `String[0]` and a full environment reach the child identically.
An earlier note here blamed an empty array for a garbled remote script; that was a
misdiagnosis of the duplicated-`argv[0]` trap above, which was fixed in the same edit.

**The remote cwd is the invoking cwd, and often ignored.** The server gates `chdir`
on `access(dir, X_OK)`, which uid 2000 cannot satisfy for app-private storage, so a
cwd under `$HOME` silently leaves the remote in the server's directory. Sending
`$HOME` (as this client first did) can therefore never work; sending `user.dir`
matches upstream and works wherever the directory is world-executable.

**The loader owns the Looper, and arms a 5-second suicide timer.** `Client.main`
calls `handler.removeCallbacksAndMessages(null)` first thing, because upstream's
`postDelayed(abort, 5000)` calls `System.exit(1)` with a "Request timeout … battery
optimization" message. It covers the pre-handoff window only; left armed it caps
every privileged command at five seconds. It must be the `(null)` form — the abort is
an unnamed lambda we hold no reference to.

**`android.jar` cannot be a `-bootclasspath`.** It is a framework jar with no
`java.lang.invoke.LambdaMetafactory`, so every lambda fails to compile with
*"Unable to find method metafactory"*. Put it on the **classpath** and let the JDK
supply `java.*`; `d8 --lib` re-checks against the framework afterwards.

## Layout

| file | purpose |
|---|---|
| `Client.java` | entered by upstream's `ShizukuShellLoader` with the binder already acquired; attach, permission, version floor, arg parsing, exit-code table. The only `System.exit`. |
| `Session.java` | one command end to end: pipes → createHost → pumps → both barriers → real status. Calls no `System.exit` and touches no global state, so it is the seam a privileged-side daemon would cut along. |
| `Protocol.java` | transaction codes, the single safe `transact` helper, and the local `IShizukuApplication`. |
| `Pump.java` | joinable byte pump plus the stdin forwarder. |

Both pipe and pty mode. The pty is allocated by the *server*; the client holds
ordinary pipes either way, which is why the barrier logic is identical in both.

**The server only implements masks 0, 2, 3, 6 and 7.** It opens a pty whenever the
mask is non-zero but reads the master only when stdout is a tty, so masks 1, 4 and 5
hand the child a pty nobody drains — remote stderr is discarded outright and the
remote eventually blocks. Mask 5 is the everyday `rish -c 'screencap -p' > x.png`
from a terminal. `Client.sanitise` therefore normalises the mask in one place (and
before `separateStderr` is derived from it, or the `createHost` parcel would
desynchronise): no native helper → pipes, `ATTY_IN` cleared unless stdin really is a
tty, and any mask without `ATTY_OUT` → pipes.

Raw mode is entered only when `ATTY_IN` is set. Doing it for any non-zero mask
cleared `ISIG` on a terminal nothing was reading, which made
`echo x | rish -c 'sleep 60'` uninterruptible.

## Provenance

Derived from two upstreams, both permissive:

- `rikka.rish.*` (`RishTerminal`, `RishService`, `RishConfig`) and the
  createHost/getExitCode wire format — **RikkaApps/Shizuku-API, MIT**. This
  repository's `LICENSE` is that licence, unmodified.
- The `REQUEST_BINDER` handshake is no longer reimplemented here at all: upstream's
  `rikka.shizuku.shell.ShizukuShellLoader` (**RikkaApps/Shizuku, Apache-2.0**) is
  compiled into the same dex and reflects into `Client.main`, so there is only one
  handshake to maintain and we inherit its Android 8.0/8.1 fallback. The fork of that
  file removes the `BaseDexClassLoader` hop into the manager APK — which is what
  eliminated the `dev.rikka.tools.refine` dependency and made the dex buildable with
  plain `javac` + `d8` — and drops package auto-detection so
  `dev.rikka.hidden:compat` is not dexed.

The interface token `moe.shizuku.server.IShizukuService` and the private rish
transaction base `30000` are not published; they were recovered from the publicly
distributed Shizuku APK and are pinned here, with the server's major version
checked at startup so a protocol change fails loudly.
