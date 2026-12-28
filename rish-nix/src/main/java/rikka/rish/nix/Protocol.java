/*
 * Copyright (c) 2026 Bingchen Gong
 * SPDX-License-Identifier: MIT
 *
 * Wire protocol for the Shizuku privileged server, reimplemented from
 * RikkaApps/Shizuku-API (MIT): rish/src/main/java/rikka/rish/{RishConfig,
 * RishTerminal}.java and api/src/main/java/rikka/shizuku/Shizuku.java.
 *
 * Two transaction families live on the same binder:
 *
 *   public  IShizukuService  ...  code = 1 + the id declared in IShizukuService.aidl
 *   private rish protocol    ...  code = 30000 + {0 createHost, 1 setWindowSize,
 *                                                 2 getExitCode,
 *                                                 3 createDirectHost, gt4o4's server only}
 *
 * The 30000 base and the interface token are published nowhere; upstream's
 * manager APK passes them to RishConfig.init() at runtime.  They are pinned here
 * and the server's version is checked at startup, so a protocol change fails
 * loudly instead of misbehaving.
 *
 * EVERY transaction goes through call() below, which always passes a real reply
 * Parcel.  That is deliberate, and it is the fix for upstream's exit-status bug:
 * RishTerminal.requestExitCode() passes `null` as the reply and then reads from a
 * separate, empty Parcel, so readInt() runs past the end and yields 0 — which is
 * why upstream reports exit 0 for everything.  One choke point makes that class
 * of mistake unrepresentable.
 */
