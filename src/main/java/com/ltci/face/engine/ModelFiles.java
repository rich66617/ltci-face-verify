package com.ltci.face.engine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * 模型文件定位工具。
 * <p>
 * 解决一个 Windows 上的坑：OpenCV 的 C++ 层（cv::dnn::readNet、FaceRecognizerSF 等）
 * 用窄字符 fopen 打开文件，**含中文的路径一律打不开**，报 "Can't read ONNX file"。
 * 项目在桌面上、路径带中文时必然踩到，所以统一在这里把模型复制到纯 ASCII 的临时目录再加载。
 */
public final class ModelFiles {

    private static final Logger log = LoggerFactory.getLogger(ModelFiles.class);

    private ModelFiles() {
    }

    /** 定位模型文件，返回一个 OpenCV 一定能打开的绝对路径。 */
    public static File locate(String path) {
        File f = new File(path);
        if (!f.isAbsolute()) {
            f = new File(System.getProperty("user.dir"), path);
        }
        return f;
    }

    /** 返回可安全传给 OpenCV C++ 层的路径；必要时先暂存到 ASCII 目录。 */
    public static String stage(String path) {
        File f = locate(path);
        if (!f.exists() || f.length() == 0) {
            throw new IllegalStateException("模型文件不存在或为空: " + f.getAbsolutePath());
        }
        String abs = f.getAbsolutePath();
        if (isAscii(abs)) {
            return abs;
        }
        File dir = tempModelDir();
        File staged = new File(dir, f.getName());
        try {
            if (!staged.exists() || staged.length() != f.length()) {
                Files.copy(f.toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING);
                log.info("模型路径含非 ASCII 字符，已暂存到 {}", staged.getAbsolutePath());
            }
        } catch (IOException e) {
            throw new IllegalStateException("模型暂存失败: " + e.getMessage(), e);
        }
        return staged.getAbsolutePath();
    }

    public static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) {
                return false;
            }
        }
        return true;
    }

    private static File tempModelDir() {
        String tmp = System.getProperty("java.io.tmpdir");
        File base = isAscii(tmp) ? new File(tmp) : new File("C:/Windows/Temp");
        File dir = new File(base, "ltci-face-models");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建模型暂存目录: " + dir.getAbsolutePath());
        }
        return dir;
    }
}
