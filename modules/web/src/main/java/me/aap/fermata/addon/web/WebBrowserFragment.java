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
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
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
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
	private static final String KRAL_EXT_STATE_URL = "http://127.0.0.1:8765/api/ext/state?src=aa";
	private boolean fullScreenOnResume;
	private final Handler kralHandler = new Handler(Looper.getMainLooper());
	private final ExecutorService kralPostExec = Executors.newSingleThreadExecutor();
	private View kralHomeBtn;
	private FermataWebView kralWebView;
	private FermataWebView kralExtWebView;
	private FermataChromeClient kralExtChromeClient;
	private boolean kralFullscreen;
	private boolean kralExtVisible;
	private boolean kralExtBgActive;
	private boolean kralPageLoadedOnce;
	private boolean kralDestroyed;
	private int kralLastVolPct = -1;
	private String kralCurExtUrl = "";
	private String kralLastExtMediaJson = "{\"active\":false}";
	private GestureDetector kralFsDetector;
	private final Runnable kralHomeHideTask = () -> {
		if (kralFullscreen && kralHomeBtn != null) {
			kralHomeBtn.animate().alpha(0f).setDuration(220).withEndAction(() -> {
				if (kralFullscreen && kralHomeBtn != null) kralHomeBtn.setVisibility(View.GONE);
				if (kralHomeBtn != null) kralHomeBtn.setAlpha(1f);
			}).start();
		}
	};

	private static boolean isKralLocalUrl(String url) {
		if (url == null || url.isEmpty() || "about:blank".equals(url)) return true;
		String low = url.toLowerCase();
		return low.startsWith("http://127.0.0.1:8765") || low.startsWith("https://127.0.0.1:8765");
	}

	private void postExtMediaToBridge(String jsonStr) {
		if (jsonStr == null || jsonStr.isEmpty()) return;
		final byte[] body = jsonStr.getBytes(StandardCharsets.UTF_8);
		try {
			kralPostExec.execute(() -> {
				HttpURLConnection conn = null;
				try {
					conn = (HttpURLConnection) new URL(KRAL_EXT_STATE_URL).openConnection();
					conn.setRequestMethod("POST");
					conn.setConnectTimeout(1500);
					conn.setReadTimeout(1500);
					conn.setDoOutput(true);
					conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
					try (OutputStream os = conn.getOutputStream()) {
						os.write(body);
						os.flush();
					}
					conn.getResponseCode();
				} catch (Throwable ignored) {
				} finally {
					if (conn != null) conn.disconnect();
				}
			});
		} catch (Throwable ignored) {}
	}

	private int readSystemVolPct(Context ctx) {
		try {
			AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
			if (am == null) return -1;
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am.isStreamMute(AudioManager.STREAM_MUSIC)) return 0;
			int maxV = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
			int curV = am.getStreamVolume(AudioManager.STREAM_MUSIC);
			return Math.max(0, Math.min(100, (int) Math.round((curV * 100.0) / maxV)));
		} catch (Throwable ignored) {
			return -1;
		}
	}

	private final Runnable kralVolPoller = new Runnable() {
		@Override
		public void run() {
			if (kralDestroyed) return;
			Context c = getContext();
			if (c != null) {
				int pct = readSystemVolPct(c);
				if (pct >= 0 && pct != kralLastVolPct) {
					applyExtVolumePct(pct);
					if (kralWebView != null && kralPageLoadedOnce) {
						try {
							kralWebView.evaluateJavascript("if(window.applyRemoteVolume)window.applyRemoteVolume(" + pct + ");", null);
						} catch (Throwable ignored) {}
					}
				}
			}
			kralHandler.postDelayed(this, 250L);
		}
	};

	private void applyExtVolumePct(int pct) {
		final int clamped = Math.max(0, Math.min(100, pct));
		kralLastVolPct = clamped;
		final String volStr = String.valueOf(clamped / 100.0);
		final String muteStr = (clamped == 0) ? "true" : "false";
		kralHandler.post(() -> {
			if (kralDestroyed || kralExtWebView == null) return;
			try {
				kralExtWebView.evaluateJavascript(
						"(function(){try{window.__kralExtVol=" + volStr + ";window.__kralExtVolPct=" + clamped + ";window.__kralExtMuted=" + muteStr + ";" +
								"document.querySelectorAll('video,audio').forEach(function(e){try{e.volume=window.__kralExtVol;e.muted=window.__kralExtMuted;}catch(ex){}});" +
								"var mp=document.getElementById('movie_player');if(mp){try{if(typeof mp.setVolume==='function')mp.setVolume(window.__kralExtVolPct);if(window.__kralExtMuted&&typeof mp.mute==='function')mp.mute();else if(!window.__kralExtMuted&&typeof mp.unMute==='function')mp.unMute();}catch(ex){}}" +
								"var pb=document.querySelector('ytmusic-player-bar');if(pb&&pb.playerApi){try{if(typeof pb.playerApi.setVolume==='function')pb.playerApi.setVolume(window.__kralExtVolPct);if(window.__kralExtMuted&&typeof pb.playerApi.mute==='function')pb.playerApi.mute();else if(!window.__kralExtMuted&&typeof pb.playerApi.unMute==='function')pb.playerApi.unMute();}catch(ex){}}" +
								"}catch(e){}})();",
						null);
			} catch (Throwable ignored) {}
		});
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

	/** Exposed as window.AndroidHost on the KRAL dashboard WebView (AA mode, isPhoneApp=false). */
	private final class KralAndroidHostBridge {
		@JavascriptInterface
		public boolean isPhoneApp() {
			return false;
		}

		@JavascriptInterface
		public void openExternalWeb(String url) {
			if (url == null || url.isEmpty()) return;
			showExtWebUrl(url);
		}

		@JavascriptInterface
		public void openExternalWebBg(String url) {
			if (url == null || url.isEmpty()) return;
			loadExtWebBg(url);
		}

		@JavascriptInterface
		public void openExternalWebFs(String url) {
			if (url == null || url.isEmpty()) return;
			showExtWebUrl(url, true);
		}

		@JavascriptInterface
		public void extMediaControl(String cmd) {
			if (cmd == null) return;
			controlExtMedia(cmd);
		}

		@JavascriptInterface
		public void setExtVolume(int pct) {
			applyExtVolumePct(pct);
		}

		@JavascriptInterface
		public void hideExtToBg() {
			WebBrowserFragment.this.hideExtToBg();
		}

		@JavascriptInterface
		public void stopExtBgMedia() {
			WebBrowserFragment.this.stopExtBgMedia();
		}

		@JavascriptInterface
		public String getExtBgMediaJson() {
			return kralLastExtMediaJson;
		}

		@JavascriptInterface
		public void openUrlInBrowser(String url) {
			if (url == null || url.isEmpty()) return;
			final String target = (url.startsWith("http://") || url.startsWith("https://")) ? url : "https://" + url;
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx != null) {
					try {
						Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
						i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
						ctx.startActivity(i);
						return;
					} catch (Throwable ignored) {}
				}
				showExtWebUrl(target);
			});
		}

		@JavascriptInterface
		public void openNavigationUri(String primaryUri, String fallbackUri, String webUri, String pkg) {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx != null) {
					java.util.List<Intent> tries = new java.util.ArrayList<>();
					if (primaryUri != null && !primaryUri.isEmpty()) {
						Uri pUri = Uri.parse(primaryUri);
						if (pkg != null && !pkg.isEmpty()) {
							Intent ip = new Intent(Intent.ACTION_VIEW, pUri);
							ip.setPackage(pkg);
							ip.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
							tries.add(ip);
						}
						Intent ip2 = new Intent(Intent.ACTION_VIEW, pUri);
						ip2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
						tries.add(ip2);
					}
					if (fallbackUri != null && !fallbackUri.isEmpty()) {
						Uri fUri = Uri.parse(fallbackUri);
						if (pkg != null && !pkg.isEmpty()) {
							Intent if1 = new Intent(Intent.ACTION_VIEW, fUri);
							if1.setPackage(pkg);
							if1.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
							tries.add(if1);
						}
						Intent if2 = new Intent(Intent.ACTION_VIEW, fUri);
						if2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
						tries.add(if2);
					}
					for (Intent intent : tries) {
						try {
							ctx.startActivity(intent);
							return;
						} catch (Throwable ignored) {}
					}
					if (webUri != null && !webUri.isEmpty()) {
						try {
							Intent iw = new Intent(Intent.ACTION_VIEW, Uri.parse(webUri));
							iw.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
							ctx.startActivity(iw);
							return;
						} catch (Throwable ignored) {}
					}
				}
				if (webUri != null && !webUri.isEmpty()) {
					showExtWebUrl(webUri);
				} else if (ctx != null) {
					try { android.widget.Toast.makeText(ctx, "Harita uygulaması bulunamadı", android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
				}
			});
		}

		private void safeLaunch(Intent intent, String failMsg) {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null || intent == null) return;
				try {
					intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
					ctx.startActivity(intent);
				} catch (Throwable ignored) {
					try { android.widget.Toast.makeText(ctx, failMsg, android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored2) {}
				}
			});
		}

		@JavascriptInterface
		public void copyText(String txt) {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null || txt == null) return;
				try {
					android.content.ClipboardManager cm = (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
					if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("KRAL", txt));
					android.widget.Toast.makeText(ctx, "Kopyalandı ✓", android.widget.Toast.LENGTH_SHORT).show();
				} catch (Throwable ignored) {}
			});
		}

		@JavascriptInterface
		public void shareText(String txt) {
			if (txt == null) return;
			Intent send = new Intent(Intent.ACTION_SEND);
			send.setType("text/plain");
			send.putExtra(Intent.EXTRA_TEXT, txt);
			safeLaunch(Intent.createChooser(send, "Raporu Paylaş"), "Paylaşım açılamadı");
		}

		@JavascriptInterface
		public void startVoice() {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null) return;
				try {
					Intent i = new Intent("ACTION_START_VOICE");
					i.setClassName("com.otokokpit.bridge", "com.otokokpit.bridge.BridgeService");
					if (VERSION.SDK_INT >= VERSION_CODES.O) ctx.startForegroundService(i);
					else ctx.startService(i);
				} catch (Throwable ignored) {
					try { android.widget.Toast.makeText(ctx, "Sesli asistan başlatılamadı", android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored2) {}
				}
			});
		}

		@JavascriptInterface
		public void triggerKral() {
			startVoice();
		}

		@JavascriptInterface
		public void openDevSettings() {
			safeLaunch(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), "Geliştirici seçenekleri açılamadı");
		}

		@JavascriptInterface
		public void openWirelessDebuggingSettings() {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null) return;
				try {
					Intent i = new Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS");
					i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
					ctx.startActivity(i);
				} catch (Throwable ignored) {
					try {
						Intent i2 = new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
						i2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
						ctx.startActivity(i2);
					} catch (Throwable ignored2) {
						try { android.widget.Toast.makeText(ctx, "Geliştirici seçeneklerini manuel açın", android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored3) {}
					}
				}
			});
		}

		@JavascriptInterface
		public void openBluetoothSettings() {
			safeLaunch(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS), "Bluetooth ayarları açılamadı");
		}

		@JavascriptInterface
		public void openShizuku() {
			launchAppPkg("moe.shizuku.privileged.api");
		}

		@JavascriptInterface
		public void openKingInstaller() {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null) return;
				String[] pkgs = new String[] { "com.kinginstaller.app", "com.github.kinginstaller", "com.kinginstaller" };
				for (String p : pkgs) {
					try {
						Intent i = ctx.getPackageManager().getLaunchIntentForPackage(p);
						if (i != null) {
							i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
							ctx.startActivity(i);
							return;
						}
					} catch (Throwable ignored) {}
				}
				try { android.widget.Toast.makeText(ctx, "KingInstaller yüklü değil", android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
			});
		}

		@JavascriptInterface
		public void startSelfRepair() {
			Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
			i.setData(Uri.parse("package:com.otokokpit.bridge"));
			safeLaunch(i, "Uygulama ayarları açılamadı");
		}

		@JavascriptInterface
		public void openAndroidAutoSettings() {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null) return;
				try {
					Intent aa = ctx.getPackageManager().getLaunchIntentForPackage("com.google.android.projection.gearhead");
					if (aa != null) {
						aa.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
						ctx.startActivity(aa);
						return;
					}
				} catch (Throwable ignored) {}
				try {
					Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:com.otokokpit.bridge"));
					i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
					ctx.startActivity(i);
				} catch (Throwable ignored) {}
			});
		}

		@JavascriptInterface
		public void openOverlaySettings() {
			Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:com.otokokpit.bridge"));
			safeLaunch(i, "Üstte gösterme ayarı açılamadı");
		}

		@JavascriptInterface
		public void openBatterySettings() {
			safeLaunch(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), "Pil ayarları açılamadı");
		}

		@JavascriptInterface
		public void openNotificationSettings() {
			Intent i = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
			i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, "com.otokokpit.bridge");
			safeLaunch(i, "Bildirim ayarları açılamadı");
		}

		@JavascriptInterface
		public void launchAppPkg(String pkg) {
			if (pkg == null || pkg.isEmpty()) return;
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null) return;
				try {
					Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
					if (i != null) {
						i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
						ctx.startActivity(i);
					} else {
						android.widget.Toast.makeText(ctx, "Uygulama bulunamadı", android.widget.Toast.LENGTH_SHORT).show();
					}
				} catch (Throwable ignored) {
					try { android.widget.Toast.makeText(ctx, "Uygulama açılamadı", android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored2) {}
				}
			});
		}

		@JavascriptInterface
		public void openApp(String pkg) {
			launchAppPkg(pkg);
		}

		private void pushUpdateState(JSONObject state) {
			final String json = state.toString();
			kralHandler.post(() -> {
				if (kralDestroyed || kralWebView == null) return;
				try {
					kralWebView.evaluateJavascript("if(window.onUpdateState){try{window.onUpdateState(" + json + ");}catch(e){}}", null);
				} catch (Throwable ignored) {}
			});
		}

		@JavascriptInterface
		public String getAppVersionJson() {
			Context ctx = getContext();
			return (ctx != null) ? KralUpdateHelper.getVersionJson(ctx) : "{\"appName\":\"KRAL Tam Ekran\",\"autoInstall\":false}";
		}

		@JavascriptInterface
		public String getUpdateDownloadDirLabel() {
			Context ctx = getContext();
			return (ctx != null) ? KralUpdateHelper.getSavedDirLabel(ctx) : KralUpdateHelper.DEFAULT_DIR_LABEL;
		}

		@JavascriptInterface
		public void pickUpdateDownloadDir() {
			kralHandler.post(() -> {
				Context ctx = getContext();
				if (ctx == null) return;
				try {
					MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> {
						Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
						i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
								Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
								Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION |
								Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
						a.startActivityForResult(() -> i).onCompletion((data, err) -> {
							if (err != null || data == null || data.getData() == null) return;
							Uri uri = data.getData();
							Context c = getContext();
							if (c == null) return;
							String label = KralUpdateHelper.savePickedTreeUri(c, uri);
							try { android.widget.Toast.makeText(c, "İndirme klasörü: " + label, android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
							try {
								pushUpdateState(new JSONObject()
										.put("phase", "dir_changed")
										.put("dirLabel", label)
										.put("hasCustomDir", true)
										.put("msg", "İndirme konumu kaydedildi: " + label));
							} catch (Throwable ignored) {}
						});
					});
				} catch (Throwable ignored) {
					try { android.widget.Toast.makeText(ctx, "Dosya yöneticisi bu ekranda açılamadı", android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable ignored2) {}
				}
			});
		}

		@JavascriptInterface
		public void clearUpdateDownloadDir() {
			Context ctx = getContext();
			if (ctx == null) return;
			KralUpdateHelper.clearSavedDir(ctx);
			try {
				pushUpdateState(new JSONObject()
						.put("phase", "dir_changed")
						.put("dirLabel", KralUpdateHelper.DEFAULT_DIR_LABEL)
						.put("hasCustomDir", false)
						.put("msg", "İndirme konumu varsayılana döndürüldü: " + KralUpdateHelper.DEFAULT_DIR_LABEL));
			} catch (Throwable ignored) {}
		}

		@JavascriptInterface
		public void checkAndDownloadUpdate() {
			Context ctx = getContext();
			if (ctx == null) return;
			KralUpdateHelper.checkAndDownloadOnly(ctx.getApplicationContext(), false, this::pushUpdateState);
		}

		@JavascriptInterface
		public void forceDownloadUpdate() {
			Context ctx = getContext();
			if (ctx == null) return;
			KralUpdateHelper.checkAndDownloadOnly(ctx.getApplicationContext(), true, this::pushUpdateState);
		}
	}

	/** Exposed as window.KralHost on the background YouTube/YT Music WebView. */
	private final class KralJsBridge {
		@JavascriptInterface
		public void reportMedia(String jsonStr) {
			if (kralDestroyed || jsonStr == null || jsonStr.isEmpty()) return;
			try {
				JSONObject obj = new JSONObject(jsonStr);
				boolean active = obj.optBoolean("active", false);
				boolean playing = obj.optBoolean("playing", false);
				String u = obj.optString("url", "");
				if (u.startsWith("http")) kralCurExtUrl = u;
				kralExtBgActive = active && (playing || u.contains("youtube.com") || u.contains("youtu.be") || u.contains("spotify.com"));
				kralLastExtMediaJson = obj.toString();
				postExtMediaToBridge(kralLastExtMediaJson);
				kralHandler.post(WebBrowserFragment.this::pushExtMediaToKokpit);
			} catch (Throwable ignored) {}
		}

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

	private void pushExtMediaToKokpit() {
		if (kralDestroyed || kralWebView == null || !kralPageLoadedOnce) return;
		try {
			kralWebView.evaluateJavascript("if(window.onExtBgMedia){try{window.onExtBgMedia(" + kralLastExtMediaJson + ");}catch(e){}}", null);
		} catch (Throwable ignored) {}
	}

	private void notifyKokpitExtState(boolean visible, boolean goHome) {
		if (kralDestroyed || kralWebView == null || !kralPageLoadedOnce) return;
		final String js = "(function(){try{window.__kralExtVisible=" + (visible ? "true" : "false") + ";" +
				(goHome ? "if(typeof window.kralGoHomeFromHost==='function')window.kralGoHomeFromHost(true);" : "") +
				"if(typeof window._resetIdleToSpeedo==='function')window._resetIdleToSpeedo();" +
				"}catch(e){}})();";
		try {
			kralWebView.evaluateJavascript(js, null);
		} catch (Throwable ignored) {}
	}

	private void loadExtWebBg(String url) {
		if (url == null || url.isEmpty()) return;
		final String target = (url.startsWith("http://") || url.startsWith("https://")) ? url : "https://" + url;
		kralHandler.post(() -> {
			if (kralDestroyed || kralExtWebView == null) return;
			try {
				kralExtVisible = false;
				notifyKokpitExtState(false, false);
				String cur = kralExtWebView.getUrl() != null ? kralExtWebView.getUrl() : "";
				String curHost = "";
				String tgtHost = "";
				try {
					curHost = Uri.parse(cur).getHost() != null ? Uri.parse(cur).getHost().toLowerCase() : "";
					tgtHost = Uri.parse(target).getHost() != null ? Uri.parse(target).getHost().toLowerCase() : "";
				} catch (Throwable ignored) {}
				boolean isSameRootHome = !curHost.isEmpty() && curHost.equals(tgtHost) &&
						("https://music.youtube.com".equals(target) || "https://music.youtube.com/".equals(target) ||
								"https://m.youtube.com".equals(target) || "https://m.youtube.com/".equals(target));
				if (!isSameRootHome && !cur.equals(target)) {
					kralCurExtUrl = target;
					kralExtWebView.evaluateJavascript("window.__kralAutoPlayUrl='';window.__kralLastPayload='';", null);
					kralExtWebView.loadUrl(target);
					kralHandler.postDelayed(() -> {
						if (!kralDestroyed && kralExtWebView != null) {
							injectExtEarlyHook(kralExtWebView);
							injectExtBackgroundAndGestures(kralExtWebView, target);
						}
					}, 900L);
				} else if (cur.startsWith("http")) {
					kralCurExtUrl = cur;
				}
				kralExtWebView.setVisibility(View.INVISIBLE);
				if (kralWebView != null) kralWebView.bringToFront();
				if (kralHomeBtn != null) kralHomeBtn.setVisibility(View.GONE);
				kralExtWebView.onResume();
				kralExtWebView.resumeTimers();
				if (kralLastVolPct >= 0) applyExtVolumePct(kralLastVolPct);
			} catch (Throwable ignored) {}
		});
	}

	private void showExtWebUrl(String url) {
		showExtWebUrl(url, false);
	}

	private void showExtWebUrl(String url, boolean tryFullscreen) {
		if (url == null || url.isEmpty()) return;
		final String target = (url.startsWith("http://") || url.startsWith("https://")) ? url : "https://" + url;
		kralHandler.post(() -> {
			if (kralDestroyed || kralExtWebView == null) return;
			try {
				String low = target.toLowerCase();
				if (kralFullscreen && !tryFullscreen && !low.contains("/watch") && !low.contains("/shorts/") && !low.contains("/live/")) {
					exitKralFullscreen();
				}
				if (!kralFullscreen && kralExtChromeClient != null) {
					ViewGroup fsView = kralExtChromeClient.getFullScreenView();
					if (fsView != null && fsView.getVisibility() == View.VISIBLE && !kralExtChromeClient.isFullScreen()) {
						fsView.setVisibility(View.GONE);
					}
				}
				kralExtVisible = true;
				notifyKokpitExtState(true, false);
				String cur = kralExtWebView.getUrl() != null ? kralExtWebView.getUrl() : "";
				String curHost = "";
				String tgtHost = "";
				try {
					curHost = Uri.parse(cur).getHost() != null ? Uri.parse(cur).getHost().toLowerCase() : "";
					tgtHost = Uri.parse(target).getHost() != null ? Uri.parse(target).getHost().toLowerCase() : "";
				} catch (Throwable ignored) {}
				boolean isSameRootHome = !curHost.isEmpty() && curHost.equals(tgtHost) &&
						("https://music.youtube.com".equals(target) || "https://music.youtube.com/".equals(target) ||
								"https://m.youtube.com".equals(target) || "https://m.youtube.com/".equals(target));
				if (!isSameRootHome && !cur.equals(target)) {
					kralCurExtUrl = target;
					kralExtWebView.evaluateJavascript("window.__kralAutoPlayUrl='';window.__kralLastPayload='';", null);
					kralExtWebView.loadUrl(target);
					kralHandler.postDelayed(() -> {
						if (!kralDestroyed && kralExtWebView != null) {
							injectExtEarlyHook(kralExtWebView);
							injectExtBackgroundAndGestures(kralExtWebView, target);
						}
					}, 900L);
				} else if (cur.startsWith("http")) {
					kralCurExtUrl = cur;
				}
				kralExtWebView.setVisibility(View.VISIBLE);
				kralExtWebView.bringToFront();
				kralExtWebView.requestLayout();
				kralExtWebView.invalidate();
				if (kralExtWebView.getParent() instanceof View parentView) {
					parentView.requestLayout();
				}
				updateKralHomeVisibility();
				kralExtWebView.onResume();
				kralExtWebView.resumeTimers();
				if (kralLastVolPct >= 0) applyExtVolumePct(kralLastVolPct);
				if (tryFullscreen) {
					kralHandler.postDelayed(() -> {
						if (kralDestroyed || !kralExtVisible || kralExtWebView == null) return;
						try {
							kralExtWebView.evaluateJavascript(
									"(function(){try{if(document.fullscreenElement||document.webkitFullscreenElement)return;" +
											"var p=document.getElementById('movie_player')||document.querySelector('.html5-video-player,#player-container-id,video');" +
											"if(p){if(typeof p.requestFullscreen==='function'){p.requestFullscreen().catch(function(){});return;}else if(typeof p.webkitRequestFullscreen==='function'){p.webkitRequestFullscreen();return;}}" +
											"var b=document.querySelector('button.fullscreen-icon,button[aria-label*=\"Tam ekran\"],button[aria-label*=\"Full screen\"],.ytp-fullscreen-button');" +
											"if(b)b.click();}catch(e){}})();",
									null);
						} catch (Throwable ignored) {}
					}, 650L);
				}
			} catch (Throwable ignored) {}
		});
	}

	private void hideExtToBg() {
		hideExtToBg(false);
	}

	private void hideExtToBg(boolean goHome) {
		kralHandler.post(() -> {
			kralHandler.removeCallbacks(kralHomeHideTask);
			if (kralFullscreen) exitKralFullscreen();
			kralExtVisible = false;
			if (kralHomeBtn != null) kralHomeBtn.setVisibility(View.GONE);
			if (kralExtWebView != null) kralExtWebView.setVisibility(View.INVISIBLE);
			if (kralWebView != null) kralWebView.bringToFront();
			if (kralExtBgActive && kralExtWebView != null) {
				try {
					kralExtWebView.onResume();
					kralExtWebView.resumeTimers();
				} catch (Throwable ignored) {}
			}
			notifyKokpitExtState(false, goHome);
			pushExtMediaToKokpit();
		});
	}

	private void stopExtBgMedia() {
		kralHandler.post(() -> {
			kralHandler.removeCallbacks(kralHomeHideTask);
			if (kralFullscreen) exitKralFullscreen();
			kralExtBgActive = false;
			kralExtVisible = false;
			kralLastExtMediaJson = "{\"active\":false}";
			kralCurExtUrl = "";
			if (kralHomeBtn != null) kralHomeBtn.setVisibility(View.GONE);
			if (kralExtWebView != null) {
				kralExtWebView.setVisibility(View.INVISIBLE);
				try {
					kralExtWebView.evaluateJavascript(
							"(function(){try{window.__kralExtKeepUntil=0;window.__kralLastGood=null;document.querySelectorAll('video,audio').forEach(function(el){el.pause();});window.__kralLastPayload='';}catch(e){}})();",
							null);
					kralExtWebView.loadUrl("about:blank");
				} catch (Throwable ignored) {}
			}
			if (kralWebView != null) kralWebView.bringToFront();
			notifyKokpitExtState(false, false);
			postExtMediaToBridge("{\"active\":false}");
			pushExtMediaToKokpit();
		});
	}

	private void controlExtMedia(String cmd) {
		if (kralDestroyed || kralExtWebView == null) return;
		if ("reopen".equals(cmd)) {
			kralHandler.post(() -> {
				String u = kralExtWebView.getUrl() != null ? kralExtWebView.getUrl() : "";
				if (kralCurExtUrl.startsWith("http") || u.startsWith("http")) {
					kralExtVisible = true;
					notifyKokpitExtState(true, false);
					kralExtWebView.setVisibility(View.VISIBLE);
					kralExtWebView.bringToFront();
					updateKralHomeVisibility();
					kralExtWebView.onResume();
					kralExtWebView.resumeTimers();
					if (kralLastVolPct >= 0) applyExtVolumePct(kralLastVolPct);
				}
			});
			return;
		}
		if ("exit_fs".equals(cmd)) {
			kralHandler.post(() -> {
				if (kralFullscreen || (kralExtChromeClient != null && kralExtChromeClient.isFullScreen())) {
					exitKralFullscreen();
				}
			});
			return;
		}
		if ("hide".equals(cmd)) {
			hideExtToBg();
			return;
		}
		if ("stop".equals(cmd)) {
			stopExtBgMedia();
			return;
		}
		if ("pause".equals(cmd)) {
			String js = "(function(){try{" +
					"window.__kralExtKeepUntil=0;" +
					"var ms=window.__kralMsHandlers||{};" +
					"var els=Array.prototype.slice.call(document.querySelectorAll('video,audio'));" +
					"var v=els.find(function(e){return !e.paused&&!e.ended&&(e.currentSrc||e.readyState>=2);})||els.find(function(e){return !!(e.currentSrc||e.src)&&e.readyState>=1;})||els[0]||null;" +
					"if(v&&!v.paused){if(typeof ms.pause==='function'){try{ms.pause();return;}catch(e){}}v.pause();return;}" +
					"var btn=document.querySelector('#play-pause-button[aria-label*=\"Duraklat\" i],#play-pause-button[aria-label*=\"Pause\" i],button[aria-label*=\"Duraklat\" i],button[aria-label*=\"Pause\" i]');" +
					"if(btn)btn.click();" +
					"}catch(e){}})();";
			kralHandler.post(() -> {
				try { kralExtWebView.evaluateJavascript(js, null); } catch (Throwable ignored) {}
			});
			return;
		}
		if ("play".equals(cmd)) {
			String js = "(function(){try{" +
					"window.__kralExtKeepUntil=Date.now()+3500;" +
					"var ms=window.__kralMsHandlers||{};" +
					"var els=Array.prototype.slice.call(document.querySelectorAll('video,audio'));" +
					"var v=els.find(function(e){return !!(e.currentSrc||e.src)&&e.readyState>=1;})||els[0]||null;" +
					"if(v&&v.paused){if(typeof ms.play==='function'){try{ms.play();return;}catch(e){}}v.play().catch(function(){});return;}" +
					"var btn=document.querySelector('#play-pause-button[aria-label*=\"Oynat\" i],#play-pause-button[aria-label*=\"Play\" i],button[aria-label*=\"Oynat\" i],button[aria-label*=\"Play\" i]');" +
					"if(btn)btn.click();" +
					"}catch(e){}})();";
			kralHandler.post(() -> {
				try { kralExtWebView.evaluateJavascript(js, null); } catch (Throwable ignored) {}
			});
			return;
		}
		if ("toggle".equals(cmd)) {
			String js = "(function(){try{" +
					"window.__kralExtKeepUntil=Date.now()+3500;" +
					"var els=Array.prototype.slice.call(document.querySelectorAll('video,audio'));" +
					"var v=els.find(function(e){return !e.paused&&!e.ended&&(e.currentSrc||e.readyState>=2);})||els.find(function(e){return !!(e.currentSrc||e.src)&&e.readyState>=1;})||els[0]||null;" +
					"var ms=window.__kralMsHandlers||{};" +
					"if(v&&(v.currentSrc||v.readyState>=1)){" +
					"if(v.paused){if(typeof ms.play==='function'){try{ms.play();return;}catch(e){}}v.play().catch(function(){});}" +
					"else{if(typeof ms.pause==='function'){try{ms.pause();return;}catch(e){}}v.pause();}" +
					"return;}" +
					"var btn=document.querySelector('#play-pause-button,ytmusic-player-bar #play-pause-button,button[aria-label*=\"Oynat\"],button[aria-label*=\"Duraklat\"],button[aria-label*=\"Play\"],button[aria-label*=\"Pause\"]');" +
					"if(btn)btn.click();" +
					"}catch(e){}})();";
			kralHandler.post(() -> {
				try { kralExtWebView.evaluateJavascript(js, null); } catch (Throwable ignored) {}
			});
			return;
		}
		if ("next".equals(cmd) || "prev".equals(cmd)) {
			boolean isNext = "next".equals(cmd);
			String msAction = isNext ? "nexttrack" : "previoustrack";
			String pm = isNext ? "nextVideo" : "previousVideo";
			String sel = isNext
					? ".next-button,ytmusic-player-bar .next-button,button[aria-label*=\"Sonraki\"],button[aria-label*=\"Next\"]"
					: ".previous-button,ytmusic-player-bar .previous-button,button[aria-label*=\"Önceki\"],button[aria-label*=\"Previous\"]";
			String kc = isNext ? "N" : "P";
			int code = isNext ? 78 : 80;
			String js = "(function(){try{" +
					"window.__kralExtKeepUntil=Date.now()+4500;" +
					"var ms=window.__kralMsHandlers||{};" +
					"if(typeof ms." + msAction + "==='function'){ms." + msAction + "();return 'ms';}" +
					"var pb=document.querySelector('ytmusic-player-bar');" +
					"if(pb&&pb.playerApi&&typeof pb.playerApi." + pm + "==='function'){pb.playerApi." + pm + "();return 'pb';}" +
					"var mp=document.getElementById('movie_player');" +
					"if(mp&&typeof mp." + pm + "==='function'){mp." + pm + "();return 'mp';}" +
					"var btn=document.querySelector('" + sel + "');" +
					"if(btn&&!btn.disabled){btn.click();return 'btn';}" +
					"var app=document.querySelector('ytmusic-app')||document;" +
					"app.dispatchEvent(new KeyboardEvent('keydown',{key:'" + kc + "',code:'Key" + kc + "',keyCode:" + code + ",which:" + code + ",shiftKey:true,bubbles:true}));" +
					"}catch(e){}})();";
			kralHandler.post(() -> {
				try { kralExtWebView.evaluateJavascript(js, null); } catch (Throwable ignored) {}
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
		if (!kralExtVisible || isKralLocalUrl(kralCurExtUrl)) {
			kralHandler.removeCallbacks(kralHomeHideTask);
			kralHomeBtn.setVisibility(View.GONE);
			return;
		}
		positionKralHomeBtn(kralCurExtUrl, kralFullscreen);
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
		if (isFs && kralExtChromeClient != null) {
			ViewGroup fs = kralExtChromeClient.getFullScreenView();
			if (fs != null && fs.getVisibility() == View.VISIBLE) {
				fs.bringToFront();
				fs.requestLayout();
			}
		}
		if (kralExtWebView != null) {
			try { kralExtWebView.evaluateJavascript("window.__kralNativeFs=" + (isFs ? "true" : "false") + ";", null); } catch (Throwable ignored) {}
		}
		kralHandler.removeCallbacks(kralHomeHideTask);
		updateKralHomeVisibility();
	}

	private void showKralHomeTemporarily() {
		if (kralHomeBtn == null || !kralExtVisible) return;
		kralHandler.removeCallbacks(kralHomeHideTask);
		positionKralHomeBtn(kralCurExtUrl, true);
		kralHomeBtn.animate().cancel();
		kralHomeBtn.setAlpha(1f);
		kralHomeBtn.setVisibility(View.VISIBLE);
		kralHomeBtn.bringToFront();
		kralHandler.postDelayed(kralHomeHideTask, 5000L);
	}

	private void exitKralFullscreen() {
		kralHandler.removeCallbacks(kralHomeHideTask);
		if (kralExtChromeClient != null && kralExtChromeClient.isFullScreen()) {
			kralExtChromeClient.exitFullScreen();
		}
		if (kralExtWebView != null) {
			try {
				kralExtWebView.evaluateJavascript(
						"(function(){try{window.__kralNativeFs=false;window.__kralLastFsToggle=Date.now();window.__kralSpeedGuardUntil=Date.now()+2000;document.querySelectorAll('video').forEach(function(v){if(v&&v.playbackRate!==1)v.playbackRate=1;});if(Date.now()-(window.__kralLastExitClick||0)>600){var ex=document.querySelector('button[aria-label*=\"Tam ekrandan çık\"],button[aria-label*=\"Exit full screen\"],button[aria-label*=\"Küçült\"],button.fullscreen-icon[aria-pressed=\"true\"]');if(ex){window.__kralLastExitClick=Date.now();window.__kralSelfClick=true;try{ex.click();}finally{window.__kralSelfClick=false;}}}if(document.fullscreenElement&&document.exitFullscreen)document.exitFullscreen().catch(function(){});else if(document.webkitFullscreenElement&&document.webkitExitFullscreen)document.webkitExitFullscreen();}catch(e){}})();",
						null);
			} catch (Throwable ignored) {}
		}
		updateKralFullscreen(false);
	}

	private void injectExtEarlyHook(FermataWebView wv) {
		if (!BuildConfig.AUTO || wv == null) return;
		try {
			wv.evaluateJavascript(
					"(function(){try{if(window.__kralMsHooked)return;window.__kralMsHooked=true;window.__kralMsHandlers=window.__kralMsHandlers||{};if(navigator.mediaSession&&typeof navigator.mediaSession.setActionHandler==='function'){var orig=navigator.mediaSession.setActionHandler.bind(navigator.mediaSession);navigator.mediaSession.setActionHandler=function(a,h){try{if(typeof h==='function')window.__kralMsHandlers[a]=h;else delete window.__kralMsHandlers[a];}catch(e){}return orig(a,h);};}}catch(e){}})()",
					null);
		} catch (Throwable ignored) {}
	}

	private void injectExtBackgroundAndGestures(FermataWebView wv, String url) {
		if (!BuildConfig.AUTO || wv == null || url == null || isKralLocalUrl(url)) return;
		try {
			wv.evaluateJavascript(
					"(function(){try{" +
							"if(!window.__kralBgShim){window.__kralBgShim=true;" +
							"try{Object.defineProperty(document,'hidden',{configurable:true,get:function(){return false;}});}catch(e){}" +
							"try{Object.defineProperty(document,'visibilityState',{configurable:true,get:function(){return 'visible';}});}catch(e){}" +
							"try{Object.defineProperty(document,'webkitHidden',{configurable:true,get:function(){return false;}});}catch(e){}" +
							"try{Object.defineProperty(document,'webkitVisibilityState',{configurable:true,get:function(){return 'visible';}});}catch(e){}" +
							"var sv=function(ev){ev.stopImmediatePropagation();};" +
							"document.addEventListener('visibilitychange',sv,true);document.addEventListener('webkitvisibilitychange',sv,true);window.addEventListener('pagehide',sv,true);" +
							"window.addEventListener('beforeunload',function(ev){try{delete ev.returnValue;}catch(e){}},true);}" +
							"if(!window.__kralExtMon){window.__kralExtKeepUntil=0;window.__kralLastGood=null;" +
							"window.__kralExtMon=setInterval(function(){try{" +
							"var now=Date.now(),h=(location.hostname||'').toLowerCase(),p=location.pathname||'';" +
							"var isYtm=h.indexOf('music.youtube.com')>=0,isYt=!isYtm&&(h.indexOf('youtube.com')>=0||h.indexOf('youtu.be')>=0),isSp=h.indexOf('spotify.com')>=0;" +
							"var isMedia=isYtm||isYt||isSp;" +
							"var els=Array.prototype.slice.call(document.querySelectorAll('video,audio'));" +
							"if(typeof window.__kralExtVol==='number'){var vv=Math.max(0,Math.min(1,window.__kralExtVol)),vp=typeof window.__kralExtVolPct==='number'?window.__kralExtVolPct:Math.round(vv*100),mt=!!window.__kralExtMuted;els.forEach(function(e){try{if(Math.abs((e.volume||0)-vv)>0.02)e.volume=vv;if(e.muted!==mt)e.muted=mt;}catch(ex){}});var mpp=document.getElementById('movie_player');if(mpp){try{if(typeof mpp.setVolume==='function'&&Math.abs((mpp.getVolume?mpp.getVolume():vp)-vp)>2)mpp.setVolume(vp);if(mt&&typeof mpp.mute==='function')mpp.mute();else if(!mt&&typeof mpp.unMute==='function')mpp.unMute();}catch(ex){}}var pbb=document.querySelector('ytmusic-player-bar');if(pbb&&pbb.playerApi){try{if(typeof pbb.playerApi.setVolume==='function')pbb.playerApi.setVolume(vp);if(mt&&typeof pbb.playerApi.mute==='function')pbb.playerApi.mute();else if(!mt&&typeof pbb.playerApi.unMute==='function')pbb.playerApi.unMute();}catch(ex){}}}" +
							"var ae=els.find(function(e){return !e.paused&&!e.ended&&(e.currentSrc||e.readyState>=2);})||els.find(function(e){return !!(e.currentSrc||e.src)&&e.readyState>=1;})||null;" +
							"var md=(navigator.mediaSession&&navigator.mediaSession.metadata)||null;" +
							"var title=(md&&md.title)?String(md.title).trim():'';" +
							"var sub=(md&&md.artist)?String(md.artist).trim():((md&&md.album)?String(md.album).trim():'');" +
							"var art=(md&&md.artwork&&md.artwork.length)?(md.artwork[md.artwork.length-1].src||''):'';" +
							"if(!title){var t=String(document.title||'').replace(/\\s*[-–|•]\\s*(YouTube Music|YouTube|Spotify)\\s*$/i,'').trim();if(t&&!/^(YouTube Music|YouTube|Spotify|about:blank|loading\\.\\.\\.)$/i.test(t))title=t;}" +
							"var playing=!!(ae&&!ae.paused&&!ae.ended);" +
							"if(!playing&&navigator.mediaSession&&navigator.mediaSession.playbackState==='playing')playing=true;" +
							"if(isMedia&&p.indexOf('/watch')>=0&&window.__kralAutoPlayUrl!==location.href){var ap=document.querySelector('video,audio');if(ap&&ap.paused&&(ap.currentSrc||ap.readyState>=1)){window.__kralAutoPlayUrl=location.href;ap.play().catch(function(){});}}" +
							"if(playing&&isMedia)window.__kralExtKeepUntil=now+3500;" +
							"var gr=isMedia&&now<(window.__kralExtKeepUntil||0);" +
							"var ow=p.indexOf('/watch')>=0||p.indexOf('/shorts/')>=0||p.indexOf('/live/')>=0||!!ae;" +
							"var active=!!(h&&location.href!=='about:blank'&&(playing||(ow&&title)||gr));" +
							"var type=isYtm?'ytm':(isYt?'yt':(isSp?'spotify':'web'));" +
							"if(!sub)sub=isYtm?'YouTube Music':(isYt?'YouTube':(isSp?'Spotify':h));" +
							"if(title){window.__kralLastGood={title:title,sub:sub,art:art,type:type};}" +
							"else if(gr&&window.__kralLastGood){title=window.__kralLastGood.title;sub=window.__kralLastGood.sub;art=window.__kralLastGood.art||art;}" +
							"var pl=JSON.stringify({active:active,type:type,title:title||(isYtm?'YouTube Music':(isYt?'YouTube':h)),sub:sub,playing:playing||(gr&&!ae),url:location.href,art:art});" +
							"if(window.__kralLastPayload!==pl){window.__kralLastPayload=pl;if(window.KralHost&&window.KralHost.reportMedia)window.KralHost.reportMedia(pl);}" +
							"}catch(e){}},600);}" +
							"if(!window.__kralYtFsInit){window.__kralYtFsInit=true;" +
							"window.__kralSpeedGuardUntil=0;window.__kralDblSuppressUntil=0;window.__kralSelfClick=false;window.__kralNativeFs=false;window.__kralLastFsToggle=0;" +
							"var cs=function(){try{if(Date.now()>(window.__kralSpeedGuardUntil||0))return;document.querySelectorAll('video').forEach(function(v){if(v&&v.playbackRate&&v.playbackRate!==1)v.playbackRate=1;});}catch(e){}};" +
							"document.addEventListener('ratechange',cs,true);" +
							"var gs=function(){window.__kralSpeedGuardUntil=Date.now()+2000;cs();setTimeout(cs,120);setTimeout(cs,400);setTimeout(cs,850);};" +
							"var ck=function(el){if(!el)return false;try{window.__kralSelfClick=true;el.click();return true;}catch(e){return false;}finally{window.__kralSelfClick=false;}};" +
							"var vis=function(el){if(!el)return false;try{var r=el.getBoundingClientRect();return r.width>8&&r.height>8;}catch(e){return false;}};" +
							"var isFs=function(){return !!(document.fullscreenElement||document.webkitFullscreenElement||window.__kralNativeFs);};" +
							"var rep=function(){var df=!!(document.fullscreenElement||document.webkitFullscreenElement);window.__kralNativeFs=df;if(window.KralHost&&window.KralHost.onWebFullscreen)window.KralHost.onWebFullscreen(df);};" +
							"document.addEventListener('fullscreenchange',rep,true);document.addEventListener('webkitfullscreenchange',rep,true);" +
							"var lt=0,lx=0,ly=0,pd=false,sx=0,sy=0;" +
							"var isYt=function(){var h=(location.hostname||'').toLowerCase();return h.indexOf('youtube.com')>=0&&h.indexOf('music.youtube.com')<0;};" +
							"var onP=function(t,x,y){if(t&&t.closest&&t.closest('#movie_player,.html5-video-player,#player-container-id,.player-container,ytm-player,#player,video'))return true;var v=document.querySelector('video');if(v){var r=v.getBoundingClientRect();return r.width>120&&r.height>80&&x>=r.left&&x<=r.right&&y>=r.top&&y<=r.bottom;}return false;};" +
							"var en=function(){var nw=Date.now();if(nw-(window.__kralLastFsToggle||0)<650)return;window.__kralLastFsToggle=nw;gs();var p=document.getElementById('movie_player')||document.querySelector('.html5-video-player,#player-container-id,video');if(p){if(typeof p.requestFullscreen==='function'){try{var pr=p.requestFullscreen();if(pr&&typeof pr.catch==='function')pr.catch(function(){var b=document.querySelector('button.fullscreen-icon,button[aria-label*=\"Tam ekran\"],button[aria-label*=\"Full screen\"],.ytp-fullscreen-button');if(b)ck(b);});return;}catch(e){}}else if(typeof p.webkitRequestFullscreen==='function'){try{p.webkitRequestFullscreen();return;}catch(e){}}}var b=document.querySelector('button.fullscreen-icon,.fullscreen-icon,button[aria-label*=\"Tam ekran\"],button[aria-label*=\"Full screen\"],.ytp-fullscreen-button');if(b&&vis(b)){ck(b);return;}var v=document.querySelector('video');if(v){if(typeof v.requestFullscreen==='function')v.requestFullscreen().catch(function(){});else if(typeof v.webkitRequestFullscreen==='function')try{v.webkitRequestFullscreen();}catch(e){}}};" +
							"var ex=function(){var nw=Date.now();if(nw-(window.__kralLastFsToggle||0)<650)return;window.__kralLastFsToggle=nw;gs();var eb=document.querySelector('button[aria-label*=\"Tam ekrandan çık\"],button[aria-label*=\"Exit full screen\"],button[aria-label*=\"Küçült\"],button.fullscreen-icon[aria-pressed=\"true\"]');if(eb&&vis(eb)){window.__kralLastExitClick=Date.now();ck(eb);}try{if(document.fullscreenElement&&document.exitFullscreen)document.exitFullscreen().catch(function(){});else if(document.webkitFullscreenElement&&document.webkitExitFullscreen)document.webkitExitFullscreen();}catch(e){}if(window.KralHost&&window.KralHost.exitFullscreen)window.KralHost.exitFullscreen();};" +
							"['pointerdown','mousedown','click','dblclick'].forEach(function(et){document.addEventListener(et,function(ev){if(!window.__kralSelfClick&&Date.now()<(window.__kralDblSuppressUntil||0)){ev.preventDefault();ev.stopImmediatePropagation();}},true);});" +
							"document.addEventListener('touchstart',function(ev){try{if(!ev.touches||ev.touches.length!==1)return;var tc=ev.touches[0];sx=tc.clientX;sy=tc.clientY;if(!isYt())return;var fs=isFs(),nw=Date.now(),dx=Math.abs(tc.clientX-lx),dy=Math.abs(tc.clientY-ly);if(nw-lt<350&&dx<65&&dy<65&&(fs||onP(ev.target,tc.clientX,tc.clientY))){pd=true;window.__kralDblSuppressUntil=nw+500;gs();ev.preventDefault();ev.stopImmediatePropagation();}else{pd=false;}}catch(e){}},{capture:true,passive:false});" +
							"document.addEventListener('touchend',function(ev){try{if(!ev.changedTouches||!ev.changedTouches.length)return;var tc=ev.changedTouches[0],fs=isFs();if(fs&&window.KralHost&&window.KralHost.onUserTap)window.KralHost.onUserTap();if(!isYt())return;if(pd){pd=false;lt=0;window.__kralDblSuppressUntil=Date.now()+450;ev.preventDefault();ev.stopImmediatePropagation();if(fs)ex();else en();return;}if(Math.abs(tc.clientX-sx)+Math.abs(tc.clientY-sy)<32){lt=Date.now();lx=tc.clientX;ly=tc.clientY;}}catch(e){}},{capture:true,passive:false});}" +
							"}catch(e){}})()", null);
		} catch (Throwable ignored) {}
	}

	private void wakeKralBridge(Context ctx) {
		try {
			Intent i = new Intent("com.otokokpit.bridge.ACTION_KRAL_HOST_OPEN");
			i.setClassName("com.otokokpit.bridge", "com.otokokpit.bridge.BridgeService");
			if (VERSION.SDK_INT >= VERSION_CODES.O) ctx.startForegroundService(i);
			else ctx.startService(i);
		} catch (Throwable ignored) {
			try {
				Intent b = new Intent("com.otokokpit.bridge.ACTION_KRAL_HOST_OPEN");
				b.setPackage("com.otokokpit.bridge");
				ctx.sendBroadcast(b);
			} catch (Throwable ignored2) {}
		}
	}

	private void notifyKralBridgeClosed(Context ctx) {
		try {
			Intent i = new Intent("com.otokokpit.bridge.ACTION_KRAL_HOST_CLOSE");
			i.setClassName("com.otokokpit.bridge", "com.otokokpit.bridge.BridgeService");
			ctx.startService(i);
		} catch (Throwable ignored) {
			try {
				Intent b = new Intent("com.otokokpit.bridge.ACTION_KRAL_HOST_CLOSE");
				b.setPackage("com.otokokpit.bridge");
				ctx.sendBroadcast(b);
			} catch (Throwable ignored2) {}
		}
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
		kralPageLoadedOnce = false;
		Context ctx = view.getContext();
		wakeKralBridge(ctx);
		FermataWebView webView = view.findViewById(R.id.browserWebView);
		FermataWebView extWebView = view.findViewById(R.id.browserExtWebView);
		ViewGroup fullScreenView = view.findViewById(R.id.browserFullScreenView);
		kralWebView = webView;
		kralExtWebView = extWebView;

		FermataWebClient webClient = new FermataWebClient();
		FermataChromeClient chromeClient = new FermataChromeClient(webView, fullScreenView);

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
			kralHomeBtn.setOnClickListener(v -> hideExtToBg(true));
			root.addView(kralHomeBtn, new FrameLayout.LayoutParams((int) (44 * d), (int) (44 * d), Gravity.BOTTOM | Gravity.END));

			webView.addJavascriptInterface(new KralAndroidHostBridge(), "AndroidHost");
			webClient.setExternalInterceptor(url -> {
				if (url == null || url.isEmpty() || isKralLocalUrl(url)) return false;
				if (url.startsWith("http://") || url.startsWith("https://")) {
					showExtWebUrl(url);
					return true;
				}
				return false;
			});
			webClient.setUrlListener((url, finished) -> kralHandler.post(() -> {
				if (finished && isKralLocalUrl(url)) {
					kralPageLoadedOnce = true;
					injectAaPerfCss(webView);
					pushExtMediaToKokpit();
				}
			}));

			if (extWebView != null) {
				FermataWebClient extWebClient = new FermataWebClient();
				FermataChromeClient extChromeClient = new FermataChromeClient(extWebView, fullScreenView);
				kralExtChromeClient = extChromeClient;
				extChromeClient.setFullScreenHost(new FermataChromeClient.FullScreenHost() {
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
				extWebClient.setExternalInterceptor(url -> {
					if (url != null && isKralLocalUrl(url) && !url.equals("about:blank")) {
						hideExtToBg();
						return true;
					}
					return false;
				});
				extWebClient.setUrlListener((url, finished) -> kralHandler.post(() -> {
					if (url != null && url.startsWith("http") && !isKralLocalUrl(url)) {
						kralCurExtUrl = url;
					}
					injectExtEarlyHook(extWebView);
					if (finished && url != null && url.startsWith("http") && !isKralLocalUrl(url)) {
						updateKralHomeVisibility();
						injectExtBackgroundAndGestures(extWebView, url);
					}
				}));
				extWebView.addJavascriptInterface(new KralJsBridge(), "KralHost");
				extWebView.init(addon, extWebClient, extChromeClient);
				tuneWebView(extWebView);
				try {
					WebSettings es = extWebView.getSettings();
					es.setUserAgentString(es.getUserAgentString().replace("; wv)", ")").replace("Version/4.0 ", ""));
				} catch (Throwable ignored) {}
				extWebView.setVisibility(View.INVISIBLE);
			}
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
		kralHandler.removeCallbacks(kralVolPoller);
		try { kralPostExec.shutdownNow(); } catch (Throwable ignored) {}
		kralHomeBtn = null;
		kralWebView = null;
		kralExtWebView = null;
		kralExtChromeClient = null;
		Context c = getContext();
		if (c != null) notifyKralBridgeClosed(c);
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
		kralHandler.removeCallbacks(kralVolPoller);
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
		Context c = getContext();
		if (c != null) wakeKralBridge(c);
		if (BuildConfig.AUTO) {
			kralHandler.removeCallbacks(kralVolPoller);
			kralHandler.post(kralVolPoller);
		}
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
		if (kralExtVisible || kralFullscreen) return false;
		FermataWebView v = getWebView();
		if ((v == null) || (v.getWebChromeClient() == null)) return true;
		return !v.getWebChromeClient().isFullScreen() && !v.canGoBack();
	}

	@Override
	public boolean onBackPressed() {
		if (kralExtVisible) {
			if (kralFullscreen || (kralExtChromeClient != null && kralExtChromeClient.isFullScreen())) {
				exitKralFullscreen();
				return true;
			}
			if (kralExtWebView != null && kralExtWebView.canGoBack()) {
				kralExtWebView.goBack();
				return true;
			}
			hideExtToBg(true);
			return true;
		}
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
