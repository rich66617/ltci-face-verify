package com.ltci.face.mp;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 人脸建档特征库。
 * <p>
 * 只存 128 维特征向量，<b>不存原图</b>——这是合规底线：原图一旦落盘，
 * 泄露就是生物特征信息泄露，而特征向量不可还原成人脸。
 * <p>
 * 两种存储模式，由 {@code face.mp.store} 控制：
 * <ul>
 *   <li>{@code file} —— 本地 TSV，便于无数据库环境演示与算法调试（默认）</li>
 *   <li>{@code mysql} —— 写入 {@code ltci_face_record}，生产使用；特征先 AES-GCM 加密再入库</li>
 * </ul>
 * 建表脚本见工程根目录 {@code sql/ltci_face_record_20261102.sql}。
 * <p>
 * <b>为什么要记 source / operator / version</b>：底照是整个核身链路的信任根。
 * 审计问"这张底照哪来的、谁确认是本人、后来谁换过"，如果只存一个 embedding，
 * 这三个问题一个都答不上来。所以每次改动都追加一条到变更表，
 * 主表只保留当前有效版本（免得多版本比对逻辑变复杂）。
 */
@Component
public class FaceTemplateStore {

    private static final Logger log = LoggerFactory.getLogger(FaceTemplateStore.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    /** 当前小程序链路统一按 mpUserId 建档，user_type 固定 MP；接入后台人员库时可改成 ASSESSOR / WORKER / INSURED。 */
    private static final String DEFAULT_USER_TYPE = "MP";

    private static final String SELECT_ONE = """
            SELECT user_id, embedding, algo, updated_at, created_at, source, operator_id, version
            FROM ltci_face_record
            WHERE user_id = ? AND user_type = ? AND deleted = 0
            LIMIT 1
            """;

    /**
     * 一条建档记录。
     *
     * @param source   底照来源：ONSITE 现场采集 / REMOTE 远程收照 / ID_CARD 证件照
     * @param operator 建档操作人（谁确认这张照片是本人）
     * @param version  版本号，从 1 开始，换底照递增
     */
    public record Template(String userId, float[] embedding, String algo, String createdAt,
                           String source, String operator, int version) {
    }

    private record Row(long id, int version, int deleted, byte[] embedding) {
    }

    private final String mode;
    private final Path file;
    private final Path historyFile;
    private final String userType;
    private final JdbcTemplate jdbc;
    private final AesGcmCipher cipher;
    private final Map<String, Template> store = new ConcurrentHashMap<>();

    public FaceTemplateStore(@Value("${face.mp.store:file}") String mode,
                             @Value("${face.mp.template-file:face-templates.tsv}") String file,
                             @Value("${face.mp.template-history-file:face-templates.history.tsv}") String historyFile,
                             @Value("${face.mp.user-type:MP}") String userType,
                             DataSource dataSource,
                             AesGcmCipher cipher) {
        this.mode = normalizeMode(mode);
        this.file = Paths.get(file);
        this.historyFile = Paths.get(historyFile);
        this.userType = (userType == null || userType.isBlank()) ? DEFAULT_USER_TYPE : userType.trim();
        this.jdbc = isMysql() ? new JdbcTemplate(dataSource) : null;
        this.cipher = cipher;
    }

    private boolean isMysql() {
        return "mysql".equals(mode);
    }

    private static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "file";
        }
        String m = mode.trim().toLowerCase();
        return "mysql".equals(m) ? "mysql" : "file";
    }

    @PostConstruct
    void load() {
        if (isMysql()) {
            loadMysql();
        } else {
            loadFile();
        }
    }

    private void loadMysql() {
        try {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ltci_face_record WHERE user_type = ? AND deleted = 0",
                    Integer.class, userType);
            log.info("人脸建档库已连接 MySQL：表 ltci_face_record，user_type={}，有效档案 {} 条，特征加密={}",
                    userType, count, cipher.enabled() ? "AES-GCM" : "明文(开发)");
        } catch (RuntimeException e) {
            throw new IllegalStateException("人脸建档库 MySQL 初始化失败：请先执行 sql/ltci_face_record_20261102.sql，"
                    + "并检查 spring.datasource 配置。原因：" + e.getMessage(), e);
        }
    }

    private void loadFile() {
        if (!Files.exists(file)) {
            log.info("人脸建档库不存在，首次建档时自动创建：{}", file.toAbsolutePath());
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int bad = 0;
            for (String line : lines) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                Template t = parse(line);
                if (t == null) {
                    bad++;
                    continue;
                }
                store.put(t.userId(), t);
            }
            log.info("人脸建档库已加载 {} 条{}：{}", store.size(),
                    bad > 0 ? "（跳过 " + bad + " 条损坏记录）" : "", file.toAbsolutePath());
        } catch (IOException e) {
            // 建档库损坏不能拖垮整个服务，否则连活体调试都做不了
            log.error("人脸建档库读取失败，本次以空库运行：{} ({})", file.toAbsolutePath(), e.getMessage());
        }
    }

    public Optional<Template> get(String userId) {
        if (isMysql()) {
            List<Template> rows = jdbc.query(SELECT_ONE,
                    (rs, i) -> new Template(
                            rs.getString("user_id"),
                            fromBytes(cipher.decrypt(rs.getBytes("embedding"))),
                            rs.getString("algo"),
                            fmt(rs.getTimestamp("updated_at") != null
                                    ? rs.getTimestamp("updated_at") : rs.getTimestamp("created_at")),
                            rs.getString("source"),
                            rs.getString("operator_id"),
                            rs.getInt("version")),
                    userId, userType);
            return rows.stream().findFirst();
        }
        return Optional.ofNullable(store.get(userId));
    }

    public boolean exists(String userId) {
        if (isMysql()) {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ltci_face_record WHERE user_id = ? AND user_type = ? AND deleted = 0",
                    Integer.class, userId, userType);
            return n != null && n > 0;
        }
        return store.containsKey(userId);
    }

    public int size() {
        if (isMysql()) {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ltci_face_record WHERE user_type = ? AND deleted = 0",
                    Integer.class, userType);
            return n == null ? 0 : n;
        }
        return store.size();
    }

    /**
     * 建档 / 换底照。已有档案时版本号递增，旧版本只留在变更表里。
     */
    @Transactional
    public Template save(String userId, float[] embedding, String algo, String source, String operator) {
        if (isMysql()) {
            return saveMysql(userId, embedding, algo, source, operator);
        }
        Template old = store.get(userId);
        int version = old == null ? 1 : old.version() + 1;
        Template t = new Template(userId, embedding, algo, TS.format(Instant.now()),
                blankTo(source, "ONSITE"), blankTo(operator, "-"), version);
        store.put(userId, t);
        flush();
        appendHistory(old == null ? "ENROLL" : "REPLACE", t);
        log.info("{} uid={} version={} source={} operator={}",
                old == null ? "建档" : "换底照", userId, version, t.source(), t.operator());
        return t;
    }

    private Template saveMysql(String userId, float[] embedding, String algo, String source, String operator) {
        String src = blankTo(source, "ONSITE");
        String op = blankTo(operator, "-");
        byte[] encrypted = cipher.encrypt(toBytes(embedding));
        String hash = sha256Hex(toBytes(embedding));

        List<Row> rows = jdbc.query(
                "SELECT id, version, deleted, embedding FROM ltci_face_record "
                        + "WHERE user_id = ? AND user_type = ? ORDER BY id DESC LIMIT 1",
                (rs, i) -> new Row(rs.getLong("id"), rs.getInt("version"), rs.getInt("deleted"),
                        rs.getBytes("embedding")),
                userId, userType);

        long recordId;
        int version;
        String event;
        if (rows.isEmpty()) {
            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO ltci_face_record"
                                + "(user_id, user_type, embedding, algo, source, operator_id, version, status, created_at, updated_at) "
                                + "VALUES(?,?,?,?,?,?,1,1,NOW(),NOW())",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, userId);
                ps.setString(2, userType);
                ps.setBytes(3, encrypted);
                ps.setString(4, algo);
                ps.setString(5, src);
                ps.setString(6, op);
                return ps;
            }, keyHolder);
            Number key = keyHolder.getKey();
            if (key == null) {
                throw new IllegalStateException("人脸建档写入失败：未取得自增主键");
            }
            recordId = key.longValue();
            version = 1;
            event = "ENROLL";
        } else {
            Row row = rows.get(0);
            recordId = row.id();
            version = row.version() + 1;
            event = row.deleted() == 0 ? "REPLACE" : "ENROLL";
            jdbc.update("UPDATE ltci_face_record SET embedding = ?, algo = ?, source = ?, operator_id = ?, "
                            + "version = ?, status = 1, deleted = 0, updated_at = NOW() WHERE id = ?",
                    encrypted, algo, src, op, version, recordId);
        }

        insertLog(recordId, userId, event, src, op, version, hash, null);
        log.info("{} uid={} version={} source={} operator={} 存储=MySQL",
                "ENROLL".equals(event) ? "建档" : "换底照", userId, version, src, op);
        return new Template(userId, embedding, algo, TS.format(Instant.now()), src, op, version);
    }

    @Transactional
    public boolean remove(String userId) {
        if (isMysql()) {
            return removeMysql(userId);
        }
        Template old = store.remove(userId);
        if (old != null) {
            flush();
            appendHistory("DELETE", old);
        }
        return old != null;
    }

    private boolean removeMysql(String userId) {
        List<Row> rows = jdbc.query(
                "SELECT id, version, deleted, embedding FROM ltci_face_record "
                        + "WHERE user_id = ? AND user_type = ? AND deleted = 0 LIMIT 1",
                (rs, i) -> new Row(rs.getLong("id"), rs.getInt("version"), rs.getInt("deleted"),
                        rs.getBytes("embedding")),
                userId, userType);
        if (rows.isEmpty()) {
            return false;
        }
        Row row = rows.get(0);
        jdbc.update("UPDATE ltci_face_record SET deleted = 1, status = 0, updated_at = NOW() WHERE id = ?",
                row.id());
        insertLog(row.id(), userId, "DELETE", null, null, row.version(),
                sha256Hex(cipher.decrypt(row.embedding())), "用户注销或撤回同意");
        log.info("删档 uid={} 存储=MySQL", userId);
        return true;
    }

    private void insertLog(long recordId, String userId, String event, String source, String operator,
                           int version, String embeddingHash, String reason) {
        jdbc.update("INSERT INTO ltci_face_record_log"
                        + "(record_id, user_id, user_type, event, source, operator_id, version, embedding_hash, reason) "
                        + "VALUES(?,?,?,?,?,?,?,?,?)",
                recordId, userId, userType, event, source, operator, version, embeddingHash, reason);
    }

    /************************ 文件模式（演示/离线） ************************/

    /** 全量重写。数量级是千人内，重写比增量维护简单且不会写坏。 */
    private void flush() {
        List<String> lines = new ArrayList<>();
        lines.add("# userId\talgo\tcreatedAt\tsource\toperator\tversion\tembedding"
                + "   仅存特征向量，不存原图；本文件含生物特征，禁止进仓库/外发");
        for (Template t : store.values()) {
            lines.add(join(t));
        }
        try {
            Path abs = file.toAbsolutePath();
            Path parent = abs.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(abs, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("人脸建档库写入失败：{}", e.getMessage());
        }
    }

    /** 追加式留痕，只增不改。审计要的就是这个。 */
    private void appendHistory(String event, Template t) {
        String line = TS.format(Instant.now()) + "\t" + event + "\t" + join(t) + System.lineSeparator();
        try {
            Path abs = historyFile.toAbsolutePath();
            Path parent = abs.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(abs, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.error("建档变更记录写入失败：{}", e.getMessage());
        }
    }

    private static String join(Template t) {
        return t.userId() + "\t" + t.algo() + "\t" + t.createdAt() + "\t" + t.source() + "\t"
                + t.operator() + "\t" + t.version() + "\t" + joinEmbedding(t.embedding());
    }

    /** 兼容旧的四列格式（userId/algo/createdAt/embedding），老文件不用手工迁移。 */
    private static Template parse(String line) {
        String[] p = line.split("\t", -1);
        if (p.length >= 7) {
            float[] emb = parseEmbedding(p[6]);
            return emb == null ? null
                    : new Template(p[0], emb, p[1], p[2], p[3], p[4], intOf(p[5], 1));
        }
        if (p.length >= 4) {
            float[] emb = parseEmbedding(p[3]);
            return emb == null ? null : new Template(p[0], emb, p[1], p[2], "UNKNOWN", "-", 1);
        }
        return null;
    }

    private static int intOf(String s, int dft) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return dft;
        }
    }

    private static String blankTo(String s, String dft) {
        return (s == null || s.isBlank()) ? dft : s.replace('\t', ' ').replace('\n', ' ').trim();
    }

    private static String joinEmbedding(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 10);
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Float.toString(v[i]));
        }
        return sb.toString();
    }

    private static float[] parseEmbedding(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String[] cells = s.split(",");
        if (cells.length < 32) {
            return null;
        }
        float[] v = new float[cells.length];
        try {
            for (int i = 0; i < cells.length; i++) {
                v[i] = Float.parseFloat(cells[i].trim());
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return v;
    }

    /************************ 公共工具 ************************/

    private static String fmt(Timestamp ts) {
        return ts == null ? "" : TS.format(ts.toInstant());
    }

    /** 特征向量固定按小端 float32 序列化，加密与哈希都不依赖读取端字节序。 */
    private static byte[] toBytes(float[] v) {
        ByteBuffer buf = ByteBuffer.allocate(v.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float f : v) {
            buf.putFloat(f);
        }
        return buf.array();
    }

    /** 与 {@link #toBytes(float[])} 对应：小端 float32 反序列化。 */
    private static float[] fromBytes(byte[] bytes) {
        if (bytes == null || bytes.length < Float.BYTES) {
            throw new IllegalStateException("人脸特征数据为空或长度异常");
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int n = bytes.length / Float.BYTES;
        float[] v = new float[n];
        for (int i = 0; i < n; i++) {
            v[i] = buf.getFloat();
        }
        return v;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("计算人脸特征哈希失败：" + e.getMessage(), e);
        }
    }
}
