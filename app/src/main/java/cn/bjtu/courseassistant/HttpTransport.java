package cn.bjtu.courseassistant;

import java.io.*;
import java.net.SocketException;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import okhttp3.*;

/** A private connection pool, explicit redirects, and no implicit replay of login/submission POSTs. */
final class HttpTransport {
    static HttpUrl secureSsoUrl(HttpUrl url) {
        // The campus HTTPS logout endpoint currently redirects back to port 80.
        // Apply this narrow HTTPS-only policy to initial URLs and every redirect.
        if (url.scheme().equals("http") && url.host().equals("sso.bjtu.edu.cn") && url.port() == 80)
            return url.newBuilder().scheme("https").port(443).build();
        return url;
    }
    static OkHttpClient client() {
        return new OkHttpClient.Builder()
            .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
            .protocols(Collections.singletonList(Protocol.HTTP_1_1))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS).build();
    }
    static Response execute(OkHttpClient client, Request request, Consumer<Call> onCall) throws IOException {
        boolean idempotent = request.method().equals("GET") || request.method().equals("HEAD");
        for (int attempt = 0; ; attempt++) {
            Call call = client.newCall(request); onCall.accept(call);
            try { return call.execute(); }
            catch (IOException e) {
                if (!idempotent || attempt != 0 || call.isCanceled() || !disconnected(e)) throw e;
                // Retry one read-only request on a fresh socket. POST is never retried here.
            }
        }
    }
    private static boolean disconnected(Throwable error) {
        for (Throwable e = error; e != null; e = e.getCause()) {
            if (e instanceof InterruptedIOException || e instanceof javax.net.ssl.SSLException) return false;
            if (e instanceof EOFException || e instanceof SocketException) return true;
        }
        return false;
    }
}
