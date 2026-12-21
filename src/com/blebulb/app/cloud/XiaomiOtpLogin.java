package com.blebulb.app.cloud;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;

/**
 * 小米账号登录（密码 → 70016 二次验证 → 短信 OTP）在 Android 上的实现。
 *
 * 流程（参考 miband-pulse / MiService）：
 *   1. GET /pass/serviceLogin?sid=xiaomiio&_json=true → 拿 _sign
 *   2. POST /pass/serviceLoginAuth2 {user, hash=MD5(pw).upper(), _sign,...}
 *      若 result 非 ok 且带 notificationUrl → 进入身份验证
 *   3. 访问 notificationUrl（authStart）跟随重定向拿 identity_session cookie
 *   4. GET /identity/list?...&context=... → 取 options（4=短信）
 *   5. GET /identity/auth/verifyPhone?_flag=4&_json=true → 探测（拿 maskedPhone）
 *   6. POST /identity/auth/sendPhoneTicket {_flag:4, retry, icode, _json:true} → 发短信
 *   7. POST /identity/auth/verifyPhone {_flag:4, ticket:<code>, trust:true, _json:true}
 *   8. 跟随 verify 返回的 location 重定向链直到拿到 serviceToken / ssecurity
 *
 * 所有请求共用同一个 CookieStore（按域名存名=值）。
 */
public class XiaomiOtpLogin {

    public interface LogSink { void log(String s); }

    private static final String ACCOUNT = "https://account.xiaomi.com";
    private static final String SID = "xiaomiio";
    // 小米身份验证接口会把请求端设备纳入风控判断；使用稳定的随机设备 ID，
    // 不要每次请求更换，也不要把真实硬件标识写入日志。
    private static final String UA = "APP/com.xiaomi.smarthome APPV/11.10.703 Android/14 MiHome/11.10.703 Region/CN L/zh_CN";
    private static final String CALLBACK = "https://sts.api.io.mi.com/sts";

    private LogSink log;

    // ---- cookie jar ----
    private final Map<String, String> cookies = new LinkedHashMap<>();
    private String deviceId = createDeviceId();
    // 同一轮二次验证必须复用同一个 identity_session；重新打开 authStart
    // 会让已经发送的验证码落到另一会话，随后校验必然失败。
    private String activeNotificationUrl = "";
    private String activeFinalUrl = "";
    private String activeContext = "";
    // 同一轮 OTP 挑战只初始化一次 identity/list。重复请求会在部分账号上
    // 轮换 identity_session，使已经发送的验证码与后续校验不再属于同一会话。
    private final java.util.Set<String> warmedIdentitySessions = new java.util.HashSet<String>();

    public void setLog(LogSink l) { this.log = l; }

    public static String createDeviceId() {
        final char[] hex = "0123456789ABCDEF".toCharArray();
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder(16);
        for (byte v : b) {
            int n = v & 0xFF;
            s.append(hex[n >>> 4]).append(hex[n & 0x0F]);
        }
        return s.toString();
    }

    public void setDeviceId(String id) {
        if (id != null && id.matches("[0-9A-Fa-f]{16}")) {
            deviceId = id.toUpperCase(java.util.Locale.US);
        }
    }

    private void dlog(String s) {
        LogSink l = log;
        if (l != null) { try { l.log(s); } catch (Exception ignore) {} }
    }

    // ------------------------------------------------------------------
    // 结果类型
    // ------------------------------------------------------------------

    public static final class PasswordResult {
        public boolean ok;
        public String notificationUrl;
        public String captchaUrl;
        public String desc;
        public String userId;
        public String ssecurity;
        public String location;
        public String raw;
        public CloudAuth.Session session; // ok 时可用
    }

    public static final class SendResult {
        public boolean ok;
        public boolean needsCaptcha;
        public String captchaUrl;
        public String captchaIck;
        public String maskedPhone;
        public boolean contextPresent;
        public boolean identitySessionPresent;
        public boolean ickPresent;
        public int code = -1;
        public String desc;
        public String raw;
    }

