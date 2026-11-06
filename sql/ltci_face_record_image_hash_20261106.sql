-- ============================================================
-- 2026-11-06  人脸建档表补 image_hash 列
-- ------------------------------------------------------------
-- 补什么洞：
--   「同一张照片不能给两个账号建档」原来只有主后端的兼容层在做，而且拿 embedding 列比对。
--   兼容层往 embedding 塞的是原图 SHA-256，8090 往同一列塞的是 AES-GCM 加密的 128 维特征，
--   两个值永远不可能相等 —— 只要 FACE_BASE_URL 指向 8090，这条查重就完全失效，
--   一张别人的照片可以给任意多个编号建底照。
--
--   把「原图哈希」单独成列，两个入口都写、都查，语义才一致。
--
-- 执行顺序：
--   1. 本脚本（一次即可，幂等：已存在会报 duplicate column，忽略即可）
--   2. 重启 8090 —— 它启动时也会自动检测并补列，本脚本只是给「没权限自动 DDL」的环境兜底
--
-- 注意：
--   历史记录的 image_hash 为空，不参与查重（那时也没存原图，无从补算）。
--   从本脚本执行之后建档的记录才开始互相查重。
-- ============================================================

ALTER TABLE ltci_face_record
  ADD COLUMN image_hash CHAR(64) NULL COMMENT '底照原图 SHA-256，跨账号查重用',
  ADD KEY idx_image_hash (image_hash);

-- 核对是否补上（应返回 1 行）
-- SELECT COLUMN_NAME, COLUMN_TYPE, COLUMN_COMMENT
--   FROM information_schema.COLUMNS
--  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ltci_face_record' AND COLUMN_NAME = 'image_hash';

-- 核对已建档记录里有多少条带上了原图哈希
-- SELECT COUNT(*) AS total, SUM(image_hash IS NOT NULL) AS hashed
--   FROM ltci_face_record WHERE deleted = 0;
