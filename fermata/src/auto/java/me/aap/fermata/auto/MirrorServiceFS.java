package me.aap.fermata.auto;

import static android.os.SystemClock.uptimeMillis;
import static android.view.MotionEvent.ACTION_DOWN;
import static android.view.MotionEvent.ACTION_MOVE;
import static android.view.MotionEvent.ACTION_UP;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static androidx.core.graphics.drawable.IconCompat.createWithResource;

import android.annotation.SuppressLint;
import android.app.Presentation;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.car.app.AppManager;
import androidx.car.app.CarAppService;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.SessionInfo;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.car.app.validation.HostValidator;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import me.aap.fermata.R;
import me.aap.utils.log.Log;

public class MirrorServiceFS extends CarAppService {
	private static final String KRAL_BASE = "http://127.0.0.1:8765";
	private static final String KRAL_URL = "http://127.0.0.1:8765/?client=aa";
	static SurfaceContainer sc;
	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	private VirtualDisplay virtualDisplay;
	private KralPresentation presentation;
	private int surfaceWidth;
	private int surfaceHeight;
	private int surfaceDpi;
	private int retryCount;

	@Override
	public void onCreate() {
		super.onCreate();
		wakeKralBridge();
	}

	@Override
	public void onDestroy() {
		releaseAll();
		super.onDestroy();
	}

