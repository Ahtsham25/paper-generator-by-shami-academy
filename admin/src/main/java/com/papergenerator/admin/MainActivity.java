package com.papergenerator.admin;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebChromeClient;
import android.webkit.WebViewClient;

// Separate owner-only admin app. No ads, not published on Play Store.
public class MainActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WebView webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        webView.setWebViewClient(new WebViewClient());
        // Zaroori: is ke baghair JS alert()/confirm() phone par nazar hi nahi
        // aate — Login dabane par error chhup jata tha aur kuch hota nazar nahi aata tha.
        webView.setWebChromeClient(new WebChromeClient());
        webView.loadUrl("file:///android_asset/admin.html");
        setContentView(webView);
    }
}
