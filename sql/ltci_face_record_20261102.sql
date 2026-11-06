-- 方案 2：人脸特征入库（MySQL 8.0）
-- 执行库：与主业务库一致（默认 ltci）
-- 说明：只存 128 维特征向量，不存人脸原图；特征由人脸服务用 AES-GCM 加密后写入。

CREATE TABLE IF NOT EXISTS ltci_face_record (
  id            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
  user_id       VARCHAR(64)   NOT NULL                COMMENT '人员标识，小程序端为 mpUserId',
  user_type     VARCHAR(20)   NOT NULL DEFAULT 'MP'   COMMENT 'MP 小程序账号 / ASSESSOR 评估员 / WORKER 护工 / INSURED 参保人',
  real_name     VARCHAR(64)   DEFAULT NULL            COMMENT '姓名，展示时脱敏',
  embedding     VARBINARY(1024) NOT NULL              COMMENT 'SFace 128 维 float32（512 字节），AES-GCM 加密后存',
  algo          VARCHAR(40)   NOT NULL DEFAULT 'opencv-sface' COMMENT '算法标识，换模型后需整表重刷',
  algo_version  VARCHAR(20)   DEFAULT NULL            COMMENT '模型版本（如 2021dec）',
  source        VARCHAR(20)   NOT NULL DEFAULT 'ONSITE' COMMENT 'ONSITE 现场采集 / REMOTE 远程收照 / ID_CARD 证件照 / SELF 小程序自助',
  operator_id   VARCHAR(64)   DEFAULT NULL            COMMENT '建档操作人',
  version       INT           NOT NULL DEFAULT 1      COMMENT '版本号，换底照递增',
  status        TINYINT       NOT NULL DEFAULT 1      COMMENT '1 有效 / 0 停用',
  created_at    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  deleted       TINYINT       NOT NULL DEFAULT 0      COMMENT '软删；重新建档时复用并置回 0',
  PRIMARY KEY (id),
  -- 一人一条主记录：删除后重新建档案复用同一行，历史留在 ltci_face_record_log
  UNIQUE KEY uk_user (user_id, user_type),
  KEY idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='人脸建档表：只存特征向量，不存原图';

CREATE TABLE IF NOT EXISTS ltci_face_record_log (
  id             BIGINT       NOT NULL AUTO_INCREMENT,
  record_id      BIGINT       NOT NULL              COMMENT 'ltci_face_record.id',
  user_id        VARCHAR(64)  NOT NULL,
  user_type      VARCHAR(20)  NOT NULL,
  event          VARCHAR(20)  NOT NULL              COMMENT 'ENROLL 建档 / REPLACE 换底照 / DELETE 删档',
  source         VARCHAR(20)  DEFAULT NULL,
  operator_id    VARCHAR(64)  DEFAULT NULL          COMMENT '操作人',
  version        INT          DEFAULT NULL,
  embedding_hash CHAR(64)     DEFAULT NULL          COMMENT '特征 SHA-256，用于核对是否换过而不落明文',
  reason         VARCHAR(255) DEFAULT NULL          COMMENT '换底照原因：老人消瘦 / 原照质量差 / 申诉',
  created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_user (user_id, user_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='人脸建档变更留痕：只增不改';