	private void wakeKralBridge() {
		try {
			Intent i = new Intent();
			i.setClassName("com.otokokpit.bridge", "com.otokokpit.bridge.BridgeService");
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
				startForegroundService(i);
			} else {
				startService(i);
			}
		} catch (Throwable ignored) {
		}
	}

	private void attachSurface(@NonNull CarContext carCtx, @NonNull SurfaceContainer container) {
		Surface surface = container.getSurface();
		if ((surface == null) || !surface.isValid()) return;
		int w = container.getWidth();
		int h = container.getHeight();
		int dpi = (container.getDpi() > 0) ? container.getDpi() : 160;
		if ((w <= 0) || (h <= 0)) return;

		mainHandler.post(() -> {
			try {
				if (virtualDisplay == null) {
					DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
					if (dm == null) return;
					virtualDisplay = dm.createVirtualDisplay(
							"KRAL_NAV_DISPLAY",
							w, h, dpi,
							surface,
							DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY |
									DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
					);
					surfaceWidth = w;
					surfaceHeight = h;
					surfaceDpi = dpi;
					presentation = new KralPresentation(carCtx, virtualDisplay.getDisplay());
					presentation.show();
				} else {
					if ((w != surfaceWidth) || (h != surfaceHeight) || (dpi != surfaceDpi)) {
						virtualDisplay.resize(w, h, dpi);
						surfaceWidth = w;
						surfaceHeight = h;
						surfaceDpi = dpi;
					}
					virtualDisplay.setSurface(surface);
					if (presentation != null) {
						if (!presentation.isShowing()) presentation.show();
						presentation.resumeWeb();
					}
				}
			} catch (Throwable err) {
				Log.e(err, "KRAL Nav surface attach failed");
				releaseAllSync();
			}
		});
	}

	private void detachSurface() {
		mainHandler.post(() -> {
			try {
				if (virtualDisplay != null) virtualDisplay.setSurface(null);
			} catch (Throwable ignored) {
			}
		});
	}

	private void releaseAll() {
		if (Looper.myLooper() == Looper.getMainLooper()) {
			releaseAllSync();
		} else {
			mainHandler.post(this::releaseAllSync);
		}
	}

	private void releaseAllSync() {
		mainHandler.removeCallbacksAndMessages(null);
		sc = null;
		try {
			if (presentation != null) {
				presentation.destroyWeb();
				presentation.dismiss();
			}
		} catch (Throwable ignored) {
		}
		presentation = null;
		try {
			if (virtualDisplay != null) virtualDisplay.release();
		} catch (Throwable ignored) {
		}
		virtualDisplay = null;
		surfaceWidth = 0;
		surfaceHeight = 0;
		surfaceDpi = 0;
	}

	@NonNull
	@Override
	public Session onCreateSession(@NonNull SessionInfo sessionInfo) {
		return new Session() {
			@NonNull
			@Override
			public Screen onCreateScreen(@NonNull Intent intent) {
				return new KralNavScreen(getCarContext());
			}

			@Override
			public void onNewIntent(@NonNull Intent intent) {
				super.onNewIntent(intent);
				wakeKralBridge();
			}
		};
	}

	@NonNull
	@Override
	public HostValidator createHostValidator() {
		return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;
	}

	private final class KralNavScreen extends Screen implements SurfaceCallback {
		private float scrollStartX;
		private float scrollStartY;
		private float scrollX;
		private float scrollY;
		private long scrollDownTime;
		private long scrollMoveTime;
		private boolean scrolling;
		private final Runnable scrollUpTask = new Runnable() {
			@Override
			public void run() {
				if (!scrolling) return;
				long time = uptimeMillis();
				long end = scrollMoveTime + 350L;
				if (end > time) {
					mainHandler.postDelayed(this, end - time);
				} else {
					scrolling = false;
					dispatchTouch(scrollDownTime, time, ACTION_UP, scrollX, scrollY);
				}
			}
		};

		KralNavScreen(@NonNull CarContext ctx) {
			super(ctx);
			ctx.getCarService(AppManager.class).setSurfaceCallback(this);
			Log.i("KralNavScreen created. API level: ", ctx.getCarAppApiLevel());
		}

		@Override
		public void onSurfaceAvailable(@NonNull SurfaceContainer container) {
			if (container.getSurface() == null) return;
			MirrorServiceFS.sc = container;
			scrollStartX = container.getWidth() / 2f;
			scrollStartY = container.getHeight() / 2f;
			attachSurface(getCarContext(), container);
		}

		@Override
		public void onSurfaceDestroyed(@NonNull SurfaceContainer container) {
			MirrorServiceFS.sc = null;
			scrolling = false;
			mainHandler.removeCallbacks(scrollUpTask);
			detachSurface();
		}

		@Override
		public void onClick(float x, float y) {
			scrolling = false;
			mainHandler.removeCallbacks(scrollUpTask);
			scrollStartX = x;
			scrollStartY = y;
			long down = uptimeMillis();
			dispatchTouch(down, down, ACTION_DOWN, x, y);
			mainHandler.postDelayed(() -> dispatchTouch(down, uptimeMillis(), ACTION_UP, x, y), 60L);
		}

		@Override
		public void onScroll(float distanceX, float distanceY) {
			long time = uptimeMillis();
			scrollMoveTime = time;
			if (!scrolling) {
				scrolling = true;
				scrollX = scrollStartX;
				scrollY = scrollStartY;
				scrollDownTime = time;
				dispatchTouch(time, time, ACTION_DOWN, scrollX, scrollY);
			}
			scrollX = clamp(scrollX - distanceX, 0f, Math.max(1f, surfaceWidth));
			scrollY = clamp(scrollY - distanceY, 0f, Math.max(1f, surfaceHeight));
			dispatchTouch(scrollDownTime, time, ACTION_MOVE, scrollX, scrollY);
			mainHandler.removeCallbacks(scrollUpTask);
			mainHandler.postDelayed(scrollUpTask, 350L);
		}

		@Override
		public void onScale(float focusX, float focusY, float scaleFactor) {
			scrollStartX = focusX;
			scrollStartY = focusY;
		}

		private float clamp(float val, float min, float max) {
			return Math.max(min, Math.min(max, val));
		}

		private void dispatchTouch(long downTime, long eventTime, int action, float x, float y) {
			mainHandler.post(() -> {
				if (presentation == null) return;
				View target = presentation.getTouchTarget();
				if (target == null) return;
				try {
					MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
					target.dispatchTouchEvent(ev);
					ev.recycle();
				} catch (Throwable ignored) {
				}
			});
		}

		@NonNull
		@Override
		public Template onGetTemplate() {
			Action homeButton = new Action.Builder()
					.setIcon(new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.home)).build())
					.setOnClickListener(() -> mainHandler.post(() -> {
						wakeKralBridge();
						if (presentation != null) presentation.goHome();
					}))
					.build();

			return new NavigationTemplate.Builder()
					.setActionStrip(new ActionStrip.Builder()
							.addAction(homeButton)
							.build())
					.setMapActionStrip(new ActionStrip.Builder()
							.addAction(Action.PAN)
							.build())
					.build();
		}
	}

	private final class KralPresentation extends Presentation {
		private FrameLayout root;
		private FrameLayout fullScreenContainer;
		private WebView webView;
		private View customView;
		private WebChromeClient.CustomViewCallback customViewCallback;
		private volatile String currentWebUrl = KRAL_URL;
		private volatile boolean pendingAutoPlay = false;
		private volatile boolean syncAlive = false;
		private Thread syncThread;
		private long lastHostSyncSeq = -1L;

		KralPresentation(Context outerContext, Display display) {
			super(outerContext, display);
		}

		@SuppressLint("SetJavaScriptEnabled")
		@SuppressWarnings("deprecation")
		@Override
		protected void onCreate(Bundle savedInstanceState) {
			super.onCreate(savedInstanceState);
			Window w = getWindow();
			if (w != null) {
				w.setFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
						WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
				w.getDecorView().setBackgroundColor(0xFF0A0A0C);
			}

			Context ctx = getContext();
			root = new FrameLayout(ctx);
			root.setBackgroundColor(0xFF0A0A0C);

			fullScreenContainer = new FrameLayout(ctx);
			fullScreenContainer.setBackgroundColor(0xFF000000);
			fullScreenContainer.setVisibility(View.GONE);

			webView = new WebView(ctx);
			webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
			webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
			webView.setVerticalScrollBarEnabled(false);
			webView.setHorizontalScrollBarEnabled(false);
			webView.setBackgroundColor(0xFF0A0A0C);
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
				webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
			}

			WebSettings s = webView.getSettings();
			s.setJavaScriptEnabled(true);
			s.setDomStorageEnabled(true);
			s.setDatabaseEnabled(true);
			s.setCacheMode(WebSettings.LOAD_DEFAULT);
			s.setMediaPlaybackRequiresUserGesture(false);
			s.setUseWideViewPort(true);
			s.setLoadWithOverviewMode(true);
			s.setSupportMultipleWindows(false);
			s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
				s.setAlgorithmicDarkeningAllowed(false);
			} else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
				s.setForceDark(WebSettings.FORCE_DARK_OFF);
			}

			try {
				String ua = s.getUserAgentString();
				if (ua != null) {
					s.setUserAgentString(ua.replace("; wv", "").replace("Version/4.0 ", ""));
				}
			} catch (Throwable ignored) {
			}

			try {
				CookieManager cm = CookieManager.getInstance();
				cm.setAcceptCookie(true);
				cm.setAcceptThirdPartyCookies(webView, true);
			} catch (Throwable ignored) {
			}

			webView.setWebViewClient(new WebViewClient() {
				@Override
				public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
					super.doUpdateVisitedHistory(view, url, isReload);
					if ((url != null) && !url.isEmpty()) currentWebUrl = url;
				}

				@Override
				public void onPageFinished(WebView view, String url) {
					retryCount = 0;
					if ((url != null) && !url.isEmpty()) currentWebUrl = url;
					injectAaPerfCss(view);
					boolean isYtPlayable = (url != null) && (url.contains("youtube.com/watch") ||
							url.contains("youtube.com/shorts/") || url.contains("youtube.com/live/"));
					if ((pendingAutoPlay || isYtPlayable) && (url != null) && !url.startsWith(KRAL_BASE)) {
						pendingAutoPlay = false;
						injectAutoPlayExternal(view);
					}
					try {
						CookieManager.getInstance().flush();
					} catch (Throwable ignored) {
					}
				}

				@Override
				public void onReceivedError(WebView view, WebResourceRequest request,
																		WebResourceError error) {
					if ((request != null) && request.isForMainFrame()) {
						String reqUrl = (request.getUrl() != null) ? request.getUrl().toString() : "";
						if (reqUrl.startsWith(KRAL_BASE) && (retryCount < 8)) {
							retryCount++;
							wakeKralBridge();
							mainHandler.postDelayed(() -> {
								if (webView != null) loadUrlSafe(KRAL_URL);
							}, 1200L);
						}
					}
				}
			});

			webView.setWebChromeClient(new WebChromeClient() {
				@Override
				public void onShowCustomView(View view, CustomViewCallback callback) {
					if (customView != null) {
						callback.onCustomViewHidden();
						return;
					}
					customView = view;
					customViewCallback = callback;
					fullScreenContainer.addView(view, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
					fullScreenContainer.setVisibility(View.VISIBLE);
					webView.setVisibility(View.INVISIBLE);
				}

				@Override
				public void onHideCustomView() {
					exitCustomView();
				}
			});

			root.addView(webView, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
			root.addView(fullScreenContainer, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
			setContentView(root, new ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT));

			wakeKralBridge();
			loadUrlSafe(KRAL_URL);
			startSyncPoller();
		}

		private void loadUrlSafe(String url) {
			if ((webView == null) || (url == null) || url.isEmpty()) return;
			currentWebUrl = url;
			webView.loadUrl(url);
		}

		private void injectAutoPlayExternal(WebView view) {
			if (view == null) return;
			String js = "(function(){function go(){try{document.querySelectorAll('video,audio').forEach(function(m){try{m.muted=false;if(m.paused)m.play().catch(function(){});}catch(e){}});var ub=document.querySelector('.ytp-unmute,.ytm-unmute-button,button[aria-label*=\"Unmute\"],button[aria-label*=\"Sesi aç\"]');if(ub)ub.click();var pb=document.querySelector('.ytp-large-play-button,button[aria-label=\"Play\"],button[aria-label=\"Oynat\"]');if(pb&&document.querySelector('video')?.paused)pb.click();}catch(e){}}setTimeout(go,650);setTimeout(go,1700);setTimeout(go,3000);})();";
			try {
				view.evaluateJavascript(js, null);
			} catch (Throwable ignored) {
			}
		}

		private void startSyncPoller() {
			stopSyncPoller();
			syncAlive = true;
			syncThread = new Thread(() -> {
				while (syncAlive) {
					try {
						String curUrl = currentWebUrl != null ? currentWebUrl : KRAL_URL;
						String encUrl = URLEncoder.encode(curUrl, "UTF-8");
						String pollUrl = KRAL_BASE + "/api/sync/poll?client=aa&since=" + lastHostSyncSeq + "&url=" + encUrl;
						HttpURLConnection conn = (HttpURLConnection) new URL(pollUrl).openConnection();
						conn.setConnectTimeout(1200);
						conn.setReadTimeout(1500);
						conn.setRequestMethod("GET");
						if (conn.getResponseCode() == 200) {
							StringBuilder sb = new StringBuilder();
							try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
								String line;
								while ((line = br.readLine()) != null) sb.append(line);
							}
							JSONObject res = new JSONObject(sb.toString());
							long latestSeq = res.optLong("seq", lastHostSyncSeq);
							if (lastHostSyncSeq < 0L) {
								lastHostSyncSeq = latestSeq;
							} else {
								JSONArray events = res.optJSONArray("events");
								boolean onCockpit = curUrl.startsWith(KRAL_BASE);
								if (events != null && events.length() > 0 && !onCockpit) {
									for (int i = 0; i < events.length(); i++) {
										JSONObject ev = events.optJSONObject(i);
										if (ev == null) continue;
										long evSeq = ev.optLong("seq", 0L);
										if (evSeq > lastHostSyncSeq) lastHostSyncSeq = evSeq;
										String kind = ev.optString("kind", "");
										JSONObject payload = ev.optJSONObject("payload");
										if ("ext_url".equals(kind) && payload != null) {
											String targetUrl = payload.optString("url", "");
											boolean autoPlay = payload.optBoolean("autoPlay", true);
											if (!targetUrl.isEmpty() && !targetUrl.equals(curUrl)) {
												mainHandler.post(() -> {
													exitCustomView();
													pendingAutoPlay = autoPlay;
													loadUrlSafe(targetUrl);
												});
											}
										} else if ("return_cockpit".equals(kind)) {
											mainHandler.post(() -> {
												exitCustomView();
												loadUrlSafe(KRAL_URL);
											});
										} else if ("tv_play".equals(kind) || "yt_play".equals(kind) ||
												"local_video".equals(kind) || "obd_cmd".equals(kind) ||
												"media_stop".equals(kind)) {
											final long replayId = evSeq;
											mainHandler.post(() -> {
												exitCustomView();
												loadUrlSafe(KRAL_URL + "&replay=" + replayId);
											});
											break;
										}
									}
								}
								if (latestSeq > lastHostSyncSeq) lastHostSyncSeq = latestSeq;
							}
						}
						conn.disconnect();
					} catch (Throwable ignored) {
					}
					try {
						Thread.sleep(900L);
					} catch (InterruptedException e) {
						break;
					}
				}
			}, "KralAaSyncPoller");
			syncThread.setDaemon(true);
			syncThread.start();
		}

		private void stopSyncPoller() {
			syncAlive = false;
			if (syncThread != null) {
				try {
					syncThread.interrupt();
				} catch (Throwable ignored) {
				}
				syncThread = null;
			}
		}

		private void exitCustomView() {
			if (customView == null) return;
			try {
				fullScreenContainer.removeView(customView);
				fullScreenContainer.setVisibility(View.GONE);
				webView.setVisibility(View.VISIBLE);
				if (customViewCallback != null) customViewCallback.onCustomViewHidden();
			} catch (Throwable ignored) {
			}
			customView = null;
			customViewCallback = null;
		}

		private void injectAaPerfCss(WebView view) {
			if (view == null) return;
			try {
				view.evaluateJavascript(
						"(function(){" +
								"if(location.hostname!=='127.0.0.1'||document.getElementById('kral-aa-perf'))return;" +
								"var s=document.createElement('style');s.id='kral-aa-perf';" +
								"s.textContent='*,*::before,*::after{backdrop-filter:none!important;-webkit-backdrop-filter:none!important;}body{-webkit-tap-highlight-color:transparent;}';" +
								"(document.head||document.documentElement).appendChild(s);" +
								"})()",
						null
				);
			} catch (Throwable ignored) {
			}
		}

		@Nullable
		View getTouchTarget() {
			if ((customView != null) && (fullScreenContainer != null) &&
					(fullScreenContainer.getVisibility() == View.VISIBLE)) {
				return fullScreenContainer;
			}
			return webView;
		}

		void resumeWeb() {
			if (webView == null) return;
			try {
				webView.onResume();
				webView.resumeTimers();
				String u = webView.getUrl();
				if ((u == null) || u.isEmpty() || u.startsWith("chrome-error")) {
					wakeKralBridge();
					loadUrlSafe(KRAL_URL);
				} else {
					currentWebUrl = u;
					injectAaPerfCss(webView);
				}
			} catch (Throwable ignored) {
			}
		}

		void goHome() {
			exitCustomView();
			if (webView == null) return;
			String cur = webView.getUrl();
			if ((cur != null) && cur.startsWith(KRAL_BASE)) {
				webView.evaluateJavascript("if(typeof window.kralGoHomeFromHost==='function')window.kralGoHomeFromHost();", null);
			} else {
				loadUrlSafe(KRAL_URL);
			}
		}

		void goBack() {
			if (customView != null) {
				exitCustomView();
				return;
			}
			if (webView == null) return;
			String cur = webView.getUrl();
			if ((cur != null) && cur.startsWith(KRAL_BASE)) {
				webView.evaluateJavascript(
						"(function(){return (typeof window.kokpitBack==='function' && window.kokpitBack())?'1':'0';})()",
						res -> {
							if (!"\"1\"".equals(res) && (webView != null)) {
								if (webView.canGoBack()) webView.goBack();
							}
						}
				);
			} else if (webView.canGoBack()) {
				webView.goBack();
			} else {
				loadUrlSafe(KRAL_URL);
			}
		}

		void destroyWeb() {
			stopSyncPoller();
			exitCustomView();
			if (webView != null) {
				try {
					webView.stopLoading();
					webView.destroy();
				} catch (Throwable ignored) {
				}
				webView = null;
			}
		}
	}
}
