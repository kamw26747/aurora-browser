// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 环境种子派生(与 console/.../seed/EnvSeed.kt 逐字节一致):
 * envSeed = HMAC-SHA256(key = masterSeed, msg = "aurora:v1:env|" + envId) 的小写 hex。
 */
final class AuroraEnvSeed {
    private static final String ENV_PREFIX = "aurora:v1:env|";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private AuroraEnvSeed() {}

    static String envSeedHex(byte[] masterSeed, String envId) {
        if (masterSeed == null || masterSeed.length == 0) {
            throw new IllegalArgumentException("masterSeed 不能为空");
        }
        if (envId == null || envId.isEmpty()) {
            throw new IllegalArgumentException("envId 不能为空");
        }
        return hmacSha256Hex(masterSeed, (ENV_PREFIX + envId).getBytes(StandardCharsets.UTF_8));
    }

    static String hmacSha256Hex(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] out = mac.doFinal(message);
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                int v = b & 0xff;
                sb.append(HEX[v >>> 4]);
                sb.append(HEX[v & 0x0f]);
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 失败: " + e.getMessage(), e);
        }
    }
}
