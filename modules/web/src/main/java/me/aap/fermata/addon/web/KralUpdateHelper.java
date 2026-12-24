package me.aap.fermata.addon.web;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Download-only GitHub Release updater for KRAL Tam Ekran.
 * Never launches the Android package installer (installed via KingInstaller by the user).
 */
final class KralUpdateHelper {
	private static final String PREF_FILE = "kral_updater";
	private static final String KEY_DIR_URI = "upd_dir_uri";
	private static final String KEY_DIR_LABEL = "upd_dir_label";
	private static final String VERSION_JSON_URL = "https://github.com/Biosemx/KRAL/releases/download/latest/version.json";
	private static final String APK_BASE_URL = "https://github.com/Biosemx/KRAL/releases/download/latest/";
	static final String DEFAULT_DIR_LABEL = "İndirilenler / KRAL";

	private static final AtomicBoolean BUSY = new AtomicBoolean(false);

	interface StateListener {
		void onState(JSONObject state);
	}

	private KralUpdateHelper() {}

	private static SharedPreferences prefs(Context ctx) {
		return ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
	}

	static long getVersionCode(Context ctx) {
		try {
			PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
			return (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ? pi.getLongVersionCode() : pi.versionCode;
		} catch (Throwable ignored) {
			return 0L;
		}
	}

	static String getVersionName(Context ctx) {
		try {
			PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
			return (pi.versionName != null && !pi.versionName.isEmpty()) ? pi.versionName : "1.0";
		} catch (Throwable ignored) {
			return "1.0";
		}
	}

	static String getSavedDirLabel(Context ctx) {
		SharedPreferences p = prefs(ctx);
		String uri = p.getString(KEY_DIR_URI, "");
		String lbl = p.getString(KEY_DIR_LABEL, "");
		return (uri != null && !uri.isEmpty() && lbl != null && !lbl.isEmpty()) ? lbl : DEFAULT_DIR_LABEL;
	}

	static boolean hasCustomDir(Context ctx) {
		String uri = prefs(ctx).getString(KEY_DIR_URI, "");
		return uri != null && !uri.isEmpty();
	}

	static String getVersionJson(Context ctx) {
		try {
			return new JSONObject()
					.put("appName", "KRAL Tam Ekran")
					.put("repo", "Biosemx/KRAL")
					.put("versionCode", getVersionCode(ctx))
					.put("versionName", getVersionName(ctx))
					.put("autoInstall", false)
					.put("dirLabel", getSavedDirLabel(ctx))
					.put("hasCustomDir", hasCustomDir(ctx))
					.toString();
		} catch (Throwable ignored) {
			return "{\"appName\":\"KRAL Tam Ekran\",\"autoInstall\":false}";
		}
	}

	static String savePickedTreeUri(Context ctx, Uri uri) {
		try {
			int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
			ctx.getContentResolver().takePersistableUriPermission(uri, flags);
		} catch (Throwable ignored) {}
		String label = describeTreeUri(uri);
		prefs(ctx).edit()
				.putString(KEY_DIR_URI, uri.toString())
				.putString(KEY_DIR_LABEL, label)
				.apply();
		return label;
	}

	static void clearSavedDir(Context ctx) {
		prefs(ctx).edit().remove(KEY_DIR_URI).remove(KEY_DIR_LABEL).apply();
	}

	private static String describeTreeUri(Uri uri) {
		try {
			String docId = DocumentsContract.getTreeDocumentId(uri);
			if (docId == null) return "Seçili Klasör";
			int colon = docId.indexOf(':');
			String vol = (colon >= 0) ? docId.substring(0, colon) : "";
			String clean = (colon >= 0) ? docId.substring(colon + 1) : docId;
			while (clean.startsWith("/")) clean = clean.substring(1);
			while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
			if (!clean.isEmpty() && ("primary".equalsIgnoreCase(vol) || vol.isEmpty())) return clean;
			if (!clean.isEmpty()) return vol + " / " + clean;
			if ("primary".equalsIgnoreCase(vol)) return "Dahili Depolama";
			return uri.getLastPathSegment() != null ? uri.getLastPathSegment() : "Seçili Klasör";
		} catch (Throwable ignored) {
			return uri.getLastPathSegment() != null ? uri.getLastPathSegment() : "Seçili Klasör";
		}
	}

	private static HttpURLConnection openFollowingRedirects(String urlStr, int timeoutMs) throws Exception {
		String cur = urlStr;
		for (int hops = 0; hops < 8; hops++) {
			HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection();
			conn.setInstanceFollowRedirects(false);
			conn.setConnectTimeout(timeoutMs);
			conn.setReadTimeout(timeoutMs);
			conn.setRequestMethod("GET");
			conn.setRequestProperty("User-Agent", "KRAL-Tam-Ekran-Updater/1.0");
			conn.setRequestProperty("Cache-Control", "no-cache");
			int code = conn.getResponseCode();
			if (code >= 301 && code <= 308) {
				String loc = conn.getHeaderField("Location");
				conn.disconnect();
				if (loc == null || loc.isEmpty()) throw new Exception("Yönlendirme adresi boş");
				cur = loc.startsWith("http") ? loc : new URL(new URL(cur), loc).toString();
				continue;
			}
			return conn;
		}
		throw new Exception("Çok fazla yönlendirme");
	}

	private static boolean isValidApk(File file) {
		if (!file.exists() || file.length() < 500_000L) return false;
		try (FileInputStream fis = new FileInputStream(file)) {
			byte[] hdr = new byte[4];
			return fis.read(hdr) == 4 && hdr[0] == 0x50 && hdr[1] == 0x4B;
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static void copyStream(InputStream in, OutputStream out) throws Exception {
		byte[] buf = new byte[32 * 1024];
		int r;
		while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
		out.flush();
	}

	private static String saveToSafTree(Context ctx, Uri treeUri, File src, String fileName) throws Exception {
		ContentResolver resolver = ctx.getContentResolver();
		String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
		Uri parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);
		try {
			Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId);
			try (Cursor c = resolver.query(childrenUri, new String[] {
					DocumentsContract.Document.COLUMN_DOCUMENT_ID,
					DocumentsContract.Document.COLUMN_DISPLAY_NAME
			}, null, null, null)) {
				if (c != null) {
					while (c.moveToNext()) {
						if (fileName.equals(c.getString(1))) {
							Uri oldUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0));
							try { DocumentsContract.deleteDocument(resolver, oldUri); } catch (Throwable ignored) {}
						}
					}
				}
			}
		} catch (Throwable ignored) {}

