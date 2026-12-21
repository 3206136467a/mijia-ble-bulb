package com.blebulb.app.cloud;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 米家账号扫码登录 + 云 API（ENCRYPT-RC4）。
 *
 * 流程（协议与社区公开实现一致）：
 *  1. GET https://account.xiaomi.com/longPolling/loginUrl?...sid=xiaomiio...
 *     返回 qr（二维码图片 URL）、loginUrl、lp（长轮询 URL）、timeout。
 *  2. 界面显示二维码，用户用米家 App 扫码并在手机上确认登录。
 *  3. GET lp（长轮询）等待，成功后返回 userId、ssecurity、cUserId、location。
 *  4. GET location → 响应 Set-Cookie 中拿到 serviceToken。
 *  5. 云 API：POST https://api.io.mi.com/app/<path>，参数 ENCRYPT-RC4 加密签名。
 */
public class CloudAuth {

    /** 诊断日志钩子（可选） */
    public interface LogSink { void log(String s); }
    public static volatile LogSink logHook;

    private static void dlog(String s) {
        LogSink h = logHook;
        if (h != null) {
            try { h.log(s); } catch (Exception ignore) { }
        }
    }

    public interface QrListener {
        void onQr(String qrImageUrl, String loginUrl);
        void onQrScanned();
        void onLoggedIn(String userId, String ssecurity, String serviceToken);
        void onFailed(String message);
    }

    public static final class Session {
        public String userId;
        public String ssecurity;
        public String serviceToken;
        public String cUserId;
    }

    private static final String SID = "xiaomiio";
    private static final String CALLBACK = "https://sts.api.io.mi.com/sts";
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";

    private final String region;

    public CloudAuth(String region) {
        this.region = region == null ? "cn" : region;
    }

    private String apiBase() {
        return "cn".equals(region) ? "https://api.io.mi.com/app" : "https://" + region + ".api.io.mi.com/app";
    }

    // ------------------------------------------------------------------
    // 扫码登录
    // ------------------------------------------------------------------