    // ------------------------------------------------------------------
    // 1) 密码登录
    // ------------------------------------------------------------------

    public PasswordResult loginWithPassword(String user, String password) throws Exception {
        PasswordResult res = new PasswordResult();
        cookies.clear();
        cookies.put("deviceId", deviceId);
        cookies.put("sdkVersion", "3.9");
        activeNotificationUrl = "";
        activeFinalUrl = "";
        activeContext = "";
        warmedIdentitySessions.clear();
        dlog("otp.login deviceId=present");
        // step 1: _sign
        Map<String, String> h1 = new LinkedHashMap<>();
        String s1 = get(ACCOUNT + "/pass/serviceLogin?sid=" + SID + "&_json=true", h1);
        JSONObject j1 = parseJson(s1);
        String sign = j1.optString("_sign", "");
        dlog("otp.step1 _sign=" + (sign.isEmpty() ? "(none)" : "yes"));

        // step 2: Auth2
        String md5 = md5Upper(password);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("sid", SID);
        form.put("hash", md5);
        form.put("callback", CALLBACK);
        form.put("qs", "?sid=" + SID + "&_json=true");
        form.put("user", user);
        form.put("_json", "true");
        form.put("_locale", "zh_CN");
        if (!sign.isEmpty()) form.put("_sign", sign);

        String body = post(ACCOUNT + "/pass/serviceLoginAuth2", form, new LinkedHashMap<>(), null);
        res.raw = body;
        JSONObject j = parseJson(body);
        res.desc = j.optString("desc", j.optString("description", ""));
        res.userId = j.optString("userId", "");
        res.ssecurity = j.optString("ssecurity", "");
        res.location = j.optString("location", "");
        res.captchaUrl = j.optString("captchaUrl", "");
        res.notificationUrl = j.optString("notificationUrl", "");
        res.captchaUrl = absoluteUrl(ACCOUNT + "/pass/serviceLoginAuth2", res.captchaUrl);
        res.notificationUrl = absoluteUrl(ACCOUNT + "/pass/serviceLoginAuth2", res.notificationUrl);
        String result = j.optString("result", "");
        dlog("otp.step2 result=" + result + " code=" + j.optInt("code", -1)
                + " notificationUrl=" + (res.notificationUrl.isEmpty() ? "none" : "yes")
                + " captchaUrl=" + (res.captchaUrl.isEmpty() ? "none" : "yes")
                + " location=" + (res.location.isEmpty() ? "none" : "yes")
                + " ssecurity=" + (res.ssecurity.isEmpty() ? "none" : "yes")
                + " rawLen=" + body.length());

        if ("ok".equals(result) || (res.ssecurity.length() > 0 && res.location.length() > 0)) {
            if (res.location.isEmpty()) {
                res.desc = "登录成功但 location 为空（响应长度 " + body.length() + "）";
                return res;
            }
            CloudAuth.Session s = exchangeLocation(res.location);
            if (s != null) {
                res.ok = true;
                res.session = s;
                return res;
            }
            res.desc = "换取 serviceToken 失败";
            return res;
        }
        // 70016 with notificationUrl → need OTP
        return res;
    }

    // ------------------------------------------------------------------
    // 2) 发送短信验证码
    // ------------------------------------------------------------------

