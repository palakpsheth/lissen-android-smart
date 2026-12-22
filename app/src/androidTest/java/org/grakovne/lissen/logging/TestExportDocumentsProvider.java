package org.grakovne.lissen.logging;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Real {@link DocumentsProvider} used by {@code SafExportFileSinkAndroidTest}, {@code
 * SettingsE2ETest}, and {@code ConfigBackupE2ETest} to verify SAF export semantics on Android: AOSP
 * {@link MimeTypeMap} extension appending, {@code createDocument} collision deduplication and
 * in-place reuse, {@code renameDocument} collision failures, and real {@link
 * ParcelFileDescriptor#parseMode} truncation handling.
 *
 * <p>Implemented in pure Java (zero {@code kotlin-stdlib} / AndroidX references) because Android
 * instantiates providers declared in {@code androidTest/AndroidManifest.xml} inside the standalone
 * {@code com.triplicatebio.lissen.debug.test} process, where AGP deduplicates {@code kotlin-stdlib}
 * out of {@code app-debug-androidTest.apk}.
 */
public final class TestExportDocumentsProvider extends DocumentsProvider {
  public static final String AUTHORITY = "com.triplicatebio.lissen.debug.test.exportdocuments";
  public static final String ROOT_DOC_ID = "root";
  private static final String DEBUG_TARGET_PACKAGE = "com.triplicatebio.lissen.debug";

  public static final String METHOD_RESET = "test:reset";
  public static final String METHOD_CONFIGURE = "test:configure";
  public static final String METHOD_SEED_DIR = "test:seedDir";
  public static final String METHOD_SEED_FILE = "test:seedFile";
  public static final String METHOD_LIST_FILES = "test:listFiles";
  public static final String METHOD_LIST_DIRS = "test:listDirs";
  public static final String METHOD_READ_FILE = "test:readFile";

  public static final String EXTRA_SUPPORTS_RENAME = "supportsRename";
  public static final String EXTRA_REUSE_EXISTING_ON_CREATE = "reuseExistingOnCreate";
  public static final String EXTRA_DEDUPLICATE_OPAQUE_ON_CREATE = "deduplicateOpaqueOnCreate";
  public static final String EXTRA_FAIL_NEXT_BAK_RENAME = "failNextBakRename";
  public static final String EXTRA_FAIL_NEXT_FINAL_RENAME = "failNextFinalRename";
  public static final String EXTRA_MANGLE_NEXT_FINAL_RENAME = "mangleNextFinalRename";
  public static final String EXTRA_NAMES = "names";
  public static final String EXTRA_BYTES = "bytes";

  private static final String[] DEFAULT_ROOT_PROJECTION =
      new String[] {
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_TITLE,
        Root.COLUMN_FLAGS,
      };

  private static final String[] DEFAULT_DOCUMENT_PROJECTION =
      new String[] {
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED,
      };

  private final Object lock = new Object();
  private File rootDir;
  private File opaqueBlobsDir;

  private boolean supportsRename = true;
  private boolean reuseExistingOnCreate = false;
  private boolean deduplicateOpaqueOnCreate = false;
  private boolean failNextBakRename = false;
  private boolean failNextFinalRename = false;
  private String mangleNextFinalRenameTo = null;
  private int nextOpaqueId = 1;

  private static final class OpaqueDoc {
    final String id;
    String displayName;
    final String mimeType;
    final File file;

    OpaqueDoc(String id, String displayName, String mimeType, File file) {
      this.id = id;
      this.displayName = displayName;
      this.mimeType = mimeType;
      this.file = file;
    }

    boolean isDirectory() {
      return Document.MIME_TYPE_DIR.equals(mimeType);
    }
  }

  private final Map<String, OpaqueDoc> opaqueDocs = new LinkedHashMap<>();

  @Override
  public void attachInfo(Context context, ProviderInfo info) {
    ProviderInfo patched = new ProviderInfo(info);
    patched.exported = true;
    patched.grantUriPermissions = true;
    patched.readPermission = Manifest.permission.MANAGE_DOCUMENTS;
    patched.writePermission = Manifest.permission.MANAGE_DOCUMENTS;
    super.attachInfo(context, patched);
    // Access is strictly gated by enforceCallerUid() to the test & debug target UIDs.
    setReadPermission(null);
    setWritePermission(null);
  }

  @Override
  public boolean onCreate() {
    Context context = getContext();
    if (context == null) {
      throw new IllegalStateException("Context unavailable");
    }
    File base = new File(context.getCacheDir(), "test_export_saf");
    rootDir = new File(base, "fs_root");
    rootDir.mkdirs();
    opaqueBlobsDir = new File(base, "opaque_blobs");
    opaqueBlobsDir.mkdirs();
    return true;
  }

  private void enforceCallerUid() {
    int callingUid = Binder.getCallingUid();
    if (callingUid == Process.myUid()) {
      return;
    }
    Context context = getContext();
    if (context != null) {
      try {
        int targetUid =
            context.getPackageManager().getApplicationInfo(DEBUG_TARGET_PACKAGE, 0).uid;
        if (callingUid == targetUid) {
          return;
        }
      } catch (PackageManager.NameNotFoundException ignored) {
        // Deny unknown callers below.
      }
    }
    throw new SecurityException("Unauthorized caller UID: " + callingUid);
  }

  @Override
  public Bundle call(String method, String arg, Bundle extras) {
    enforceCallerUid();
    if (method == null || !method.startsWith("test:")) {
      return super.call(method, arg, extras);
    }
    synchronized (lock) {
      if (METHOD_RESET.equals(method)) {
        deleteRecursively(rootDir);
        rootDir.mkdirs();
        deleteRecursively(opaqueBlobsDir);
        opaqueBlobsDir.mkdirs();
        opaqueDocs.clear();
        nextOpaqueId = 1;
        supportsRename = true;
        reuseExistingOnCreate = false;
        deduplicateOpaqueOnCreate = false;
        failNextBakRename = false;
        failNextFinalRename = false;
        mangleNextFinalRenameTo = null;
        return new Bundle();
      }
      if (METHOD_CONFIGURE.equals(method)) {
        if (extras != null) {
          if (extras.containsKey(EXTRA_SUPPORTS_RENAME)) {
            supportsRename = extras.getBoolean(EXTRA_SUPPORTS_RENAME);
          }
          if (extras.containsKey(EXTRA_REUSE_EXISTING_ON_CREATE)) {
            reuseExistingOnCreate = extras.getBoolean(EXTRA_REUSE_EXISTING_ON_CREATE);
          }
          if (extras.containsKey(EXTRA_DEDUPLICATE_OPAQUE_ON_CREATE)) {
            deduplicateOpaqueOnCreate = extras.getBoolean(EXTRA_DEDUPLICATE_OPAQUE_ON_CREATE);
          }
          if (extras.containsKey(EXTRA_FAIL_NEXT_BAK_RENAME)) {
            failNextBakRename = extras.getBoolean(EXTRA_FAIL_NEXT_BAK_RENAME);
          }
          if (extras.containsKey(EXTRA_FAIL_NEXT_FINAL_RENAME)) {
            failNextFinalRename = extras.getBoolean(EXTRA_FAIL_NEXT_FINAL_RENAME);
          }
          if (extras.containsKey(EXTRA_MANGLE_NEXT_FINAL_RENAME)) {
            mangleNextFinalRenameTo = extras.getString(EXTRA_MANGLE_NEXT_FINAL_RENAME);
          }
        }
        return new Bundle();
      }
      if (METHOD_SEED_DIR.equals(method)) {
        if (arg == null || arg.isEmpty()) {
          throw new IllegalArgumentException("Missing directory name");
        }
        File validated = resolveFsFile(ROOT_DOC_ID + "/" + arg);
        if (supportsRename) {
          if (!validated.mkdirs() && !validated.isDirectory()) {
            throw new IllegalStateException("Failed to seed directory: " + arg);
          }
        } else {
          String id = "opaque-dir-" + (nextOpaqueId++);
          opaqueDocs.put(id, new OpaqueDoc(id, arg, Document.MIME_TYPE_DIR, null));
        }
        return new Bundle();
      }
      if (METHOD_SEED_FILE.equals(method)) {
        if (arg == null || arg.isEmpty()) {
          throw new IllegalArgumentException("Missing file name");
        }
        byte[] content = extras != null ? extras.getByteArray(EXTRA_BYTES) : null;
        if (content == null) {
          content = new byte[0];
        }
        File validated = resolveFsFile(ROOT_DOC_ID + "/" + arg);
        if (supportsRename) {
          writeFileBytes(validated, content);
        } else {
          String id = "opaque-" + (nextOpaqueId++);
          File blob = new File(opaqueBlobsDir, id);
          writeFileBytes(blob, content);
          opaqueDocs.put(id, new OpaqueDoc(id, arg, inferMimeType(arg), blob));
        }
        return new Bundle();
      }
      if (METHOD_LIST_FILES.equals(method)) {
        ArrayList<String> names = new ArrayList<>();
        if (supportsRename) {
          File[] files = rootDir.listFiles();
          if (files != null) {
            for (File file : files) {
              if (file.isFile()) {
                names.add(file.getName());
              }
            }
          }
        } else {
          for (OpaqueDoc doc : opaqueDocs.values()) {
            if (!doc.isDirectory()) {
              names.add(doc.displayName);
            }
          }
        }
        Collections.sort(names);
        Bundle result = new Bundle();
        result.putStringArrayList(EXTRA_NAMES, names);
        return result;
      }
      if (METHOD_LIST_DIRS.equals(method)) {
        ArrayList<String> names = new ArrayList<>();
        if (supportsRename) {
          File[] files = rootDir.listFiles();
          if (files != null) {
            for (File file : files) {
              if (file.isDirectory()) {
                names.add(file.getName());
              }
            }
          }
        } else {
          for (OpaqueDoc doc : opaqueDocs.values()) {
            if (doc.isDirectory()) {
              names.add(doc.displayName);
            }
          }
        }
        Collections.sort(names);
        Bundle result = new Bundle();
        result.putStringArrayList(EXTRA_NAMES, names);
        return result;
      }
      if (METHOD_READ_FILE.equals(method)) {
        if (arg == null || arg.isEmpty()) {
          throw new IllegalArgumentException("Missing file name");
        }
        File validated = resolveFsFile(ROOT_DOC_ID + "/" + arg);
        byte[] bytes;
        if (supportsRename) {
          if (!validated.isFile()) {
            throw new IllegalStateException("File not found: " + arg);
          }
          bytes = readFileBytes(validated);
        } else {
          List<OpaqueDoc> matches = new ArrayList<>();
          for (OpaqueDoc doc : opaqueDocs.values()) {
            if (!doc.isDirectory() && arg.equals(doc.displayName)) {
              matches.add(doc);
            }
          }
          if (matches.size() != 1) {
            throw new IllegalStateException(
                "Expected 1 '" + arg + "', found " + matches.size());
          }
          bytes = readFileBytes(matches.get(0).file);
        }
        Bundle result = new Bundle();
        result.putByteArray(EXTRA_BYTES, bytes);
        return result;
      }
      throw new UnsupportedOperationException("Unknown test method: " + method);
    }
  }

  @Override
  public boolean isChildDocument(String parentDocumentId, String documentId) {
    enforceCallerUid();
    synchronized (lock) {
      if (ROOT_DOC_ID.equals(parentDocumentId)) {
        if (ROOT_DOC_ID.equals(documentId)) {
          return true;
        }
        if (!supportsRename) {
          return opaqueDocs.containsKey(documentId);
        }
      }
      if (!supportsRename) {
        return false;
      }
      String parent = canonicalPath(resolveFsFile(parentDocumentId));
      String child = canonicalPath(resolveFsFile(documentId));
      return child.equals(parent) || child.startsWith(parent + "/");
    }
  }

  @Override
  public Cursor queryRoots(String[] projection) {
    enforceCallerUid();
    MatrixCursor cursor =
        new MatrixCursor(projection != null ? projection : DEFAULT_ROOT_PROJECTION);
    MatrixCursor.RowBuilder row = cursor.newRow();
    row.add(Root.COLUMN_ROOT_ID, "test-export-root");
    row.add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC_ID);
    row.add(Root.COLUMN_TITLE, "Test Export Folder");
    row.add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD);
    return cursor;
  }

  @Override
  public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
    enforceCallerUid();
    synchronized (lock) {
      MatrixCursor cursor =
          new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
      if (!supportsRename) {
        if (ROOT_DOC_ID.equals(documentId)) {
          includeRow(
              cursor,
              ROOT_DOC_ID,
              "root",
              Document.MIME_TYPE_DIR,
              Document.FLAG_DIR_SUPPORTS_CREATE,
              0L,
              rootDir.lastModified());
        } else {
          OpaqueDoc doc = opaqueDocs.get(documentId);
          if (doc == null) {
            throw new FileNotFoundException(documentId);
          }
          includeOpaqueDoc(cursor, doc);
        }
      } else {
        File file = resolveFsFile(documentId);
        if (!file.exists()) {
          throw new FileNotFoundException(documentId);
        }
        includeFsFile(cursor, documentId, file);
      }
      return cursor;
    }
  }

  @Override
  public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
      throws FileNotFoundException {
    enforceCallerUid();
    synchronized (lock) {
      MatrixCursor cursor =
          new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
      if (!supportsRename) {
        if (!ROOT_DOC_ID.equals(parentDocumentId)) {
          throw new FileNotFoundException(parentDocumentId);
        }
        for (OpaqueDoc doc : opaqueDocs.values()) {
          includeOpaqueDoc(cursor, doc);
        }
      } else {
        File dir = resolveFsFile(parentDocumentId);
        if (!dir.isDirectory()) {
          throw new FileNotFoundException(parentDocumentId);
        }
        File[] children = dir.listFiles();
        if (children != null) {
          Arrays.sort(children, Comparator.comparing(File::getName));
          for (File child : children) {
            includeFsFile(cursor, toFsDocId(child), child);
          }
        }
      }
      return cursor;
    }
  }

  @Override
  public String createDocument(String parentDocumentId, String mimeType, String displayName)
      throws FileNotFoundException {
    enforceCallerUid();
    synchronized (lock) {
      String normalizedName = applyAospMimeTypeExtensionRule(mimeType, displayName);
      boolean isDir = Document.MIME_TYPE_DIR.equals(mimeType);
      if (!supportsRename) {
        if (!ROOT_DOC_ID.equals(parentDocumentId)) {
          throw new FileNotFoundException(parentDocumentId);
        }
        if (!isDir && reuseExistingOnCreate) {
          for (OpaqueDoc existing : opaqueDocs.values()) {
            if (!existing.isDirectory() && normalizedName.equals(existing.displayName)) {
              return existing.id;
            }
          }
        }
        String effectiveName =
            deduplicateOpaqueOnCreate
                ? buildUniqueOpaqueName(normalizedName, isDir)
                : normalizedName;
        String id = "opaque-" + (nextOpaqueId++);
        File blob = null;
        if (!isDir) {
          blob = new File(opaqueBlobsDir, id);
          createNewFileOrThrow(blob);
        }
        opaqueDocs.put(id, new OpaqueDoc(id, effectiveName, mimeType, blob));
        return id;
      }

      File parent = resolveFsFile(parentDocumentId);
      if (!parent.isDirectory()) {
        throw new FileNotFoundException(parentDocumentId);
      }
      if (!isDir && reuseExistingOnCreate) {
        File existing = new File(parent, normalizedName);
        if (existing.isFile()) {
          return toFsDocId(existing);
        }
      }
      File target = buildUniqueFsFile(parent, normalizedName, isDir);
      boolean created = isDir ? target.mkdir() : createNewFileChecked(target);
      if (!created) {
        throw new IllegalStateException("Failed to create " + target);
      }
      return toFsDocId(target);
    }
  }

  @Override
  public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
    enforceCallerUid();
    synchronized (lock) {
      if (!supportsRename) {
        throw new UnsupportedOperationException("Rename is disabled");
      }
      File before = resolveFsFile(documentId);
      if (!before.exists()) {
        throw new FileNotFoundException(documentId);
      }

      if (displayName.endsWith(".bak") && failNextBakRename) {
        failNextBakRename = false;
        throw new UnsupportedOperationException("Injected .bak staging failure for " + displayName);
      }

      boolean beforeIsPart = isStagingPartName(before.getName());
      boolean afterIsPart = isStagingPartName(displayName);
      boolean isFinalTarget =
          !displayName.endsWith(".bak") && !afterIsPart && beforeIsPart;
      if (isFinalTarget && failNextFinalRename) {
        failNextFinalRename = false;
        throw new IllegalStateException("Injected rename failure for " + displayName);
      }

      String effectiveName;
      if (isFinalTarget && mangleNextFinalRenameTo != null) {
        effectiveName = mangleNextFinalRenameTo;
        mangleNextFinalRenameTo = null;
      } else {
        effectiveName = displayName;
      }

      File after = new File(before.getParentFile(), effectiveName);
      if (after.exists()) {
        throw new IllegalStateException("Target already exists: " + after.getName());
      }
      if (!before.renameTo(after)) {
        throw new IllegalStateException(
            "Failed to rename " + before.getName() + " to " + after.getName());
      }
      return toFsDocId(after);
    }
  }

  @Override
  public void deleteDocument(String documentId) throws FileNotFoundException {
    enforceCallerUid();
    synchronized (lock) {
      if (!supportsRename) {
        OpaqueDoc removed = opaqueDocs.remove(documentId);
        if (removed == null) {
          throw new FileNotFoundException(documentId);
        }
        if (removed.file != null) {
          removed.file.delete();
        }
        return;
      }
      File target = resolveFsFile(documentId);
      if (!target.exists()) {
        throw new FileNotFoundException(documentId);
      }
      if (!deleteRecursively(target)) {
        throw new IllegalStateException("Unable to delete " + documentId);
      }
    }
  }

  @Override
  public ParcelFileDescriptor openDocument(
      String documentId, String mode, CancellationSignal signal) throws FileNotFoundException {
    enforceCallerUid();
    File file;
    synchronized (lock) {
      if (!supportsRename) {
        OpaqueDoc doc = opaqueDocs.get(documentId);
        if (doc == null || doc.file == null) {
          throw new FileNotFoundException(documentId);
        }
        file = doc.file;
      } else {
        File resolved = resolveFsFile(documentId);
        if (!resolved.isFile()) {
          throw new FileNotFoundException(documentId);
        }
        file = resolved;
      }
    }
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
  }

  private static boolean isStagingPartName(String name) {
    return name.endsWith(".part") || name.contains(".part.");
  }

  private static String applyAospMimeTypeExtensionRule(String mimeType, String displayName) {
    if (Document.MIME_TYPE_DIR.equals(mimeType) || "application/octet-stream".equals(mimeType)) {
      return displayName;
    }
    MimeTypeMap mimeMap = MimeTypeMap.getSingleton();
    int dotIndex = displayName.lastIndexOf('.');
    String currentExt =
        dotIndex >= 0 ? displayName.substring(dotIndex + 1).toLowerCase(Locale.ROOT) : "";
    String currentMime =
        !currentExt.isEmpty() ? mimeMap.getMimeTypeFromExtension(currentExt) : null;
    if (mimeType != null && mimeType.equals(currentMime)) {
      return displayName;
    }
    String canonicalExt = mimeMap.getExtensionFromMimeType(mimeType);
    if (canonicalExt == null) {
      if ("application/json".equals(mimeType)) {
        canonicalExt = "json";
      } else if ("application/zip".equals(mimeType)) {
        canonicalExt = "zip";
      }
    }
    return (canonicalExt != null && !canonicalExt.isEmpty())
        ? displayName + "." + canonicalExt
        : displayName;
  }

  private String buildUniqueOpaqueName(String name, boolean isDirectory) {
    if (!hasOpaqueDisplayName(name)) {
      return name;
    }
    int dotIndex = isDirectory ? -1 : name.lastIndexOf('.');
    String baseName = dotIndex > 0 ? name.substring(0, dotIndex) : name;
    String extSuffix = dotIndex > 0 ? name.substring(dotIndex) : "";
    int n = 1;
    String candidate = baseName + " (" + n + ")" + extSuffix;
    while (hasOpaqueDisplayName(candidate)) {
      n += 1;
      candidate = baseName + " (" + n + ")" + extSuffix;
    }
    return candidate;
  }

  private boolean hasOpaqueDisplayName(String displayName) {
    for (OpaqueDoc doc : opaqueDocs.values()) {
      if (displayName.equals(doc.displayName)) {
        return true;
      }
    }
    return false;
  }

  private static File buildUniqueFsFile(File parent, String name, boolean isDirectory) {
    File candidate = new File(parent, name);
    if (!candidate.exists()) {
      return candidate;
    }

    int dotIndex = isDirectory ? -1 : name.lastIndexOf('.');
    String baseName = dotIndex > 0 ? name.substring(0, dotIndex) : name;
    String extSuffix = dotIndex > 0 ? name.substring(dotIndex) : "";
    int n = 1;
    while (candidate.exists()) {
      candidate = new File(parent, baseName + " (" + n + ")" + extSuffix);
      n += 1;
    }
    return candidate;
  }

  private File resolveFsFile(String documentId) {
    if (ROOT_DOC_ID.equals(documentId)) {
      return rootDir;
    }
    String prefix = ROOT_DOC_ID + "/";
    if (documentId == null || !documentId.startsWith(prefix)) {
      throw new IllegalArgumentException("Invalid documentId: " + documentId);
    }
    String relative = documentId.substring(prefix.length());
    File resolved = new File(rootDir, relative);
    String rootCanonical = canonicalPath(rootDir);
    String targetCanonical = canonicalPath(resolved);
    if (!targetCanonical.equals(rootCanonical)
        && !targetCanonical.startsWith(rootCanonical + "/")) {
      throw new IllegalArgumentException("Path traversal outside root: " + documentId);
    }
    return resolved;
  }

  private String toFsDocId(File file) {
    String rootCanonical = canonicalPath(rootDir);
    String fileCanonical = canonicalPath(file);
    if (fileCanonical.equals(rootCanonical)) {
      return ROOT_DOC_ID;
    }
    String prefix = rootCanonical + "/";
    String relative =
        fileCanonical.startsWith(prefix)
            ? fileCanonical.substring(prefix.length())
            : fileCanonical;
    return ROOT_DOC_ID + "/" + relative;
  }

  private static void includeOpaqueDoc(MatrixCursor cursor, OpaqueDoc doc) {
    int flags =
        doc.isDirectory()
            ? (Document.FLAG_DIR_SUPPORTS_CREATE | Document.FLAG_SUPPORTS_DELETE)
            : (Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE);
    long size = doc.file != null ? doc.file.length() : 0L;
    long lastModified = doc.file != null ? doc.file.lastModified() : 0L;
    includeRow(cursor, doc.id, doc.displayName, doc.mimeType, flags, size, lastModified);
  }

  private static String inferMimeType(String fileName) {
    int dot = fileName.lastIndexOf('.');
    String ext = dot >= 0 ? fileName.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    String resolved = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    if (resolved != null) {
      return resolved;
    }
    if ("json".equals(ext)) {
      return "application/json";
    }
    if ("zip".equals(ext)) {
      return "application/zip";
    }
    return "application/octet-stream";
  }

  private void includeFsFile(MatrixCursor cursor, String docId, File file) {
    boolean isDir = file.isDirectory();
    String mimeType = isDir ? Document.MIME_TYPE_DIR : inferMimeType(file.getName());

    int flags;
    if (isDir) {
      flags =
          Document.FLAG_DIR_SUPPORTS_CREATE
              | Document.FLAG_SUPPORTS_DELETE
              | (supportsRename && !ROOT_DOC_ID.equals(docId) ? Document.FLAG_SUPPORTS_RENAME : 0);
    } else {
      flags =
          Document.FLAG_SUPPORTS_WRITE
              | Document.FLAG_SUPPORTS_DELETE
              | (supportsRename ? Document.FLAG_SUPPORTS_RENAME : 0);
    }
    includeRow(
        cursor,
        docId,
        ROOT_DOC_ID.equals(docId) ? "root" : file.getName(),
        mimeType,
        flags,
        isDir ? 0L : file.length(),
        file.lastModified());
  }

  private static void includeRow(
      MatrixCursor cursor,
      String docId,
      String displayName,
      String mimeType,
      int flags,
      long size,
      long lastModified) {
    MatrixCursor.RowBuilder row = cursor.newRow();
    for (String column : cursor.getColumnNames()) {
      if (Document.COLUMN_DOCUMENT_ID.equals(column)) {
        row.add(docId);
      } else if (Document.COLUMN_DISPLAY_NAME.equals(column)) {
        row.add(displayName);
      } else if (Document.COLUMN_MIME_TYPE.equals(column)) {
        row.add(mimeType);
      } else if (Document.COLUMN_FLAGS.equals(column)) {
        row.add(flags);
      } else if (Document.COLUMN_SIZE.equals(column)) {
        row.add(size);
      } else if (Document.COLUMN_LAST_MODIFIED.equals(column)) {
        row.add(lastModified);
      } else {
        row.add(null);
      }
    }
  }

  private static String canonicalPath(File file) {
    try {
      return file.getCanonicalPath();
    } catch (IOException ex) {
      throw new IllegalStateException("Unable to resolve canonical path for " + file, ex);
    }
  }

  private static void createNewFileOrThrow(File file) {
    try {
      if (!file.createNewFile() && !file.exists()) {
        throw new IllegalStateException("Failed to create " + file);
      }
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to create " + file, ex);
    }
  }

  private static boolean createNewFileChecked(File file) {
    try {
      return file.createNewFile();
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to create " + file, ex);
    }
  }

  private static void writeFileBytes(File file, byte[] bytes) {
    try (FileOutputStream out = new FileOutputStream(file, false)) {
      out.write(bytes);
      out.flush();
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to seed file " + file, ex);
    }
  }

  private static boolean deleteRecursively(File target) {
    if (!target.exists()) {
      return true;
    }
    if (target.isDirectory()) {
      File[] children = target.listFiles();
      if (children != null) {
        for (File child : children) {
          if (!deleteRecursively(child)) {
            return false;
          }
        }
      }
    }
    return target.delete();
  }

  private static byte[] readFileBytes(File file) {
    try (FileInputStream in = new FileInputStream(file);
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] buffer = new byte[8192];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to read " + file, ex);
    }
  }
}