    /** 账号密码登录（小米官方 serviceLogin 流程）。返回的 Session 可直接用于云 API。 */
    public Session loginWithPassword(String user, String password) throws Exception {
        if (user == null || user.isEmpty() || password == null) {
            throw new Exception("账号或密码为空");
        }
        // step 1: 拿 _sign
        String signUrl = "https://account.xiaomi.com/pass/serviceLogin?sid=xiaomiio&_json=true";
        String signBody = httpGet(signUrl, null);
        JSONObject signJson = stripPrefixJson(signBody);
        String sign = signJson.optString("_sign", "");

        // step 2: 提交账号密码
        String md5;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(password.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02X", b & 0xFF));
            md5 = sb.toString();
        } catch (Exception e) {
            throw new Exception("MD5 失败: " + e);
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("sid", SID);
        form.put("hash", md5);
        form.put("callback", CALLBACK);
        form.put("qs", "?sid=xiaomiio&_json=true");
        form.put("user", user);
        form.put("_json", "true");
        if (!sign.isEmpty()) form.put("_sign", sign);

        String authUrl = "https://account.xiaomi.com/pass/serviceLoginAuth2";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/x-www-form-urlencoded");
        String resp = httpPostForm(authUrl, form, headers);
        JSONObject j = stripPrefixJson(resp);
        dlog("pw auth response fields: result=" + j.optString("result", "")
                + " code=" + j.optInt("code", -1)
                + " location=" + (j.optString("location", "").isEmpty() ? "none" : "present")
                + " notificationUrl=" + (j.optString("notificationUrl", "").isEmpty() ? "none" : "present")
                + " captchaUrl=" + (j.optString("captchaUrl", "").isEmpty() ? "none" : "present"));
        String result = j.optString("result", "");
        if (!"ok".equals(result)) {
            int code = j.optInt("code", -1);
            String desc = j.optString("desc", "");
            String captcha = j.optString("captchaUrl", "");
            String verify = j.optString("notificationUrl", "");
            String hint = desc.isEmpty() ? ("code=" + code) : desc;
            if (!captcha.isEmpty()) hint += " | 需要图形验证码";
            if (!verify.isEmpty()) hint += " | 需要二次验证";
            throw new Exception("登录失败：" + hint);
        }
        String location = j.optString("location", "");
        Session s = new Session();
        s.userId = j.optString("userId", "");
        s.ssecurity = j.optString("ssecurity", "");
        s.cUserId = j.optString("cUserId", "");
        if (location.isEmpty()) throw new Exception("未返回 location，无法换取 serviceToken");
        s.serviceToken = fetchServiceToken(location);
        return s;
    }

    /** 以 application/x-www-form-urlencoded body 发 POST */
    private String httpPostForm(String url, Map<String, String> form, Map<String, String> headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        byte[] out = encodeParams(form).getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(out.length);
        OutputStream os = c.getOutputStream();
        os.write(out);
        os.close();
        int code = c.getResponseCode();
        dlog("POST " + url.substring(0, Math.min(60, url.length())) + " -> " + code);
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = is == null ? "" : readAll(is);
        c.disconnect();
        if (code >= 400) throw new Exception("HTTP " + code);
        return text;
    }

    public JSONObject initQr() throws Exception {
        String url = "https://account.xiaomi.com/longPolling/loginUrl";
        Map<String, String> p = new LinkedHashMap<>();
        p.put("_qrsize", "480");
        p.put("qs", "?sid=xiaomiio&_json=true");
        p.put("callback", CALLBACK);
        p.put("_hasLogo", "false");
        p.put("sid", SID);
        p.put("serviceParam", "");
        p.put("_locale", "zh_CN");
        p.put("_dc", String.valueOf(System.currentTimeMillis()));
        String full = url + "?" + encodeParams(p);
        String body = httpGet(full, null);
        return stripPrefixJson(body);
    }

    /** 可取消标记（登录界面刷新二维码时用来让旧长轮询尽快退出） */
    public interface CancelCheck {
        boolean cancelled();
    }

    /** 长轮询等待扫码确认，返回 lp 响应 JSON（含 userId/ssecurity/location） */
    public JSONObject waitForLogin(String lpUrl, long timeoutMs) throws Exception {
        return waitForLogin(lpUrl, timeoutMs, null);
    }

    public JSONObject waitForLogin(String lpUrl, long timeoutMs, CancelCheck cancel) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Exception last = null;
        // 若 lp 域名是 c3.lp... 且返回 403，则自动换到 ak.lp 接入点重试
        String curUrl = lpUrl;
        boolean triedAlt = false;
        while (System.currentTimeMillis() < deadline) {
            if (cancel != null && cancel.cancelled()) {
                throw new Exception("已取消登录");
            }
            try {
                dlog("lp: about to GET host=" + hostOf(curUrl));
                Object[] r = httpGetWithCode(curUrl, 5000);
                int code = (Integer) r[0];
                String body = (String) r[1];
                dlog("lp: code=" + code + " len=" + (body == null ? -1 : body.length()));
                if (code == 403 && !triedAlt && curUrl.contains(".lp.account.xiaomi.com") && !curUrl.contains("//ak.lp.")) {
                    String alt = curUrl.replaceFirst("//[^/]+/", "//ak.lp.account.xiaomi.com/");
                    dlog("lp 403 → switch to " + hostOf(alt));
                    curUrl = alt;
                    triedAlt = true;
                    continue;
                }
                if (body != null && body.trim().startsWith("{")) {
                    JSONObject j = stripPrefixJson(body);
                    if (j.has("userId")) return j;
                } else if (body != null && body.length() > 0) {
                    dlog("lp non-json: " + body.substring(0, Math.min(60, body.length())));
                }
            } catch (Exception e) {
                dlog("lp err: " + e);
                last = e;
            }
            Thread.sleep(1500);
        }
        throw last != null ? last : new Exception("二维码登录超时");
    }

    private static String hostOf(String url) {
        try {
            return new java.net.URL(url).getHost();
        } catch (Exception e) {
            return url;
        }
    }

