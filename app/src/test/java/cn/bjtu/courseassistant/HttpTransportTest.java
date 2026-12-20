package cn.bjtu.courseassistant;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class HttpTransportTest {
    @Test public void ssoDowngradeRedirectsStayOnHttps() {
        String[] redirects = {
            "http://sso.bjtu.edu.cn/sso/logout?service=https%3A%2F%2Fuc.bjtu.edu.cn%2Fuser%2Flogin",
            "http://sso.bjtu.edu.cn/sso/login?service=https%3A%2F%2Fuc.bjtu.edu.cn%2Fuser%2Flogin&pageName=login",
            "http://sso.bjtu.edu.cn:80/sso/logout"
        };
        for (String redirect : redirects) {
            HttpUrl original = HttpUrl.get(redirect);
            HttpUrl secured = HttpTransport.secureSsoUrl(original);
            assertEquals("https", secured.scheme());
            assertEquals(443, secured.port());
            assertEquals(original.encodedPath(), secured.encodedPath());
            assertEquals(original.encodedQuery(), secured.encodedQuery());
            assertEquals(secured, HttpTransport.secureSsoUrl(secured));
        }
    }
    @Test public void unrelatedHostsAndNonstandardPortsAreUnchanged() {
        for (String address : new String[]{"http://123.121.147.7:88/ve/", "http://sso.bjtu.edu.cn.example.com/sso/logout",
                "http://sso.bjtu.edu.cn:8080/sso/logout", "https://sso.bjtu.edu.cn/sso/login"}) {
            HttpUrl original = HttpUrl.get(address);
            assertEquals(original, HttpTransport.secureSsoUrl(original));
        }
    }
    @Test public void disconnectedGetRetriesOnce() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            server.enqueue(new MockResponse().setBody("ok"));
            try (Response response = HttpTransport.execute(HttpTransport.client(), new Request.Builder()
                    .url(server.url("/login")).header("Connection", "close").build(), call -> {})) {
                assertEquals("ok", response.body().string());
                assertEquals(Protocol.HTTP_1_1, response.protocol());
            }
            assertEquals(2, server.getRequestCount());
        }
    }
    @Test public void disconnectedPostIsNotReplayed() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            try {
                HttpTransport.execute(HttpTransport.client(), new Request.Builder().url(server.url("/login"))
                        .post(RequestBody.create("fixture", MediaType.get("text/plain"))).build(), call -> {});
                fail("POST must report the disconnect");
            } catch (IOException expected) { assertEquals(1, server.getRequestCount()); }
        }
    }
    @Test public void redirectsAreExplicit() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", "/next"));
            try (Response response = HttpTransport.execute(HttpTransport.client(), new Request.Builder()
                    .url(server.url("/login")).build(), call -> {})) {
                assertEquals(302, response.code());
                assertEquals("/next", response.header("Location"));
            }
            assertEquals(1, server.getRequestCount());
        }
    }
    @Test public void cancellationIsNotRetried() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            Request request = new Request.Builder().url(server.url("/cancel")).build();
            try {
                HttpTransport.execute(HttpTransport.client(), request, Call::cancel);
                fail("Canceled call must fail");
            } catch (IOException expected) { assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS)); }
        }
    }
}
