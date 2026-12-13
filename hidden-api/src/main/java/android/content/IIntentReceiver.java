package android.content;

import android.os.IInterface;

/**
 * Compile-time subset of the device's IIntentReceiver. Named only as a parameter type of
 * {@link IIntentSender#send}; it is never implemented or called.
 */
public interface IIntentReceiver extends IInterface {
}
