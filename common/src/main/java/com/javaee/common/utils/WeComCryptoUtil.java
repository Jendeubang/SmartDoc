package com.javaee.common.utils;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Official WeCom (Enterprise WeChat) callback signature verification and AES-256-CBC
 * PKCS#7 message encryption/decryption utility (zero third-party dependencies).
 *
 * Protocol spec: https://developer.work.weixin.qq.com/document/path/90968
 */
public final class WeComCryptoUtil {
    private static final int BLOCK_SIZE = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private WeComCryptoUtil() {
    }

    public static String sign(String token, String timestamp, String nonce, String encryptedPayload) {
        String[] parts = new String[]{
                nullToEmpty(token),
                nullToEmpty(timestamp),
                nullToEmpty(nonce),
                nullToEmpty(encryptedPayload)
        };
        Arrays.sort(parts);
        String joined = String.join("", parts);
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest(joined.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-1 计算失败", e);
        }
    }

    public static boolean verifySignature(String expectedSignature, String token, String timestamp,
                                          String nonce, String encryptedPayload) {
        if (expectedSignature == null || expectedSignature.isBlank()) return false;
        String computed = sign(token, timestamp, nonce, encryptedPayload);
        return MessageDigest.isEqual(
                expectedSignature.trim().toLowerCase().getBytes(StandardCharsets.UTF_8),
                computed.getBytes(StandardCharsets.UTF_8));
    }

    public static String decrypt(String encodingAesKey, String expectedCorpId, String cipherBase64) {
        byte[] aesKey = decodeAesKey(encodingAesKey);
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            SecretKeySpec keySpec = new SecretKeySpec(aesKey, "AES");
            IvParameterSpec iv = new IvParameterSpec(Arrays.copyOfRange(aesKey, 0, 16));
            cipher.init(Cipher.DECRYPT_MODE, keySpec, iv);
            byte[] raw = cipher.doFinal(Base64.getDecoder().decode(cipherBase64.trim()));
            byte[] unpadded = pkcs7Unpad(raw);
            if (unpadded.length < 20) {
                throw new IllegalArgumentException("密文长度不合法");
            }
            int msgLen = ByteBuffer.wrap(unpadded, 16, 4).getInt();
            if (msgLen < 0 || 20 + msgLen > unpadded.length) {
                throw new IllegalArgumentException("消息长度字段越界");
            }
            String plaintext = new String(unpadded, 20, msgLen, StandardCharsets.UTF_8);
            String receiveId = new String(unpadded, 20 + msgLen, unpadded.length - (20 + msgLen), StandardCharsets.UTF_8);
            if (expectedCorpId != null && !expectedCorpId.isBlank() && !expectedCorpId.equals(receiveId)) {
                throw new SecurityException("企业微信 CorpID 校验不匹配");
            }
            return plaintext;
        } catch (SecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("企业微信消息解密失败: " + e.getMessage(), e);
        }
    }

    public static String encrypt(String encodingAesKey, String corpId, String plaintext) {
        byte[] aesKey = decodeAesKey(encodingAesKey);
        byte[] random16 = new byte[16];
        RANDOM.nextBytes(random16);
        byte[] msgBytes = nullToEmpty(plaintext).getBytes(StandardCharsets.UTF_8);
        byte[] corpBytes = nullToEmpty(corpId).getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(16 + 4 + msgBytes.length + corpBytes.length);
        buf.put(random16);
        buf.putInt(msgBytes.length);
        buf.put(msgBytes);
        buf.put(corpBytes);
        byte[] padded = pkcs7Pad(buf.array());
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            SecretKeySpec keySpec = new SecretKeySpec(aesKey, "AES");
            IvParameterSpec iv = new IvParameterSpec(Arrays.copyOfRange(aesKey, 0, 16));
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, iv);
            return Base64.getEncoder().encodeToString(cipher.doFinal(padded));
        } catch (Exception e) {
            throw new IllegalStateException("企业微信消息加密失败: " + e.getMessage(), e);
        }
    }

    /**
     * Extracts a simple XML tag value (supports both CDATA and plain element text) without enabling XXE.
     */
    public static String extractXmlTag(String xml, String tagName) {
        if (xml == null || tagName == null || tagName.isBlank()) return null;
        Pattern cdata = Pattern.compile("<" + Pattern.quote(tagName) + ">\\s*<!\\[CDATA\\[(.*?)]]>\\s*</" + Pattern.quote(tagName) + ">", Pattern.DOTALL);
        Matcher m1 = cdata.matcher(xml);
        if (m1.find()) return m1.group(1);
        Pattern plain = Pattern.compile("<" + Pattern.quote(tagName) + ">([^<]*)</" + Pattern.quote(tagName) + ">", Pattern.DOTALL);
        Matcher m2 = plain.matcher(xml);
        return m2.find() ? m2.group(1).trim() : null;
    }

    private static byte[] decodeAesKey(String encodingAesKey) {
        if (encodingAesKey == null || encodingAesKey.trim().length() != 43) {
            throw new IllegalArgumentException("EncodingAESKey 必须为 43 位字符");
        }
        return Base64.getDecoder().decode(encodingAesKey.trim() + "=");
    }

    private static byte[] pkcs7Pad(byte[] input) {
        int pad = BLOCK_SIZE - (input.length % BLOCK_SIZE);
        if (pad == 0) pad = BLOCK_SIZE;
        byte[] out = Arrays.copyOf(input, input.length + pad);
        Arrays.fill(out, input.length, out.length, (byte) pad);
        return out;
    }

    private static byte[] pkcs7Unpad(byte[] input) {
        if (input.length == 0) return input;
        int pad = input[input.length - 1] & 0xFF;
        if (pad < 1 || pad > BLOCK_SIZE || pad > input.length) {
            return input;
        }
        return Arrays.copyOfRange(input, 0, input.length - pad);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
