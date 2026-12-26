// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.io.FileOutputStream;
import java.security.KeyStore;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 主种子 Vault:格式与外部 Console 的 MasterSeedVault 保持一致
 * (<filesDir>/vault/master_seed.bin = [version=1][12B IV][ciphertext+tag],
 *  Android Keystore AES-256-GCM 别名 aurora_master_seed_v1)。
 */
final class AuroraMasterSeedVault {
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS = "aurora_master_seed_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int SEED_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final byte FORMAT_VERSION = 1;

    private final File mDir;
    private final File mFile;

    AuroraMasterSeedVault(Context context) {
        mDir = new File(context.getFilesDir(), "vault");
        makeOwnerOnlyDir(mDir);
        mFile = new File(mDir, "master_seed.bin");
    }

    synchronized byte[] getOrCreateMasterSeed() {
        byte[] existing = getMasterSeedOrNull();
        if (existing != null) return existing;
        byte[] seed = new byte[SEED_BYTES];
        new SecureRandom().nextBytes(seed);
        writeSeed(seed);
        return seed;
    }

    synchronized byte[] getMasterSeedOrNull() {
        if (!mFile.isFile()) return null;
        try {
            byte[] blob = readAll(mFile);
            byte[] seed = decrypt(blob);
            return seed != null && seed.length == SEED_BYTES ? seed : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void writeSeed(byte[] seed) {
        try {
            File tmp = new File(mDir, "master_seed.bin.tmp");
            byte[] blob = encrypt(seed);
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(blob);
                out.getFD().sync();
            } finally {
                out.close();
            }
            restrictToOwner(tmp);
            if (!tmp.renameTo(mFile)) {
                //noinspection ResultOfMethodCallIgnored
                mFile.delete();
                if (!tmp.renameTo(mFile)) {
                    throw new IllegalStateException("无法写入 Vault: " + mFile.getAbsolutePath());
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("写入 Vault 失败: " + e.getMessage(), e);
        }
    }

    private byte[] encrypt(byte[] seed) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] iv = cipher.getIV();
        byte[] body = cipher.doFinal(seed);
        byte[] out = new byte[1 + iv.length + body.length];
        out[0] = FORMAT_VERSION;
        System.arraycopy(iv, 0, out, 1, iv.length);
        System.arraycopy(body, 0, out, 1 + iv.length, body.length);
        return out;
    }

    private byte[] decrypt(byte[] blob) throws Exception {
        if (blob.length <= 1 + IV_BYTES) throw new IllegalArgumentException("Vault 密文过短");
        if (blob[0] != FORMAT_VERSION) throw new IllegalArgumentException("未知的 Vault 格式版本");
        byte[] iv = new byte[IV_BYTES];
        byte[] body = new byte[blob.length - 1 - IV_BYTES];
        System.arraycopy(blob, 1, iv, 0, IV_BYTES);
        System.arraycopy(blob, 1 + IV_BYTES, body, 0, body.length);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(TAG_BITS, iv));
        return cipher.doFinal(body);
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        SecretKey existing = (SecretKey) keyStore.getKey(ALIAS, null);
        if (existing != null) return existing;
        KeyGenerator generator =
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(
                new KeyGenParameterSpec.Builder(
                                ALIAS,
                                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setRandomizedEncryptionRequired(true)
                        .build());
        return generator.generateKey();
    }

    private static void makeOwnerOnlyDir(File dir) {
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        dir.setReadable(false, false);
        dir.setWritable(false, false);
        dir.setExecutable(false, false);
        dir.setReadable(true, true);
        dir.setWritable(true, true);
        dir.setExecutable(true, true);
    }

    private static void restrictToOwner(File f) {
        f.setReadable(false, false);
        f.setWritable(false, false);
        f.setExecutable(false, false);
        f.setReadable(true, true);
        f.setWritable(true, true);
    }

    private static byte[] readAll(File file) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            byte[] data = new byte[(int) file.length()];
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off == data.length) return data;
            byte[] shorter = new byte[off];
            System.arraycopy(data, 0, shorter, 0, off);
            return shorter;
        } finally {
            in.close();
        }
    }
}
