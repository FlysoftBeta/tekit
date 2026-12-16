package app.tekit

import android.os.Process
import app.tekit.protocol.Endpoints

/**
 * The user this App process is installed for. A normal App UID is `userId * USER_ID_RANGE + appId`;
 * the hidden `UserHandle` accessors are not part of the App's compile classpath.
 */
internal fun currentUserId(): Int = Process.myUid() / Endpoints.USER_ID_RANGE
