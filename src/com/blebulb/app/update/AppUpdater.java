package com.blebulb.app.update;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub Releases 自动更新模块（零第三方依赖）：
 *  1) 主通道：GitHub Releases REST API（/repos/{owner}/{repo}/releases/latest）
 *  2) 限流兜底：raw.githubusercontent.com/{owner}/{repo}/main/update.json + /releases/latest 302 跳转解析
 *  3) 流式下载 APK + 实时进度 + ZIP 魔数与可选 SHA-256 校验
 *  4) 使用 Android 原生 PackageInstaller 会话安装（无需 FileProvider，兼容 Android 7–15 / targetSdk 35）
 */
public final class AppUpdater {

    public static final String GITHUB_OWNER = "3206136467a";
    public static final String GITHUB_REPO = "mijia-ble-bulb";
    public static final String REPO_URL = "https://github.com/" + GITHUB_OWNER + "/" + GITHUB_REPO;
    public static final String LATEST_API_URL =
            "https://api.github.com/repos/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases/latest";
    public static final String LATEST_WEB_URL = REPO_URL + "/releases/latest";
    public static final String RAW_MANIFEST_URL =
            "https://raw.githubusercontent.com/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/main/update.json";
    private static final String[] GITHUB_MIRROR_PREFIXES = {
            "https://ghproxy.net/",
            "https://gh-proxy.com/"
    };

    private static final String TAG = "BleBulbUpdate";
    private static final String PREF_NAME = "blebulb_update";
    private static final String KEY_AUTO_CHECK = "auto_check_enabled";
    private static final String KEY_IGNORED_TAG = "ignored_tag";