    public SendResult sendSmsCode(String notificationUrl, String captchaCode, int retryCount) throws Exception {
        SendResult r = new SendResult();
        String finalUrl = ensureIdentitySession(notificationUrl);
        String context = activeContext;
        r.contextPresent = !context.isEmpty();
        r.identitySessionPresent = cookies.containsKey("identity_session");
        r.ickPresent = cookies.containsKey("ick");
        dlog("otp.authStart final=" + safeUrl(finalUrl) + " cookies=" + cookies.keySet()
                + " context=" + (context.isEmpty() ? "missing" : "present"));

        // 4) /identity/list
        if (!warmedIdentitySessions.contains(context)) {
            String listUrl = ACCOUNT + "/identity/list?sid=" + SID + "&context=" + enc(context)
                    + "&supportedMask=0&_locale=zh_CN&_json=true";
            try {
                String listBody = get(listUrl, singletonHeaders("Referer", finalUrl));
                JSONObject listObj = parseJson(listBody);
                dlog("otp.identity.list options=" + listObj.optJSONArray("options") + " code=" + listObj.optInt("code", -1));
                // identity_session 已由 authStart 建立；列表成功后锁定本轮会话。
                warmedIdentitySessions.add(context);
            } catch (Exception e) {
                // 即使列表接口短暂失败，也不要重复请求而轮换 OTP 会话。
                dlog("otp.identity.list unavailable; keep current session");
            }
        } else {
            dlog("otp.identity.list reused context=yes");
        }

        // 5) 探测 verifyPhone
        String probeUrl = ACCOUNT + "/identity/auth/verifyPhone?_flag=4&_json=true" + (context.isEmpty() ? "" : "&sid=" + SID + "&context=" + enc(context));
        String probeBody = get(probeUrl, singletonHeaders("Referer", finalUrl));
        JSONObject probe = parseJson(probeBody);
        r.maskedPhone = probe.optString("maskedPhone", probe.optString("phone", ""));
        dlog("otp.probe code=" + probe.optInt("code", -1) + " maskedPhone=" + r.maskedPhone);

        // 6) sendPhoneTicket
        Map<String, String> form = new LinkedHashMap<>();
        // 新版 identity 接口要求把验证通道同时放在表单里；只放在
        // verifyPhone 的 URL 上时，部分账号会返回 70022 而不下发短信。
        form.put("_flag", "4");
        form.put("retry", String.valueOf(retryCount));
        form.put("icode", captchaCode == null ? "" : captchaCode);
        form.put("_json", "true");
        String ick = cookies.get("ick");
        if (ick != null && !ick.isEmpty()) form.put("ick", ick);

        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-Requested-With", "XMLHttpRequest");
        String sendUrl = ACCOUNT + "/identity/auth/sendPhoneTicket?_dc=" + System.currentTimeMillis()
                + (context.isEmpty() ? "" : "&sid=" + SID + "&context=" + enc(context) + "&mask=0&_locale=zh_CN");
        String sendBody = post(sendUrl, form, h, finalUrl);
        JSONObject sj = parseJson(sendBody);
        r.code = sj.optInt("code", -1);
        r.desc = sj.optString("desc", sj.optString("description", ""));
        r.raw = sendBody;
        dlog("otp.sendPhoneTicket code=" + r.code + " desc=" + r.desc);

        if (r.code == 0) {
            r.ok = true;
            return r;
        }
        if (r.code == 87001) {
            r.needsCaptcha = true;
            r.captchaUrl = absoluteUrl(finalUrl, sj.optString("captchaUrl", ""));
            dlog("otp.sendPhoneTicket needs captcha url=" + safeUrl(r.captchaUrl));
        }
        return r;
    }

    /** 建立并缓存本轮 identity_session，重复点击发送/校验时不得重新 authStart。 */
    private String ensureIdentitySession(String notificationUrl) throws Exception {
        if (notificationUrl == null || notificationUrl.isEmpty()) {
            throw new Exception("小米身份验证地址为空");
        }
        if (notificationUrl.equals(activeNotificationUrl) && !activeFinalUrl.isEmpty()) {
            return activeFinalUrl;
        }
        String finalUrl = followRedirects(notificationUrl, 8);
        activeNotificationUrl = notificationUrl;
        activeFinalUrl = finalUrl;
        activeContext = queryParam(finalUrl, "context");
        if (activeContext.isEmpty()) {
            activeContext = queryParam(notificationUrl, "context");
        }
        if (activeContext.isEmpty()) {
            throw new Exception("小米身份验证会话缺少 context");
        }
        return finalUrl;
    }

