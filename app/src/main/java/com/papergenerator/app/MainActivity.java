package com.papergenerator.app;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.print.PrintManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.content.Intent;
import android.net.Uri;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.os.Handler;
import android.os.Looper;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import java.security.MessageDigest;
import android.content.ContentValues;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.gms.ads.rewarded.RewardedAd;
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback;
import com.google.android.gms.ads.appopen.AppOpenAd;
import android.content.SharedPreferences;

// Ad unit IDs: owner ke real AdMob IDs by default. Owner changes them from the
// Admin Panel (Ad Manager) -> Firestore config -> web app passes them here
// via AndroidAds.setAdUnitIds(); saved in SharedPreferences for next launch.
// NOTE: AdMob App ID lives in AndroidManifest and can only change with a new APK.
public class MainActivity extends Activity {
    private static final String DEF_BANNER = "ca-app-pub-9508264963334654/2259257709";
    private static final String DEF_INTERSTITIAL = "ca-app-pub-9508264963334654/4613958303";
    private static final String DEF_REWARDED = "ca-app-pub-9508264963334654/1680352406";
    private static final String DEF_APP_OPEN = "ca-app-pub-9508264963334654/4244449334";
    private String bannerId = DEF_BANNER, interstitialId = DEF_INTERSTITIAL;
    private String rewardedId = DEF_REWARDED, appOpenId = DEF_APP_OPEN;
    private LinearLayout rootLayout;
    private AdView bannerView;
    private AppOpenAd appOpenAd;
    private boolean appOpenShown = false;
    private long appStartMs = 0; // splash 5s: app-open us ke baad hi dikhe

    // Premium buyer ko KOI ad nahi: banner, interstitial, rewarded,
    // app-open — chaaron band. Web app AndroidAds.setPremium() se batati
    // hai; halat SharedPreferences mein rehti hai taake app khulte hi
    // (web load hone se pehle) bhi ad na aaye. Expiry guzar jaye to
    // ads khud wapas aa jate hain.
    private boolean premiumActive = false;

    private WebView webView;
    private RewardedAd rewardedAd;
    private InterstitialAd interstitialAd;

    // Har ad type BILKUL alag load hota hai — koi chaining nahi.
    // Har ek ka apna Handler (retry), apna in-flight guard aur apna
    // callback hai: ek ad fail/retry ho to baaki teen par koi asar
    // nahi padta, aur ek hi ad ki duplicate load/retry loops bhi
    // nahi banti. Premium user ke liye chaaron band rehte hain.
    private final Handler bannerHandler = new Handler(Looper.getMainLooper());
    private final Handler interstitialHandler = new Handler(Looper.getMainLooper());
    private final Handler rewardedHandler = new Handler(Looper.getMainLooper());
    private final Handler appOpenHandler = new Handler(Looper.getMainLooper());
    private boolean bannerLoading = false;
    private boolean interstitialLoading = false;
    private boolean rewardedLoading = false;
    private boolean appOpenLoading = false;
    // Fill/revenue behtar karne ke liye: har ad ki load time (purana cached
    // ad show nahi hota), retry backoff counters, aur rewarded ka pending
    // tap (ad ready na ho to load hote hi khud show ho jaye).
    private long rewardedLoadedAt = 0, interstitialLoadedAt = 0;
    private int bannerRetryCount = 0, interstitialRetryCount = 0;
    private int rewardedRetryCount = 0, appOpenRetryCount = 0;
    private String pendingRewardChapter = null;
    private long pendingRewardAt = 0;
    private boolean adsStarted = false, consentGathered = false;
    private static final long FULLSCREEN_AD_MAX_AGE_MS = 50L * 60L * 1000L;