    private static final Pattern PAT_VER_CODE = Pattern.compile(
            "\\[?versionCode[\\s*`]*[:=][\\s*`]*(\\d+)\\]?", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAT_SHA256 = Pattern.compile(
            "SHA-?256[\\s*`]*[:=][\\s*`]*([0-9a-fA-F]{64})", Pattern.CASE_INSENSITIVE);

    private AppUpdater() {}

    public static final class ReleaseInfo {
        public String tagName = "";
        public String versionName = "";
        public int versionCode = -1;
        public String title = "";
        public String changelog = "";
        public String htmlUrl = LATEST_WEB_URL;
        public String apkName = "";
        public String apkUrl = "";
        public long apkSize = -1L;
        public String sha256 = "";
        public String publishedAt = "";
        public String source = "";
    }

    public interface ProgressListener {
        void onProgress(long downloadedBytes, long totalBytes);
    }

    // ------------------------------------------------------------------
    // 本地版本与偏好设置
    // ------------------------------------------------------------------

    public static String getCurrentVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                return pi.versionName.trim();
            }
        } catch (Exception ignore) {
        }
        return "1.0.0";
    }

    @SuppressWarnings("deprecation")
    public static int getCurrentVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi != null) {
                if (Build.VERSION.SDK_INT >= 28) {
                    return (int) pi.getLongVersionCode();
                }
                return pi.versionCode;
            }
        } catch (Exception ignore) {
        }
        return 1;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isAutoCheckEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO_CHECK, true);
    }

    public static void setAutoCheckEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_CHECK, enabled).apply();
    }

    public static String getIgnoredTag(Context ctx) {
        return prefs(ctx).getString(KEY_IGNORED_TAG, "");
    }

    public static void setIgnoredTag(Context ctx, String tag) {
        prefs(ctx).edit().putString(KEY_IGNORED_TAG, tag == null ? "" : tag).apply();
    }

    // ------------------------------------------------------------------
    // 版本号比较
    // ------------------------------------------------------------------

    public static String normalizeVersion(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1).trim();
        }
        int dash = s.indexOf('-');
        if (dash > 0) s = s.substring(0, dash);
        return s;
    }

    public static int compareVersionNames(String a, String b) {
        String na = normalizeVersion(a);
        String nb = normalizeVersion(b);
        if (na.equals(nb)) return 0;
        String[] pa = na.isEmpty() ? new String[0] : na.split("[^0-9]+");
        String[] pb = nb.isEmpty() ? new String[0] : nb.split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = parseIntSafe(i < pa.length ? pa[i] : "0");
            int vb = parseIntSafe(i < pb.length ? pb[i] : "0");
            if (va != vb) return va > vb ? 1 : -1;
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    public static boolean isNewer(ReleaseInfo remote, String localVerName, int localVerCode) {
        if (remote == null || remote.apkUrl == null || remote.apkUrl.isEmpty()) return false;
        if (remote.versionCode > 0 && localVerCode > 0) {
            if (remote.versionCode != localVerCode) {
                return remote.versionCode > localVerCode;
            }
        }
        return compareVersionNames(remote.versionName, localVerName) > 0;
    }

    // ------------------------------------------------------------------
    // 查询 GitHub 最新 Release（主 API + raw update.json + 302 跳转三层兜底）
    // ------------------------------------------------------------------

    public static ReleaseInfo fetchLatestRelease(Context ctx) throws Exception {
        String ua = "ble-bulb-android/" + getCurrentVersionName(ctx);
        Exception firstErr = null;

        // 1) 主通道：GitHub Releases REST API
        try {
            HttpResp resp = httpGet(LATEST_API_URL, ua, true);
            if (resp.code == 200) {
                ReleaseInfo info = parseGithubReleaseJson(resp.body);
                if (info != null && !info.apkUrl.isEmpty()) {
                    info.source = "GitHub Releases API";
                    return info;
                }
            } else if (resp.code == 404) {
                firstErr = new IOException("GitHub 仓库暂无已发布的 Release");
            } else {
                firstErr = new IOException("GitHub API HTTP " + resp.code);
            }
        } catch (Exception e) {
            Log.w(TAG, "GitHub API failed, trying fallback: " + e);
            firstErr = e;
        }

        // 2) 兜底 A：仓库内维护的 raw update.json（无 API 60次/小时限流）
        try {
            HttpResp resp = httpGet(RAW_MANIFEST_URL, ua, false);
            if (resp.code == 200) {
                ReleaseInfo info = parseManifestJson(resp.body);
                if (info != null && !info.apkUrl.isEmpty()) {
                    info.source = "GitHub Raw Manifest";
                    return info;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Raw manifest fallback failed: " + e);
        }

        for (String prefix : GITHUB_MIRROR_PREFIXES) {
            try {
                HttpResp resp = httpGet(prefix + RAW_MANIFEST_URL, ua, false);
                if (resp.code == 200) {
                    ReleaseInfo info = parseManifestJson(resp.body);
                    if (info != null && !info.apkUrl.isEmpty()) {
                        info.source = "GitHub mirror manifest";
                        return info;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Mirror manifest failed: " + e.getClass().getSimpleName());
            }
        }

        // 3) 兜底 B：解析 /releases/latest 的 302 重定向获取最新 tag
        try {
            ReleaseInfo info = fetchViaLatestRedirect(ua);
            if (info != null && !info.apkUrl.isEmpty()) {
                info.source = "GitHub Release Redirect";
                return info;
            }
        } catch (Exception e) {
            Log.w(TAG, "Redirect fallback failed: " + e);
        }

        if (firstErr != null) throw firstErr;
        throw new IOException("未找到可用的 APK 更新包");
    }

    private static ReleaseInfo parseGithubReleaseJson(String jsonStr) throws Exception {
        JSONObject j = new JSONObject(jsonStr);
        if (j.optBoolean("draft", false)) return null;

        ReleaseInfo info = new ReleaseInfo();
        info.tagName = j.optString("tag_name", "").trim();
        info.versionName = normalizeVersion(info.tagName);
        info.title = j.optString("name", info.tagName).trim();
        info.changelog = j.optString("body", "").trim();
        info.htmlUrl = j.optString("html_url", LATEST_WEB_URL).trim();
        info.publishedAt = j.optString("published_at", "").trim();

        parseMetadataFromBody(info);

        JSONArray assets = j.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String name = a.optString("name", "");
                String dl = a.optString("browser_download_url", "");
                if (name.toLowerCase(Locale.US).endsWith(".apk") && !dl.isEmpty()) {
                    info.apkName = name;
                    info.apkUrl = dl;
                    info.apkSize = a.optLong("size", -1L);
                    break;
                }
            }
        }
        return info;
    }

    private static ReleaseInfo parseManifestJson(String jsonStr) throws Exception {
        JSONObject j = new JSONObject(jsonStr);
        ReleaseInfo info = new ReleaseInfo();
        info.tagName = j.optString("tag_name", "").trim();
        String vn = j.optString("version_name", "").trim();
        info.versionName = vn.isEmpty() ? normalizeVersion(info.tagName) : normalizeVersion(vn);
        if (info.tagName.isEmpty() && !info.versionName.isEmpty()) {
            info.tagName = "v" + info.versionName;
        }
        info.versionCode = j.optInt("version_code", -1);
        info.title = j.optString("title", info.tagName).trim();
        info.changelog = j.optString("changelog", "").trim();
        info.htmlUrl = j.optString("html_url", LATEST_WEB_URL).trim();
        info.apkName = j.optString("apk_name", "").trim();
        info.apkUrl = j.optString("apk_url", "").trim();
        info.apkSize = j.optLong("apk_size", -1L);
        info.sha256 = j.optString("sha256", "").trim();
        info.publishedAt = j.optString("published_at", "").trim();
        return info;
    }

    private static ReleaseInfo fetchViaLatestRedirect(String ua) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(LATEST_WEB_URL).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(12000);
        conn.setRequestProperty("User-Agent", ua);
        try {
            int code = conn.getResponseCode();
            String loc = conn.getHeaderField("Location");
            if ((code == 301 || code == 302 || code == 307 || code == 308) && loc != null) {
                int idx = loc.lastIndexOf("/releases/tag/");
                if (idx >= 0) {
                    String tag = loc.substring(idx + "/releases/tag/".length()).trim();
                    int q = tag.indexOf('?');
                    if (q > 0) tag = tag.substring(0, q);
                    String ver = normalizeVersion(tag);
                    if (!ver.isEmpty()) {
                        ReleaseInfo info = new ReleaseInfo();
                        info.tagName = tag;
                        info.versionName = ver;
                        info.title = "灯泡 " + tag;
                        info.changelog = "发现新版本 " + tag + "，点击立即更新下载安装。";
                        info.htmlUrl = loc;
                        info.apkName = "ble-bulb-" + ver + ".apk";
                        info.apkUrl = REPO_URL + "/releases/download/" + tag + "/" + info.apkName;
                        return info;
                    }
                }
            }
            return null;
        } finally {
            conn.disconnect();
        }
    }

    private static void parseMetadataFromBody(ReleaseInfo info) {
        if (info.changelog == null || info.changelog.isEmpty()) return;
        Matcher mc = PAT_VER_CODE.matcher(info.changelog);
        if (mc.find()) {
            info.versionCode = parseIntSafe(mc.group(1));
        }
        Matcher ms = PAT_SHA256.matcher(info.changelog);
        if (ms.find()) {
            info.sha256 = ms.group(1).toLowerCase(Locale.US);
        }
    }

    // ------------------------------------------------------------------
    // 流式下载 APK（支持跨域名 302 重定向、进度回调、取消、ZIP 魔数与 SHA-256 校验）
    // ------------------------------------------------------------------

    public static File downloadApk(
            Context ctx,
            ReleaseInfo info,
            ProgressListener progressListener,
            AtomicBoolean cancelFlag) throws Exception {
        if (info == null || info.apkUrl == null || info.apkUrl.isEmpty()) {
            throw new IOException("更新包下载地址为空");
        }
        Exception lastError = null;
        String[] urls = new String[GITHUB_MIRROR_PREFIXES.length + 1];
        urls[0] = info.apkUrl;
        for (int i = 0; i < GITHUB_MIRROR_PREFIXES.length; i++) {
            urls[i + 1] = GITHUB_MIRROR_PREFIXES[i] + info.apkUrl;
        }
        for (int i = 0; i < urls.length; i++) {
            if (cancelFlag != null && cancelFlag.get()) throw new IOException("已取消下载");
            try {
                return downloadApkFromUrl(ctx, info, urls[i], progressListener, cancelFlag);
            } catch (Exception e) {
                lastError = e;
                Log.w(TAG, "APK source " + (i + 1) + " failed: " + e.getClass().getSimpleName());
            }
        }
        throw lastError == null ? new IOException("所有更新下载源均失败") : lastError;
    }

    private static File downloadApkFromUrl(
            Context ctx,
            ReleaseInfo info,
            String apkUrl,
            ProgressListener progressListener,
            AtomicBoolean cancelFlag) throws Exception {
        File dir = new File(ctx.getCacheDir(), "updates");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建更新缓存目录");
        }
        String safeName = (info.apkName != null && info.apkName.endsWith(".apk"))
                ? info.apkName.replaceAll("[^a-zA-Z0-9._-]", "_")
                : ("ble-bulb-" + info.versionName + ".apk");
        File tmpFile = new File(dir, safeName + ".tmp");
        File finalFile = new File(dir, safeName);
        if (tmpFile.exists()) tmpFile.delete();

        String ua = "ble-bulb-android/" + getCurrentVersionName(ctx);
        HttpURLConnection conn = openFollowingRedirects(apkUrl, ua, 6);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("下载失败 HTTP " + code);
            }
            long total = conn.getContentLengthLong();
            if (total <= 0 && info.apkSize > 0) total = info.apkSize;

            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            byte[] magic = new byte[4];
            int magicFilled = 0;
            long downloaded = 0L;
            long lastNotifyMs = 0L;

            InputStream in = new BufferedInputStream(conn.getInputStream());
            FileOutputStream out = new FileOutputStream(tmpFile);
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelFlag != null && cancelFlag.get()) {
                        throw new IOException("已取消下载");
                    }
                    if (magicFilled < 4) {
                        int take = Math.min(4 - magicFilled, n);
                        System.arraycopy(buf, 0, magic, magicFilled, take);
                        magicFilled += take;
                    }
                    out.write(buf, 0, n);
                    sha.update(buf, 0, n);
                    downloaded += n;

                    long now = System.currentTimeMillis();
                    if (progressListener != null && (now - lastNotifyMs >= 100L || (total > 0 && downloaded >= total))) {
                        lastNotifyMs = now;
                        progressListener.onProgress(downloaded, total);
                    }
                }
                out.flush();
            } finally {
                try { out.close(); } catch (Exception ignore) {}
                try { in.close(); } catch (Exception ignore) {}
            }

            if (downloaded < 4096 || magicFilled < 4
                    || magic[0] != 0x50 || magic[1] != 0x4B || magic[2] != 0x03 || magic[3] != 0x04) {
                tmpFile.delete();
                throw new IOException("下载内容不是有效的 APK 安装包");
            }

            String expectedSha = info.sha256 == null ? "" : info.sha256.trim();
            if (!expectedSha.matches("(?i)[0-9a-f]{64}")) {
                tmpFile.delete();
                throw new IOException("更新清单缺少有效的 APK SHA-256");
            }
            String actualSha = toHex(sha.digest());
            if (!expectedSha.equalsIgnoreCase(actualSha)) {
                tmpFile.delete();
                throw new IOException("APK SHA-256 校验不匹配");
            }

            if (finalFile.exists()) finalFile.delete();
            if (!tmpFile.renameTo(finalFile)) {
                throw new IOException("写入更新文件失败");
            }
            if (progressListener != null) {
                progressListener.onProgress(downloaded, total > 0 ? total : downloaded);
            }
            return finalFile;
        } catch (Exception e) {
            if (tmpFile.exists()) tmpFile.delete();
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    // ------------------------------------------------------------------
    // 原生 PackageInstaller 安装（Android 7–15 / targetSdk 35）
    // ------------------------------------------------------------------

    public static boolean canRequestPackageInstalls(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    public static Intent buildUnknownSourcesIntent(Context ctx) {
        return new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.getPackageName()));
    }

    public static void installApk(Context ctx, File apkFile) throws IOException {
        if (apkFile == null || !apkFile.isFile() || apkFile.length() <= 0) {
            throw new IOException("安装包文件不存在");
        }
        Context appCtx = ctx.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !canRequestPackageInstalls(appCtx)) {
            throw new IOException("未授予本应用安装未知应用权限");
        }
        PackageInstaller installer = appCtx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(appCtx.getPackageName());
        params.setSize(apkFile.length());

        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = null;
        try {
            session = installer.openSession(sessionId);
            OutputStream out = session.openWrite("blebulb_update.apk", 0, apkFile.length());
            InputStream in = new BufferedInputStream(new FileInputStream(apkFile));
            try {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            } finally {
                try { in.close(); } catch (Exception ignore) {}
                try { out.close(); } catch (Exception ignore) {}
            }

            // 使用显式、可变 PendingIntent 接收 PackageInstaller 回填的确认 Intent。
            // 用 FLAG_ONE_SHOT 避免系统重发 session 回调时重复启动安装确认页。
            Intent cbIntent = new Intent(appCtx, UpdateInstallReceiver.class);
            cbIntent.setAction(UpdateInstallReceiver.ACTION_INSTALL_RESULT);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_ONE_SHOT;
            if (Build.VERSION.SDK_INT >= 31) {
                piFlags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(appCtx, sessionId, cbIntent, piFlags);
            session.commit(pi.getIntentSender());
            Log.i(TAG, "PackageInstaller session committed id=" + sessionId);
        } catch (IOException e) {
            try {
                installer.abandonSession(sessionId);
            } catch (Exception ignore) {}
            throw e;
        } finally {
            if (session != null) {
                try { session.close(); } catch (Exception ignore) {}
            }
        }
    }

    public static String formatSize(long bytes) {
        if (bytes <= 0) return "未知大小";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    public static String formatDisplayNotes(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "包含功能优化与问题修复，建议更新体验。";
        }
        String[] lines = raw.replace("\r\n", "\n").split("\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            // 隐藏机器校验注释行
            if (t.startsWith("<!--") && t.endsWith("-->")) continue;
            sb.append(t).append('\n');
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? "包含功能优化与问题修复，建议更新体验。" : out;
    }

    // ------------------------------------------------------------------
    // HTTP 工具
    // ------------------------------------------------------------------

    private static final class HttpResp {
        final int code;
        final String body;
        HttpResp(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpResp httpGet(String urlStr, String ua, boolean githubApi) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(urlStr, ua, 4, githubApi);
        try {
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            String body = readStreamUtf8(stream);
            return new HttpResp(code, body);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr, String ua, int maxHops) throws IOException {
        return openFollowingRedirects(urlStr, ua, maxHops, false);
    }

    private static HttpURLConnection openFollowingRedirects(
            String urlStr, String ua, int maxHops, boolean githubApi) throws IOException {
        String cur = urlStr;
        for (int hop = 0; hop <= maxHops; hop++) {
            URL u = new URL(cur);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("User-Agent", ua);
            if (githubApi && hop == 0) {
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("重定向缺少 Location 头");
                }
                cur = new URL(u, loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("下载重定向次数过多");
    }

    private static String readStreamUtf8(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        try {
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } finally {
            try { in.close(); } catch (Exception ignore) {}
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
