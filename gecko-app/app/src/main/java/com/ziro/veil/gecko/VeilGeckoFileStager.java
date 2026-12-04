package com.ziro.veil.gecko;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.webkit.MimeTypeMap;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stages Android picker {@code content://} URIs into App-private cache files ({@code
 * cacheDir/gecko_file_uploads/<ts>_<seq>/...}) before confirming GeckoView {@code FilePrompt}.
 *
 * <p>Matches Firefox Android (Fenix) upload handling so PhotoPicker / OEM gallery URIs without
 * extensions or restricted content-process grants still preserve real filenames, MIME extensions,
 * and readable {@code file://} descriptors for web AI apps (ChatGPT, Gemini, Claude, DeepSeek).
 */
public final class VeilGeckoFileStager {
  private static final String TAG = "VeilGeckoFileStager";

  public static final String UPLOAD_CACHE_SUBDIR = "gecko_file_uploads";
  public static final long MAX_STAGE_FILE_BYTES = 200L * 1024L * 1024L;
  public static final long STALE_STAGE_MAX_AGE_MS = 2L * 60L * 60L * 1000L;
  public static final int COPY_BUFFER_BYTES = 16 * 1024;

  private static final AtomicInteger BATCH_SEQ = new AtomicInteger(1);
  private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
  private static final ExecutorService STAGE_EXECUTOR =
      Executors.newSingleThreadExecutor(
          new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
              Thread t = new Thread(r, "veil-gecko-file-stager");
              t.setDaemon(true);
              return t;
            }
          });

  public interface StageCallback {
    void onStaged(@NonNull Uri[] stagedUris);
  }

  private VeilGeckoFileStager() {}

  /** Stages picker URIs on a single background thread and posts {@code file://} URIs to main thread. */
  public static void stageUrisAsync(
      @NonNull Context context, @NonNull Uri[] uris, @NonNull StageCallback callback) {
    final Context appCtx = context.getApplicationContext();
    final Uri[] snapshot = uris.clone();
    STAGE_EXECUTOR.execute(
        () -> {
          Uri[] result = stageUrisToCache(appCtx, snapshot);
          Runnable deliver = () -> callback.onStaged(result);
          if (Looper.myLooper() == Looper.getMainLooper()) {
            deliver.run();
          } else {
            MAIN_HANDLER.post(deliver);
          }
        });
  }

  /** Synchronously cleans expired caches and stages each URI into {@code cacheDir/gecko_file_uploads}. */
  @NonNull
  public static Uri[] stageUrisToCache(@NonNull Context context, @NonNull Uri[] uris) {
    File cacheRoot = context.getCacheDir();
    cleanupExpiredUploads(cacheRoot, System.currentTimeMillis(), STALE_STAGE_MAX_AGE_MS);

    File uploadsRoot = new File(cacheRoot, UPLOAD_CACHE_SUBDIR);
    File batchDir =
        new File(uploadsRoot, System.currentTimeMillis() + "_" + BATCH_SEQ.getAndIncrement());
    ContentResolver resolver = context.getContentResolver();

    List<Uri> staged = new ArrayList<>(uris.length);
    for (Uri uri : uris) {
      if (uri == null) continue;
      if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
        File local = new File(uri.getPath());
        if (local.exists() && local.isFile() && local.canRead()) {
          staged.add(Uri.fromFile(local));
          continue;
        }
      }
      staged.add(stageSingleContentUri(resolver, batchDir, uri));
    }
    return staged.toArray(new Uri[0]);
  }

  @NonNull
  private static Uri stageSingleContentUri(
      @Nullable ContentResolver resolver, @NonNull File batchDir, @NonNull Uri uri) {
    if (resolver == null) {
      return uri;
    }
    String displayName = queryDisplayName(resolver, uri);
    String mimeType = queryMimeType(resolver, uri);
    InputStream in = null;
    try {
      in = resolver.openInputStream(uri);
      if (in == null) {
        Log.w(TAG, "openInputStream returned null for " + uri);
        return uri;
      }
      File stagedFile =
          stageStreamToDir(batchDir, in, displayName, mimeType, MAX_STAGE_FILE_BYTES);
      return Uri.fromFile(stagedFile);
    } catch (Throwable t) {
      Log.w(TAG, "Failed to stage URI to cache, falling back to original URI: " + uri, t);
      return uri;
    } finally {
      if (in != null) {
        try {
          in.close();
        } catch (IOException ignored) {}
      }
    }
  }

  /**
   * Streams {@code in} into {@code batchDir} using a sanitized filename with MIME-backed extension
   * fallback and strict size limit.
   */
  @NonNull
  public static File stageStreamToDir(
      @NonNull File batchDir,
      @NonNull InputStream in,
      @Nullable String rawDisplayName,
      @Nullable String mimeType,
      long maxBytes)
      throws IOException {
    if (!batchDir.exists() && !batchDir.mkdirs()) {
      throw new IOException("Cannot create staging directory: " + batchDir);
    }
    String clean = sanitizeFileName(rawDisplayName);
    String withExt = ensureExtensionForMime(clean, mimeType);
    File destFile = resolveUniqueFileInDir(batchDir, withExt);

    boolean ok = false;
    FileOutputStream out = null;
    try {
      out = new FileOutputStream(destFile);
      byte[] buf = new byte[COPY_BUFFER_BYTES];
      long total = 0L;
      int n;
      while ((n = in.read(buf)) != -1) {
        total += n;
        if (total > maxBytes) {
          throw new IOException("Staged file exceeds max size limit (" + maxBytes + " bytes)");
        }
        out.write(buf, 0, n);
      }
      out.flush();
      ok = true;
      return destFile;
    } finally {
      if (out != null) {
        try {
          out.close();
        } catch (IOException ignored) {}
      }
      if (!ok && destFile.exists()) {
        // Remove partial file so failed/oversized copies never leave corrupt artifacts.
        destFile.delete();
      }
    }
  }

  /** Removes subdirectories/files inside {@code gecko_file_uploads/} older than {@code maxAgeMs}. */
  public static int cleanupExpiredUploads(
      @Nullable File cacheRoot, long nowMs, long maxAgeMs) {
    if (cacheRoot == null) return 0;
    File uploadsRoot = new File(cacheRoot, UPLOAD_CACHE_SUBDIR);
    if (!uploadsRoot.exists() || !uploadsRoot.isDirectory()) return 0;
    File[] children = uploadsRoot.listFiles();
    if (children == null || children.length == 0) return 0;

    int deletedCount = 0;
    long cutoff = nowMs - Math.max(0L, maxAgeMs);
    for (File child : children) {
      if (child == null) continue;
      if (child.lastModified() < cutoff) {
        if (deleteRecursively(child)) {
          deletedCount++;
        }
      }
    }
    return deletedCount;
  }

  private static boolean deleteRecursively(@NonNull File target) {
    if (target.isDirectory()) {
      File[] nested = target.listFiles();
      if (nested != null) {
        for (File f : nested) {
          deleteRecursively(f);
        }
      }
    }
    return target.delete();
  }

  @NonNull
  public static String sanitizeFileName(@Nullable String rawName) {
    if (rawName == null) return "upload";
    String trimmed = rawName.trim();
    if (trimmed.isEmpty()) return "upload";
    // Strip path segments first so "../../foo.png" becomes "foo.png".
    int lastSlash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
    String leaf = lastSlash >= 0 ? trimmed.substring(lastSlash + 1) : trimmed;
    if (".".equals(leaf) || "..".equals(leaf)) {
      return "upload";
    }
    leaf = leaf.replace("..", "_");
    StringBuilder sb = new StringBuilder(leaf.length());
    for (int i = 0; i < leaf.length(); i++) {
      char ch = leaf.charAt(i);
      if (ch < 0x20 || ch == '<' || ch == '>' || ch == ':' || ch == '"' || ch == '|' || ch == '?' || ch == '*') {
        sb.append('_');
      } else {
        sb.append(ch);
      }
    }
    String cleaned = sb.toString().trim();
    if (cleaned.isEmpty() || cleaned.replace(".", "").isEmpty()) {
      return "upload";
    }
    if (cleaned.length() > 120) {
      int dot = cleaned.lastIndexOf('.');
      String ext = (dot > 0 && cleaned.length() - dot <= 16) ? cleaned.substring(dot) : "";
      int stemLen = Math.max(16, 120 - ext.length());
      cleaned = cleaned.substring(0, Math.min(stemLen, cleaned.length())) + ext;
    }
    return cleaned;
  }

  @NonNull
  public static String ensureExtensionForMime(
      @NonNull String sanitizedName, @Nullable String mimeType) {
    String base = sanitizedName.isEmpty() ? "upload" : sanitizedName;
    if (hasValidExtension(base) || mimeType == null || mimeType.trim().isEmpty()) {
      return base;
    }
    String ext = extensionFromMimeType(mimeType);
    if (ext != null && !ext.isEmpty()) {
      return base + "." + ext;
    }
    return base;
  }

  private static boolean hasValidExtension(@NonNull String fileName) {
    int dot = fileName.lastIndexOf('.');
    return dot > 0 && dot < fileName.length() - 1;
  }

  @Nullable
  public static String extensionFromMimeType(@Nullable String mimeType) {
    if (mimeType == null) return null;
    String m = mimeType.toLowerCase(Locale.ROOT).trim();
    int semi = m.indexOf(';');
    if (semi >= 0) {
      m = m.substring(0, semi).trim();
    }
    if (m.isEmpty() || "application/octet-stream".equals(m)) {
      return null;
    }
    switch (m) {
      case "image/jpeg":
      case "image/jpg":
        return "jpg";
      case "image/png":
        return "png";
      case "image/webp":
        return "webp";
      case "image/gif":
        return "gif";
      case "image/heic":
        return "heic";
      case "image/heif":
        return "heif";
      case "image/avif":
        return "avif";
      case "image/svg+xml":
        return "svg";
      case "application/pdf":
        return "pdf";
      case "text/plain":
        return "txt";
      case "text/markdown":
        return "md";
      case "text/csv":
        return "csv";
      case "application/json":
        return "json";
      case "application/zip":
        return "zip";
      default:
        break;
    }
    try {
      String mapped = MimeTypeMap.getSingleton().getExtensionFromMimeType(m);
      if (mapped != null && !mapped.trim().isEmpty()) {
        return mapped.trim().toLowerCase(Locale.ROOT);
      }
    } catch (Throwable ignored) {}
    return null;
  }

  @NonNull
  private static File resolveUniqueFileInDir(@NonNull File batchDir, @NonNull String fileName)
      throws IOException {
    File dirCanon = batchDir.getCanonicalFile();
    int dot = fileName.lastIndexOf('.');
    String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
    String ext = dot > 0 ? fileName.substring(dot) : "";
    for (int i = 0; i < 1000; i++) {
      String candidateName = (i == 0) ? fileName : (stem + "_" + i + ext);
      File candidate = new File(dirCanon, candidateName).getCanonicalFile();
      if (!candidate.getPath().startsWith(dirCanon.getPath() + File.separator)) {
        throw new IOException("Resolved path escapes staging directory: " + candidateName);
      }
      if (!candidate.exists()) {
        return candidate;
      }
    }
    return new File(dirCanon, System.currentTimeMillis() + "_" + fileName);
  }

  @Nullable
  private static String queryDisplayName(@NonNull ContentResolver resolver, @NonNull Uri uri) {
    Cursor cursor = null;
    try {
      cursor = resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null);
      if (cursor != null && cursor.moveToFirst()) {
        int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
        if (idx >= 0) {
          String val = cursor.getString(idx);
          if (val != null && !val.trim().isEmpty()) {
            return val;
          }
        }
      }
    } catch (Throwable t) {
      Log.w(TAG, "DISPLAY_NAME query failed for " + uri, t);
    } finally {
      if (cursor != null) {
        try {
          cursor.close();
        } catch (Throwable ignored) {}
      }
    }
    String seg = uri.getLastPathSegment();
    return (seg != null && !seg.trim().isEmpty()) ? seg : "upload";
  }

  @Nullable
  private static String queryMimeType(@NonNull ContentResolver resolver, @NonNull Uri uri) {
    try {
      return resolver.getType(uri);
    } catch (Throwable t) {
      Log.w(TAG, "getType failed for " + uri, t);
      return null;
    }
  }
}
