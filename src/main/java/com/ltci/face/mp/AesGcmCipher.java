package com.ltci.face.mp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 人脸特征向量的 AES-GCM 加解密。
 * <p>
 * 生物特征属于敏感个人信息，正式环境必须加密后入库。
 * 密钥通过 {@code face.mp.encryption-key} 配置，推荐直接给 32 字节的 Base64。
 * 留空时按明文读写，仅用于本地开发，启动时会打印警告。
 */
@Component
public class AesGcmCipher {

    private static final Logger log = LoggerFactory.getLogger(AesGcmCipher.class);
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;

    public AesGcmCipher(@Value("${face.mp.encryption-key:}") String configured) {
        if (configured == null || configured.isBlank()) {
            this.key = null;
            log.warn("face.mp.encryption-key 未配置，人脸特征将明文写入数据库；仅限开发环境，生产必须配置 32 字节 Base64 密钥");
            return;
        }
        this.key = new SecretKeySpec(deriveKey(configured), "AES");
    }

    public byte[] encrypt(byte[] plain) {
        if (key == null) {
            return plain;
        }
        try {
            byte[] iv = new byte[IV_LEN];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(plain);
            byte[] out = new byte[IV_LEN + cipherText.length];
            System.arraycopy(iv, 0, out, 0, IV_LEN);
            System.arraycopy(cipherText, 0, out, IV_LEN, cipherText.length);
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("人脸特征加密失败：" + e.getMessage(), e);
        }
    }

    public byte[] decrypt(byte[] data) {
        if (key == null) {
            return data;
        }
        if (data == null || data.length < IV_LEN + 16) {
            throw new IllegalStateException("人脸特征密文长度异常，无法解密");
        }
        try {
            byte[] iv = new byte[IV_LEN];
            System.arraycopy(data, 0, iv, 0, IV_LEN);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return cipher.doFinal(data, IV_LEN, data.length - IV_LEN);
        } catch (Exception e) {
            throw new IllegalStateException("人脸特征解密失败，请检查 face.mp.encryption-key 是否与入库时一致：" + e.getMessage(), e);
        }
    }

    public boolean enabled() {
        return key != null;
    }

    /** 优先按 Base64 解出 32 字节；不符合时用 SHA-256 派生，保证配置写错也能启动。 */
    private static byte[] deriveKey(String configured) {
        try {
            byte[] raw = Base64.getDecoder().decode(configured.trim());
            if (raw.length == 32) {
                return raw;
            }
            log.warn("face.mp.encryption-key Base64 解码后不是 32 字节，改用 SHA-256 派生密钥");
        } catch (IllegalArgumentException e) {
            log.warn("face.mp.encryption-key 不是合法 Base64，改用 SHA-256 派生密钥");
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(configured.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("无法派生人脸特征加密密钥：" + e.getMessage(), e);
        }
    }
}