    /** 获取图形验证码图片（返回原始字节） */
    public byte[] fetchCaptcha(java .net.URL captchaUrl) throws Exception {
        HttpURLConnection c = open(captchaUrl.toString());
        try {
            int code = c.getResponseCode();
            captureCookies(c);
            String captchaIck = c.getHeaderField("ick");
            if (captchaIck != null && !captchaIck.isEmpty()) {
                cookies.put("ick", captchaIck);
                dlog("otp.captcha ick=present");
            }
            if (code != 200) return null;
            return readBytes(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------
    // 3) 验证短信验证码 → 完成登录
    // ------------------------------------------------------------------

    public CloudAuth.Session verifySmsCode(String notificationUrl, String code) throws Exception {
        String finalUrl = ensureIdentitySession(notificationUrl);
        String context = activeContext;

        Map<String, String> form = new LinkedHashMap<>();
        form.put("_flag", "4");
        form.put("ticket", code.trim());
        // trust=true 会被部分账号的二次验证策略拒绝；官方客户端首次提交
        // 验证码使用 false，验证通过后再由 serviceLogin 完成会话升级。
        form.put("trust", "false");
        form.put("_json", "true");
        String ick = cookies.get("ick");
        if (ick != null && !ick.isEmpty()) form.put("ick", ick);

        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-Requested-With", "XMLHttpRequest");
        String vUrl = ACCOUNT + "/identity/auth/verifyPhone?_dc=" + System.currentTimeMillis()
                + "&_flag=4&_json=true&sid=" + SID + "&context=" + enc(context)
                + "&mask=0&_locale=zh_CN";
        String vBody = post(vUrl, form, h, finalUrl);
        JSONObject v = parseJson(vBody);
        int vc = v.optInt("code", -1);
        dlog("otp.verifyPhone code=" + vc + " desc=" + v.optString("desc", v.optString("description", "")));
        if (vc != 0) {
            throw new Exception("验证码校验失败 code=" + vc + " " + v.optString("desc", v.optString("description", "")));
        }
        String location = v.optString("location", "");
        dlog("otp.verifyPhone location=" + (location.isEmpty() ? "missing" : "present"));
        if (location.isEmpty()) {
            throw new Exception("验证码通过但未返回 location");
        }
        // 跟随 location 重定向链直到 serviceToken
        return followLocationToSession(location);
    }

    // ------------------------------------------------------------------
    // 4) 跟随重定向，拿 session
    // ------------------------------------------------------------------

    private CloudAuth.Session exchangeLocation(String location) throws Exception {
        return followLocationToSession(location);
    }

    private CloudAuth.Session followLocationToSession(String startUrl) throws Exception {
        String cur = startUrl;
        String ssecurity = "";
        String userId = "";
        String cUserId = "";
        boolean tipsRetried = false;
        for (int hop = 0; hop < 14; hop++) {
            HttpURLConnection c = open(cur);
            int code;
            try {
                code = c.getResponseCode();
                captureCookies(c);
                String pragma = c.getHeaderField("extension-pragma");
                if (pragma != null && !pragma.isEmpty()) {
                    try {
                        JSONObject p = new JSONObject(pragma);
                        String ss = p.optString("ssecurity", "");
                        if (!ss.isEmpty()) ssecurity = ss;
                    } catch (Exception ignore) {}
                }
                String loc = c.getHeaderField("Location");
                String stHead = c.getHeaderField(SID + "_serviceToken");
                if (stHead == null || stHead.isEmpty()) stHead = c.getHeaderField("serviceToken");
                if (stHead != null && !stHead.isEmpty()) cookies.put("serviceToken", stHead);
                    dlog("otp.follow[" + hop + "] " + code + " host=" + safeHost(cur) + " loc=" + (loc == null ? "-" : "present")
                        + " pragma=" + (pragma != null && !pragma.isEmpty() ? "yes" : "-")
                        + " stHead=" + (stHead != null && !stHead.isEmpty() ? "yes" : "-"));
                byte[] body = null;
                if (code >= 400) {
                    InputStream es = c.getErrorStream();
                    if (es != null) readBytes(es);
                } else if (code == 200) {
                    InputStream is = c.getInputStream();
                    body = readBytes(is);
                }
                // 尝试从 cookie 取 serviceToken
                String st = cookies.get("serviceToken");
                if (st == null || st.isEmpty()) st = cookies.get("yetAnotherServiceToken");
                // userId 优先从 URL query 取（serviceLoginAuth2/end?userId=...），cookie 里可能被设成 EXPIRED
                String qUser = queryParam(cur, "userId");
                if (qUser != null && !qUser.isEmpty() && !"EXPIRED".equalsIgnoreCase(qUser)) {
                    userId = qUser;
                }
                if (userId.isEmpty()) {
                    String cu = cookies.getOrDefault("userId", "");
                    if (!"EXPIRED".equalsIgnoreCase(cu)) userId = cu;
                }
                if (cUserId.isEmpty()) cUserId = cookies.getOrDefault("cUserId", "");

                if (code >= 300 && code < 400 && loc != null && !loc.isEmpty()) {
                    String next = resolve(cur, loc);
                    cur = next;
                    // 一旦跳到 sts.api.io.mi.com，就停止提前返回 —— 必须由 STS 换出真正的 serviceToken
                    if (!"sts.api.io.mi.com".equalsIgnoreCase(safeHost(next))) {
                        if (st != null && !st.isEmpty() && ssecurity != null && !ssecurity.isEmpty()) {
                            CloudAuth.Session s = new CloudAuth.Session();
                            s.serviceToken = st; s.ssecurity = ssecurity; s.userId = userId; s.cUserId = cUserId;
                            return s;
                        }
                    }
                    continue;
                }
                // 200: 看响应头有没有 serviceToken set-cookie（captureCookies 已处理）
                if (!"sts.api.io.mi.com".equalsIgnoreCase(safeHost(cur))) {
                    if (st != null && !st.isEmpty() && ssecurity != null && !ssecurity.isEmpty()) {
                        CloudAuth.Session s = new CloudAuth.Session();
                        s.serviceToken = st; s.ssecurity = ssecurity; s.userId = userId; s.cUserId = cUserId;
                        return s;
                    }
                }
                if (body != null) {
                    String text = new String(body, StandardCharsets.UTF_8);
                    dlog("otp.follow bodyLen=" + text.length() + " tips=" + text.contains("Xiaomi Account - Tips"));
                    // 200 HTML "Xiaomi Account - Tips"：再请求一次同一 URL
                    if (!tipsRetried && text.contains("Xiaomi Account - Tips")) {
                        tipsRetried = true;
                        dlog("otp.follow tips page, retry once");
                        continue;
                    }
                    // 小米新增的"确认手机号仍在使用"页面（/fe/service/verifyPhone?skipUrl=...&confirmUrl=...）
                    if (cur.contains("verifyPhone") && hop < 13) {
                        String skip = queryParam(cur, "skipUrl");
                        String confirm = queryParam(cur, "confirmUrl");
                        String next = !skip.isEmpty() ? skip : confirm;
                        dlog("otp.follow confirm-phone page skipUrl=" + (!skip.isEmpty() ? "present" : "missing")
                                + " confirmUrl=" + (!confirm.isEmpty() ? "present" : "missing"));
                        if (!next.isEmpty()) {
                            cur = resolve(cur, next);
                            continue;
                        }
                    }
                    // body 里有 STS URL 且已有 ssecurity → 继续跟随
                    if (ssecurity != null && !ssecurity.isEmpty()) {
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile("https://[a-zA-Z0-9.\\-]*(?:sts[^\\s\"'<>]*|hlth\\.io\\.mi\\.com)[^\\s\"'<>]*")
                                .matcher(text);
                        if (m.find()) {
                            String next = m.group();
                            if (!next.equals(cur) && hop < 13) {
                                dlog("otp.follow body STS url -> " + safeUrl(next));
                                cur = next;
                                continue;
                            }
                        }
                    }
                    if (ssecurity.isEmpty()) {
                        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"ssecurity\"\\s*:\\s*\"([^\"]+)\"").matcher(text);
                        if (m.find()) ssecurity = m.group(1);
                    }
                    if (ssecurity.isEmpty()) dlog("otp.follow no ssecurity; bodyLen=" + text.length());
                }
                // 没有更多跳转就结束
                break;
            } finally {
                c.disconnect();
            }
        }
        String st0 = cookies.get("serviceToken");
        if (st0 == null || st0.isEmpty()) st0 = cookies.get("yetAnotherServiceToken");
        if (st0 != null && !st0.isEmpty() && (ssecurity == null || ssecurity.isEmpty())) {
            // 已拿到 serviceToken 但缺 ssecurity：再查一次 serviceLogin 看能否补上
            try {
                String sl = get(ACCOUNT + "/pass/serviceLogin?sid=" + SID + "&_json=true", null);
                JSONObject j = parseJson(sl);
                String ss = j.optString("ssecurity", "");
                String loc = j.optString("location", "");
                dlog("otp.follow fallback serviceLogin ssecurity=" + (ss.isEmpty() ? "none" : "yes")
                        + " location=" + (loc.isEmpty() ? "none" : "yes"));
                if (!ss.isEmpty()) ssecurity = ss;
                if (!loc.isEmpty() && (ssecurity == null || ssecurity.isEmpty())) {
                    // 再跟随一次 location 拿 ssecurity
                    return followLocationToSession(loc);
                }
            } catch (Exception e) {
                dlog("otp.follow fallback serviceLogin err: " + e);
            }
        }
        if (st0 != null && !st0.isEmpty() && ssecurity != null && !ssecurity.isEmpty()) {
            CloudAuth.Session s = new CloudAuth.Session();
            s.serviceToken = st0; s.ssecurity = ssecurity;
            s.userId = userId.isEmpty() ? cookies.getOrDefault("userId", "") : userId;
            s.cUserId = cUserId.isEmpty() ? cookies.getOrDefault("cUserId", "") : cUserId;
            return s;
        }
        throw new Exception("重定向结束后仍未拿到 serviceToken（ssecurity=" + (ssecurity.isEmpty() ? "空" : "有")
                + " cookies=" + cookies.keySet() + "）");
    }

    // ------------------------------------------------------------------
    // HTTP helpers
    // ------------------------------------------------------------------

    private HttpURLConnection open(String url) throws Exception {
        if (!isAllowedXiaomiHost(url)) {
            throw new Exception("拒绝访问非小米认证地址");
        }
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Encoding", "identity");
        String cookieHeader = cookieHeader(url);
        if (!cookieHeader.isEmpty()) c.setRequestProperty("Cookie", cookieHeader);
        return c;
    }

    private String get(String url, Map<String, String> headers) throws Exception {
        HttpURLConnection c = open(url);
        try {
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            int code = c.getResponseCode();
            captureCookies(c);
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = is == null ? "" : new String(readBytes(is), StandardCharsets.UTF_8);
            dlog("otp.GET " + safeHost(url) + " -> " + code + " len=" + body.length());
            return body;
        } finally {
            c.disconnect();
        }
    }

    private String post(String url, Map<String, String> form, Map<String, String> headers, String referer) throws Exception {
        HttpURLConnection c = open(url);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            if (referer != null && !referer.isEmpty()) c.setRequestProperty("Referer", referer);
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            byte[] out = encodeForm(form).getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(out.length);
            OutputStream os = c.getOutputStream();
            os.write(out);
            os.close();
            int code = c.getResponseCode();
            captureCookies(c);
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = is == null ? "" : new String(readBytes(is), StandardCharsets.UTF_8);
            dlog("otp.POST " + safeHost(url) + " -> " + code + " len=" + body.length());
            return body;
        } finally {
            c.disconnect();
        }
    }

    private String followRedirects(String url, int maxHop) throws Exception {
        String cur = url;
        for (int i = 0; i < maxHop; i++) {
            HttpURLConnection c = open(cur);
            try {
                int code = c.getResponseCode();
                captureCookies(c);
                String loc = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && loc != null && !loc.isEmpty()) {
                    cur = resolve(cur, loc);
                    continue;
                }
                dlog("otp.followStart final=" + safeHost(cur));
                return cur;
            } finally {
                c.disconnect();
            }
        }
        return cur;
    }

