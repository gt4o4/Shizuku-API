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
 *                                                 2 getExitCode}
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

public final class Protocol {

    public static final String TOKEN = "moe.shizuku.server.IShizukuService";

    /** code = 1 + AIDL id; verified against dev.rikka.shizuku:aidl and the installed server. */
    public static final int TX_GET_VERSION = 3;
    public static final int TX_REQUEST_PERMISSION = 15;
    public static final int TX_CHECK_SELF_PERMISSION = 16;
    public static final int TX_ATTACH_APPLICATION = 18;

    /** RishConfig.transactionCodeStart, as passed by the manager APK. */
    public static final int RISH_BASE = 30000;
    public static final int TX_CREATE_HOST = RISH_BASE;
    public static final int TX_SET_WINDOW_SIZE = RISH_BASE + 1;
    public static final int TX_GET_EXIT_CODE = RISH_BASE + 2;

    /** RishHost.exitCode's initial value: "the reaper thread has not run yet". */
    public static final int EXIT_CODE_UNSET = Integer.MAX_VALUE;

    private static final String ATTACH_API_VERSION = "shizuku:attach-api-version";
    private static final String ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    private static final int API_VERSION = 13;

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
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TOKEN);
            if (body != null) {
                body.write(data);
            }
            if (!binder.transact(code, data, reply, 0)) {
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

    public void callVoid(int code, Body body) throws Exception {
        call(code, body, null);
    }

    public int getVersion() throws Exception {
        return call(TX_GET_VERSION, null, Parcel::readInt);
    }

    public boolean checkSelfPermission() throws Exception {
        return call(TX_CHECK_SELF_PERMISSION, null, r -> r.readInt() != 0);
    }

    public void requestPermission(int requestCode) throws Exception {
        callVoid(TX_REQUEST_PERMISSION, d -> d.writeInt(requestCode));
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
     * Local IShizukuApplication.  The server calls back into this after
     * attachApplication to report its version and whether we are authorised.
     * Codes are from IShizukuApplication.aidl (1 + declared id).
     */
    public static final class AppBinder extends Binder implements IInterface {
        private static final String APP_TOKEN = "moe.shizuku.server.IShizukuApplication";
        private static final int TX_BIND_APPLICATION = 2;
        private static final int TX_REQUEST_PERMISSION_RESULT = 3;
        private static final int TX_SHOW_PERMISSION_CONFIRMATION = 10001;

        private static final String REPLY_VERSION = "shizuku:attach-reply-version";
        private static final String REPLY_PERMISSION = "shizuku:attach-reply-permission-granted";

        public volatile int serverVersion = -1;
        public volatile boolean permissionGranted;

        public AppBinder() {
            attachInterface(this, APP_TOKEN);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            switch (code) {
                case TX_BIND_APPLICATION: {
                    data.enforceInterface(APP_TOKEN);
                    if (data.readInt() != 0) {
                        Bundle b = Bundle.CREATOR.createFromParcel(data);
                        b.setClassLoader(AppBinder.class.getClassLoader());
                        serverVersion = b.getInt(REPLY_VERSION, -1);
                        permissionGranted = b.getBoolean(REPLY_PERMISSION, false);
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
                case TX_REQUEST_PERMISSION_RESULT:
                case TX_SHOW_PERMISSION_CONFIRMATION: {
                    // Unused by a non-interactive client, but must be answered so
                    // the server never blocks waiting on us.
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
