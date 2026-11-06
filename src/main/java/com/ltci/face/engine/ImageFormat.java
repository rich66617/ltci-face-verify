package com.ltci.face.engine;

/**
 * 从字节头判断图片格式。
 * <p>
 * 手机上传失败时最常见的问法就是"图片无法解码"，但真正原因通常是格式不对（HEIC/AVIF）
 * 或者文件其实是空的。把判断结果写进错误消息和日志，一次就能定位。
 */
public final class ImageFormat {

    private ImageFormat() {
    }

    public static String describe(byte[] b) {
        if (b == null || b.length == 0) {
            return "空文件";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "JPEG";
        }
        if (b.length >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "PNG";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "WebP";
        }
        if (b.length >= 4 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') {
            return "GIF";
        }
        if (b.length >= 2 && b[0] == 'B' && b[1] == 'M') {
            return "BMP";
        }
        if (b.length >= 4 && ((b[0] == 'I' && b[1] == 'I' && b[2] == 0x2A && b[3] == 0)
                || (b[0] == 'M' && b[1] == 'M' && b[2] == 0 && b[3] == 0x2A))) {
            return "TIFF";
        }
        // ISO BMFF：偏移 4 处为 "ftyp"，其后 4 字节为品牌
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            String brand = new String(b, 8, 4, java.nio.charset.StandardCharsets.ISO_8859_1).toLowerCase();
            if (brand.startsWith("heic") || brand.startsWith("heix") || brand.startsWith("hevc")
                    || brand.startsWith("mif1") || brand.startsWith("msf1") || brand.startsWith("heim")) {
                return "HEIC/HEIF";
            }
            if (brand.startsWith("avif") || brand.startsWith("avis")) {
                return "AVIF";
            }
            return "ISO-BMFF(" + brand + ")";
        }
        return "未知格式";
    }

    /** 前 n 字节的十六进制，用于日志排查。 */
    public static String hexHead(byte[] b, int n) {
        if (b == null || b.length == 0) {
            return "";
        }
        int len = Math.min(n, b.length);
        StringBuilder sb = new StringBuilder(len * 3);
        for (int i = 0; i < len; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%02X", b[i] & 0xFF));
        }
        return sb.toString();
    }
}