    /** 用 location 换取 serviceToken（响应 Set-Cookie） */
    public String fetchServiceToken(String location) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/x-www-form-urlencoded");
        return httpGetForCookie(location, headers);
    }

    // ------------------------------------------------------------------
    // 云 API（ENCRYPT-RC4）
    // ------------------------------------------------------------------

    private static final class HttpResp {
        int code;
        String body;
        String setCookie;
    }

    private HttpResp rawGet(String url, Map<String, String> headers) throws Exception {
        return rawGet(url, headers, 30000);
    }

    private HttpResp rawGet(String url, Map<String, String> headers, int readTimeoutMs) throws Exception {
        String cur = url;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Encoding", "identity");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            HttpResp r = new HttpResp();
            dlog("GET open " + cur.substring(0, Math.min(60, cur.length())));
            r.code = c.getResponseCode();
            dlog("GET code " + r.code);
            r.setCookie = c.getHeaderField("Set-Cookie");
            dlog("GET " + cur.substring(0, Math.min(90, cur.length())) + " -> " + r.code);
            if (r.code == 301 || r.code == 302 || r.code == 303 || r.code == 307 || r.code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) return new HttpResp();
                if (loc.startsWith("/")) {
                    java.net.URL u = new java.net.URL(cur);
                    loc = u.getProtocol() + "://" + u.getHost() + loc;
                }
                dlog("redirect -> " + loc.substring(0, Math.min(90, loc.length())));
                cur = loc;
                continue;
            }
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = is == null ? "" : readAll(is);
            c.disconnect();
            return r;
        }
        return new HttpResp();
    }

    public String httpGet(String url, Map<String, String> headers) throws Exception {
        HttpResp r = rawGet(url, headers);
        return r.body;
    }

    public String httpGetTimeout(String url, int readTimeoutMs) throws Exception {
        HttpResp r = rawGet(url, null, readTimeoutMs);
        return r.body;
    }

    /** 返回 {code, body} 供上层判断 HTTP 状态 */
    public Object[] httpGetWithCode(String url, int readTimeoutMs) throws Exception {
        HttpResp r = rawGet(url, null, readTimeoutMs);
        return new Object[]{r.code, r.body};
    }

    private String httpGetForCookie(String url, Map<String, String> headers) throws Exception {
        HttpResp r = rawGet(url, headers);
        if (r.setCookie == null) throw new Exception("登录响应没有 serviceToken");
        for (String part : r.setCookie.split(";")) {
            String t = part.trim();
            if (t.startsWith("serviceToken=")) return t.substring("serviceToken=".length());
        }
        // 某些情况下 cookie 名不同
        for (String part : r.setCookie.split(";")) {
            String t = part.trim();
            if (t.contains("Token=")) return t.substring(t.indexOf('=') + 1);
        }
        throw new Exception("未找到 serviceToken： " + r.setCookie.substring(0, Math.min(80, r.setCookie.length())));
    }

    /**
     * 调用云 API：返回 JSONObject（响应可能是明文 JSON，也可能是 RC4 加密）。
     */
    public JSONObject callApi(Session s, String path, Map<String, Object> data) throws Exception {
        String nonce = genNonce();
        String signedNonce = signedNonce(s.ssecurity, nonce);
        String url = apiBase() + path;
        String dataJson = new JSONObject(data).toString();

        Map<String, String> params = new LinkedHashMap<>();
        params.put("data", dataJson);
        // rc4_hash__ = sha1(method & path & params & signedNonce)
        params.put("rc4_hash__", encSignature(url, "POST", signedNonce, params));
        for (String k : new LinkedHashMap<>(params).keySet()) {
            params.put(k, rc4EncryptB64(signedNonce, params.get(k)));
        }
        params.put("signature", encSignature(url, "POST", signedNonce, params));
        params.put("ssecurity", s.ssecurity);
        params.put("_nonce", nonce);

        String body = "?";
        // 以 form-urlencoded 放在 query？米家云使用 query + POST
        Map<String, String> cookie = new LinkedHashMap<>();
        cookie.put("userId", s.userId);
        cookie.put("yetAnotherServiceToken", s.serviceToken);
        cookie.put("serviceToken", s.serviceToken);
        cookie.put("locale", "zh_CN");
        cookie.put("timezone", "GMT+08:00");
        cookie.put("is_daylight", "0");
        cookie.put("dst_offset", "0");
        cookie.put("channel", "MI_APP_STORE");

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept-Encoding", "identity");
        headers.put("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2");
        headers.put("content-type", "application/x-www-form-urlencoded");
        headers.put("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4");
        headers.put("Cookie", encodeCookies(cookie));
        headers.put("User-Agent", UA);

        String full = url + "?" + encodeParams(params);
        String respText = httpPost(full, "", headers);

        String trimmed = respText.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return new JSONObject(trimmed);
        }
        if (trimmed.startsWith("&&&START&&&")) {
            return new JSONObject(trimmed.substring("&&&START&&&".length()));
        }
        byte[] dec = rc4DecryptB64(signedNonce(s.ssecurity, params.get("_nonce")), trimmed);
        String json = new String(dec, StandardCharsets.UTF_8);
        if (json.startsWith("&&&START&&&")) json = json.substring("&&&START&&&".length());
        return new JSONObject(json);
    }

    private String httpPost(String url, String bodyText, Map<String, String> headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        byte[] out = bodyText.getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(out.length);
        OutputStream os = c.getOutputStream();
        os.write(out);
        os.close();
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = is == null ? "" : readAll(is);
        c.disconnect();
        if (code >= 400) throw new Exception("HTTP " + code + ": " + text.substring(0, Math.min(200, text.length())));
        return text;
    }

    // ------------------------------------------------------------------
    // 加解密工具（ENCRYPT-RC4）
    // ------------------------------------------------------------------

    public static String genNonce() {
        byte[] r = new byte[8];
        new SecureRandom().nextBytes(r);
        long m = System.currentTimeMillis() / 60000L;
        byte[] out = new byte[12];
        System.arraycopy(r, 0, out, 0, 8);
        out[8] = (byte) ((m >> 24) & 0xFF);
        out[9] = (byte) ((m >> 16) & 0xFF);
        out[10] = (byte) ((m >> 8) & 0xFF);
        out[11] = (byte) (m & 0xFF);
        return B64.encode(out);
    }

    public static String signedNonce(String ssecurity, String nonce) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] a = B64.decode(ssecurity);
        byte[] b = B64.decode(nonce);
        md.update(a);
        md.update(b);
        return B64.encode(md.digest());
    }

    /** 签名：base64(sha1(method & uri & k=v... & signedNonce)) */
    private static String encSignature(String url, String method, String signedNonce, Map<String, String> params) throws Exception {
        String uri = url.substring(url.indexOf("com") + 3).replace("/app/", "/");
        StringBuilder sb = new StringBuilder();
        sb.append(method.toUpperCase()).append('&').append(uri);
        for (Map.Entry<String, String> e : params.entrySet()) {
            sb.append('&').append(e.getKey()).append('=').append(e.getValue());
        }
        sb.append('&').append(signedNonce);
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] d = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
        return B64.encode(d);
    }

    /** RC4 流密码状态（等价于 ARC4.new(key) 后先 encrypt(1024字节0) 再 encrypt(data)） */
    private static final class Rc4State {
        final byte[] s = new byte[256];
        int i = 0, j = 0;

        Rc4State(byte[] key) {
            for (int k = 0; k < 256; k++) s[k] = (byte) k;
            int jj = 0;
            for (int k = 0; k < 256; k++) {
                jj = (jj + (s[k] & 0xFF) + (key[k % key.length] & 0xFF)) & 0xFF;
                byte t = s[k];
                s[k] = s[jj];
                s[jj] = t;
            }
            // 丢弃前 1024 字节密钥流
            byte[] discard = new byte[1024];
            process(discard, 0, discard.length);
        }

        void process(byte[] data, int off, int len) {
            for (int x = 0; x < len; x++) {
                i = (i + 1) & 0xFF;
                j = (j + (s[i] & 0xFF)) & 0xFF;
                byte t = s[i];
                s[i] = s[j];
                s[j] = t;
                data[off + x] ^= s[((s[i] & 0xFF) + (s[j] & 0xFF)) & 0xFF];
            }
        }

        byte[] crypt(byte[] data) {
            byte[] out = data.clone();
            process(out, 0, out.length);
            return out;
        }
    }

    private static String rc4EncryptB64(String signedNonce, String plain) {
        byte[] key = B64.decode(signedNonce);
        Rc4State st = new Rc4State(key);
        byte[] enc = st.crypt(plain.getBytes(StandardCharsets.UTF_8));
        return B64.encode(enc);
    }

    private static byte[] rc4DecryptB64(String signedNonce, String b64) {
        byte[] key = B64.decode(signedNonce);
        Rc4State st = new Rc4State(key);
        byte[] data = B64.decode(b64);
        return st.crypt(data);
    }

    // ------------------------------------------------------------------
    // 业务：拉取家庭 Mesh 密钥与设备列表
    // ------------------------------------------------------------------

    /** 拉取 /v2/blemesh/ctl_info，返回 {netKey, appKey, ivIndex} */
    public static final class MeshKeys {
        public String netKey;
        public String appKey;
        public int ivIndex;
    }

    public MeshKeys fetchMeshKeys(Session s) throws Exception {
        Map<String, Object> d = new LinkedHashMap<>();
        JSONObject j = callApi(s, "/v2/blemesh/ctl_info", d);
        JSONObject result = j.optJSONObject("result");
        JSONObject ctl = result != null ? result : j;
        if (ctl == null) throw new Exception("ctl_info 无 result");
        MeshKeys k = new MeshKeys();
        k.netKey = extractKeyHex(ctl, "primary_netkey", "net_key", "netkey");
        k.appKey = extractKeyHex(ctl, "ctl_appkey", "app_key", "appkey");
        k.ivIndex = ctl.optInt("iv_index", 0);

        // 兜底：部分账号 ctl_info 不直接返回 key，需要单独接口
        if (k.netKey == null) {
            try {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("offset", 0);
                p.put("limit", 20);
                JSONObject r = callApi(s, "/v2/blemesh/ctl_netkey_get", p);
                k.netKey = extractKeyHex(r.has("result") ? (JSONObject) r.opt("result") : r,
                        "net_key", "netkey", "primary_netkey");
                if (k.netKey == null) k.netKey = findHex32(r.toString());
            } catch (Exception ignore) {
            }
        }
        if (k.appKey == null) {
            try {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("offset", 0);
                p.put("limit", 20);
                JSONObject r = callApi(s, "/v2/blemesh/ctl_appkey_get", p);
                k.appKey = extractKeyHex(r.has("result") ? (JSONObject) r.opt("result") : r,
                        "app_key", "appkey", "ctl_appkey");
                if (k.appKey == null) k.appKey = findHex32(r.toString());
            } catch (Exception ignore) {
            }
        }

        if (k.netKey == null || k.appKey == null) {
            throw new Exception("ctl_info 未返回 NetKey/AppKey：" + ctl.toString().substring(0, Math.min(200, ctl.toString().length())));
        }
        return k;
    }

    /** 在 JSON 字符串里找第一个 32 位十六进制串（兜底） */
    private static String findHex32(String json) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([0-9a-fA-F]{32})\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static String extractKeyHex(JSONObject o, String name, String... altNames) {
        Object v = o.opt(name);
        String r = keyHex(v);
        if (r != null) return r;
        for (String a : altNames) {
            v = o.opt(a);
            r = keyHex(v);
            if (r != null) return r;
        }
        return null;
    }

    private static String keyHex(Object v) {
        if (v == null) return null;
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (s.matches("(?i)[0-9a-f]{32}")) return s;
            return null;
        }
        if (v instanceof JSONObject) {
            JSONObject j = (JSONObject) v;
            for (String f : new String[]{"key", "net_key", "netkey", "app_key", "appkey", "value"}) {
                String r = keyHex(j.opt(f));
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 拉取单个 Mesh 设备的详细信息（含 pri_address 单播地址、dev_key 等） */
    public JSONObject queryMeshDevice(Session s, String did) throws Exception {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("did", did);
        JSONObject j = callApi(s, "/v2/blemesh/query_dev", d);
        if (j.has("result")) {
            Object r = j.opt("result");
            if (r instanceof JSONObject) return (JSONObject) r;
        }
        return j;
    }

    public JSONObject fetchDevices(Session s) throws Exception {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("getVirtualModel", true);
        d.put("getHuamiDevices", 1);
        d.put("get_split_device", true);
        d.put("get_third_device", true);
        d.put("support_smart_home", true);
        return callApi(s, "/home/device_list", d);
    }

    // ------------------------------------------------------------------
    // HTTP 工具
    // ------------------------------------------------------------------

    private static JSONObject stripPrefixJson(String text) throws Exception {
        String t = text.trim();
        if (t.startsWith("&&&START&&&")) t = t.substring("&&&START&&&".length());
        return new JSONObject(t);
    }

    private static String encodeParams(Map<String, String> p) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : p.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=').append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return sb.toString();
    }

    private static String encodeCookies(Map<String, String> c) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : c.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}

