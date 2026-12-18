package ca.clk.treadmill;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Talks to Strava directly with Christian's own Strava API app (Client ID + Secret typed into Settings).
 * Only used when you tap "Upload to Strava".
 */
final class Strava {
    private Strava() {}

    static final String REDIRECT = "clktreadmill://localhost/strava";
    private static final String API = "https://www.strava.com/api/v3";

    static String clientId(Context c) { return Store.prefs(c).getString("strava_client_id", "").trim(); }
    static String clientSecret(Context c) { return Store.prefs(c).getString("strava_client_secret", "").trim(); }
    static boolean configured(Context c) { return !clientId(c).isEmpty() && !clientSecret(c).isEmpty(); }
    static boolean connected(Context c) { return !Store.prefs(c).getString("strava_refresh", "").isEmpty(); }
    static String athlete(Context c) { return Store.prefs(c).getString("strava_athlete", ""); }

    static Uri authorizeUri(Context c) {
        return Uri.parse("https://www.strava.com/oauth/mobile/authorize").buildUpon()
                .appendQueryParameter("client_id", clientId(c))
                .appendQueryParameter("redirect_uri", REDIRECT)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("approval_prompt", "auto")
                .appendQueryParameter("scope", "read,activity:write")
                .build();
    }

    /** Swaps the code Strava sent back for tokens. Runs on a background thread. */
    static void exchangeCode(Context c, String code) throws IOException {
        JSONObject j = post("https://www.strava.com/oauth/token",
                "client_id=" + enc(clientId(c)) + "&client_secret=" + enc(clientSecret(c))
                        + "&code=" + enc(code) + "&grant_type=authorization_code");
        saveTokens(c, j);
        JSONObject athlete = j.optJSONObject("athlete");
        if (athlete != null) {
            String name = (athlete.optString("firstname", "") + " " + athlete.optString("lastname", "")).trim();
            Store.prefs(c).edit().putString("strava_athlete", name).apply();
        }
    }

    static void disconnect(Context c) {
        Store.prefs(c).edit().remove("strava_access").remove("strava_refresh").remove("strava_expires")
                .remove("strava_athlete").apply();
    }

    private static void saveTokens(Context c, JSONObject j) throws IOException {
        String access = j.optString("access_token", "");
        if (access.isEmpty()) throw new IOException("Strava didn't return a token: " + j);
        SharedPreferences.Editor e = Store.prefs(c).edit();
        e.putString("strava_access", access);
        String refresh = j.optString("refresh_token", "");
        if (!refresh.isEmpty()) e.putString("strava_refresh", refresh);
        e.putLong("strava_expires", j.optLong("expires_at", 0));
        e.apply();
    }

    private static String token(Context c) throws IOException {
        SharedPreferences p = Store.prefs(c);
        long expires = p.getLong("strava_expires", 0);
        String access = p.getString("strava_access", "");
        if (!access.isEmpty() && expires > System.currentTimeMillis() / 1000 + 120) return access;
        String refresh = p.getString("strava_refresh", "");
        if (refresh.isEmpty()) throw new IOException("Not connected to Strava. Connect it in Settings.");
        JSONObject j = post("https://www.strava.com/oauth/token",
                "client_id=" + enc(clientId(c)) + "&client_secret=" + enc(clientSecret(c))
                        + "&refresh_token=" + enc(refresh) + "&grant_type=refresh_token");
        saveTokens(c, j);
        return j.optString("access_token");
    }

    interface Progress { void step(String text); }

    /** Uploads a FIT file and waits for Strava to process it. Returns the new activity id. */
    static long upload(Context c, byte[] fit, String name, String externalId, Progress progress) throws IOException {
        String token = token(c);
        progress.step("Uploading…");
        String boundary = "----treadmill" + System.currentTimeMillis();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, boundary, "data_type", "fit");
        field(body, boundary, "name", name);
        field(body, boundary, "trainer", "1");
        field(body, boundary, "external_id", externalId);
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + externalId
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(fit);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpURLConnection h = open(API + "/uploads", "POST", token);
        h.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        h.setDoOutput(true);
        try (OutputStream o = h.getOutputStream()) { o.write(body.toByteArray()); }
        JSONObject j = read(h);
        long uploadId = j.optLong("id", 0);
        if (uploadId == 0) throw new IOException("Strava refused the upload: " + j.optString("error", j.toString()));

        for (int i = 0; i < 30; i++) {
            long activity = j.optLong("activity_id", 0);
            if (activity != 0) return activity;
            String error = j.optString("error", "");
            if (!error.isEmpty() && !"null".equals(error)) {
                Matcher m = Pattern.compile("duplicate of (?:activity )?.*?(\\d{6,})").matcher(error);
                if (m.find()) return Long.parseLong(m.group(1)); // already on Strava
                throw new IOException("Strava: " + error.replaceAll("<[^>]+>", ""));
            }
            progress.step("Strava is processing the run…");
            try { Thread.sleep(2000); } catch (InterruptedException e) { throw new IOException("Interrupted"); }
            j = read(open(API + "/uploads/" + uploadId, "GET", token));
        }
        throw new IOException("Strava is still processing. Check Strava in a minute.");
    }

    // ---- HTTP helpers ----

    private static void field(ByteArrayOutputStream b, String boundary, String name, String value) throws IOException {
        b.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static HttpURLConnection open(String url, String method, String token) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setRequestMethod(method);
        h.setConnectTimeout(20000);
        h.setReadTimeout(60000);
        if (token != null) h.setRequestProperty("Authorization", "Bearer " + token);
        return h;
    }

    private static JSONObject post(String url, String form) throws IOException {
        HttpURLConnection h = open(url, "POST", null);
        h.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        h.setDoOutput(true);
        try (OutputStream o = h.getOutputStream()) { o.write(form.getBytes(StandardCharsets.UTF_8)); }
        return read(h);
    }

    private static JSONObject read(HttpURLConnection h) throws IOException {
        int code = h.getResponseCode();
        InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
        String text = "";
        if (in != null) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            in.close();
            text = new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
        h.disconnect();
        JSONObject j;
        try { j = new JSONObject(text); } catch (Exception e) { j = new JSONObject(); }
        if (code == 401) throw new IOException("Strava said the sign-in is no longer valid. Reconnect Strava in Settings.");
        if (code >= 400 && j.optLong("id", 0) == 0) {
            String msg = j.optString("message", "");
            throw new IOException("Strava error " + code + (msg.isEmpty() ? "" : ": " + msg));
        }
        return j;
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }
}
