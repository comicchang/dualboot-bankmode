package com.local.bankmode;

import android.content.ContentProviderClient;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.os.SystemClock;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import moe.shizuku.api.BinderContainer;

/**
 * Minimal hand-written Shizuku v13 client (zero dependencies, zero network).
 *
 * Protocol reverse-engineered from the manager APK actually installed on the
 * device (moe.shizuku.privileged.api 13.6/13.7, classes.dex + rish_shizuku.dex):
 *
 *  - Binder acquisition (per-app; the manager's provider is guarded by
 *    INTERACT_ACROSS_USERS_FULL so a normal app cannot call sendBinder):
 *      broadcast  "rikka.shizuku.intent.action.REQUEST_BINDER"
 *        setPackage("moe.shizuku.privileged.api"), FLAG_INCLUDE_STOPPED_PACKAGES,
 *        extra "data" = Bundle with putBinder("binder", ourCallback)
 *    The manager's BinderRequestReceiver calls our callback oneway with
 *    transaction code 1 carrying (strongBinder=IShizukuService, String). This
 *    mirrors rish_shizuku.dex exactly (its K.onTransact accepts code 1 the
 *    same way). A ServiceManager legacy-name lookup (v12 style) is kept as a
 *    cheap first attempt, and the provider sendBinder call as a bonus path.
 *
 *  - Authorization is per-app server-side: every API dispatch passes through
 *    the server's a.p(name) gate which rejects callers without an attached,
 *    granted client record. Handshake:
 *      1. attachApplication — IShizukuService code 18, parcel =
 *         (strongBinder=our callback as IShizukuApplication, typed Bundle
 *         {shizuku:attach-package-name, shizuku:attach-api-version}).
 *         Verified against the server stub (routes into s() which reads those
 *         bundle keys); code 14 (binder + String pkg) kept as fallback.
 *         Attaching while ungranted is what makes the server pop the manager's
 *         authorization dialog ("moe.shizuku.privileged.api.intent.action
 *         .REQUEST_PERMISSION" flow).
 *      2. checkSelfPermission — code 16 (session grant) then code 17
 *         (persistent grant), both writeNoException + writeInt(bool).
 *      3. poll 16/17 until the user allows, then call APIs.
 *
 *  - IShizukuService token "moe.shizuku.server.IShizukuService":
 *      8  newProcess(String[] cmd, String[] env, String dir) -> IRemoteProcess
 *         (server runs Runtime.exec with its shell/root uid; denied callers
 *         get a SecurityException in the reply)
 *  - IRemoteProcess token "moe.shizuku.server.IRemoteProcess":
 *      1 getOutputStream, 2 getInputStream, 3 getErrorStream, 4 waitFor
 */
final class ShizukuHelper {

    private static final String MANAGER_PKG = "moe.shizuku.privileged.api";
    private static final String AUTHORITY = MANAGER_PKG + ".shizuku";
    private static final String ACTION_REQUEST_BINDER =
            "rikka.shizuku.intent.action.REQUEST_BINDER";
    private static final String METHOD_SEND_BINDER = "sendBinder";
    private static final String BUNDLE_KEY_BINDER =
            "moe.shizuku.privileged.api.intent.extra.BINDER";
    private static final String SVC_SERVICE = "moe.shizuku.server.IShizukuService";
    private static final String SVC_REMOTE_PROCESS = "moe.shizuku.server.IRemoteProcess";
    private static final String KEY_ATTACH_PKG = "shizuku:attach-package-name";
    private static final String KEY_ATTACH_API = "shizuku:attach-api-version";

    /** v12-style binder names checked first (absent on v13 but harmless). */
    private static final String[] LEGACY_BINDER_NAMES = {
            "user_service", "shizuku", "moe.shizuku.privileged.api.IPrivilegedService"
    };

    private static final int TX_NEW_PROCESS = 8;
    private static final int TX_REQUEST_PERMISSION = 15;
    private static final int TX_ATTACH_APP_BUNDLE = 18;
    private static final int TX_ATTACH_APP_STRING = 14;
    private static final int TX_CHECK_GRANTED_SESSION = 16;
    private static final int TX_CHECK_GRANTED_PERSIST = 17;
    private static final int TX_REMOTE_GET_INPUT_STREAM = 2;
    private static final int TX_REMOTE_WAIT_FOR = 4;

    private static final int MAX_PROVIDER_RETRIES = 6;

    /** execReboot() result codes. */
    static final int OK = 0;
    static final int ERR_NO_SERVICE = -10;
    static final int ERR_ATTACH = -11;
    static final int ERR_EXEC = -12;
    static final int ERR_DENIED = -20;

    /** The IShizukuService binder once delivered; binder-pool writes, UI reads. */
    private static volatile IBinder sService;
    private static volatile boolean sAttached;

    /** Fired when the server pushes an event on our application callback. */
    private static volatile Runnable sPermissionPrompt;

    private ShizukuHelper() {
    }