    // Har request ke saath app ka asal mauzu bhejo taake AdMob ko sahi
    // (education) ads match karne mein asani ho. Koi zaati data nahi.
    private AdRequest adRequest() {
        return new AdRequest.Builder()
                .setContentUrl("https://apluspapergen.online/")
                .addKeyword("education").addKeyword("school")
                .addKeyword("teacher").addKeyword("exam paper")
                .addKeyword("board exam").build();
    }
    // Fail par foran bar bar request bhejna fill girata hai aur policy ke
    // khilaf bhi ja sakta hai: 5s, 10s, 20s, 40s, phir 60s par ruk jao.
    private long retryDelayMs(int attempt) {
        return Math.min(60000L, 5000L << Math.min(attempt, 4));
    }
    private boolean isStale(long loadedAt) {
        return loadedAt > 0 && System.currentTimeMillis() - loadedAt > FULLSCREEN_AD_MAX_AGE_MS;
    }
    private final Runnable bannerRetry = () -> loadBannerAd();
    private final Runnable interstitialRetry = () -> loadInterstitial();
    private final Runnable rewardedRetry = () -> loadRewarded();
    private final Runnable appOpenRetry = () -> loadAppOpen();

    // Chaaron ads ko alag alag Runnable mein start karo taake kisi ek
    // ki synchronous ghalti baakiyon ko rok hi na sake. AdMob ki har
    // load wese bhi async hai, is liye chaaron parallel chalte hain.
    private void startAdsIndependently() {
        if (premiumActive) return;
        adsStarted = true;
        bannerHandler.post(() -> { try { setupBanner(false); } catch (Exception ignored) {} });
        interstitialHandler.post(() -> { try { loadInterstitial(); } catch (Exception ignored) {} });
        rewardedHandler.post(() -> { try { loadRewarded(); } catch (Exception ignored) {} });
        appOpenHandler.post(() -> { try { loadAppOpen(); } catch (Exception ignored) {} });
    }

    // Pehle UMP consent (EEA/UK users ke liye lazmi; Pakistan mein form
    // nahi aata), phir MobileAds init, phir chaaron ads preload. Consent
    // fail ho jaye to bhi ads chalte hain (SDK khud non-personalized
    // ads de deta hai jahan consent na mila ho).
    private void gatherConsentThenStartAds() {
        if (premiumActive) return;
        if (consentGathered) { initAdsAndStart(); return; }
        consentGathered = true;
        try {
            ConsentInformation consentInfo = UserMessagingPlatform.getConsentInformation(this);
            consentInfo.requestConsentInfoUpdate(this,
                    new ConsentRequestParameters.Builder().build(),
                    () -> UserMessagingPlatform.loadAndShowConsentFormIfRequired(this,
                            formError -> initAdsAndStart()),
                    requestError -> initAdsAndStart());
        } catch (Exception e) { initAdsAndStart(); }
        // Safety: consent/init callback kabhi na aaye to 6s baad ads shuru
        appOpenHandler.postDelayed(() -> { if (!adsStarted) initAdsAndStart(); }, 6000);
    }
    private void initAdsAndStart() {
        if (premiumActive) return;
        try {
            MobileAds.initialize(this, status -> startAdsIndependently());
        } catch (Exception e) { startAdsIndependently(); }
        appOpenHandler.postDelayed(() -> { if (!adsStarted) startAdsIndependently(); }, 4000);
    }

    private void cancelAllAdRetries() {
        bannerHandler.removeCallbacks(bannerRetry);
        interstitialHandler.removeCallbacks(interstitialRetry);
        rewardedHandler.removeCallbacks(rewardedRetry);
        appOpenHandler.removeCallbacks(appOpenRetry);
        bannerLoading = interstitialLoading = rewardedLoading = appOpenLoading = false;
    }

    public class PrintBridge {
        @JavascriptInterface public void print() {
            runOnUiThread(() -> {
                PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                pm.print("Paper Generator", webView.createPrintDocumentAdapter("Paper"), null);
            });
        }
    }

