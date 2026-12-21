package com.blebulb.app.update;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/** Exposes only verified APKs in the private updates cache to the system installer. */
public final class UpdateApkProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode) || uri == null || uri.getPathSegments().size() != 2
                || !"updates".equals(uri.getPathSegments().get(0))) {
            throw new FileNotFoundException("Invalid update APK URI");
        }
        String name = uri.getPathSegments().get(1);
        if (!name.matches("[a-zA-Z0-9._-]+\\.apk")) {
            throw new FileNotFoundException("Invalid APK name");
        }
        File dir = new File(getContext().getCacheDir(), "updates");
        File apk = new File(dir, name);
        try {
            if (!apk.getCanonicalFile().getParentFile().equals(dir.getCanonicalFile())
                    || !apk.isFile() || apk.length() <= 0) {
                throw new FileNotFoundException("Verified update APK is unavailable");
            }
            return ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only provider");
    }
}
