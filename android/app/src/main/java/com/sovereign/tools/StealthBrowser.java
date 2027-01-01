package com.sovereign.tools;

import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Color;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

@CapacitorPlugin(name = "StealthBrowser")
public class StealthBrowser extends Plugin {

    private static final String[] AD_SERVERS = {
        "doubleclick.net", "google-analytics.com", "googlesyndication.com",
        "facebook.com/tr", "connect.facebook.net", "googleadservices.com",
        "amazon-adsystem.com", "taboola.com", "outbrain.com", "criteo.com",
        "scorecardresearch.com", "quantserve.com", "zedo.com", "moatads.com"
    };

    private static final String MOBILE_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/120.0.6099.144 Mobile Safari/537.36";

    private static final int BG_BAR = 0xFF18181B;
    private static final int BG_TAB_STRIP = 0xFF0F0F12;
    private static final int BG_TAB_ACTIVE = 0xFF0E7490;
    private static final int BG_TAB_INACTIVE = 0xFF27272A;
    private static final int ACCENT = 0xFF22D3EE;

    private DialogState current;

    private static class TabItem {
        long id;
        String url;
        String title;
        TabItem(long id, String url, String title) {
            this.id = id;
            this.url = url;
            this.title = title;
        }
    }

    private static class DialogState {
        final List<TabItem> tabs = new ArrayList<>();
        long activeTabId = 0;
        WebView webView;
        EditText urlInput;
        LinearLayout tabStrip;
        LinearLayout mainLayout;
        FrameLayout customViewContainer;
        Dialog dialog;
        PluginCall call;
        boolean autoNuke = true;
        WebChromeClient chromeClient;
        View customView;
        WebChromeClient.CustomViewCallback customViewCallback;
        boolean showingErrorPage = false;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v,
            getActivity().getResources().getDisplayMetrics());
    }

    @PluginMethod
    public void openNative(PluginCall call) {
        String urlArg = call.getString("url");
        Boolean nukeFlag = call.getBoolean("autoNuke", true);
        String proxyHost = call.getString("proxyHost", "");
        Integer proxyPort = call.getInt("proxyPort", 0);
        JSONArray incomingTabs = call.getArray("tabs");
        Long incomingActive = call.getLong("activeTabId");

        if ((urlArg == null || urlArg.isEmpty()) && incomingTabs == null) {
            call.reject("No URL provided");
            return;
        }

        final DialogState st = new DialogState();
        st.call = call;
        st.autoNuke = nukeFlag == null || nukeFlag;

        if (incomingTabs != null) {
            try {
                for (int i = 0; i < incomingTabs.length(); i++) {
                    JSONObject obj = incomingTabs.getJSONObject(i);
                    long id = obj.optLong("id", System.currentTimeMillis() + i);
                    String turl = obj.optString("url", "about:blank");
                    String title = obj.optString("title", "New Tab");
                    st.tabs.add(new TabItem(id, turl, title));
                }
            } catch (Exception ignored) {}
        }
        if (st.tabs.isEmpty()) {
            long id = System.currentTimeMillis();
            st.tabs.add(new TabItem(id, urlArg, shortenTitle(urlArg)));
        }
        if (incomingActive != null && incomingActive > 0) {
            st.activeTabId = incomingActive;
        } else {
            st.activeTabId = st.tabs.get(0).id;
        }

        final DialogState previous = current;
        current = st;

        final String proxyHostFinal = proxyHost;
        final int proxyPortFinal = proxyPort != null ? proxyPort : 0;

        getActivity().runOnUiThread(() -> {
            if (previous != null && previous.dialog != null && previous.dialog.isShowing()) {
                try { previous.dialog.dismiss(); } catch (Exception ignored) {}
            }
            applyProxy(proxyHostFinal, proxyPortFinal);
            buildBrowserDialog(st);
        });
    }

    private void applyProxy(String proxyHost, int proxyPort) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return;
        if (proxyHost != null && !proxyHost.isEmpty() && proxyPort > 0) {
            String proxyUrl = proxyHost;
            if (!proxyUrl.startsWith("http") && !proxyUrl.startsWith("socks")) {
                proxyUrl = "socks://" + proxyUrl;
            }
            ProxyConfig strictProxy = new ProxyConfig.Builder()
                .addProxyRule(proxyUrl + ":" + proxyPort)
                .build();
            ProxyController.getInstance().setProxyOverride(strictProxy, command -> command.run(), () -> {});
        } else {
            ProxyController.getInstance().clearProxyOverride(command -> command.run(), () -> {});
        }
    }

    private void buildBrowserDialog(final DialogState st) {
        st.dialog = new Dialog(getActivity(), android.R.style.Theme_NoTitleBar_Fullscreen);
        st.dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (st.dialog.getWindow() != null) {
            st.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
            st.dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        FrameLayout root = new FrameLayout(getActivity());
        root.setBackgroundColor(Color.BLACK);

        st.mainLayout = new LinearLayout(getActivity());
        st.mainLayout.setOrientation(LinearLayout.VERTICAL);
        st.mainLayout.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- TOP NAV BAR ----------
        LinearLayout topBar = new LinearLayout(getActivity());
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setBackgroundColor(BG_BAR);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        Button closeBtn = new Button(getActivity());
        closeBtn.setText("✕");
        closeBtn.setTextSize(18);
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setBackgroundColor(Color.TRANSPARENT);
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.MATCH_PARENT));
        closeBtn.setOnClickListener(v -> st.dialog.dismiss());

        st.urlInput = new EditText(getActivity());
        LinearLayout.LayoutParams urlParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        urlParams.setMargins(dp(8), 0, dp(8), 0);
        st.urlInput.setLayoutParams(urlParams);
        st.urlInput.setTextColor(Color.WHITE);
        st.urlInput.setHintTextColor(0xFF71717A);
        st.urlInput.setHint("Search or enter website");
        st.urlInput.setBackgroundColor(0xFF27272A);
        st.urlInput.setPadding(dp(14), dp(8), dp(14), dp(8));
        st.urlInput.setSingleLine(true);
        st.urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        st.urlInput.setInputType(InputType.TYPE_TEXT_VARIATION_URI);

        Button menuBtn = new Button(getActivity());
        menuBtn.setText("⋮");
        menuBtn.setTextSize(22);
        menuBtn.setTextColor(Color.WHITE);
        menuBtn.setBackgroundColor(Color.TRANSPARENT);
        menuBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.MATCH_PARENT));
        menuBtn.setOnClickListener(v -> showMenu(st, menuBtn));

        topBar.addView(closeBtn);
        topBar.addView(st.urlInput);
        topBar.addView(menuBtn);

        // ---------- TAB STRIP ----------
        HorizontalScrollView tabScroll = new HorizontalScrollView(getActivity());
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setBackgroundColor(BG_TAB_STRIP);
        tabScroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        st.tabStrip = new LinearLayout(getActivity());
        st.tabStrip.setOrientation(LinearLayout.HORIZONTAL);
        st.tabStrip.setGravity(Gravity.CENTER_VERTICAL);
        st.tabStrip.setPadding(dp(8), 0, dp(8), 0);
        tabScroll.addView(st.tabStrip, new HorizontalScrollView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- WEBVIEW ----------
        st.webView = new WebView(getActivity());
        st.webView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        WebSettings settings = st.webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setUserAgentString(MOBILE_CHROME_UA);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setAllowFileAccess(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(st.webView, false);

        // Custom WebChromeClient — enables HTML5 fullscreen video
        st.chromeClient = new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (st.customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                st.customView = view;
                st.customViewCallback = callback;
                st.mainLayout.setVisibility(View.GONE);
                st.customViewContainer.addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                st.customViewContainer.setVisibility(View.VISIBLE);
            }

            @Override
            public void onHideCustomView() {
                st.customViewContainer.setVisibility(View.GONE);
                st.customViewContainer.removeAllViews();
                st.customView = null;
                st.mainLayout.setVisibility(View.VISIBLE);
                if (st.customViewCallback != null) {
                    st.customViewCallback.onCustomViewHidden();
                    st.customViewCallback = null;
                }
            }
        };
        st.webView.setWebChromeClient(st.chromeClient);

        st.webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (st.showingErrorPage) {
                    st.showingErrorPage = false;
                    return;
                }
                String clean = url != null ? url : "";
                if (st.urlInput != null && !st.urlInput.isFocused()) {
                    st.urlInput.setText(clean);
                }
                updateActiveTabUrl(st, clean);
                rebuildTabBar(st);
                JSObject ret = new JSObject();
                ret.put("url", clean);
                notifyListeners("onUrlSync", ret);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String reqUrl = request.getUrl().toString();
                return reqUrl.startsWith("intent://") || reqUrl.startsWith("market://");
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (isAdOrTracker(url)) {
                    return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (!request.isForMainFrame()) return;
                if (st.showingErrorPage) return;
                st.showingErrorPage = true;
                String msg = (error != null && error.getDescription() != null)
                    ? error.getDescription().toString()
                    : "Network error";
                loadErrorPage(st, request.getUrl().toString(), msg);
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
                if (!request.isForMainFrame()) return;
                if (st.showingErrorPage) return;
                int code = errorResponse != null ? errorResponse.getStatusCode() : 0;
                if (code >= 400) {
                    st.showingErrorPage = true;
                    loadErrorPage(st, request.getUrl().toString(), "HTTP error " + code);
                }
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
                int code = error != null ? error.getPrimaryError() : 0;
                if (code == android.net.http.SslError.SSL_DATE_INVALID
                    || code == android.net.http.SslError.SSL_EXPIRED) {
                    handler.proceed();
                } else {
                    handler.cancel();
                }
            }
        });

        st.urlInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                String newUrl = st.urlInput.getText().toString().trim();
                if (!newUrl.isEmpty()) {
                    if (!newUrl.startsWith("http://") && !newUrl.startsWith("https://")) {
                        newUrl = "https://" + newUrl;
                    }
                    loadUrlInActiveTab(st, newUrl);
                    st.urlInput.clearFocus();
                }
                return true;
            }
            return false;
        });

        // Hardware back button: fullscreen → WebView history → dismiss dialog
        st.dialog.setOnKeyListener((dialog, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                if (st.customView != null && st.chromeClient != null) {
                    st.chromeClient.onHideCustomView();
                    return true;
                }
                if (st.webView.canGoBack()) {
                    st.webView.goBack();
                } else {
                    st.dialog.dismiss();
                }
                return true;
            }
            return false;
        });

        st.mainLayout.addView(topBar);
        st.mainLayout.addView(tabScroll);
        st.mainLayout.addView(st.webView);

        st.customViewContainer = new FrameLayout(getActivity());
        st.customViewContainer.setBackgroundColor(Color.BLACK);
        st.customViewContainer.setVisibility(View.GONE);
        st.customViewContainer.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(st.mainLayout);
        root.addView(st.customViewContainer);

        st.dialog.setContentView(root);

        st.dialog.setOnDismissListener(d -> {
            WebView wv = st.webView;
            if (st.autoNuke && wv != null) {
                try {
                    wv.clearCache(true);
                    wv.clearHistory();
                    wv.clearFormData();
                    CookieManager.getInstance().removeAllCookies(null);
                    CookieManager.getInstance().flush();
                } catch (Exception ignored) {}
            }

            JSObject ret = new JSObject();
            ret.put("url", getActiveTabUrl(st));
            ret.put("activeTabId", st.activeTabId);
            ret.put("tabs", tabsToJson(st));
            if (st.call != null) {
                try { st.call.resolve(ret); } catch (Exception ignored) {}
            }

            try { if (wv != null) wv.destroy(); } catch (Exception ignored) {}
        });

        rebuildTabBar(st);

        TabItem active = findTab(st, st.activeTabId);
        String startUrl = (active != null && active.url != null && !active.url.isEmpty())
            ? active.url : "about:blank";

        st.dialog.show();
        st.webView.loadUrl(startUrl);
    }

    // ---------- Tab helpers ----------

    private TabItem findTab(DialogState st, long id) {
        for (TabItem t : st.tabs) {
            if (t.id == id) return t;
        }
        return null;
    }

    private String getActiveTabUrl(DialogState st) {
        TabItem tab = findTab(st, st.activeTabId);
        return (tab != null && tab.url != null) ? tab.url : "";
    }

    private void switchToTab(DialogState st, long id) {
        if (id == st.activeTabId) return;
        st.activeTabId = id;
        TabItem tab = findTab(st, id);
        if (tab != null && tab.url != null && !tab.url.isEmpty()) {
            st.webView.loadUrl(tab.url);
            if (st.urlInput != null) st.urlInput.setText(tab.url);
        }
        rebuildTabBar(st);
    }

    private void closeTab(DialogState st, long id) {
        int index = -1;
        for (int i = 0; i < st.tabs.size(); i++) {
            if (st.tabs.get(i).id == id) { index = i; break; }
        }
        if (index < 0) return;

        st.tabs.remove(index);

        if (st.tabs.isEmpty()) {
            TabItem fresh = new TabItem(System.currentTimeMillis(), "about:blank", "New Tab");
            st.tabs.add(fresh);
            st.activeTabId = fresh.id;
            st.webView.loadUrl("about:blank");
            if (st.urlInput != null) st.urlInput.setText("");
        } else if (id == st.activeTabId) {
            int nextIndex = Math.min(index, st.tabs.size() - 1);
            TabItem next = st.tabs.get(nextIndex);
            st.activeTabId = next.id;
            String u = (next.url != null && !next.url.isEmpty()) ? next.url : "about:blank";
            st.webView.loadUrl(u);
            if (st.urlInput != null) st.urlInput.setText(u);
        }
        rebuildTabBar(st);
    }

    private void createNewTab(DialogState st) {
        TabItem fresh = new TabItem(System.currentTimeMillis(), "about:blank", "New Tab");
        st.tabs.add(fresh);
        st.activeTabId = fresh.id;
        st.webView.loadUrl("about:blank");
        if (st.urlInput != null) {
            st.urlInput.setText("");
            st.urlInput.requestFocus();
        }
        rebuildTabBar(st);
    }

    private void loadUrlInActiveTab(DialogState st, String url) {
        TabItem tab = findTab(st, st.activeTabId);
        if (tab == null) return;
        tab.url = url;
        tab.title = shortenTitle(url);
        st.webView.loadUrl(url);
        rebuildTabBar(st);
    }

    private void updateActiveTabUrl(DialogState st, String url) {
        if (url == null) return;
        if (url.startsWith("about:") || url.startsWith("data:")) return;
        TabItem tab = findTab(st, st.activeTabId);
        if (tab == null) return;
        tab.url = url;
        tab.title = shortenTitle(url);
    }

    private void rebuildTabBar(final DialogState st) {
        if (st.tabStrip == null) return;
        st.tabStrip.removeAllViews();

        for (final TabItem tab : st.tabs) {
            final boolean active = tab.id == st.activeTabId;

            LinearLayout tabView = new LinearLayout(getActivity());
            tabView.setOrientation(LinearLayout.HORIZONTAL);
            tabView.setGravity(Gravity.CENTER_VERTICAL);
            tabView.setPadding(dp(12), dp(6), dp(6), dp(6));
            tabView.setBackgroundColor(active ? BG_TAB_ACTIVE : BG_TAB_INACTIVE);

            TextView titleView = new TextView(getActivity());
            titleView.setText(shortenTitle(tab.title));
            titleView.setTextColor(active ? Color.WHITE : 0xFFA1A1AA);
            titleView.setTextSize(12);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setMaxWidth(dp(140));
            titleView.setPadding(0, 0, dp(8), 0);
            titleView.setOnClickListener(v -> switchToTab(st, tab.id));

            TextView closeView = new TextView(getActivity());
            closeView.setText("✕");
            closeView.setTextColor(active ? Color.WHITE : 0xFF71717A);
            closeView.setTextSize(12);
            closeView.setPadding(dp(4), dp(2), dp(4), dp(2));
            closeView.setOnClickListener(v -> closeTab(st, tab.id));

            tabView.addView(titleView);
            tabView.addView(closeView);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
            lp.setMargins(0, 0, dp(6), 0);
            tabView.setLayoutParams(lp);

            st.tabStrip.addView(tabView);
        }

        // "+" new tab button
        TextView plus = new TextView(getActivity());
        plus.setText("+");
        plus.setTextColor(ACCENT);
        plus.setTextSize(18);
        plus.setGravity(Gravity.CENTER);
        plus.setPadding(dp(12), dp(4), dp(12), dp(4));
        plus.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(36)));
        plus.setOnClickListener(v -> createNewTab(st));
        st.tabStrip.addView(plus);
    }

    private String shortenTitle(String raw) {
        if (raw == null || raw.isEmpty() || raw.equalsIgnoreCase("about:blank")) return "New Tab";
        String title = raw.replace("https://", "").replace("http://", "");
        if (title.startsWith("www.")) title = title.substring(4);
        int slash = title.indexOf('/');
        if (slash > 0) title = title.substring(0, slash);
        if (title.length() > 20) title = title.substring(0, 20) + "…";
        return title.isEmpty() ? "New Tab" : title;
    }

    private JSONArray tabsToJson(DialogState st) {
        JSONArray arr = new JSONArray();
        for (TabItem tab : st.tabs) {
            try {
                JSONObject obj = new JSONObject();
                obj.put("id", tab.id);
                obj.put("url", tab.url != null ? tab.url : "about:blank");
                obj.put("title", tab.title != null ? tab.title : "New Tab");
                arr.put(obj);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    // ---------- Error pages ----------

    private void loadErrorPage(DialogState st, String url, String message) {
        String html = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>body{margin:0;font-family:system-ui,-apple-system,sans-serif;"
            + "background:#0a0a0a;color:#e4e4e7;display:flex;flex-direction:column;"
            + "align-items:center;justify-content:center;height:100vh;padding:24px;text-align:center;}"
            + "h1{font-size:18px;margin:0 0 10px;color:#f87171;}"
            + "p{margin:0;font-size:13px;color:#a1a1aa;line-height:1.5;word-break:break-word;}"
            + "code{display:block;margin-top:16px;font-size:11px;color:#71717a;word-break:break-all;}"
            + "</style></head><body>"
            + "<h1>Can't load this page</h1>"
            + "<p>" + escapeHtml(message) + "</p>"
            + "<code>" + escapeHtml(url) + "</code>"
            + "</body></html>";
        st.webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ---------- Menu, ad block, ripper ----------

    private boolean isAdOrTracker(String url) {
        if (url == null) return false;
        for (String server : AD_SERVERS) {
            if (url.contains(server)) return true;
        }
        return false;
    }

    private void showMenu(final DialogState st, View anchor) {
        PopupMenu popup = new PopupMenu(getActivity(), anchor);
        popup.getMenu().add(0, 1, 0, "🎯 Scan & Rip Media");
        popup.getMenu().add(0, 2, 0, "★ Bookmark Site");
        popup.getMenu().add(0, 3, 0, "↻ Reload");
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    scanAndRipMedia(st);
                    return true;
                case 2:
                    JSObject ret = new JSObject();
                    ret.put("url", st.webView.getUrl());
                    notifyListeners("onBookmark", ret);
                    Toast.makeText(getActivity(), "Site Bookmarked!", Toast.LENGTH_SHORT).show();
                    return true;
                case 3:
                    st.webView.reload();
                    return true;
            }
            return false;
        });
        popup.show();
    }

    private void scanAndRipMedia(final DialogState st) {
        String script = "(function() { " +
            "var urls = []; " +
            "var regex = /(https?:\\/\\/[^\"\\'\\s]+\\.(?:mp4|webm|m3u8|mp3|wav|jpg|jpeg|png|gif))/gi; " +
            "var matches = document.documentElement.innerHTML.match(regex); " +
            "if (matches) { urls = urls.concat(matches); } " +
            "var vids = document.querySelectorAll('video'); " +
            "for(var i=0; i<vids.length; i++) { if(vids[i].src) urls.push(vids[i].src); } " +
            "var auds = document.querySelectorAll('audio'); " +
            "for(var i=0; i<auds.length; i++) { if(auds[i].src) urls.push(auds[i].src); } " +
            "var imgs = document.querySelectorAll('img'); " +
            "for(var i=0; i<imgs.length; i++) { if(imgs[i].src) urls.push(imgs[i].src); } " +
            "return [...new Set(urls)].join(','); " +
        "})();";

        st.webView.evaluateJavascript(script, value -> {
            String currentUrl = st.webView.getUrl();
            boolean isYouTube = currentUrl != null
                && (currentUrl.contains("youtube.com") || currentUrl.contains("youtu.be"));

            if (value == null || value.equals("null") || value.replace("\"", "").trim().isEmpty()) {
                if (isYouTube) {
                    sendToRipper(currentUrl);
                } else {
                    Toast.makeText(getActivity(), "No media payloads found on this page.", Toast.LENGTH_SHORT).show();
                }
                return;
            }

            String cleanVals = value.replace("\"", "").trim();
            String[] mediaList = cleanVals.split(",");

            if (isYouTube) {
                String[] newMediaList = new String[mediaList.length + 1];
                newMediaList[0] = currentUrl;
                System.arraycopy(mediaList, 0, newMediaList, 1, mediaList.length);
                mediaList = newMediaList;
            }

            final String[] finalMediaList = mediaList;
            String[] displayList = new String[finalMediaList.length];
            for (int i = 0; i < finalMediaList.length; i++) {
                if (isYouTube && i == 0) {
                    displayList[i] = "🔴 Main YouTube Video Stream";
                } else {
                    String[] parts = finalMediaList[i].split("/");
                    String filename = parts[parts.length - 1];
                    if (filename.length() > 35) filename = filename.substring(0, 35) + "...";
                    displayList[i] = filename;
                }
            }

            AlertDialog.Builder builder = new AlertDialog.Builder(st.dialog.getContext());
            builder.setTitle("🎯 Select Payload to Rip");
            builder.setItems(displayList, (dialog, which) -> sendToRipper(finalMediaList[which]));
            builder.setNegativeButton("Cancel", null);
            builder.show();
        });
    }

    private void sendToRipper(String url) {
        JSObject ret = new JSObject();
        ret.put("url", url);
        if (current != null && current.webView != null) {
            String pageUrl = current.webView.getUrl();
            if (pageUrl != null && !pageUrl.isEmpty()) {
                ret.put("referer", pageUrl);
            }
        }
        notifyListeners("onMediaDetected", ret);
        Toast.makeText(getActivity(), "Extraction Started in Background...", Toast.LENGTH_SHORT).show();
    }
}