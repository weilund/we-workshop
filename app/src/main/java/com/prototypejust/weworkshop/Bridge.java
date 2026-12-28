package com.prototypejust.weworkshop;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.prototypejust.weworkshop.steam.SteamService;
import com.prototypejust.weworkshop.steam.WorkshopDownloader;

public class Bridge {
    private static final String PREFS = "weworkshop";
    private final Activity activity;
    private final WebView webView;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    public Bridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    /** 初始化 Steam 会话与监听（主线程调用，WebView 就绪后）。 */
    public void initSteam() {
        SteamService.setStateListener(this::pushSteamState);
        SteamService.setGuardListener(this::pushSteamGuard);
        WorkshopDownloader.setProgressListener(this::pushDownloadProgress);
        DownloadStore.init(activity);
        // 启动即归档：把「记录说在下载/上次失败、但进程里没有任务」的条目先改成 paused，
        // Steam 登录恢复后自动续传（见 pushSteamState）。
        try {
            WorkshopDownloader.markInterruptedAsPaused(activity);
        } catch (Throwable ignored) {
        }
        SteamService.init(activity);
    }

    private boolean interruptedAutoResumed = false;

    private void pushSteamState() {
        final String js = "window.__steamState && window.__steamState(" + SteamService.stateJson() + ")";
        main.post(() -> webView.evaluateJavascript(js, null));
        // 登录恢复后自动续传上次被系统中断/失败的下载，无需用户手动点继续。
        if (!interruptedAutoResumed && SteamService.INSTANCE.isLoggedIn()) {
            interruptedAutoResumed = true;
            pool.execute(() -> {
                int resumed = 0;
                try {
                    resumed = WorkshopDownloader.autoResumeInterrupted(activity);
                } catch (Throwable ignored) {
                }
                if (resumed > 0) {
                    final int n = resumed;
                    main.post(() -> {
                        toast(n > 1 ? ("正在自动续传 " + n + " 个中断的下载") : "正在自动续传中断的下载");
                    });
                }
            });
        }
    }

    private void pushSteamGuard() {
        final String js = "window.__steamGuard && window.__steamGuard("
                + JSONObject.quote(SteamService.INSTANCE.getGuardType()) + ","
                + JSONObject.quote(SteamService.INSTANCE.getGuardEmail()) + ")";
        main.post(() -> webView.evaluateJavascript(js, null));
    }

    private void pushDownloadProgress(long itemId, long received, long total,
                                      String phase, boolean done, boolean paused, String error) {
        if (!MainActivity.isForeground && !done && !paused && error == null) {
            return;
        }
        String err = error == null ? "null" : JSONObject.quote(error);
        final String js = "window.__downloadProgress && window.__downloadProgress({itemId:" + itemId
                + ",received:" + received + ",total:" + total
                + ",phase:" + JSONObject.quote(phase)
                + ",done:" + done + ",paused:" + paused + ",error:" + err + "})";
        main.post(() -> webView.evaluateJavascript(js, null));
    }

    /** 读取已保存的代理（host:port，空串=直连）并应用到 HttpClient。 */
    public static void applySavedProxy(Activity activity) {
        String v = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
                .getString("proxy", "");
        HttpClient.setProxyHostPort(v);
    }

    @JavascriptInterface
    public String getProxy() {
        return activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
                .getString("proxy", "");
    }

    /** 状态栏高度（px），网页用于避开状态栏。 */
    @JavascriptInterface
    public int getSafeTop() {
        return Math.round(MainActivity.safeTopPx / activity.getResources().getDisplayMetrics().density);
    }

    /** 底部导航栏/手势条高度（px）。 */
    @JavascriptInterface
    public int getSafeBottom() {
        return Math.round(MainActivity.safeBottomPx / activity.getResources().getDisplayMetrics().density);
    }

    /** 同步保存代理设置，返回 "ok" 或错误文本。 */
    @JavascriptInterface
    public String setProxy(String hostPort) {
        String v = hostPort == null ? "" : hostPort.trim();
        if (!v.isEmpty() && v.lastIndexOf(':') <= 0) {
            return "err:格式应为 host:port";
        }
        activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
                .edit().putString("proxy", v).apply();
        HttpClient.setProxyHostPort(v);
        return "ok";
    }

    private void reply(String cb, String json) {
        final String js = "window.__bridgeResult(" + JSONObject.quote(cb) + "," + json + ")";
        main.post(() -> webView.evaluateJavascript(js, null));
    }

    @JavascriptInterface
    public void browse(String query, String cb) {
        pool.execute(() -> {
            try {
                String html = HttpClient.get("https://steamcommunity.com/workshop/browse/?" + query);
                reply(cb, WorkshopParser.parseBrowse(html));
            } catch (Exception e) {
                reply(cb, error(e));
            }
        });
    }

