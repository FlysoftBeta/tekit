package app.tekit.bridge;

import app.tekit.bridge.IDaemonCallback;

interface IDaemonService {
    String call(String method, String paramsJson);
    void callAsync(String method, String paramsJson, IDaemonCallback callback);
}