package rikka.rish.nix;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class Protocol {

    public static final String TOKEN = "moe.shizuku.server.IShizukuService";

    /** code = 1 + AIDL id; verified against dev.rikka.shizuku:aidl and the installed server. */
    public static final int TX_GET_VERSION = 3;
    public static final int TX_REQUEST_PERMISSION = 15;
    public static final int TX_CHECK_SELF_PERMISSION = 16;
    public static final int TX_SHOULD_SHOW_RATIONALE = 17;
    public static final int TX_ATTACH_APPLICATION = 18;

    /** RishConfig.transactionCodeStart, as passed by the manager APK. */
    public static final int RISH_BASE = 30000;
    public static final int TX_CREATE_HOST = RISH_BASE;
    public static final int TX_SET_WINDOW_SIZE = RISH_BASE + 1;
    public static final int TX_GET_EXIT_CODE = RISH_BASE + 2;
    public static final int TX_CREATE_DIRECT_HOST = RISH_BASE + 3;

    /** RishHost.exitCode's initial value: "the reaper thread has not run yet". */
    public static final int EXIT_CODE_UNSET = Integer.MAX_VALUE;

    private static final String ATTACH_API_VERSION = "shizuku:attach-api-version";
    private static final String ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    private static final int API_VERSION = 13;

    private static final String REQUEST_REPLY_ALLOWED = "shizuku:request-permission-reply-allowed";
    /** Echoed back with the answer.  One request per process, so one code. */
    private static final int REQUEST_CODE = 0;

    private final IBinder binder;

    public Protocol(IBinder binder) {
        this.binder = binder;
    }

    /** Writes the request body into an already-tokenised Parcel. */
    public interface Body {
        void write(Parcel data) throws Exception;
    }

    /** Reads the result out of the reply while it is still valid. */
    public interface Reader<T> {
        T read(Parcel reply) throws Exception;
    }

    /**
     * The only transact() in this program.  Always supplies a reply Parcel, always
     * rethrows a server-side exception, and reports a refused transaction rather
     * than silently yielding a default value.  The reply is read inside the call
     * so it can be recycled here and never escapes as a dangling Parcel.
     */
    public <T> T call(int code, Body body, Reader<T> reader) throws Exception {
        return call(code, body, reader, null);
    }

    /** With an answer of our own for a server that does not know the transaction. */
    public <T> T call(int code, Body body, Reader<T> reader, T unknown) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TOKEN);
            if (body != null) {
                body.write(data);
            }
            if (!binder.transact(code, data, reply, 0)) {
                if (unknown != null) {
                    return unknown;
                }
                throw new ProtocolMismatch(
                        "server refused transaction " + code
                                + "; the Shizuku private protocol has changed");
            }
            reply.readException(); // rethrows the server's SecurityException etc.
            return reader == null ? null : reader.read(reply);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public boolean isAlive() {
        return binder.pingBinder();
    }

    public void callVoid(int code, Body body) throws Exception {
        call(code, body, null);
    }

    public int getVersion() throws Exception {
        return call(TX_GET_VERSION, null, Parcel::readInt);
    }

    public boolean checkSelfPermission() throws Exception {
        return call(TX_CHECK_SELF_PERMISSION, null, r -> r.readInt() != 0);
    }

    /**
     * True when the user has refused this uid for good.  The server then answers
     * requestPermission with "no" at once and shows nothing.
     */
    public boolean shouldShowRequestPermissionRationale() throws Exception {
        return call(TX_SHOULD_SHOW_RATIONALE, null, r -> r.readInt() != 0);
    }

    /**
     * Has the server open the Shizuku app's "allow this app?" dialog.  Returns as
     * soon as the dialog is started; the answer arrives on {@link AppBinder}.
     */
    public void requestPermission() throws Exception {
        callVoid(TX_REQUEST_PERMISSION, d -> d.writeInt(REQUEST_CODE));
    }

    /** RishHost.getExitCode(): EXIT_CODE_UNSET until the server's reaper runs. */
    public int getExitCode() throws Exception {
        return call(TX_GET_EXIT_CODE, null, Parcel::readInt);
    }

    public void setWindowSize(long packed) throws Exception {
        callVoid(TX_SET_WINDOW_SIZE, d -> d.writeLong(packed));
    }

    /**
     * Registers this (uid, pid) as an attached client.  Mandatory: the server's
     * Service.enforceCallingPermission() rejects callers with no client record,
     * so createHost throws SecurityException until this succeeds.
     */
    public void attachApplication(IBinder application, String packageName) throws Exception {
        Bundle args = new Bundle();
        args.putInt(ATTACH_API_VERSION, API_VERSION);
        args.putString(ATTACH_PACKAGE_NAME, packageName);
        callVoid(TX_ATTACH_APPLICATION, d -> {
            d.writeStrongBinder(application);
            d.writeInt(1); // non-null Bundle marker
            args.writeToParcel(d, 0);
        });
    }

    /** Raised when the server does not speak the protocol we pinned. */
    public static final class ProtocolMismatch extends RemoteException {
        public ProtocolMismatch(String message) {
            super(message);
        }
    }

    /**
     * Local IShizukuApplication.  The server needs a binder to call back into or
     * attachApplication is refused, but we deliberately read nothing out of
     * bindApplication: it reports the server version and our permission, both of
     * which we then fetch synchronously anyway (getVersion / checkSelfPermission),
     * and doing it synchronously avoids depending on a `oneway` callback having
     * landed.  The answer to requestPermission has no synchronous form, so that one
     * callback is read, and handed to whoever waits in awaitPermissionResult.
     *
     * showPermissionConfirmation is NOT oneway, so answering every code we are sent
     * is what keeps the server from blocking on us.  Codes are from
     * IShizukuApplication.aidl (1 + declared id).
     */
    public static final class AppBinder extends Binder implements IInterface {
        private static final String APP_TOKEN = "moe.shizuku.server.IShizukuApplication";
        private static final int TX_BIND_APPLICATION = 2;
        private static final int TX_REQUEST_PERMISSION_RESULT = 3;
        private static final int TX_SHOW_PERMISSION_CONFIRMATION = 10001;

        private final ArrayBlockingQueue<Boolean> permissionResult = new ArrayBlockingQueue<>(1);

        public AppBinder() {
            attachInterface(this, APP_TOKEN);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        /** The user's answer to requestPermission, or null if none came in time. */
        public Boolean awaitPermissionResult(long timeoutMs) throws InterruptedException {
            return permissionResult.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }

        /** oneway void dispatchRequestPermissionResult(int requestCode, in Bundle data) */
        private void readPermissionResult(Parcel data) {
            data.enforceInterface(APP_TOKEN);
            int requestCode = data.readInt();
            Bundle result = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
            if (requestCode == REQUEST_CODE && result != null) {
                // offer, not put: this is a binder thread and must not wait on us.
                permissionResult.offer(result.getBoolean(REQUEST_REPLY_ALLOWED, false));
            }
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            switch (code) {
                case TX_REQUEST_PERMISSION_RESULT:
                    readPermissionResult(data);
                    // fall through to the common answer
                case TX_BIND_APPLICATION:
                case TX_SHOW_PERMISSION_CONFIRMATION: {
                    // Must be answered so the server never blocks waiting on us.
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }
}
