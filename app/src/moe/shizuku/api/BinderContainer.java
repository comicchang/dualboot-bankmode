package moe.shizuku.api;

import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * Shim mirroring the Shizuku manager's real "moe.shizuku.api.BinderContainer"
 * (reverse-engineered from the installed 13.7.0 manager dex: writeToParcel does
 * exactly one writeStrongBinder(), no interface token). The cross-process
 * reply Bundle of the sendBinder provider call carries a Parcelable with this
 * exact class name; shipping a same-named class lets this app's own class
 * loader unmarshal it without any Shizuku SDK dependency.
 */
public class BinderContainer implements Parcelable {

    /** The IShizukuService binder handed out by the manager. */
    public final IBinder c;

    public BinderContainer(IBinder binder) {
        this.c = binder;
    }

    private BinderContainer(Parcel in) {
        this.c = in.readStrongBinder();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeStrongBinder(c);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BinderContainer> CREATOR = new Creator<BinderContainer>() {
        @Override
        public BinderContainer createFromParcel(Parcel in) {
            return new BinderContainer(in);
        }

        @Override
        public BinderContainer[] newArray(int size) {
            return new BinderContainer[size];
        }
    };
}