    /** 登录后通过 Steam 客户端统一消息查询工坊（结果与 WE 客户端一致）。 */
    @JavascriptInterface
    public void browseOnline(String queryJson, String cb) {
        pool.execute(() -> {
            try {
                reply(cb, SteamService.queryPublishedFiles(queryJson));
            } catch (Exception e) {
                reply(cb, error(e));
            }
        });
    }

    @JavascriptInterface
    public void details(String idsCsv, String cb) {
        pool.execute(() -> {
            try {
                reply(cb, WorkshopParser.fetchDetails(idsCsv));
            } catch (Exception e) {
                reply(cb, error(e));
            }
        });
    }

    /**
     * 上传者展示信息（昵称 / 头像）。
     * 登录态走 Steam 统一消息 Player.GetPlayerLinkDetails；未登录或失败时退回网页公开资料。
     */
    @JavascriptInterface
    public void userInfo(String steamId, final String cb) {
        pool.execute(() -> {
            String sid = steamId == null ? "" : steamId.trim();
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("steamId", sid);
                out.put("name", "");
                out.put("avatar", "");
            } catch (Exception ignored) {
            }
            if (sid.isEmpty() || !sid.matches("\\d{5,20}")) {
                reply(cb, out.toString());
                return;
            }
            // 1) 登录态：Steam 客户端接口，不依赖 steamcommunity.com
            if (SteamService.INSTANCE.isLoggedIn()) {
                try {
                    String r = SteamService.getPlayerSummaries(new long[]{Long.parseLong(sid)});
                    JSONObject users = new JSONObject(r).optJSONObject("users");
                    JSONObject u = users == null ? null : users.optJSONObject(sid);
                    if (u != null && !u.optString("name", "").isEmpty()) {
                        out.put("name", u.optString("name", ""));
                        out.put("avatar", u.optString("avatar", ""));
                        reply(cb, out.toString());
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
            // 2) 网页公开资料：?xml=1 体积小，公开资料直接给昵称与头像
            try {
                String xml = HttpClient.get("https://steamcommunity.com/profiles/" + sid + "/?xml=1");
                String name = firstGroup(xml, "<steamID><!\\[CDATA\\[(.*?)\\]\\]></steamID>");
                if (name.isEmpty()) {
                    name = firstGroup(xml, "<steamID>([^<]*)</steamID>");
                }
                String avatar = firstGroup(xml,
                        "<avatarMedium><!\\[CDATA\\[(.*?)\\]\\]></avatarMedium>");
                if (!name.isEmpty()) {
                    out.put("name", htmlUnescape(name.trim()));
                    out.put("avatar", htmlUnescape(avatar.trim()));
                    reply(cb, out.toString());
                    return;
                }
            } catch (Throwable ignored) {
            }
            // 3) 个人主页 HTML 兜底（私有资料时 xml 里可能没有昵称）
            try {
                String html = HttpClient.get("https://steamcommunity.com/profiles/" + sid + "/");
                String name = firstGroup(html, "<title>\\s*Steam Community\\s*::\\s*([^<]*)</title>");
                if (name.startsWith("Error") || name.startsWith("错误")) {
                    name = "";
                }
                if (!name.isEmpty()) {
                    out.put("name", htmlUnescape(name.trim()));
                    reply(cb, out.toString());
                    return;
                }
            } catch (Throwable ignored) {
            }
            // 全部失败：返回 ok 但 name 为空，前端退化为显示 SteamID
            reply(cb, out.toString());
        });
    }

    /**
     * 上传者的作品列表。
     * 登录态走 Steam 统一消息 PublishedFileService.GetUserFiles；
     * 未登录或 RPC 失败时回退到个人工坊页网页解析。
     */
    @JavascriptInterface
    public void userFiles(String steamId, String page, String sort, final String cb) {
        pool.execute(() -> {
            String sid = steamId == null ? "" : steamId.trim();
            if (sid.isEmpty() || !sid.matches("\\d{5,20}")) {
                reply(cb, "{\"ok\":false,\"error\":\"无效的 Steam ID\"}");
                return;
            }
            int pg = 1;
            try {
                pg = Math.max(1, Integer.parseInt(page == null ? "1" : page.trim()));
            } catch (Exception ignored) {
            }
            String sm = (sort == null || sort.trim().isEmpty()) ? "lastupdated" : sort.trim();
            String rpcErr = null;
            if (SteamService.INSTANCE.isLoggedIn()) {
                try {
                    String r = SteamService.getUserFiles(Long.parseLong(sid), pg, 30, sm);
                    JSONObject o = new JSONObject(r);
                    if (o.optBoolean("ok", false)) {
                        reply(cb, o.toString());
                        return;
                    }
                } catch (Throwable t) {
                    rpcErr = t.getClass().getSimpleName() + ": " + t.getMessage();
                }
            }
            // 网页降级：个人工坊页（结构与浏览页不同，由 parseUserFiles 解析）
            try {
                String encodedSort = java.net.URLEncoder.encode(sm, "UTF-8");
                String html = HttpClient.get("https://steamcommunity.com/profiles/" + sid
                        + "/myworkshopfiles/?appid=431960&numperpage=30&p=" + pg
                        + "&sortmethod=" + encodedSort);
                reply(cb, WorkshopParser.parseUserFiles(html));
            } catch (Exception e) {
                String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
                if (rpcErr != null) {
                    msg = msg + "（Steam 接口： " + rpcErr + "）";
                }
                try {
                    JSONObject o = new JSONObject();
                    o.put("ok", false);
                    o.put("error", msg);
                    reply(cb, o.toString());
                } catch (Exception ex) {
                    reply(cb, "{\"ok\":false,\"error\":\"unknown\"}");
                }
            }
        });
    }

    private static String firstGroup(String src, String regex) {
        if (src == null) {
            return "";
        }
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex, java.util.regex.Pattern.DOTALL).matcher(src);
            return m.find() ? (m.group(1) == null ? "" : m.group(1)) : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String htmlUnescape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'");
    }

    @JavascriptInterface
    public String steamState() {
        return SteamService.stateJson();
    }

    @JavascriptInterface
    public void steamLogin(String username, String password) {
        SteamService.loginAsync(username == null ? "" : username,
                password == null ? "" : password);
    }

    @JavascriptInterface
    public void steamGuard(String code) {
        SteamService.submitGuardCode(code == null ? "" : code);
    }

    @JavascriptInterface
    public void steamLogout() {
        SteamService.logout();
    }

    @JavascriptInterface
    public void download(String itemId, String manifestId, String title, String img) {
        try {
            main.post(() -> MainActivity.promptBatteryExemptionOnce(activity));
            WorkshopDownloader.downloadAsync(activity,
                    Long.parseLong(itemId), Long.parseLong(manifestId), title, img);
        } catch (NumberFormatException e) {
            toast("参数错误");
        }
    }

    @JavascriptInterface
    public void cancelDownload() {
        WorkshopDownloader.cancel();
    }

    /** 查询某个条目当前下载进度（JSON），界面重建/重进详情页时用来恢复进度条。 */
    @JavascriptInterface
    public String downloadState(String itemId) {
        try {
            return WorkshopDownloader.progressJson(Long.parseLong(itemId));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 某个条目是否还有下载任务在跑。 */
    /** 所有活跃下载的最新进度（JSON map），用于 WebView 暂停/重建后同步 */
    @JavascriptInterface
    public String activeProgress() {
        return WorkshopDownloader.activeProgressJson();
    }

    @JavascriptInterface
    public boolean isDownloading(String itemId) {
        try {
            return WorkshopDownloader.isActive(Long.parseLong(itemId));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 取消指定条目的下载（下载列表里的「取消」按钮）。 */
    @JavascriptInterface
    public void steamDiagnostics(String cb) {
        String json;
        try {
            json = SteamService.diagnosticsJson();
        } catch (Throwable t) {
            json = "{\"error\":\"诊断失败\"}";
        }
        reply(cb, json);
    }

    @JavascriptInterface
    public void cacheSize(String cb) {
        pool.execute(() -> {
            long bytes = 0L;
            try {
                bytes = WorkshopDownloader.cacheBytes(activity.getApplicationContext());
            } catch (Throwable ignored) {
            }
            reply(cb, "{\"ok\":true,\"bytes\":" + bytes + "}");
        });
    }

    @JavascriptInterface
    public void clearCache(String cb) {
        pool.execute(() -> {
            long freed = 0L;
            try {
                freed = WorkshopDownloader.clearCache(activity.getApplicationContext());
            } catch (Throwable ignored) {
            }
            final long f = freed;
            main.post(() -> {
                try {
                    webView.clearCache(true);
                } catch (Throwable ignored) {
                }
                reply(cb, "{\"ok\":true,\"bytes\":" + f + "}");
            });
        });
    }

    @JavascriptInterface
    public void cancelAllDownloads() {
        try {
            WorkshopDownloader.cancel(activity);
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public void cancelDownloadById(String itemId) {
        try {
            WorkshopDownloader.cancel(activity, Long.parseLong(itemId));
        } catch (NumberFormatException ignored) {
        }
    }

    /** 暂停单条下载：保留已下载分块，稍后可继续。 */
    @JavascriptInterface
    public void pauseDownload(String itemId) {
        try {
            WorkshopDownloader.pause(activity, Long.parseLong(itemId));
        } catch (NumberFormatException ignored) {
        }
    }

    /** 暂停全部正在下载的条目。 */
    @JavascriptInterface
    public void pauseAllDownloads() {
        try {
            WorkshopDownloader.pauseAll(activity);
        } catch (Throwable ignored) {
        }
    }

    /** 继续已暂停的下载：idsCsv 为空则恢复全部暂停条目。 */
    @JavascriptInterface
    public void resumePausedDownloads(String idsCsv) {
        pool.execute(() -> {
            try {
                main.post(() -> MainActivity.promptBatteryExemptionOnce(activity));
                WorkshopDownloader.resumePaused(activity, idsCsv);
            } catch (Throwable ignored) {
            }
        });
    }

    /** 重新下载失败/已取消的条目（下载列表里的「重试」按钮）。
     *  旧记录里的 manifest 曾以 JSON number 保存，超过 2^53 会被 JS 截断，
     *  因此这里优先用详情接口重新取精确的 hcontent_file。 */
    @JavascriptInterface
    public void retryDownload(String itemId, String manifestId, String title, String img) {
        pool.execute(() -> {
            long item;
            try {
                item = Long.parseLong(itemId);
            } catch (NumberFormatException e) {
                toast("参数错误");
                return;
            }
            long mid = 0;
            try {
                mid = Long.parseLong(manifestId);
            } catch (NumberFormatException ignored) {
            }
            if (mid <= 0) {
                try {
                    JSONObject root = new JSONObject(WorkshopParser.fetchDetails(itemId));
                    Object raw = root.optJSONObject("items") == null ? null
                            : root.optJSONObject("items").opt(itemId);
                    if (raw instanceof JSONObject) {
                        String hc = ((JSONObject) raw).optString("hcontent_file", "");
                        if (!hc.isEmpty()) mid = Long.parseLong(hc);
                    }
                } catch (Exception ignored) {
                }
            }
            if (mid <= 0) {
                toast("无法获取源文件信息，请从详情页重新下载");
                return;
            }
            WorkshopDownloader.downloadAsync(activity, item, mid,
                    title == null ? "" : title, img == null ? "" : img);
        });
    }

    /** 下载列表 JSON 数组。 */
    @JavascriptInterface
    public String getDownloads() {
        return DownloadStore.list().toString();
    }

    @JavascriptInterface
    public void removeDownload(String itemId) {
        try {
            // 走 removeAndClean：停协程 + 删未完成分块 + 清内存 + 删记录
            WorkshopDownloader.removeAndClean(activity, Long.parseLong(itemId));
        } catch (NumberFormatException ignored) {
        }
    }

    @JavascriptInterface
    public void clearDownloads() {
        DownloadStore.clear();
    }

    @JavascriptInterface
    public void clearFinishedDownloads() {
        DownloadStore.clearFinished();
    }

    /** 打开 Download/Wallpaper WE/<id>/ 所在目录（系统文件管理器）。 */
    @JavascriptInterface
    public void openDownloadFolder(String itemId) {
        activity.runOnUiThread(() -> {
            String rel = "primary:Download/Wallpaper WE";
            try {
                android.net.Uri uri = android.provider.DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", rel);
                android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                i.setDataAndType(uri, "vnd.android.document/directory");
                i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(i);
                return;
            } catch (Exception ignored) {
            }
            // 退化：打开 Download 根目录
            try {
                android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                i.setDataAndType(android.net.Uri.parse(
                                "content://com.android.externalstorage.documents/document/primary%3ADownload"),
                        "vnd.android.document/directory");
                activity.startActivity(i);
            } catch (Exception e) {
                toast("无法打开文件管理器");
            }
        });
    }

    @JavascriptInterface
    public void openUrl(String url) {
        activity.runOnUiThread(() -> {
            try {
                android.content.Intent i = new android.content.Intent(
                        android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url));
                activity.startActivity(i);
            } catch (Exception ignored) {
            }
        });
    }

    @JavascriptInterface
    public void toast(String msg) {
        activity.runOnUiThread(() ->
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show());
    }

    @JavascriptInterface
    public void log(String msg) {
        android.util.Log.i("WEWorkshop", msg);
    }

    private String error(Exception e) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            return o.toString();
        } catch (Exception ex) {
            return "{\"ok\":false,\"error\":\"unknown\"}";
        }
    }
}
