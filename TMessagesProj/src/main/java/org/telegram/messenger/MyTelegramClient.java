package org.telegram.messenger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches the user's own api_id/api_hash from https://my.telegram.org after the user logs in
 * there with phone number + the code Telegram sends to their app. Nothing is stored here and
 * nothing (phone, code, session cookie, hash) is logged. All requests go to my.telegram.org over
 * HTTPS only. Telegram can refuse this flow (too many tries, new or restricted accounts, VPN or
 * mobile IPs); every refusal surfaces as {@link Failure} so the caller can fall back to
 * entering the values by hand.
 */
public class MyTelegramClient {

    public static final class Failure extends Exception {
        public Failure(String message) {
            super(message);
        }
    }

    public static final class Credentials {
        public final int apiId;
        public final String apiHash;

        public Credentials(int apiId, String apiHash) {
            this.apiId = apiId;
            this.apiHash = apiHash;
        }
    }

    private static final String BASE = "https://my.telegram.org";
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";

    private String randomHash;
    private String cookie;

    // ---- pure parsing helpers (unit tested) ----

    static String parseRandomHash(String json) {
        Matcher m = Pattern.compile("\"random_hash\"\\s*:\\s*\"([^\"]+)\"").matcher(json == null ? "" : json);
        return m.find() ? m.group(1) : null;
    }

    static Credentials parseCredentials(String html) {
        if (html == null) return null;
        Matcher id = Pattern.compile("App api_id:.*?<span[^>]*>\\s*(?:<[^>]+>\\s*)*(\\d+)", Pattern.DOTALL).matcher(html);
        Matcher hash = Pattern.compile("App api_hash:.*?<span[^>]*>\\s*(?:<[^>]+>\\s*)*([0-9a-fA-F]{32})", Pattern.DOTALL).matcher(html);
        if (id.find() && hash.find()) {
            try {
                return new Credentials(Integer.parseInt(id.group(1)), hash.group(1).toLowerCase());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    static String parseCreateHash(String html) {
        if (html == null) return null;
        Matcher m = Pattern.compile("<input[^>]*name=\"hash\"[^>]*value=\"([0-9a-fA-F]+)\"").matcher(html);
        if (m.find()) return m.group(1);
        m = Pattern.compile("<input[^>]*value=\"([0-9a-fA-F]+)\"[^>]*name=\"hash\"").matcher(html);
        return m.find() ? m.group(1) : null;
    }

    static String cookieFrom(Map<String, List<String>> headers) {
        List<String> set = headers == null ? null : headers.get("Set-Cookie");
        if (set == null) return null;
        for (String c : set) {
            if (c.startsWith("stel_token=")) {
                int end = c.indexOf(';');
                return end > 0 ? c.substring(0, end) : c;
            }
        }
        return null;
    }

    // ---- network steps ----

    /** Step 1: Telegram sends a login code to the user's Telegram app. */
    public void sendCode(String phone) throws Failure {
        Response r = post("/auth/send_password", form("phone", phone), null);
        if (r.code != 200) throw new Failure(describe(r));
        randomHash = parseRandomHash(r.body);
        if (randomHash == null) throw new Failure(describe(r));
    }

    /** Step 2 and 3: log in with the code, read the app, create one when none exists yet. */
    public Credentials fetch(String phone, String code) throws Failure {
        if (randomHash == null) throw new Failure("Request a code first.");
        Response login = post("/auth/login", form("phone", phone, "random_hash", randomHash, "password", code), null);
        if (login.code != 200 || !login.body.trim().equals("true")) {
            throw new Failure(login.body.toLowerCase().contains("invalid") ? "That code is not valid." : describe(login));
        }
        cookie = cookieFrom(login.headers);
        if (cookie == null) throw new Failure("my.telegram.org did not start a session.");
        Response apps = get("/apps");
        Credentials c = parseCredentials(apps.body);
        if (c != null) return c;
        String createHash = parseCreateHash(apps.body);
        if (createHash == null) throw new Failure("Could not read the API page. Enter the values by hand.");
        String short_ = "roidgram" + (10000 + new java.util.Random().nextInt(89999));
        Response created = post("/apps/create", form("hash", createHash, "app_title", "Roidgram",
                "app_shortname", short_, "app_url", "", "app_platform", "android", "app_desc", ""), cookie);
        if (created.code != 200) throw new Failure(describe(created));
        c = parseCredentials(get("/apps").body);
        if (c == null) throw new Failure("Telegram did not create the app. Enter the values by hand.");
        return c;
    }

    // ---- plumbing ----

    private static final class Response {
        int code;
        String body = "";
        Map<String, List<String>> headers;
    }

    private static String describe(Response r) {
        String b = r.body == null ? "" : r.body.trim();
        if (b.toLowerCase().contains("too many tries")) {
            return "my.telegram.org is blocking this number for a while because of too many tries. "
                    + "Do not request more codes. Try again in a few hours, or enter the values by hand.";
        }
        if (b.length() > 160 || b.startsWith("<")) b = "";
        return "my.telegram.org refused (" + r.code + (b.isEmpty() ? "" : ": " + b) + "). Enter the values by hand.";
    }

    private static String form(String... kv) {
        StringBuilder sb = new StringBuilder();
        try {
            for (int i = 0; i < kv.length; i += 2) {
                if (sb.length() > 0) sb.append('&');
                sb.append(URLEncoder.encode(kv[i], "UTF-8")).append('=').append(URLEncoder.encode(kv[i + 1], "UTF-8"));
            }
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return sb.toString();
    }

    private Response get(String path) throws Failure {
        return call(path, "GET", null, cookie);
    }

    private Response post(String path, String body, String ck) throws Failure {
        return call(path, "POST", body, ck != null ? ck : cookie);
    }

    private Response call(String path, String method, String body, String ck) throws Failure {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE + path).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Origin", BASE);
            c.setRequestProperty("Referer", BASE + "/");
            if (ck != null) c.setRequestProperty("Cookie", ck);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            Response r = new Response();
            r.code = c.getResponseCode();
            r.headers = c.getHeaderFields();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 2_000_000) out.write(buf, 0, n);
                r.body = out.toString("UTF-8");
            }
            return r;
        } catch (IOException e) {
            throw new Failure("No connection to my.telegram.org.");
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
