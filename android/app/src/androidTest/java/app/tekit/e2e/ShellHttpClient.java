package app.tekit.e2e;

import android.os.Process;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

public final class ShellHttpClient {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || Process.myUid() != 2000) {
            throw new IllegalArgumentException("Run as uid 2000 with one URL");
        }
        PrintStream output = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        HttpURLConnection request = (HttpURLConnection) new URL(args[0]).openConnection(Proxy.NO_PROXY);
        int exitCode = 0;
        try {
            request.setConnectTimeout(6000);
            request.setReadTimeout(6000);
            request.setInstanceFollowRedirects(false);
            request.setRequestProperty("X-Tekit-E2E", "shell");
            if (request instanceof HttpsURLConnection tls) {
                tls.setSSLSocketFactory(testTrust().getSocketFactory());
            }
            int status = request.getResponseCode();
            output.println("status=" + status);
            try (InputStream body = status >= 400 ? request.getErrorStream() : request.getInputStream()) {
                if (body != null) {
                    output.print(new String(body.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            output.flush();
        } catch (IOException failure) {
            PrintStream errors = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
            failure.printStackTrace(errors);
            exitCode = 1;
        } finally {
            request.disconnect();
        }
        // Android's TLS provider starts threads that can outlive this app_process main.
        System.exit(exitCode);
    }

    private static SSLContext testTrust() throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        try (InputStream pem = ShellHttpClient.class.getResourceAsStream("/e2e/certs/example.com.pem")) {
            store.setCertificateEntry("example.com", CertificateFactory.getInstance("X.509").generateCertificate(pem));
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        return context;
    }
}