    // WebView mein blob download kaam nahi karta, is liye web app PDF/file
    // base64 mein bhejti hai aur ye bridge use phone ke Downloads folder
    // mein asal file bana kar save karta hai. true = save ho gayi.
    public class FilesBridge {
        @JavascriptInterface public boolean saveBase64File(String base64, String filename, String mime) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                String name = (filename == null || filename.trim().isEmpty())
                        ? "paper-generator-paper.pdf" : filename.replaceAll("[\\\\/:*?\"<>|]", "-");
                String type = (mime == null || mime.trim().isEmpty()) ? "application/pdf" : mime;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    values.put(MediaStore.Downloads.MIME_TYPE, type);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) return false;
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) return false;
                        out.write(bytes);
                    }
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null || (!dir.exists() && !dir.mkdirs())) {
                        dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    }
                    if (dir == null) return false;
                    try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
                        out.write(bytes);
                    }
                }
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Save ho gayi: Downloads/" + name, Toast.LENGTH_LONG).show());
                return true;
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "File save nahi ho saki", Toast.LENGTH_LONG).show());
                return false;
            }
        }
    }


    // Premium device binding: ANDROID_ID is stable for this app signing
    // key + user + phone, so uninstall/reinstall on the SAME phone gives
    // the same value (unlike a random localStorage ID, which is wiped).
    // Only a salted SHA-256 hash leaves the phone, never the raw ID.
    public class DeviceBridge {
        @JavascriptInterface public String getDeviceId() {
            try {
                String raw = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
                if (raw == null || raw.isEmpty() || "9774d56d682e549c".equals(raw)) return "";
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] h = md.digest(("paper-generator:" + raw).getBytes("UTF-8"));
                StringBuilder sb = new StringBuilder("and-");
                for (byte b : h) sb.append(String.format("%02x", b));
                return sb.toString();
            } catch (Exception e) { return ""; }
        }
    }

    public class AdsBridge {
        @JavascriptInterface public void setPremium(boolean active, long expiryMs) {
            SharedPreferences sp = getSharedPreferences("pg_ads", MODE_PRIVATE);
            sp.edit().putBoolean("premium", active).putLong("premiumExpiry", expiryMs).apply();
            runOnUiThread(() -> {
                premiumActive = active && (expiryMs <= 0 || System.currentTimeMillis() < expiryMs);
                if (premiumActive) {
                    cancelAllAdRetries();
                    if (bannerView != null) { rootLayout.removeView(bannerView); bannerView.destroy(); bannerView = null; }
                    rewardedAd = null; interstitialAd = null; appOpenAd = null;
                } else {
                    gatherConsentThenStartAds();
                }
            });
        }
        @JavascriptInterface public void showRewardedAd(String chapterNo) {
            if (premiumActive) return;
            runOnUiThread(() -> {
                if (rewardedAd != null && isStale(rewardedLoadedAt)) {
                    rewardedAd = null; // purana cached ad show nahi hota
                }
                if (rewardedAd != null) {
                    showRewardedNow(chapterNo);
                } else {
                    // Ad ready nahi: tap yaad rakho, load hote hi (12s ke
                    // andar) khud show ho jayega — user ko dobara tap nahi
                    // karna padega aur show rate barhega.
                    pendingRewardChapter = chapterNo;
                    pendingRewardAt = System.currentTimeMillis();
                    rewardedRetryCount = 0;
                    loadRewarded();
                }
            });
        }
        // Called by web app after fetching Admin Panel config (Firestore config/app)
        @JavascriptInterface public void setAdUnitIds(String banner, String interstitial, String rewarded, String appOpen) {
            runOnUiThread(() -> {
                SharedPreferences sp = getSharedPreferences("pg_ads", MODE_PRIVATE);
                SharedPreferences.Editor e = sp.edit();
                // Sirf wohi ad reload hota hai jis ki ID badli ho —
                // baaki ads apni jagah loaded/loading rehte hain.
                boolean bannerChanged = validAdId(banner) && !banner.equals(bannerId);
                boolean interstitialChanged = validAdId(interstitial) && !interstitial.equals(interstitialId);
                boolean rewardedChanged = validAdId(rewarded) && !rewarded.equals(rewardedId);
                boolean appOpenChanged = validAdId(appOpen) && !appOpen.equals(appOpenId);
                if (bannerChanged) { bannerId = banner; e.putString("banner", banner); }
                if (interstitialChanged) { interstitialId = interstitial; e.putString("interstitial", interstitial); }
                if (rewardedChanged) { rewardedId = rewarded; e.putString("rewarded", rewarded); }
                if (appOpenChanged) { appOpenId = appOpen; e.putString("appOpen", appOpen); }
                e.apply();
                if (!premiumActive) {
                    if (bannerChanged) bannerHandler.post(() -> { try { setupBanner(true); } catch (Exception ignored) {} });
                    if (interstitialChanged) { interstitialAd = null; interstitialLoading = false; interstitialHandler.removeCallbacks(interstitialRetry); interstitialHandler.post(() -> loadInterstitial()); }
                    if (rewardedChanged) { rewardedAd = null; rewardedLoading = false; rewardedHandler.removeCallbacks(rewardedRetry); rewardedHandler.post(() -> loadRewarded()); }
                    if (appOpenChanged) { appOpenAd = null; appOpenLoading = false; appOpenHandler.removeCallbacks(appOpenRetry); appOpenHandler.post(() -> loadAppOpen()); }
                }
            });
        }
        @JavascriptInterface public void showInterstitial() {
            if (premiumActive) return;
            runOnUiThread(() -> {
                if (interstitialAd != null && isStale(interstitialLoadedAt)) {
                    interstitialAd = null; loadInterstitial(); return;
                }
                if (interstitialAd != null) {
                    InterstitialAd adToShow = interstitialAd;
                    interstitialAd = null; // guard clear: next interstitial alag load ho
                    adToShow.setFullScreenContentCallback(new FullScreenContentCallback() {
                        @Override public void onAdDismissedFullScreenContent() { loadInterstitial(); }
                        @Override public void onAdFailedToShowFullScreenContent(AdError e) { loadInterstitial(); }
                    });
                    adToShow.show(MainActivity.this);
                    loadInterstitial(); // agla pehle se preload
                } else {
                    loadInterstitial();
                }
            });
        }
    }

    private void showRewardedNow(String chapterNo) {
        RewardedAd adToShow = rewardedAd;
        rewardedAd = null;
        pendingRewardChapter = null;
        adToShow.setFullScreenContentCallback(new FullScreenContentCallback() {
            @Override public void onAdDismissedFullScreenContent() { loadRewarded(); }
            @Override public void onAdFailedToShowFullScreenContent(AdError e) { loadRewarded(); }
        });
        adToShow.show(this, reward -> {
            webView.evaluateJavascript("unlockChapter(" + chapterNo + ")", null);
            loadRewarded();
        });
        loadRewarded(); // agla pehle se preload
    }

    private void loadRewarded() {
        if (premiumActive || rewardedLoading || rewardedAd != null) return;
        rewardedLoading = true;
        RewardedAd.load(this, rewardedId, adRequest(),
            new RewardedAdLoadCallback() {
                @Override public void onAdLoaded(RewardedAd ad) {
                    rewardedLoading = false; rewardedAd = ad;
                    rewardedLoadedAt = System.currentTimeMillis();
                    rewardedRetryCount = 0;
                    if (!premiumActive && pendingRewardChapter != null
                            && System.currentTimeMillis() - pendingRewardAt <= 12000) {
                        showRewardedNow(pendingRewardChapter);
                    } else {
                        pendingRewardChapter = null;
                    }
                }
                @Override public void onAdFailedToLoad(LoadAdError e) {
                    rewardedLoading = false; rewardedAd = null;
                    rewardedHandler.removeCallbacks(rewardedRetry);
                    if (!premiumActive) rewardedHandler.postDelayed(
                            rewardedRetry, retryDelayMs(rewardedRetryCount++));
                }
            });
    }

    private void loadInterstitial() {
        if (premiumActive || interstitialLoading || interstitialAd != null) return;
        interstitialLoading = true;
        InterstitialAd.load(this, interstitialId, adRequest(),
            new InterstitialAdLoadCallback() {
                @Override public void onAdLoaded(InterstitialAd ad) { interstitialLoading = false; interstitialAd = ad; interstitialLoadedAt = System.currentTimeMillis(); interstitialRetryCount = 0; }
                @Override public void onAdFailedToLoad(LoadAdError e) {
                    interstitialLoading = false; interstitialAd = null;
                    interstitialHandler.removeCallbacks(interstitialRetry);
                    if (!premiumActive) interstitialHandler.postDelayed(
                            interstitialRetry, retryDelayMs(interstitialRetryCount++));
                }
            });
    }

    private boolean validAdId(String id) {
        return id != null && id.matches("ca-app-pub-\\d+/\\d+") && !id.startsWith("ca-app-pub-3940256099942544/"); // purani saved TEST IDs ignore
    }

    private void loadAppOpen() {
        if (premiumActive || appOpenLoading || appOpenAd != null || appOpenShown) return;
        // App-open sirf launch ke qareeb maani rakhta hai: 60s ke baad
        // retry band, taake der se load hokar beech istemal mein na aaye.
        if (System.currentTimeMillis() - appStartMs > 60000) return;
        appOpenLoading = true;
        AppOpenAd.load(this, appOpenId, adRequest(),
            new AppOpenAd.AppOpenAdLoadCallback() {
                @Override public void onAdLoaded(AppOpenAd ad) {
                    appOpenLoading = false;
                    appOpenAd = ad;
                    appOpenRetryCount = 0;
                    ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                        @Override public void onAdDismissedFullScreenContent() { appOpenAd = null; }
                        @Override public void onAdFailedToShowFullScreenContent(AdError e) { appOpenAd = null; }
                    });
                    if (!appOpenShown) {
                        appOpenShown = true;
                        // Show once, after the 5s splash has passed (ads
                        // preload during splash; premium never loads them)
                        long wait = Math.max(0, 5300 - (System.currentTimeMillis() - appStartMs));
                        appOpenHandler.postDelayed(() -> {
                            if (!premiumActive && appOpenAd != null) { appOpenAd.show(MainActivity.this); appOpenAd = null; }
                        }, wait);
                    }
                }
                @Override public void onAdFailedToLoad(LoadAdError e) {
                    appOpenLoading = false; appOpenAd = null;
                    appOpenHandler.removeCallbacks(appOpenRetry);
                    if (!premiumActive && !appOpenShown
                            && System.currentTimeMillis() - appStartMs <= 60000) {
                        appOpenHandler.postDelayed(appOpenRetry, retryDelayMs(appOpenRetryCount++));
                    }
                }
            });
    }

    private void setupBanner(boolean forceRecreate) {
        if (premiumActive || rootLayout == null) return;
        if (bannerView != null && !forceRecreate) { loadBannerAd(); return; }
        bannerHandler.removeCallbacks(bannerRetry);
        bannerLoading = false;
        if (bannerView != null) { rootLayout.removeView(bannerView); bannerView.destroy(); }
        bannerView = new AdView(this);
        // Anchored adaptive banner: screen ki poori chaudai ke hisab se
        // size — fixed 320x50 se zyada fill aur behtar qeemat milti hai.
        int adWidthDp = (int) (getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        bannerView.setAdSize(AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(this, adWidthDp));
        bannerView.setAdUnitId(bannerId);
        bannerView.setAdListener(new AdListener() {
            @Override public void onAdLoaded() { bannerLoading = false; bannerRetryCount = 0; }
            @Override public void onAdFailedToLoad(LoadAdError e) {
                bannerLoading = false;
                // Banner bhi apni alag retry rakhta hai (pehle nahi thi)
                bannerHandler.removeCallbacks(bannerRetry);
                if (!premiumActive) bannerHandler.postDelayed(bannerRetry, retryDelayMs(bannerRetryCount++));
            }
        });
        rootLayout.addView(bannerView, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        loadBannerAd();
    }

    private void loadBannerAd() {
        if (premiumActive || bannerView == null || bannerLoading) return;
        bannerLoading = true;
        bannerView.loadAd(adRequest());
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        appStartMs = System.currentTimeMillis();
        SharedPreferences sp = getSharedPreferences("pg_ads", MODE_PRIVATE);
        bannerId = sp.getString("banner", DEF_BANNER);
        interstitialId = sp.getString("interstitial", DEF_INTERSTITIAL);
        rewardedId = sp.getString("rewarded", DEF_REWARDED);
        appOpenId = sp.getString("appOpen", DEF_APP_OPEN);
        if (!validAdId(bannerId)) bannerId = DEF_BANNER;
        if (!validAdId(interstitialId)) interstitialId = DEF_INTERSTITIAL;
        if (!validAdId(rewardedId)) rewardedId = DEF_REWARDED;
        if (!validAdId(appOpenId)) appOpenId = DEF_APP_OPEN;
        long premiumExpiry = sp.getLong("premiumExpiry", 0);
        premiumActive = sp.getBoolean("premium", false)
                && (premiumExpiry <= 0 || System.currentTimeMillis() < premiumExpiry);

        LinearLayout root = new LinearLayout(this);
        rootLayout = root;
        root.setOrientation(LinearLayout.VERTICAL);

        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // Page load ke BAAD lagana zaroori hai, warna override mit jata
                // hai aur window.print() WebView mein kuch nahi karta.
                view.evaluateJavascript(
                    "window.print = function(){ if(window.AndroidPrint) AndroidPrint.print(); };", null);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    // App khud file:///android_asset se chalti hai, is liye
                    // har http(s) main-frame navigation aik BAHAR ka link hai
                    // (hamari website apluspapergen.online, wa.me waghera).
                    // Pehle website link isi WebView mein khul jata tha aur
                    // website bilkul app jaisi lagne par user ko lagta tha
                    // ke wapis yehi app khul gayi hai. Ab har aisa link
                    // phone ke asal browser / mutaliqa app mein khulega.
                    // (Data/past-paper PDF fetch() se aate hain, navigation
                    // se nahi, is liye un par koi asar nahi padta.)
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); return true; }
                    catch (Exception e) { return false; }
                }
                // whatsapp://, tel:, mailto: etc. open in the right app
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
                catch (Exception e) { /* app not installed */ }
                return true;
            }
        });
        // Zaroori: is ke baghair JS alert()/confirm() phone par nazar hi nahi aate.
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new PrintBridge(), "AndroidPrint");
        webView.addJavascriptInterface(new FilesBridge(), "AndroidFiles");
        webView.addJavascriptInterface(new AdsBridge(), "AndroidAds");
        webView.addJavascriptInterface(new DeviceBridge(), "AndroidDevice");
        // http(s) downloads (blob ke ilawa) system DownloadManager se
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                android.app.DownloadManager dm =
                        (android.app.DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                android.app.DownloadManager.Request req =
                        new android.app.DownloadManager.Request(Uri.parse(url));
                req.setMimeType(mimeType);
                req.setNotificationVisibility(
                        android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                        android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType));
                if (dm != null) dm.enqueue(req);
            } catch (Exception e) { /* blob files AndroidFiles bridge se save hoti hain */ }
        });
        webView.loadUrl("file:///android_asset/index.html");
        root.addView(webView, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        // Ads preload app start par hi shuru: 5s splash ke doran banner,
        // interstitial, rewarded aur app-open load ho jate hain.
        // Premium user ke liye chaaron band (har load premiumActive check karta hai).
        gatherConsentThenStartAds();
    }

    @Override protected void onPause() {
        if (bannerView != null) bannerView.pause();
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume();
        if (bannerView != null) bannerView.resume();
    }
    @Override protected void onDestroy() {
        if (bannerView != null) { bannerView.destroy(); bannerView = null; }
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }
}
