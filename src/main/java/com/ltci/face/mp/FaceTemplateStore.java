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
    /** 跨账号人脸特征查重阈值：与核验通过线一致，达到即视为同一张脸 */
    private final float faceMatchThreshold;
    private final JdbcTemplate jdbc;
    private final AesGcmCipher cipher;
    private final Map<String, Template> store = new ConcurrentHashMap<>();
    /** file 模式下的暂存区（mysql 模式写库里另一条 user_type，不占这里） */
    private final Map<String, Template> pendingStore = new ConcurrentHashMap<>();
    /** 库里有没有 image_hash 列（原图查重用）。没有就自动补，补不上就关掉查重。 */
    private boolean hasImageHash;

    /**
     * 暂存底照的 user_type 后缀（2026-11-27）。
     *
     * <p><b>为什么用后缀而不是加一列</b>：{@code ltci_face_record} 有唯一键
     * {@code uk_user(user_id, user_type)}，一个账号只能有一条。加 status 或 deleted 做暂存会和
     * 现行底照抢同一行；把 user_type 换成 {@code MP_PENDING} 则两条记录并存、互不影响，
     * 而所有核验查询只认 {@link #userType}（MP），暂存天然不会被拿来比对。
     */
    private static final String PENDING_SUFFIX = "_PENDING";

    public FaceTemplateStore(@Value("${face.mp.store:file}") String mode,
                             @Value("${face.mp.template-file:face-templates.tsv}") String file,
                             @Value("${face.mp.template-history-file:face-templates.history.tsv}") String historyFile,
                             @Value("${face.mp.user-type:MP}") String userType,
                             @Value("${face.match-threshold:0.363}") float faceMatchThreshold,
                             DataSource dataSource,
                             AesGcmCipher cipher) {
        this.mode = normalizeMode(mode);
        this.file = Paths.get(file);
        this.historyFile = Paths.get(historyFile);
        this.userType = (userType == null || userType.isBlank()) ? DEFAULT_USER_TYPE : userType.trim();
        this.faceMatchThreshold = faceMatchThreshold;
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
            ensureImageHashColumn();
            log.info("人脸建档库已连接 MySQL：表 ltci_face_record，user_type={}，有效档案 {} 条，特征加密={}，原图查重={}",
                    userType, count, cipher.enabled() ? "AES-GCM" : "明文(开发)",
                    hasImageHash ? "开启" : "关闭");
        } catch (RuntimeException e) {
            throw new IllegalStateException("人脸建档库 MySQL 初始化失败：请先执行 sql/ltci_face_record_20261102.sql，"
                    + "并检查 spring.datasource 配置。原因：" + e.getMessage(), e);
        }
    }

    /**
     * 确保 {@code image_hash} 列存在（2026-11-06）。
     *
     * <p><b>补的是什么洞</b>：「同一张照片不能给两个账号建档」原来只做在主后端的兼容层，
     * 而且拿 embedding 列比对 —— 兼容层往 embedding 塞原图 SHA-256，
     * 8090 往同一列塞 AES-GCM 加密的 128 维特征，两个值永远不可能相等。
     * 于是只要 FACE_BASE_URL 指向 8090，这条查重就完全失效：一张照片能给两个编号建档。
     *
     * <p>原图哈希单独成一列，两个入口都写、都查，语义才一致。
     * 启动时自动补列（幂等）；补不上只 WARN 并关掉查重 —— 查重是附加防线，
     * 不能因为它把整个建档流程挡死。
     */
    private void ensureImageHashColumn() {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ltci_face_record' "
                            + "AND COLUMN_NAME = 'image_hash'", Integer.class);
            if (n != null && n > 0) {
                hasImageHash = true;
                return;
            }
            jdbc.execute("ALTER TABLE ltci_face_record ADD COLUMN image_hash CHAR(64) NULL "
                    + "COMMENT '底照原图 SHA-256，跨账号查重用', ADD KEY idx_image_hash (image_hash)");
            hasImageHash = true;
            log.info("ltci_face_record 已补 image_hash 列：历史记录该列为空，不参与跨账号查重");
        } catch (RuntimeException e) {
            hasImageHash = false;
            log.warn("image_hash 列不可用，跨账号同图查重已关闭（可手工执行 "
                    + "sql/ltci_face_record_image_hash_20261106.sql）：{}", e.getMessage());
        }
    }

    /**
     * 这张底照有没有被别的编号用过（按原图 SHA-256）。
     *
     * <p>只排自己，保证同一个人换底照不受影响。库不可用或列不存在时返回 null，
     * 交由调用方走「查重不可用」的正常路径。
     *
     * @return 占用该图的 userId；没有则 null
     */
    public String findOtherByImageHash(String imageHash, String excludeUserId) {
        if (!isMysql() || !hasImageHash || imageHash == null || imageHash.isBlank()) {
            return null;
        }
        try {
            List<String> rows = jdbc.queryForList(
                    "SELECT user_id FROM ltci_face_record WHERE user_type = ? AND deleted = 0 "
                            + "AND image_hash = ? AND user_id <> ? LIMIT 1",
                    String.class, userType, imageHash, excludeUserId);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (RuntimeException e) {
            log.warn("原图查重失败（不影响建档）：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 按人脸特征跨账号查重（2026-12-23）。
     *
     * <p><b>补的是什么洞</b>：原图哈希只能挡住「同一张照片文件」被两个账号复用；
     * 同一个人换一张重拍的照片，哈希不同就能再给另一个账号建档，核验又只跟本账号底照 1:1 比，
     * 等于一张脸可以绑多个账号。这里把新特征与库里所有有效底照（正式 MP + 暂存 MP_PENDING）
     * 做 1:N 比对，相似度达到核验通过线即视为同一张脸，拒绝给其他账号建档。
     *
     * <p>排除本人：同一个人换底照不受影响。库不可用或比对异常时返回 null（查重是附加防线，不挡死建档）。
     *
     * @return 相似度最高且达到阈值的其他账号；没有则 null
     */
    public FaceMatch findOtherByFace(float[] embedding, String excludeUserId, float threshold) {
        if (embedding == null || embedding.length == 0) {
            return null;
        }
        try {
            FaceMatch best = null;
            if (isMysql()) {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT user_id, embedding FROM ltci_face_record WHERE user_type IN (?, ?) "
                                + "AND deleted = 0 AND user_id <> ?",
                        userType, pendingType(), excludeUserId);
                for (Map<String, Object> r : rows) {
                    Object enc = r.get("embedding");
                    if (!(enc instanceof byte[] bytes) || bytes.length == 0) {
                        continue;
                    }
                    float[] other;
                    try {
                        other = fromBytes(cipher.decrypt(bytes));
                    } catch (RuntimeException e) {
                        continue;
                    }
                    if (other.length != embedding.length) {
                        continue;
                    }
                    double cos = cosine(embedding, other);
                    if (cos >= threshold && (best == null || cos > best.cosine())) {
                        best = new FaceMatch(String.valueOf(r.get("user_id")), cos);
                    }
                }
                return best;
            }
            for (Template t : store.values()) {
                if (excludeUserId != null && excludeUserId.equals(t.userId())) {
                    continue;
                }
                double cos = cosine(embedding, t.embedding());
                if (cos >= threshold && (best == null || cos > best.cosine())) {
                    best = new FaceMatch(t.userId(), cos);
                }
            }
            for (Template t : pendingStore.values()) {
                if (excludeUserId != null && excludeUserId.equals(t.userId())) {
                    continue;
                }
                double cos = cosine(embedding, t.embedding());
                if (cos >= threshold && (best == null || cos > best.cosine())) {
                    best = new FaceMatch(t.userId(), cos);
                }
            }
            return best;
        } catch (RuntimeException e) {
            log.warn("人脸特征查重失败（不影响建档）：{}", e.getMessage());
            return null;
        }
    }

    /** 跨账号人脸查重命中结果：占用账号与相似度 */
    public record FaceMatch(String userId, double cosine) {
    }

    /** 跨账号人脸查重命中时的统一提示（不透露占用账号是谁） */
    public static String duplicateFaceMessage(FaceMatch match) {
        return "该人脸已绑定其他账号（相似度 " + Math.round(match.cosine() * 100) + "%），一人只能绑定一个账号";
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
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
    // 两个重载都要标：外部无论调哪个都经过一次代理，事务才会真正开启。
    // 只标在 6 参版本上不行 —— 5 参版本内部转调属于自调用，不走代理，事务不生效。
    @Transactional
    public Template save(String userId, float[] embedding, String algo, String source, String operator) {
        return save(userId, embedding, algo, source, operator, null);
    }

    /**
     * 建档 / 换底照（带原图哈希）。
     *
     * @param imageHash 底照原图的 SHA-256，用于「同一张照片不能给两个账号建档」的跨账号查重。
     *                  传 null 表示调用方拿不到原图（例如后台只传了特征），该条不参与查重。
     */
    @Transactional
    public Template save(String userId, float[] embedding, String algo, String source, String operator,
                         String imageHash) {
        if (isMysql()) {
            return saveMysqlAs(userType, userId, embedding, algo, source, operator, imageHash);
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

    /**
     * 按指定 user_type 落库。正式底照传 {@link #userType}，暂存传 {@link #pendingType()}。
     *
     * @param ut 目标记录族（MP / MP_PENDING），决定唯一键落在哪一条上
     */
    private Template saveMysqlAs(String ut, String userId, float[] embedding, String algo, String source,
                                 String operator, String imageHash) {
        String src = blankTo(source, "ONSITE");
        String op = blankTo(operator, "-");
        byte[] encrypted = cipher.encrypt(toBytes(embedding));
        String hash = sha256Hex(toBytes(embedding));

        List<Row> rows = jdbc.query(
                "SELECT id, version, deleted, embedding FROM ltci_face_record "
                        + "WHERE user_id = ? AND user_type = ? ORDER BY id DESC LIMIT 1",
                (rs, i) -> new Row(rs.getLong("id"), rs.getInt("version"), rs.getInt("deleted"),
                        rs.getBytes("embedding")),
                userId, ut);

        long recordId;
        int version;
        String event;
        // 列不存在（老库没补）或调用方没给原图时，SQL 里就不带这一列，避免整条写入失败
        boolean withHash = hasImageHash && imageHash != null && !imageHash.isBlank();
        if (rows.isEmpty()) {
            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        withHash
                                ? "INSERT INTO ltci_face_record"
                                        + "(user_id, user_type, embedding, algo, source, operator_id, "
                                        + "version, status, image_hash, created_at, updated_at) "
                                        + "VALUES(?,?,?,?,?,?,1,1,?,NOW(),NOW())"
                                : "INSERT INTO ltci_face_record"
                                        + "(user_id, user_type, embedding, algo, source, operator_id, version, status, created_at, updated_at) "
                                        + "VALUES(?,?,?,?,?,?,1,1,NOW(),NOW())",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, userId);
                ps.setString(2, ut);
                ps.setBytes(3, encrypted);
                ps.setString(4, algo);
                ps.setString(5, src);
                ps.setString(6, op);
                if (withHash) {
                    ps.setString(7, imageHash);
                }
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
            jdbc.update(withHash
                            ? "UPDATE ltci_face_record SET embedding = ?, algo = ?, source = ?, operator_id = ?, "
                                    + "version = ?, status = 1, deleted = 0, image_hash = ?, updated_at = NOW() WHERE id = ?"
                            : "UPDATE ltci_face_record SET embedding = ?, algo = ?, source = ?, operator_id = ?, "
                                    + "version = ?, status = 1, deleted = 0, updated_at = NOW() WHERE id = ?",
                    withHash
                            ? new Object[] {encrypted, algo, src, op, version, imageHash, recordId}
                            : new Object[] {encrypted, algo, src, op, version, recordId});
        }

        insertLog(recordId, ut, userId, event, src, op, version, hash, null);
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
        insertLog(row.id(), userType, userId, "DELETE", null, null, row.version(),
                sha256Hex(cipher.decrypt(row.embedding())), "用户注销或撤回同意");
        log.info("删档 uid={} 存储=MySQL", userId);
        return true;
    }

    /************************ 暂存 → 转正（2026-11-27） ************************/

    private String pendingType() {
        return userType + PENDING_SUFFIX;
    }

    /**
     * 暂存一条底照特征（重采申请提交时用）。
     *
     * <p><b>为什么要暂存</b>：老人提交申请时人就在现场，这时算特征、跑活体，不合格当场重拍，
     * 成本最低。等到经办点「通过」再建档，一旦 8090 抖动，经办审不下去，界面只能让老人重拍 ——
     * 为了服务抖一下再跑一趟，是冤枉人。
     *
     * <p>暂存写在 {@code user_type='MP_PENDING'} 上，核验只查 {@code MP}，所以暂存期间
     * 现行底照照常使用，暂存也不会被拿去比对。
     */
    @Transactional
    public Template savePending(String userId, float[] embedding, String algo, String source, String operator,
                                String imageHash) {
        if (isMysql()) {
            return saveMysqlAs(pendingType(), userId, embedding, algo, source, operator, imageHash);
        }
        Template t = new Template(userId, embedding, algo, TS.format(Instant.now()),
                blankTo(source, "REAPPLY"), blankTo(operator, "-"), 0);
        pendingStore.put(userId, t);
        return t;
    }

    /** 有没有待转正的暂存特征 */
    public boolean hasPending(String userId) {
        if (isMysql()) {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ltci_face_record WHERE user_id = ? AND user_type = ? AND deleted = 0",
                    Integer.class, userId, pendingType());
            return n != null && n > 0;
        }
        return pendingStore.containsKey(userId);
    }

    /**
     * 暂存转正式底照（经办审核通过时调用）。
     *
     * <p>只做「读一条暂存 → 写一条正式 → 停用暂存」，<b>不跑算法、不涉及活体</b>，
     * 因此不会因为照片本身失败。版本号沿用正式底照的递增逻辑。
     *
     * @return 转正后的档案；没有暂存时返回 null（调用方回退到现场建档路径）
     */
    @Transactional
    public Template promote(String userId, String operator) {
        if (!isMysql()) {
            Template p = pendingStore.remove(userId);
            if (p == null) {
                return null;
            }
            FaceMatch dup = findOtherByFace(p.embedding(), userId, faceMatchThreshold);
            if (dup != null) {
                pendingStore.put(userId, p);
                throw new IllegalStateException(duplicateFaceMessage(dup));
            }
            return save(userId, p.embedding(), p.algo(), p.source(), blankTo(operator, p.operator()), null);
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, embedding, algo, source, image_hash FROM ltci_face_record "
                        + "WHERE user_id = ? AND user_type = ? AND deleted = 0 ORDER BY id DESC LIMIT 1",
                userId, pendingType());
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        long pendingId = ((Number) r.get("id")).longValue();
        float[] embedding = fromBytes(cipher.decrypt((byte[]) r.get("embedding")));
        String algo = r.get("algo") == null ? null : String.valueOf(r.get("algo"));
        String src = r.get("source") == null ? "REAPPLY" : String.valueOf(r.get("source"));
        String hash = r.get("image_hash") == null ? null : String.valueOf(r.get("image_hash"));

        FaceMatch dup = findOtherByFace(embedding, userId, faceMatchThreshold);
        if (dup != null) {
            throw new IllegalStateException(duplicateFaceMessage(dup));
        }
        Template t = saveMysqlAs(userType, userId, embedding, algo, src, blankTo(operator, "-"), hash);
        jdbc.update("UPDATE ltci_face_record SET deleted = 1, status = 0, updated_at = NOW() WHERE id = ?",
                pendingId);
        log.info("暂存转正 uid={} version={} source={} operator={}", userId, t.version(), t.source(), t.operator());
        return t;
    }

    /** 丢掉暂存（申请被驳回时调用，避免过期特征长期躺着） */
    public boolean discardPending(String userId) {
        if (isMysql()) {
            int n = jdbc.update("UPDATE ltci_face_record SET deleted = 1, status = 0, updated_at = NOW() "
                    + "WHERE user_id = ? AND user_type = ? AND deleted = 0", userId, pendingType());
            return n > 0;
        }
        return pendingStore.remove(userId) != null;
    }

    private void insertLog(long recordId, String ut, String userId, String event, String source, String operator,
                           int version, String embeddingHash, String reason) {
        jdbc.update("INSERT INTO ltci_face_record_log"
                        + "(record_id, user_id, user_type, event, source, operator_id, version, embedding_hash, reason) "
                        + "VALUES(?,?,?,?,?,?,?,?,?)",
                recordId, userId, ut, event, source, operator, version, embeddingHash, reason);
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
