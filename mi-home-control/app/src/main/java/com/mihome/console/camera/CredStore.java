package com.mihome.console.camera;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 凭据本地加密存储。密钥放在 AndroidKeyStore（不可导出），密文放私有 SharedPreferences。
 * allowBackup=false + 不写日志，避免账号/token 通过备份或日志外泄。
 */
public final class CredStore {
    private static final String TAG = "CredStore";
    private static final String PREF = "secure";
    private static final String ALIAS = "xiaomicamera_aes";

    public static final String USER = "user";
    public static final String PASS = "pass";
    public static final String UID = "uid";
    public static final String TOKEN = "token";
    public static final String STREAM = "stream";
    public static final String REGION = "region";
    public static final String DEVICE = "device";

    private CredStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            KeyStore.SecretKeyEntry entry =
                    (KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null);
            return entry.getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    public static void put(Context c, String k, String v) {
        if (v == null || v.isEmpty()) {
            prefs(c).edit().remove(k).apply();
            return;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(v.getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            buf.write(iv);
            buf.write(ct);
            prefs(c).edit().putString(k,
                    Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP)).apply();
        } catch (Exception e) {
            Log.e(TAG, "encrypt failed", e);
        }
    }

    public static String get(Context c, String k, String def) {
        String s = prefs(c).getString(k, null);
        if (s == null) return def;
        try {
            byte[] raw = Base64.decode(s, Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(),
                    new GCMParameterSpec(128, raw, 0, 12));
            return new String(cipher.doFinal(raw, 12, raw.length - 12),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.e(TAG, "decrypt failed", e);
            return def;
        }
    }

    public static boolean has(Context c, String k) {
        return prefs(c).contains(k);
    }

    public static void clear(Context c) {
        prefs(c).edit().clear().apply();
    }
}