    private static String resolve(String base, String loc) {
        try {
            return new URI(base).resolve(loc).toString();
        } catch (Exception e) {
            return loc;
        }
    }

    // ---- cookie 管理 ----
    private void captureCookies(HttpURLConnection c) {
        try {
            Map<String, java.util.List<String>> hf = c.getHeaderFields();
            for (Map.Entry<String, java.util.List<String>> e : hf.entrySet()) {
                if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
                for (String line : e.getValue()) {
                    if (line == null) continue;
                    int semi = line.indexOf(';');
                    String kv = semi >= 0 ? line.substring(0, semi) : line;
                    int eq = kv.indexOf('=');
                    if (eq > 0) {
                        String name = kv.substring(0, eq).trim();
                        String val = kv.substring(eq + 1).trim();
                        cookies.put(name, val);
                    }
                }
            }
        } catch (Exception ignore) {}
    }

    private String cookieHeader(String url) {
        if (cookies.isEmpty()) return "";
        String host = safeHost(url).toLowerCase(java.util.Locale.US);
        boolean xiaomiHost = host.equals("xiaomi.com") || host.endsWith(".xiaomi.com")
                || host.equals("mi.com") || host.endsWith(".mi.com");
        if (!xiaomiHost) {
            return "";
        }
        boolean isSts = host.equals("sts.api.io.mi.com");
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            // STS 换 token 时只带 deviceId，避免 account 域的 cookie 冒充 serviceToken
            if (isSts && !"deviceId".equals(e.getKey())) continue;
            if ("serviceToken".equals(e.getKey()) && isSts) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    // ---- misc ----
    private static String parseJsonPrefix(String body) {
        return body;
    }

    private static JSONObject parseJson(String body) throws Exception {
        String t = body == null ? "" : body.trim();
        if (t.startsWith("&&&START&&&")) t = t.substring("&&&START&&&".length());
        if (!t.startsWith("{")) throw new Exception("非 JSON 响应: " + t.substring(0, Math.min(80, t.length())));
        return new JSONObject(t);
    }

    private static Map<String, String> singletonHeaders(String k, String v) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(k, v);
        return m;
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static String encodeForm(Map<String, String> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return sb.toString();
    }

    private static String md5Upper(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02X", b & 0xFF));
        return sb.toString();
    }

    private static String queryParam(String url, String name) {
        try {
            String q = new URL(url).getQuery();
            if (q == null) return "";
            for (String p : q.split("&")) {
                int eq = p.indexOf('=');
                if (eq > 0 && p.substring(0, eq).equals(name)) {
                    return java.net.URLDecoder.decode(p.substring(eq + 1), "UTF-8");
                }
            }
        } catch (Exception ignore) {}
        return "";
    }

    private static String safeHost(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return url; }
    }

    private static boolean isAllowedXiaomiHost(String url) {
        String host = safeHost(url).toLowerCase(java.util.Locale.US);
        return host.equals("xiaomi.com") || host.endsWith(".xiaomi.com")
                || host.equals("mi.com") || host.endsWith(".mi.com");
    }

    private static String absoluteUrl(String base, String value) {
        if (value == null || value.isEmpty()) return "";
        try { return new URI(base).resolve(value).toString(); }
        catch (Exception e) { return value; }
    }

    private static String safe(String s) {
        if (s == null) return "";
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    /** 仅保留协议、主机和路径，日志中不写入 context/ticket 等查询参数。 */
    private static String safeUrl(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            URL u = new URL(s);
            return u.getProtocol() + "://" + u.getHost() + u.getPath();
        } catch (Exception e) {
            return safe(s);
        }
    }

    private static byte[] readBytes(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return bos.toByteArray();
    }
}
