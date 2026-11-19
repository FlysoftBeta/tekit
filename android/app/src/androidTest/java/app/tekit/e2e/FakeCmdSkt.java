package app.tekit.e2e;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;

/**
 * Emulator stand-in for the SPRD engineering-mode `cmd_skt` command service. It is started as
 * root from the host test driver, accepts the command line eng sends, and executes it as root in
 * a shell, which is exactly what the real service does as far as tekit is concerned.
 */
public final class FakeCmdSkt {
    public static void main(String[] args) throws Exception {
        try (LocalServerSocket server = new LocalServerSocket("cmd_skt")) {
            while (true) {
                try (LocalSocket socket = server.accept()) {
                    execute(readCommand(socket));
                } catch (IOException ignored) {
                    // A launcher that disconnected before sending anything is not an error.
                }
            }
        }
    }

    private static String readCommand(LocalSocket socket) throws IOException {
        ByteArrayOutputStream command = new ByteArrayOutputStream();
        socket.setSoTimeout(800);
        byte[] buffer = new byte[1024];
        try {
            int read;
            while ((read = socket.getInputStream().read(buffer)) > 0) {
                command.write(buffer, 0, read);
            }
        } catch (SocketTimeoutException expected) {
            // The launcher keeps the connection open after the command; the read timeout ends it.
        }
        return command.toString("UTF-8").trim();
    }

    private static void execute(String command) {
        if (command.isEmpty()) {
            return;
        }
        try {
            java.io.File devNull = new java.io.File("/dev/null");
            new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectInput(ProcessBuilder.Redirect.from(devNull))
                    .redirectOutput(ProcessBuilder.Redirect.to(devNull))
                    .redirectError(ProcessBuilder.Redirect.to(devNull))
                    .start();
        } catch (IOException ignored) {
            // Nothing useful can be reported: the caller only watches our abstract socket.
        }
    }
}