    /**
     * Our callback binder, dual role:
     *  - code 1: manager -> us, binder delivery (strongBinder, String)
     *  - code 2/3: server -> us on the attached IShizukuApplication
     *    (attach reply / permission-dialog push); we surface a prompt hook
     *    and otherwise swallow — authorization is polled instead.
     */
    private static final Binder sCallback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == 1) {
                IBinder b = data.readStrongBinder();
                data.readString();
                if (b != null && b.pingBinder()) {
                    sService = b;
                }
                return true;
            }
            if (code == 2 || code == 3) {
                Runnable r = sPermissionPrompt;
                if (r != null) {
                    r.run();
                }
                return true;
            }
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (RemoteException e) {
                return false;
            }
        }
    };

    // ----------------------------------------------------------- availability

    /**
     * Ensure the service binder is reachable: legacy ServiceManager lookup,
     * REQUEST_BINDER broadcast (the universal path), provider call, then wait
     * up to {@code waitMs} for the callback to land.
     */
    static boolean isServiceUp(Context context, long waitMs) {
        if (sService != null && sService.pingBinder()) {
            return true;
        }
        requestService(context);
        long deadline = SystemClock.elapsedRealtime() + waitMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (sService != null && sService.pingBinder()) {
                return true;
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return sService != null && sService.pingBinder();
    }

    /** Service binder present right now (no I/O beyond a ping). */
    static boolean isServiceUp() {
        IBinder b = sService;
        return b != null && b.pingBinder();
    }

    /** Ask the manager to hand us the service binder (all known paths). */
    private static void requestService(Context context) {
        if (legacyBinderFetch()) {
            return;
        }
        // 1) broadcast + callback binder (rish-proven, works for normal apps)
        try {
            Bundle data = new Bundle();
            data.putBinder("binder", sCallback);
            Intent intent = new Intent(ACTION_REQUEST_BINDER).setPackage(MANAGER_PKG);
            intent.addFlags(0x20); // FLAG_INCLUDE_STOPPED_PACKAGES
            intent.putExtra("data", data);
            context.sendBroadcast(intent);
        } catch (Throwable ignored) {
        }
        // 2) provider sendBinder (only succeeds when the manager allows us)
        ContentProviderClient client = null;
        for (int attempt = 0; attempt < MAX_PROVIDER_RETRIES; attempt++) {
            try {
                client = context.getContentResolver().acquireContentProviderClient(AUTHORITY);
                if (client == null) {
                    break; // manager not installed / provider unavailable
                }
                Bundle reply = client.call(METHOD_SEND_BINDER, null, null);
                if (reply != null) {
                    reply.setClassLoader(BinderContainer.class.getClassLoader());
                    Parcelable p = reply.getParcelable(BUNDLE_KEY_BINDER);
                    if (p instanceof BinderContainer) {
                        IBinder b = ((BinderContainer) p).c;
                        if (b != null && b.pingBinder()) {
                            sService = b;
                            return;
                        }
                    }
                }
                break; // reachable but no binder — broadcast path will deliver
            } catch (Throwable ignored) {
                // SecurityException (permission-guarded provider) etc.
            } finally {
                if (client != null) {
                    try {
                        client.close();
                    } catch (Throwable ignored) {
                    }
                    client = null;
                }
            }
        }
    }

    private static boolean legacyBinderFetch() {
        try {
            Method get = Class.forName("android.os.ServiceManager")
                    .getDeclaredMethod("getService", String.class);
            get.setAccessible(true);
            for (String name : LEGACY_BINDER_NAMES) {
                IBinder b = (IBinder) get.invoke(null, name);
                if (b != null && b.pingBinder()) {
                    sService = b;
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ------------------------------------------------------------ permission

    /** True when the server has granted this app (session or persistent). */
    static boolean isAuthorized() {
        if (!checkGranted(TX_CHECK_GRANTED_SESSION)) {
            return checkGranted(TX_CHECK_GRANTED_PERSIST);
        }
        return true;
    }

    /** code 16 / 17: reply = writeNoException + writeInt(bool). */
    private static boolean checkGranted(int tx) {
        IBinder svc = sService;
        if (svc == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SVC_SERVICE);
            svc.transact(tx, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Hook fired when the server pushes something on our application binder. */
    static void setPermissionPrompt(Runnable r) {
        sPermissionPrompt = r;
    }

    /**
     * requestPermission(requestCode) — IShizukuService code 15 (arg: one
     * writeInt). Server-side f(I) grants immediately when already allowed;
     * otherwise it starts the manager's RequestPermissionActivity
     * (extras uid/pid/requestCode/applicationInfo) whose dialog result comes
     * back through our attached application binder (code 2/3) — surfaced via
     * the prompt hook; poll {@link #isAuthorized()} for the outcome.
     */
    static boolean requestPermission(int requestCode) {
        IBinder svc = sService;
        if (svc == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SVC_SERVICE);
            data.writeInt(requestCode);
            svc.transact(TX_REQUEST_PERMISSION, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /**
     * attachApplication (code 18, fallback 14). Registering our record is
     * what lets the server pop the authorization dialog for this app.
     */
    static boolean attach(Context context) {
        IBinder svc = sService;
        if (svc == null || sAttached) {
            return svc != null;
        }
        String pkg = context.getPackageName();
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SVC_SERVICE);
            data.writeStrongBinder(sCallback);
            data.writeInt(1); // typed-object non-null marker
            Bundle args = new Bundle();
            args.putString(KEY_ATTACH_PKG, pkg);
            args.putInt(KEY_ATTACH_API, 13);
            args.writeToParcel(data, 0);
            svc.transact(TX_ATTACH_APP_BUNDLE, data, reply, 0);
            reply.readException();
            sAttached = true;
            return true;
        } catch (Throwable ignored) {
            // fall through to the string-pkg variant
        } finally {
            data.recycle();
            reply.recycle();
        }
        data = Parcel.obtain();
        reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SVC_SERVICE);
            data.writeStrongBinder(sCallback);
            data.writeString(pkg);
            svc.transact(TX_ATTACH_APP_STRING, data, reply, 0);
            reply.readException();
            sAttached = true;
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // ----------------------------------------------------------------- exec

    /**
     * Run the reboot as the server's uid. Attaches first when needed.
     * Returns {@link #OK}, or one of the ERR_* codes; ERR_DENIED means the
     * server-side gate rejected us (the authorization dialog may pop — poll
     * {@link #isAuthorized()} and retry).
     */
    static int execReboot(Context context) {
        IBinder svc = sService;
        if (svc == null || !svc.pingBinder()) {
            return ERR_NO_SERVICE;
        }
        if (!attach(context)) {
            return ERR_ATTACH;
        }
        try {
            IBinder proc = newProcess(svc, new String[]{
                    "sh", "-c", "svc power reboot || setprop sys.powerctl reboot"
            });
            if (proc == null) {
                return ERR_EXEC;
            }
            drainAndForget(proc);
            return OK;
        } catch (SecurityException se) {
            return ERR_DENIED;
        } catch (Throwable t) {
            return ERR_EXEC;
        }
    }

    /**
     * newProcess (IShizukuService code 8): interface token, cmd/env as
     * string arrays, null dir; reply = readException + strong interface.
     */
    private static IBinder newProcess(IBinder service, String[] cmd) throws Throwable {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SVC_SERVICE);
            writeStringArray(data, cmd);
            writeStringArray(data, new String[0]);
            data.writeString(null); // working dir
            service.transact(TX_NEW_PROCESS, data, reply, 0);
            reply.readException();
            return reply.readStrongBinder();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /**
     * Read the remote stdout until EOF so the command actually runs, then
     * waitFor() it. Any failure is swallowed — the caller does not care.
     */
    private static void drainAndForget(IBinder remoteProcess) {
        try {
            drain(remoteProcess);
        } catch (Throwable ignored) {
            // process may already be gone with the reboot
        }
        try {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SVC_REMOTE_PROCESS);
                remoteProcess.transact(TX_REMOTE_WAIT_FOR, data, reply, 0);
                reply.readException();
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Throwable ignored) {
            // reboot raced us away
        }
    }

    /** getInputStream (IRemoteProcess code 2) then read to EOF. */
    private static void drain(IBinder remoteProcess) throws Throwable {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        InputStream in = null;
        try {
            data.writeInterfaceToken(SVC_REMOTE_PROCESS);
            remoteProcess.transact(TX_REMOTE_GET_INPUT_STREAM, data, reply, 0);
            reply.readException();
            if (reply.readInt() == 0) {
                return; // server had no stream
            }
            Object pfd = unmarshalPfd(reply);
            in = openInputStream(pfd);
            byte[] buf = new byte[1024];
            while (in.read(buf) >= 0) {
                // discard output; just keep the pipe moving
            }
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            data.recycle();
            reply.recycle();
        }
    }

    // ------------------------------------------------------------- plumbing

    private static void writeStringArray(Parcel dest, String[] arr) {
        if (arr == null) {
            dest.writeInt(-1);
        } else {
            dest.writeInt(arr.length);
            for (String s : arr) {
                dest.writeString(s);
            }
        }
    }

    /**
     * The reply holds a ParcelFileDescriptor written as a typed object
     * (int marker + raw fd). Rebuild it through reflection so no hidden API
     * surface needs to be referenced directly.
     */
    private static Object unmarshalPfd(Parcel reply) throws Exception {
        Class<?> pfdClass = Class.forName("android.os.ParcelFileDescriptor");
        Constructor<?> ctor = pfdClass.getDeclaredConstructor(FileDescriptor.class);
        ctor.setAccessible(true);
        Field fdField = FileDescriptor.class.getDeclaredField("descriptor");
        fdField.setAccessible(true);
        FileDescriptor fd = new FileDescriptor();
        fdField.set(fd, reply.readFileDescriptor());
        return ctor.newInstance(fd);
    }

    private static InputStream openInputStream(Object pfd) throws Exception {
        Method m = pfd.getClass().getDeclaredMethod("getFileDescriptor");
        m.setAccessible(true);
        return new FileInputStream((FileDescriptor) m.invoke(pfd));
    }
}