		Uri outUri = DocumentsContract.createDocument(
				resolver, parentDocUri, "application/vnd.android.package-archive", fileName);
		if (outUri == null) throw new Exception("Seçili klasörde dosya oluşturulamadı");
		try (OutputStream os = resolver.openOutputStream(outUri, "wt");
			 FileInputStream fis = new FileInputStream(src)) {
			if (os == null) throw new Exception("Seçili klasöre yazılamadı");
			copyStream(fis, os);
		}
		return getSavedDirLabel(ctx) + "/" + fileName;
	}

	@SuppressWarnings("deprecation")
	private static String saveToDefaultDownloads(Context ctx, File src, String fileName) throws Exception {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			ContentResolver resolver = ctx.getContentResolver();
			ContentValues values = new ContentValues();
			values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
			values.put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive");
			values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/KRAL");
			Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
			if (uri == null) throw new Exception("İndirilenler klasörü açılamadı");
			try (OutputStream os = resolver.openOutputStream(uri, "wt");
				 FileInputStream fis = new FileInputStream(src)) {
				if (os == null) throw new Exception("İndirilenler klasörüne yazılamadı");
				copyStream(fis, os);
			}
			return "İndirilenler/KRAL/" + fileName;
		} else {
			File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "KRAL");
			if (!dir.exists()) dir.mkdirs();
			File out = new File(dir, fileName);
			try (FileInputStream fis = new FileInputStream(src);
				 FileOutputStream fos = new FileOutputStream(out)) {
				copyStream(fis, fos);
			}
			return out.getAbsolutePath();
		}
	}

	private static void emit(StateListener l, JSONObject obj) {
		try { l.onState(obj); } catch (Throwable ignored) {}
	}

	static void checkAndDownloadOnly(Context appCtx, boolean forceDownload, StateListener listener) {
		if (!BUSY.compareAndSet(false, true)) return;
		Thread t = new Thread(() -> {
			File tmpApk = null;
			try {
				long localVc = getVersionCode(appCtx);
				String localVn = getVersionName(appCtx);
				emit(listener, new JSONObject()
						.put("phase", "checking")
						.put("msg", "GitHub deposu kontrol ediliyor...")
						.put("versionName", localVn)
						.put("versionCode", localVc));

				HttpURLConnection metaConn = openFollowingRedirects(VERSION_JSON_URL + "?t=" + System.currentTimeMillis(), 15_000);
				int metaCode = metaConn.getResponseCode();
				if (metaCode == 404) {
					metaConn.disconnect();
					emit(listener, new JSONObject()
							.put("phase", "error")
							.put("msg", "GitHub'da henüz yayınlanmış sürüm (latest release) bulunamadı."));
					return;
				}
				if (metaCode < 200 || metaCode > 299) {
					metaConn.disconnect();
					throw new Exception("Sunucu yanıtı: HTTP " + metaCode);
				}
				StringBuilder sb = new StringBuilder();
				try (BufferedReader br = new BufferedReader(new InputStreamReader(metaConn.getInputStream(), StandardCharsets.UTF_8))) {
					String line;
					while ((line = br.readLine()) != null) sb.append(line);
				}
				metaConn.disconnect();

				JSONObject meta = new JSONObject(sb.toString());
				long remoteVc = meta.optLong("versionCode", 0L);
				String remoteVn = meta.optString("versionName", "");
				if (remoteVn.isEmpty()) remoteVn = String.valueOf(remoteVc);
				String apkName = meta.optString("apkName", "KRAL-Tam-Ekran-latest.apk");
				if (apkName.isEmpty()) apkName = "KRAL-Tam-Ekran-latest.apk";

				if (!forceDownload && remoteVc > 0L && remoteVc <= localVc) {
					emit(listener, new JSONObject()
							.put("phase", "uptodate")
							.put("msg", "En güncel sürümü kullanıyorsunuz (v" + localVn + ").")
							.put("versionName", localVn)
							.put("versionCode", localVc));
					return;
				}

				emit(listener, new JSONObject()
						.put("phase", "downloading")
						.put("msg", "Yeni sürüm bulundu (v" + remoteVn + "). İndiriliyor...")
						.put("versionName", remoteVn)
						.put("versionCode", remoteVc)
						.put("progress", 0));

				File cacheDir = new File(appCtx.getCacheDir(), "updates");
				if (!cacheDir.exists()) cacheDir.mkdirs();
				File[] oldFiles = cacheDir.listFiles();
				if (oldFiles != null) {
					for (File f : oldFiles) if (f.getName().endsWith(".apk")) f.delete();
				}
				String safeVer = remoteVn.replaceAll("[^a-zA-Z0-9._-]", "_");
				String fileName = "KRAL-Tam-Ekran-" + safeVer + ".apk";
				tmpApk = new File(cacheDir, fileName);

				HttpURLConnection dlConn = openFollowingRedirects(APK_BASE_URL + apkName + "?t=" + System.currentTimeMillis(), 30_000);
				int dlCode = dlConn.getResponseCode();
				if (dlCode < 200 || dlCode > 299) {
					dlConn.disconnect();
					throw new Exception("APK indirilemedi (HTTP " + dlCode + ")");
				}
				long total = dlConn.getContentLengthLong();
				long downloaded = 0L;
				long lastEmit = 0L;
				try (InputStream in = dlConn.getInputStream();
					 FileOutputStream out = new FileOutputStream(tmpApk)) {
					byte[] buf = new byte[32 * 1024];
					int r;
					while ((r = in.read(buf)) > 0) {
						out.write(buf, 0, r);
						downloaded += r;
						long now = System.currentTimeMillis();
						if (now - lastEmit > 180L) {
							lastEmit = now;
							int pct = (total > 0) ? (int) Math.min(99L, (downloaded * 100L) / total) : 0;
							String mbDone = String.format(java.util.Locale.US, "%.1f", downloaded / (1024.0 * 1024.0));
							String mbTot = (total > 0) ? String.format(java.util.Locale.US, " / %.1f MB", total / (1024.0 * 1024.0)) : " MB";
							emit(listener, new JSONObject()
									.put("phase", "downloading")
									.put("msg", "İndiriliyor (v" + remoteVn + "): %" + pct + " (" + mbDone + mbTot + ")")
									.put("versionName", remoteVn)
									.put("progress", pct));
						}
					}
					out.flush();
				}
				dlConn.disconnect();

				if (!isValidApk(tmpApk)) {
					tmpApk.delete();
					throw new Exception("İndirilen APK dosyası bozuk veya eksik.");
				}

				String customUri = prefs(appCtx).getString(KEY_DIR_URI, "");
				String savedTo;
				if (customUri != null && !customUri.isEmpty()) {
					try {
						savedTo = saveToSafTree(appCtx, Uri.parse(customUri), tmpApk, fileName);
					} catch (Throwable ignored) {
						savedTo = saveToDefaultDownloads(appCtx, tmpApk, fileName);
					}
				} else {
					savedTo = saveToDefaultDownloads(appCtx, tmpApk, fileName);
				}

				try { tmpApk.delete(); } catch (Throwable ignored) {}

				emit(listener, new JSONObject()
						.put("phase", "downloaded")
						.put("msg", "İndirildi ✓ (" + savedTo + ") — KingInstaller ile üzerine kurabilirsiniz.")
						.put("savedTo", savedTo)
						.put("versionName", remoteVn)
						.put("progress", 100));
			} catch (Throwable e) {
				if (tmpApk != null && tmpApk.exists()) {
					try { tmpApk.delete(); } catch (Throwable ignored) {}
				}
				try {
					emit(listener, new JSONObject()
							.put("phase", "error")
							.put("msg", "İndirme hatası: " + (e.getMessage() != null ? e.getMessage() : "İnternet bağlantısını kontrol edin.")));
				} catch (Throwable ignored) {}
			} finally {
				BUSY.set(false);
			}
		}, "KralTamEkranUpdater");
		t.setDaemon(true);
		t.start();
	}
}
