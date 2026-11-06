package com.ltci.face.mp;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;

/**
 * 两种哈希，用途完全不同，不能互相替代。
 * <ul>
 *   <li><b>文件哈希</b>（SHA-256）—— 同一段视频原样重传，哈希一字不差。拦的是"懒得重录，直接发上次那段"。</li>
 *   <li><b>画面哈希</b>（dHash，64 位）—— 重新编码、改容器、剪掉片头片尾，文件哈希全变，画面没变。
 *       拦的是"稍微处理一下再传"。</li>
 * </ul>
 * 只算哈希不留原文件：视频里是真人，属于敏感个人信息，落盘就多一份泄露面。
 */
public final class FrameHash {

    private FrameHash() {
    }

    /** 文件级精确哈希，取前 16 位十六进制即可，没必要存全长。 */
    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(bytes);
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 画面感知哈希（dHash）：缩到 9×8 灰度，比较相邻两像素，得到 64 位指纹。
     * <p>
     * 选 dHash 不选 aHash，是因为 aHash 只看亮暗、对整体曝光变化敏感，
     * 而老人家里灯光偏黄偏暗是常态；dHash 看的是梯度方向，对亮度整体漂移更稳。
     *
     * @return 16 位十六进制；图片解不开时返回 null
     */
    public static String imageHash(byte[] imageBytes) {
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(imageBytes));
            if (src == null) {
                return null;
            }
            BufferedImage small = new BufferedImage(9, 8, BufferedImage.TYPE_BYTE_GRAY);
            Graphics2D g = small.createGraphics();
            g.drawImage(src, 0, 0, 9, 8, null);
            g.dispose();

            long hash = 0L;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    int left = small.getRaster().getSample(x, y, 0);
                    int right = small.getRaster().getSample(x + 1, y, 0);
                    hash = (hash << 1) | (left > right ? 1L : 0L);
                }
            }
            return String.format("%016x", hash);
        } catch (Exception e) {
            return null;
        }
    }

    /** 汉明距离：两个 64 位指纹有几个 bit 不同。0 表示画面几乎一模一样。 */
    public static int hamming(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return Integer.MAX_VALUE;
        }
        try {
            long x = Long.parseUnsignedLong(a, 16) ^ Long.parseUnsignedLong(b, 16);
            return Long.bitCount(x);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }
}
