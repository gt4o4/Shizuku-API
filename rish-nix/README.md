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
| `screencap -p` PNG | — | header + 114 462 bytes intact |
| 2 MB transfer, repeated | — | 2 074 948 bytes, identical md5 ×3 |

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

**Never send an empty env array.** With `String[0]` the server's native
argv/env marshalling misbehaves; always send a populated environment (the server
discards it anyway unless `RISH_PRESERVE_ENV=1`).

**Use `Looper.prepare()`, not `prepareMainLooper()`.** The main looper refuses
`quit()` ("Main thread not allowed to quit"), and this client must stop looping
both on the reply and on the timeout. Binder transactions arrive on binder
threads either way.

**`android.jar` cannot be a `-bootclasspath`.** It is a framework jar with no
`java.lang.invoke.LambdaMetafactory`, so every lambda fails to compile with
*"Unable to find method metafactory"*. Put it on the **classpath** and let the JDK
supply `java.*`; `d8 --lib` re-checks against the framework afterwards.

## Layout

| file | purpose |
|---|---|
| `Main.java` | entry point; binder acquisition, attach, version pin, exit-code table. The only `System.exit`. |
| `Session.java` | one command end to end: pipes → createHost → pumps → both barriers → real status. Calls no `System.exit` and touches no global state, so it is the seam a privileged-side daemon would cut along. |
| `Protocol.java` | transaction codes, the single safe `transact` helper, and the local `IShizukuApplication`. |
| `Pump.java` | joinable byte pump plus the stdin forwarder. |

Pipe mode only for now (`tty = 0`), which is what scripting needs. A pty is
allocated by the *server* when the tty mask is non-zero; the client holds ordinary
pipes either way, so adding pty support later does not change the barrier logic.

## Provenance

Derived from two upstreams, both permissive:

- `rikka.rish.*` (`RishTerminal`, `RishService`, `RishConfig`) and the
  createHost/getExitCode wire format — **RikkaApps/Shizuku-API, MIT**. This
  repository's `LICENSE` is that licence, unmodified.
- The `REQUEST_BINDER` broadcast handshake in `Main.java` is derived from
  `rikka.shizuku.shell.ShizukuShellLoader` in **RikkaApps/Shizuku, Apache-2.0**.
  Changes: hidden framework calls go through reflection rather than compile-time
  stubs; the delegation into the installed manager APK's
  `moe.shizuku.manager.shell.Shell` is removed (that is where the bugs live); and
  the unconditional `System.exit(0)` after `Looper.loop()` is gone.

The interface token `moe.shizuku.server.IShizukuService` and the private rish
transaction base `30000` are not published; they were recovered from the publicly
distributed Shizuku APK and are pinned here, with the server's major version
checked at startup so a protocol change fails loudly.
