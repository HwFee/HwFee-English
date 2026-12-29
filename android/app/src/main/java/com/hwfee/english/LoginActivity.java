package com.hwfee.english;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.view.WindowCompat;

import java.net.HttpURLConnection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * In-app Shanbay login.
 *
 * The user signs in on Shanbay's own page inside the app; this activity then lifts the resulting
 * cookies out of the WebView jar and hands them to the Keystore vault. No credentials ever pass
 * through our own code.
 */
public class LoginActivity extends Activity {

    private static final String LOGIN_URL = "https://web.shanbay.com/bayaccount/login?channel=translate";
    private static final String[] COOKIE_HOSTS = {"https://web.shanbay.com", "https://apiv3.shanbay.com"};

    private WebView web;
    private boolean finishing = false;
    private String lastAttempt = null;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFFCF8EE);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(18), dp(12), dp(18), dp(12));

        TextView title = new TextView(this);
        title.setText("登录扇贝");
        title.setTextColor(0xFF322B23);
        title.setTextSize(16);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(title);

        TextView close = new TextView(this);
        close.setText("取消");
        close.setTextColor(0xFF9B5B3B);
        close.setTextSize(15);
        close.setPadding(dp(8), dp(4), 0, dp(4));
        close.setOnClickListener((view) -> finish());
        bar.addView(close);
        root.addView(bar);

        web = new WebView(this);
        web.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                return handleNavigation(view, url, request.isForMainFrame());
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // Android 6 uses this overload instead of WebResourceRequest.
                return handleNavigation(view, Uri.parse(url), true);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                captureCookies();
            }
        });
        root.addView(web);

        setContentView(root);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true);
        web.loadUrl(LOGIN_URL);
    }

    static boolean isShanbayNavigation(android.net.Uri url) {
        String host = url.getHost();
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        return NetSupport.isHttps(url.getScheme(), url.getUserInfo()) && NetSupport.isDefaultHttpsPort(url.getPort())
                && (host.equals("shanbay.com") || host.endsWith(".shanbay.com"));
    }

    static boolean isLoginNavigation(Uri url) {
        if (isShanbayNavigation(url)) return true;
        String host = url.getHost();
        return NetSupport.isHttps(url.getScheme(), url.getUserInfo()) && NetSupport.isDefaultHttpsPort(url.getPort())
                && host != null && (host.equalsIgnoreCase("open.weixin.qq.com")
                    || host.equalsIgnoreCase("long.open.weixin.qq.com") || host.equalsIgnoreCase("mp.weixin.qq.com"));
    }

    /** Discard intent extras/components; the only external destination is WeChat itself. */
    static Intent wechatIntent(Uri target, Uri source) {
        if (source == null || !isLoginNavigation(source)) return null;
        Uri destination = target;
        if ("intent".equalsIgnoreCase(target.getScheme())) {
            try {
                Intent parsed = Intent.parseUri(target.toString(), Intent.URI_INTENT_SCHEME);
                if (parsed.getPackage() != null && !"com.tencent.mm".equals(parsed.getPackage())) return null;
                destination = parsed.getData();
            } catch (java.net.URISyntaxException error) { return null; }
        }
        if (destination == null || !"weixin".equalsIgnoreCase(destination.getScheme())
                || destination.getHost() == null || destination.getUserInfo() != null) return null;
        return new Intent(Intent.ACTION_VIEW, destination).addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage("com.tencent.mm");
    }

    private boolean handleNavigation(WebView view, Uri target, boolean mainFrame) {
        if ("https".equalsIgnoreCase(target.getScheme())) {
            return mainFrame && !isLoginNavigation(target); // HTTPS CAPTCHA frames remain usable.
        }
        Intent intent = wechatIntent(target, view.getUrl() == null ? null : Uri.parse(view.getUrl()));
        if (intent != null) {
            try { startActivity(intent); }
            catch (ActivityNotFoundException | SecurityException error) {
                Toast.makeText(this, "无法打开微信，请确认已安装微信，或使用其他登录方式", Toast.LENGTH_LONG).show();
            }
        }
        return true;
    }

    @Override protected void onResume() {
        super.onResume();
        if (web != null) captureCookies();
    }

    /**
     * Shanbay sets an auth_token shaped cookie before the credentials are even entered, so a
     * present auth_token proves nothing. A captured cookie is only accepted once it authenticates
     * against /bayuser/user — otherwise the user keeps signing in and an already-working session
     * is never replaced by a guest one.
     */
    private void captureCookies() {
        if (finishing) return;
        final String cookie = mergedCookies();
        if (!cookie.contains("auth_token=")) return;
        if (cookie.equals(lastAttempt)) return;
        lastAttempt = cookie;

        new Thread(() -> {
            if (!authenticates(cookie)) {
                runOnUiThread(() -> {
                    if (cookie.equals(lastAttempt)) lastAttempt = null;
                });
                return;
            }
            runOnUiThread(() -> {
                if (finishing || isFinishing() || isDestroyed()) return;
                try {
                    Vault.put(this, "shanbay.cookie", cookie);
                    CookieManager.getInstance().flush();
                    finishing = true;
                    setResult(RESULT_OK);
                    finish();
                } catch (Exception ignored) {
                    // stay on the page; the user can still cancel or retry
                    if (cookie.equals(lastAttempt)) lastAttempt = null;
                }
            });
        }).start();
    }

    private String mergedCookies() {
        CookieManager cookies = CookieManager.getInstance();
        Set<String> pieces = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        for (String host : COOKIE_HOSTS) {
            String jar = cookies.getCookie(host);
            if (jar == null || jar.isEmpty()) continue;
            for (String part : jar.split(";")) {
                String piece = part.trim();
                if (piece.isEmpty()) continue;
                String name = piece.split("=", 2)[0];
                if (names.add(name)) pieces.add(piece);
            }
        }
        return String.join("; ", pieces);
    }

    private boolean authenticates(String cookie) {
        HttpURLConnection connection;
        try {
            connection = NetSupport.open("https://apiv3.shanbay.com/bayuser/user", "GET", 8000, 8000,
                    NetSupport.headers("Cookie", cookie, "Accept", "application/json", "User-Agent", "Mozilla/5.0"));
        } catch (Exception error) {
            return false;
        }
        try {
            return connection.getResponseCode() == 200;
        } catch (Exception error) {
            return false;
        } finally {
            NetSupport.disconnect(connection);
        }
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
