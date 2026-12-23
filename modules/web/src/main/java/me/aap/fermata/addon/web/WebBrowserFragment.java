package me.aap.fermata.addon.web;

import static android.os.Build.*;
import static me.aap.fermata.addon.web.FermataWebClient.isYoutubeUri;
import static me.aap.fermata.util.Utils.dynCtx;

import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ResourcesCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.addon.AddonManager;
import me.aap.fermata.addon.web.yt.YoutubeFragment;
import me.aap.fermata.ui.activity.MainActivityDelegate;
import me.aap.fermata.ui.activity.MainActivityListener;
import me.aap.fermata.ui.activity.VoiceCommand;
import me.aap.fermata.ui.fragment.MainActivityFragment;
import me.aap.utils.function.BooleanConsumer;
import me.aap.utils.function.Supplier;
import me.aap.utils.log.Log;
import me.aap.utils.pref.BasicPreferenceStore;
import me.aap.utils.pref.PreferenceSet;
import me.aap.utils.pref.PreferenceStore;
import me.aap.utils.ui.UiUtils;
import me.aap.utils.ui.menu.OverlayMenu;
import me.aap.utils.ui.menu.OverlayMenuItem;
import me.aap.utils.ui.view.ToolBarView;

@Keep
@SuppressWarnings("unused")
public class WebBrowserFragment extends MainActivityFragment
		implements OverlayMenu.SelectionHandler, MainActivityListener {
	private static final String KRAL_URL = "http://127.0.0.1:8765";
	private boolean fullScreenOnResume;
	private final Handler kralHandler = new Handler(Looper.getMainLooper());
	private View kralHomeBtn;
	private FermataWebView kralWebView;
	private FermataChromeClient kralChromeClient;
	private boolean kralFullscreen;
	private boolean kralDestroyed;
	private String kralCurUrl = KRAL_URL;
	private long kralSyncSeq = -1L;
	private boolean kralSyncBusy;
	private GestureDetector kralFsDetector;
	private final Runnable kralHomeHideTask = () -> {
		if (kralFullscreen && kralHomeBtn != null) {
			kralHomeBtn.animate().alpha(0f).setDuration(220).withEndAction(() -> {
				if (kralFullscreen && kralHomeBtn != null) kralHomeBtn.setVisibility(View.GONE);
				if (kralHomeBtn != null) kralHomeBtn.setAlpha(1f);
			}).start();
		}
	};
	private final Runnable kralSyncTask = new Runnable() {
		@Override
		public void run() {
			if (kralDestroyed || !BuildConfig.AUTO) return;
			if (!isKralLocalUrl(kralCurUrl)) {
				pollBridgeSyncAsync();
			} else {
				kralSyncSeq = -1L;
			}
			kralHandler.postDelayed(this, 1200L);
		}
	};

	private static boolean isKralLocalUrl(String url) {
		if (url == null || url.isEmpty() || "about:blank".equals(url)) return true;
		String low = url.toLowerCase();
		return low.startsWith("http://127.0.0.1:8765") || low.startsWith("https://127.0.0.1:8765");
	}

	private static final class KralHomeCircleView extends View {
		private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final Path housePath = new Path();

		KralHomeCircleView(Context ctx) {
			super(ctx);
			strokePaint.setColor(Color.parseColor("#FEF3C7"));
			strokePaint.setStyle(Paint.Style.STROKE);
			strokePaint.setStrokeCap(Paint.Cap.ROUND);
			strokePaint.setStrokeJoin(Paint.Join.ROUND);
		}

		@Override
		protected void onDraw(Canvas canvas) {
			super.onDraw(canvas);
			float d = getResources().getDisplayMetrics().density;
			float iconSize = 22f * d;
			float ox = (getWidth() - iconSize) / 2f;
			float oy = (getHeight() - iconSize) / 2f;
			float s = iconSize / 24f;
			strokePaint.setStrokeWidth(2.2f * s);
			housePath.reset();
			housePath.moveTo(ox + 3f * s, oy + 10.5f * s);
			housePath.lineTo(ox + 12f * s, oy + 3f * s);
			housePath.lineTo(ox + 21f * s, oy + 10.5f * s);
			housePath.moveTo(ox + 5f * s, oy + 9.5f * s);
			housePath.lineTo(ox + 5f * s, oy + 20f * s);
			housePath.quadTo(ox + 5f * s, oy + 21f * s, ox + 6f * s, oy + 21f * s);
			housePath.lineTo(ox + 10.5f * s, oy + 21f * s);
			housePath.lineTo(ox + 10.5f * s, oy + 15f * s);
			housePath.lineTo(ox + 13.5f * s, oy + 15f * s);
			housePath.lineTo(ox + 13.5f * s, oy + 21f * s);
			housePath.lineTo(ox + 18f * s, oy + 21f * s);
			housePath.quadTo(ox + 19f * s, oy + 21f * s, ox + 19f * s, oy + 20f * s);
			housePath.lineTo(ox + 19f * s, oy + 9.5f * s);
			canvas.drawPath(housePath, strokePaint);
		}
	}

	private final class KralJsBridge {
		@JavascriptInterface
		public void onWebFullscreen(boolean isFs) {
			kralHandler.post(() -> updateKralFullscreen(isFs));
		}

		@JavascriptInterface
		public void exitFullscreen() {
			kralHandler.post(WebBrowserFragment.this::exitKralFullscreen);
		}

		@JavascriptInterface
		public void onUserTap() {
			kralHandler.post(() -> {
				if (kralFullscreen) showKralHomeTemporarily();
			});
		}
	}

	private void positionKralHomeBtn(String url, boolean fs) {
		if (kralHomeBtn == null) return;
		float d = kralHomeBtn.getResources().getDisplayMetrics().density;
		int sz = (int) (44 * d);
		FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
				sz, sz, fs ? (Gravity.TOP | Gravity.START) : (Gravity.BOTTOM | Gravity.END));
		if (fs) {
			lp.topMargin = (int) (16 * d);
			lp.leftMargin = (int) (16 * d);
		} else {
			String u = url == null ? "" : url.toLowerCase();
			boolean isYtOrYtm = u.contains("music.youtube.com") || u.contains("m.youtube.com") || u.contains("youtube.com");
			lp.rightMargin = (int) (16 * d);
			lp.bottomMargin = (int) ((isYtOrYtm ? 78 : 18) * d);
		}
		kralHomeBtn.setLayoutParams(lp);
	}

	private void updateKralHomeVisibility() {
		if (kralHomeBtn == null) return;
		if (isKralLocalUrl(kralCurUrl)) {
			kralHandler.removeCallbacks(kralHomeHideTask);
			kralHomeBtn.setVisibility(View.GONE);
			return;
		}
		positionKralHomeBtn(kralCurUrl, kralFullscreen);
		kralHomeBtn.animate().cancel();
		kralHomeBtn.setAlpha(1f);
		if (kralFullscreen) {
			kralHomeBtn.setVisibility(View.GONE);
		} else {
			kralHomeBtn.setVisibility(View.VISIBLE);
			kralHomeBtn.bringToFront();
		}
	}

	private void updateKralFullscreen(boolean isFs) {
		kralFullscreen = isFs;
		kralHandler.removeCallbacks(kralHomeHideTask);
		updateKralHomeVisibility();
	}

	private void showKralHomeTemporarily() {
		if (kralHomeBtn == null || isKralLocalUrl(kralCurUrl)) return;
		kralHandler.removeCallbacks(kralHomeHideTask);
		positionKralHomeBtn(kralCurUrl, true);
		kralHomeBtn.animate().cancel();
		kralHomeBtn.setAlpha(1f);
		kralHomeBtn.setVisibility(View.VISIBLE);
		kralHomeBtn.bringToFront();
		kralHandler.postDelayed(kralHomeHideTask, 5000L);
	}

	private void exitKralFullscreen() {
		kralHandler.removeCallbacks(kralHomeHideTask);
		if (kralChromeClient != null && kralChromeClient.isFullScreen()) {
			kralChromeClient.exitFullScreen();
		}
		if (kralWebView != null) {
			try {
				kralWebView.evaluateJavascript(
						"(function(){try{window.__kralSpeedGuardUntil=Date.now()+1800;document.querySelectorAll('video').forEach(function(v){if(v&&v.playbackRate!==1)v.playbackRate=1;});var ex=document.querySelector('button[aria-label*=\"Tam ekrandan çık\"],button[aria-label*=\"Exit full screen\"],button[aria-label*=\"Küçült\"],button.fullscreen-icon[aria-pressed=\"true\"]');if(ex)ex.click();if(document.fullscreenElement&&document.exitFullscreen)document.exitFullscreen().catch(function(){});else if(document.webkitFullscreenElement&&document.webkitExitFullscreen)document.webkitExitFullscreen();}catch(e){}})();",
						null);
			} catch (Throwable ignored) {}
		}
		updateKralFullscreen(false);
	}

	private void injectYtGestures(FermataWebView wv, String url) {
		if (!BuildConfig.AUTO || wv == null || url == null || isKralLocalUrl(url)) return;
		String low = url.toLowerCase();
		if (!low.contains("youtube.com") && !low.contains("youtu.be")) return;
		try {
			wv.evaluateJavascript(
					"(function(){" +
							"if(window.__kralYtFsInit)return;window.__kralYtFsInit=true;" +
							"window.__kralSpeedGuardUntil=0;window.__kralDblSuppressUntil=0;" +
							"var cs=function(){try{if(Date.now()>(window.__kralSpeedGuardUntil||0))return;document.querySelectorAll('video').forEach(function(v){if(v&&v.playbackRate&&v.playbackRate!==1)v.playbackRate=1;});}catch(e){}};" +
							"document.addEventListener('ratechange',cs,true);" +
							"var gs=function(){window.__kralSpeedGuardUntil=Date.now()+1800;cs();setTimeout(cs,150);setTimeout(cs,450);setTimeout(cs,900);};" +
							"var isFs=function(){return !!(document.fullscreenElement||document.webkitFullscreenElement);};" +
							"var rep=function(){if(window.KralHost&&window.KralHost.onWebFullscreen)window.KralHost.onWebFullscreen(isFs());};" +
							"document.addEventListener('fullscreenchange',rep,true);document.addEventListener('webkitfullscreenchange',rep,true);" +
							"var lt=0,lx=0,ly=0,pd=false,sx=0,sy=0;" +
							"var isYt=function(){var h=(location.hostname||'').toLowerCase();return h.indexOf('youtube.com')>=0&&h.indexOf('music.youtube.com')<0;};" +
							"var onP=function(t,x,y){if(t&&t.closest&&t.closest('#movie_player,.html5-video-player,.player-container,ytm-player,#player,video'))return true;var v=document.querySelector('video');if(v){var r=v.getBoundingClientRect();return r.width>120&&r.height>80&&x>=r.left&&x<=r.right&&y>=r.top&&y<=r.bottom;}return false;};" +
							"var en=function(){gs();var b=document.querySelector('.fullscreen-icon,button.fullscreen-icon,button[aria-label*=\"Tam ekran\"],button[aria-label*=\"Full screen\"],.ytp-fullscreen-button');if(b){try{b.click();return;}catch(e){}}var p=document.getElementById('movie_player')||document.querySelector('.html5-video-player,video');if(p){if(p.requestFullscreen)p.requestFullscreen().catch(function(){});else if(p.webkitRequestFullscreen)try{p.webkitRequestFullscreen();}catch(e){}}};" +
							"var ex=function(){gs();try{var eb=document.querySelector('button[aria-label*=\"Tam ekrandan çık\"],button[aria-label*=\"Exit full screen\"],button[aria-label*=\"Küçült\"],button.fullscreen-icon[aria-pressed=\"true\"]');if(eb)eb.click();}catch(e){}try{if(document.fullscreenElement&&document.exitFullscreen)document.exitFullscreen().catch(function(){});else if(document.webkitFullscreenElement&&document.webkitExitFullscreen)document.webkitExitFullscreen();}catch(e){}if(window.KralHost&&window.KralHost.exitFullscreen)window.KralHost.exitFullscreen();};" +
							"['pointerdown','mousedown','click','dblclick'].forEach(function(et){document.addEventListener(et,function(ev){if(Date.now()<(window.__kralDblSuppressUntil||0)){ev.preventDefault();ev.stopImmediatePropagation();}},true);});" +
							"document.addEventListener('touchstart',function(ev){try{if(!ev.touches||ev.touches.length!==1)return;var tc=ev.touches[0];sx=tc.clientX;sy=tc.clientY;if(!isYt())return;var fs=isFs(),nw=Date.now(),dx=Math.abs(tc.clientX-lx),dy=Math.abs(tc.clientY-ly);if(nw-lt<350&&dx<65&&dy<65&&(fs||onP(ev.target,tc.clientX,tc.clientY))){pd=true;window.__kralDblSuppressUntil=nw+500;gs();ev.preventDefault();ev.stopImmediatePropagation();}else{pd=false;}}catch(e){}},{capture:true,passive:false});" +
							"document.addEventListener('touchend',function(ev){try{if(!ev.changedTouches||!ev.changedTouches.length)return;var tc=ev.changedTouches[0],fs=isFs();if(fs&&window.KralHost&&window.KralHost.onUserTap)window.KralHost.onUserTap();if(!isYt())return;if(pd){pd=false;lt=0;window.__kralDblSuppressUntil=Date.now()+450;ev.preventDefault();ev.stopImmediatePropagation();if(fs)ex();else en();return;}if(Math.abs(tc.clientX-sx)+Math.abs(tc.clientY-sy)<32){lt=Date.now();lx=tc.clientX;ly=tc.clientY;}}catch(e){}},{capture:true,passive:false});" +
							"})()", null);
		} catch (Throwable ignored) {}
	}

	private void pollBridgeSyncAsync() {
		if (kralSyncBusy || kralDestroyed) return;
		kralSyncBusy = true;
		final long since = kralSyncSeq;
		final String curUrl = kralCurUrl == null ? "" : kralCurUrl;
		new Thread(() -> {
			HttpURLConnection conn = null;
			try {
				String u = KRAL_URL + "/api/sync/poll?client=aa&since=" + since + "&url=" + URLEncoder.encode(curUrl, "UTF-8");
				conn = (HttpURLConnection) new URL(u).openConnection();
				conn.setConnectTimeout(1500);
				conn.setReadTimeout(2000);
				if (conn.getResponseCode() == 200) {
					BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
					StringBuilder sb = new StringBuilder();
					String line;
					while ((line = br.readLine()) != null) sb.append(line);
					br.close();
					JSONObject j = new JSONObject(sb.toString());
					long serverSeq = j.optLong("seq", -1L);
					JSONArray evs = j.optJSONArray("events");
					if (kralSyncSeq < 0L) {
						kralSyncSeq = serverSeq;
					} else if (evs != null && evs.length() > 0) {
						for (int i = 0; i < evs.length(); i++) {
							JSONObject ev = evs.optJSONObject(i);
							if (ev == null) continue;
							long es = ev.optLong("seq", 0L);
							if (es > kralSyncSeq) kralSyncSeq = es;
							String kind = ev.optString("kind", "");
							JSONObject payload = ev.optJSONObject("payload");
							if ("ext_url".equals(kind) && payload != null) {
								String target = payload.optString("url", "");
								if (target.startsWith("http")) {
									kralHandler.post(() -> {
										if (kralDestroyed || kralWebView == null) return;
										if (kralFullscreen) exitKralFullscreen();
										kralCurUrl = target;
										kralWebView.loadUrl(target);
									});
								}
							} else if ("return_cockpit".equals(kind) || "tv_play".equals(kind) ||
									"radio_play".equals(kind) || "yt_play".equals(kind) ||
									"local_video".equals(kind) || "obd_cmd".equals(kind)) {
								kralHandler.post(() -> {
									if (kralDestroyed || kralWebView == null) return;
									if (kralFullscreen) exitKralFullscreen();
									kralCurUrl = KRAL_URL;
									kralWebView.loadUrl(KRAL_URL);
								});
							}
						}
					} else if (serverSeq > kralSyncSeq) {
						kralSyncSeq = serverSeq;
					}
				}
			} catch (Throwable ignored) {
			} finally {
				if (conn != null) conn.disconnect();
				kralSyncBusy = false;
			}
		}, "kral-aa-sync").start();
	}

	private void wakeKralBridge(Context ctx) {
		try {
			Intent i = new Intent();
			i.setClassName("com.otokokpit.bridge", "com.otokokpit.bridge.BridgeService");
			if (VERSION.SDK_INT >= VERSION_CODES.O) ctx.startForegroundService(i);
			else ctx.startService(i);
		} catch (Throwable ignored) {}
	}

	@SuppressWarnings("deprecation")
	private void tuneWebView(FermataWebView webView) {
		try {
			webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
			webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
			webView.setVerticalScrollBarEnabled(false);
			webView.setHorizontalScrollBarEnabled(false);
			webView.setBackgroundColor(0xFF0A0A0C);
			if (VERSION.SDK_INT >= VERSION_CODES.O) {
				webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
			}
			WebSettings s = webView.getSettings();
			s.setDomStorageEnabled(true);
			s.setDatabaseEnabled(true);
			s.setCacheMode(WebSettings.LOAD_DEFAULT);
			s.setMediaPlaybackRequiresUserGesture(false);
			if (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) {
				s.setAlgorithmicDarkeningAllowed(false);
			} else if (VERSION.SDK_INT >= VERSION_CODES.Q) {
				s.setForceDark(WebSettings.FORCE_DARK_OFF);
			}
		} catch (Throwable ignored) {}
	}

	private void injectAaPerfCss(FermataWebView webView) {
		if (!BuildConfig.AUTO) return;
		try {
			webView.evaluateJavascript(
					"(function(){" +
							"if(location.hostname!=='127.0.0.1'||document.getElementById('kral-aa-perf'))return;" +
							"var s=document.createElement('style');s.id='kral-aa-perf';" +
							"s.textContent='*,*::before,*::after{backdrop-filter:none!important;-webkit-backdrop-filter:none!important;}body{-webkit-tap-highlight-color:transparent;}';" +
							"(document.head||document.documentElement).appendChild(s);" +
							"})()",
					null
			);
		} catch (Throwable ignored) {}
	}

	@Override
	public int getFragmentId() {
		return me.aap.fermata.R.id.web_browser_fragment;
	}

	@Nullable
	@Override
	public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
													 @Nullable Bundle savedInstanceState) {
		dynCtx(requireContext());
		return inflater.inflate(R.layout.browser, container, false);
	}

	@Override
	public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
		WebBrowserAddon addon = getAddon();
		if (addon == null) return;

		kralDestroyed = false;
		Context ctx = view.getContext();
		wakeKralBridge(ctx);
		FermataWebView webView = view.findViewById(R.id.browserWebView);
		ViewGroup fullScreenView = view.findViewById(R.id.browserFullScreenView);
		kralWebView = webView;
		FermataWebClient webClient = new FermataWebClient();
		FermataChromeClient chromeClient = new FermataChromeClient(webView, fullScreenView);
		kralChromeClient = chromeClient;

		if (BuildConfig.AUTO && view instanceof FrameLayout root) {
			float d = ctx.getResources().getDisplayMetrics().density;
			kralFsDetector = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
				@Override
				public boolean onDoubleTap(@NonNull MotionEvent e) {
					if (kralFullscreen) {
						exitKralFullscreen();
						return true;
					}
					return false;
				}
			});
			kralHomeBtn = new KralHomeCircleView(ctx);
			GradientDrawable bg = new GradientDrawable();
			bg.setShape(GradientDrawable.OVAL);
			bg.setColor(Color.parseColor("#CC121620"));
			bg.setStroke(Math.max(2, (int) (1.6f * d)), Color.parseColor("#D9B45B"));
			kralHomeBtn.setBackground(bg);
			kralHomeBtn.setElevation(12 * d);
			kralHomeBtn.setContentDescription("Ana Ekran");
			kralHomeBtn.setVisibility(View.GONE);
			kralHomeBtn.setClickable(true);
			kralHomeBtn.setFocusable(true);
			kralHomeBtn.setOnClickListener(v -> {
				if (kralFullscreen) exitKralFullscreen();
				kralCurUrl = KRAL_URL;
				kralHomeBtn.setVisibility(View.GONE);
				webView.loadUrl(KRAL_URL);
			});
			root.addView(kralHomeBtn, new FrameLayout.LayoutParams((int) (44 * d), (int) (44 * d), Gravity.BOTTOM | Gravity.END));

			webView.addJavascriptInterface(new KralJsBridge(), "KralHost");
			chromeClient.setFullScreenHost(new FermataChromeClient.FullScreenHost() {
				@Override
				public void onFullScreenChanged(boolean fullScreen) {
					kralHandler.post(() -> updateKralFullscreen(fullScreen));
				}

				@Override
				public void onFullScreenTouch(MotionEvent event) {
					if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
						kralHandler.post(WebBrowserFragment.this::showKralHomeTemporarily);
					}
					if (kralFsDetector != null) kralFsDetector.onTouchEvent(event);
				}
			});
			webClient.setUrlListener((url, finished) -> kralHandler.post(() -> {
				if (url != null && !url.isEmpty() && !"about:blank".equals(url)) {
					kralCurUrl = url;
				}
				updateKralHomeVisibility();
				if (finished) {
					injectAaPerfCss(webView);
					injectYtGestures(webView, url);
				}
			}));
			kralHandler.postDelayed(kralSyncTask, 1200L);
		}

		webView.init(addon, webClient, chromeClient);
		tuneWebView(webView);
		webView.loadUrl(KRAL_URL);
		webView.postDelayed(() -> {
			try {
				String u = webView.getUrl();
				String t = webView.getTitle();
				if (u == null || u.isEmpty() || u.startsWith("chrome-error") ||
						(t != null && t.toLowerCase().contains("not available"))) {
					wakeKralBridge(ctx);
					webView.loadUrl(KRAL_URL);
				} else {
					injectAaPerfCss(webView);
				}
			} catch (Throwable ignored) {}
		}, 1200);
		webView.postDelayed(() -> injectAaPerfCss(webView), 3000);
		MainActivityDelegate.getActivityDelegate(ctx).onSuccess(this::registerListeners);
	}

	@Override
	public void onDestroyView() {
		kralDestroyed = true;
		kralHandler.removeCallbacks(kralHomeHideTask);
		kralHandler.removeCallbacks(kralSyncTask);
		kralHomeBtn = null;
		kralWebView = null;
		kralChromeClient = null;
		MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(this::unregisterListeners);
		super.onDestroyView();
	}

	@Override
	public void onRefresh(BooleanConsumer refreshing) {
		FermataWebView v = getWebView();
		if (v != null) {
			FermataWebClient c = v.getWebViewClient();
			if (c != null) {
				c.loading = refreshing;
				v.reload();
			}
		}
	}

	@Override
	public void onPause() {
		super.onPause();
		if (!BuildConfig.AUTO) return;
		FermataWebView v = getWebView();
		if (v == null) return;
		FermataChromeClient chrome = v.getWebChromeClient();
		if (chrome != null) {
			if (chrome.isFullScreen()) {
				chrome.exitFullScreen();
				fullScreenOnResume = true;
			} else {
				fullScreenOnResume = false;
			}
		}
	}

	@Override
	public void onResume() {
		super.onResume();
		FermataWebView v = getWebView();
		if (v == null) return;
		v.onResume();
		v.resumeTimers();
		if (BuildConfig.AUTO) {
			injectAaPerfCss(v);
			v.postDelayed(() -> injectAaPerfCss(v), 800);
		}
		if (!BuildConfig.AUTO || !fullScreenOnResume) return;
		MainActivityDelegate.getActivityDelegate(getContext()).onSuccess(a -> a.post(() -> {
			FermataChromeClient chrome = v.getWebChromeClient();
			if (chrome != null) chrome.enterFullScreen();
		}));
	}

	protected void registerListeners(MainActivityDelegate a) {
		a.addBroadcastListener(this, MainActivityListener.ACTIVITY_DESTROY);
	}

	protected void unregisterListeners(MainActivityDelegate a) {
		FermataWebView v = getWebView();
		WebBrowserAddon addon = getAddon();
		a.removeBroadcastListener(this);
		if ((addon != null) && (v != null)) addon.getPreferenceStore().removeBroadcastListener(v);
	}

	@Override
	public void onActivityEvent(MainActivityDelegate a, long e) {
		if (e == ACTIVITY_DESTROY) unregisterListeners(a);
	}

	@Override
	public void setInput(Object input) {
		loadUrl(input.toString());
	}

	public void loadUrl(String url) {
		if (Uri.parse(url).getScheme() == null) url = getSearchUrl() + url;
		FermataWebView v = getWebView();
		if (v != null) {
			if (!BuildConfig.AUTO && !(this instanceof YoutubeFragment) && isYoutubeUri(Uri.parse(url)) &&
					AddonManager.get().hasAddon(me.aap.fermata.R.id.youtube_fragment)) {
				String u = url;
				MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(a -> {
					if (a.showFragment(me.aap.fermata.R.id.youtube_fragment) instanceof YoutubeFragment f)
						f.loadUrl(u);
				});
			} else {
				v.loadUrl(url);
			}
		} else {
			WebBrowserAddon addon = AddonManager.get().getAddon(WebBrowserAddon.class);
			if (addon != null) addon.setLastUrl(url);
		}
	}

	@Nullable
	public String getUrl() {
		WebView v = getWebView();
		return (v == null) ? null : v.getUrl();
	}

	@Override
	public boolean isRootPage() {
		FermataWebView v = getWebView();
		if ((v == null) || (v.getWebChromeClient() == null)) return true;
		return !v.getWebChromeClient().isFullScreen() && !v.canGoBack();
	}

	@Override
	public boolean onBackPressed() {
		FermataWebView v = getWebView();
		if (v == null) return false;
		FermataChromeClient chrome = v.getWebChromeClient();
		if ((chrome != null) && chrome.isFullScreen()) {
			chrome.exitFullScreen();
			return true;
		}
		String cur = v.getUrl();
		if (cur != null && cur.startsWith(KRAL_URL)) {
			v.evaluateJavascript(
					"(function(){return (typeof window.kokpitBack==='function' && window.kokpitBack())?'1':'0';})()",
					res -> {
						if (!"\"1\"".equals(res) && v.canGoBack()) v.goBack();
					}
			);
			return true;
		}
		if (v.canGoBack()) {
			v.goBack();
			return true;
		}
		v.loadUrl(KRAL_URL);
		return true;
	}

	@Override
	public ToolBarView.Mediator getToolBarMediator() {
		return WebToolBarMediator.getInstance();
	}

	@Nullable
	protected WebBrowserAddon getAddon() {
		return AddonManager.get().getAddon(WebBrowserAddon.class);
	}

	@Nullable
	protected FermataWebView getWebView() {
		View v = getView();
		return (v != null) ? v.findViewById(R.id.browserWebView) : null;
	}

	@Override
	public void contributeToNavBarMenu(OverlayMenu.Builder b) {
		WebBrowserAddon a = getAddon();
		FermataWebView v = getWebView();
		if ((a == null) || (v == null)) return;

		Context ctx = dynCtx(requireContext());
		Resources res = ctx.getResources();
		Resources.Theme theme = ctx.getTheme();
		b.addItem(me.aap.fermata.R.id.refresh,
				ResourcesCompat.getDrawable(res, me.aap.fermata.R.drawable.refresh, theme),
				res.getString(me.aap.fermata.R.string.refresh)).setHandler(this);

		if (isDesktopVersionSupported()) {
			b.addItem(R.id.desktop_version,
							ResourcesCompat.getDrawable(res, R.drawable.desktop, theme),
							res.getString(R.string.desktop_version)).setChecked(a.isDesktopVersion())
					.setHandler(this);
		}

		FermataChromeClient chrome = v.getWebChromeClient();
		if (chrome == null) return;

		if (!chrome.isFullScreen()) {
			if (chrome.canEnterFullScreen()) {
				b.addItem(R.id.fullscreen,
						ResourcesCompat.getDrawable(res, R.drawable.fullscreen, theme),
						res.getString(R.string.full_screen)).setHandler(this);
			}
		} else {
			b.addItem(R.id.fullscreen_exit,
					ResourcesCompat.getDrawable(res, R.drawable.fullscreen_exit, theme),
					res.getString(R.string.full_screen_exit)).setHandler(this);
		}

		b.addItem(me.aap.fermata.R.id.bookmarks,
				ResourcesCompat.getDrawable(res, me.aap.fermata.R.drawable.bookmark_filled, theme),
				res.getText(me.aap.fermata.R.string.bookmarks)).setSubmenu(this::bookmarksMenu);
	}

	protected boolean isDesktopVersionSupported() {
		return true;
	}

	@Override
	public boolean menuItemSelected(OverlayMenuItem item) {
		FermataWebView v = getWebView();
		if (v == null) return false;
		int id = item.getItemId();
		if (id == me.aap.fermata.R.id.refresh) {
			v.reload();
			return true;
		} else if (id == R.id.desktop_version) {
			WebBrowserAddon addon = getAddon();
			if (addon != null) addon.setDesktopVersion(!addon.isDesktopVersion());
			return true;
		} else if (id == R.id.fullscreen || id == R.id.fullscreen_exit) {
			FermataChromeClient chrome = v.getWebChromeClient();
			if (chrome == null) return false;
			if (id == R.id.fullscreen) chrome.enterFullScreen();
			else chrome.exitFullScreen();
			return true;
		}
		return false;
	}

	public void bookmarksMenu(OverlayMenu.Builder b) {
		WebBrowserAddon a = getAddon();
		if (a == null) return;
		b.addItem(me.aap.fermata.R.id.bookmark_create, me.aap.fermata.R.string.create_bookmark)
				.setSubmenu(this::createBookmark);
		int i = 0;
		for (Map.Entry<String, String> e : a.getBookmarks().entrySet()) {
			b.addItem(UiUtils.getArrayItemId(i++), e.getValue()).setData(e.getKey())
					.setHandler(this::bookmarkSelected);
		}
	}

	private void createBookmark(OverlayMenu.Builder b) {
		FermataWebView v = getWebView();
		if (v == null) return;
		PreferenceStore store = new BasicPreferenceStore();
		PreferenceStore.Pref<Supplier<String>> name = PreferenceStore.Pref.s("name", v.getTitle());
		PreferenceStore.Pref<Supplier<String>> url = PreferenceStore.Pref.s("url", v.getUrl());
		PreferenceSet set = new PreferenceSet();
		set.addStringPref(o -> { o.store = store; o.pref = name; o.title = me.aap.fermata.R.string.bookmark_name; });
		set.addStringPref(o -> { o.store = store; o.pref = url; o.title = R.string.url; });
		set.addToMenu(b, true);
		b.setCloseHandlerHandler(m -> {
			WebBrowserAddon a = getAddon();
			if (a != null) a.addBookmark(store.getStringPref(name), store.getStringPref(url));
		});
	}

	private boolean bookmarkSelected(OverlayMenuItem item) {
		if (item.isLongClick()) {
			String url = item.getData();
			item.getMenu().show(b ->
					b.addItem(me.aap.fermata.R.id.bookmark_remove, me.aap.fermata.R.string.remove_bookmark)
							.setHandler(i -> {
								WebBrowserAddon a = getAddon();
								if (a != null) a.removeBookmark(url);
								return true;
							})
			);
		} else {
			loadUrl(item.getData());
		}
		return true;
	}

	@Override
	public boolean isVoiceCommandsSupported() {
		return true;
	}

	@Override
	public void voiceCommand(VoiceCommand cmd) {
		String q = cmd.getQuery();
		if (cmd.isOpen()) {
			WebBrowserAddon a = getAddon();
			if (a != null) {
				for (Map.Entry<String, String> e : a.getBookmarks().entrySet()) {
					if (q.equalsIgnoreCase(e.getValue())) {
						loadUrl(e.getKey());
						return;
					}
				}
			}
		}
		try {
			var encoded = (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU)
					? URLEncoder.encode(q, StandardCharsets.UTF_8)
					: URLEncoder.encode(q, "UTF-8");
			loadUrl(getSearchUrl() + encoded);
		} catch (UnsupportedEncodingException ex) {
			Log.e(ex, "Failed to encode query ", q);
		}
	}

	protected String getSearchUrl() {
		return "https://www.google.com/search?q=";
	}
}
