package com.ltci.face.mp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 灰区抽查池（2026-11-05 新增）
 *
 * <p><b>为什么要有这个池子</b>：判定改三档以后，相似度落在 review-threshold ~ match-threshold
 * 之间的核验会「放行但打标记」。这些是机器判不准、人一眼能判的样本 ——
 * 老人不用重拍，经办机构也不用逐单看，事后抽几条就行。
 *
 * <p>经办机构只有 3 个人，做不了实时复核。所以这里不是「审核队列」，是「抽查池」：
 * 不阻塞任何业务，只是把可疑的攒起来，每周抽 5 条看。
 *
 * <p>落两份：内存里留最近 N 条给页面看，磁盘 TSV 供审计（内存重启即丢，审计要能追溯）。
 *
 * <p><b>不存人脸图</b>：只留 userId / 场景 / 单号 / 分数 / 时间。要看图自己去业务侧调，
 * 人脸原图属于敏感个人信息，不该在核验服务里长期沉淀。
 *
 * @author ltci
 */
@Component
public class FaceReviewStore
{
    private static final Logger log = LoggerFactory.getLogger(FaceReviewStore.class);

    /** 一条待抽查记录。frames=参与投票的帧数，strong/weak 是强通过帧与灰区帧的计数。 */
    public record Item(String at, String userId, String scene, String bizId,
                       double cosine, String source, int strong, int weak, int frames)
    {
    }

    private final Path file;
    private final List<Item> recent = new ArrayList<>();
    private static final int RECENT_MAX = 500;

    public FaceReviewStore(@Value("${face.mp.review-file:face-review.tsv}") String file)
    {
        this.file = Paths.get(file);
    }

    public void record(Item item)
    {
        if (item == null)
        {
            return;
        }
        synchronized (recent)
        {
            recent.add(0, item);
            if (recent.size() > RECENT_MAX)
            {
                recent.remove(recent.size() - 1);
            }
        }
        String line = String.join("\t",
                item.at(),
                safe(item.userId()),
                safe(item.scene()),
                safe(item.bizId()),
                String.format(java.util.Locale.ROOT, "%.4f", item.cosine()),
                safe(item.source()),
                String.valueOf(item.strong()),
                String.valueOf(item.weak()),
                String.valueOf(item.frames())) + System.lineSeparator();
        try
        {
            Path abs = file.toAbsolutePath();
            Path parent = abs.getParent();
            if (parent != null)
            {
                Files.createDirectories(parent);
            }
            if (!Files.exists(abs))
            {
                Files.writeString(abs, "# 时间\tuserId\tscene\tbizId\tcosine\t采集方式\t强通过帧\t灰区帧\t参与投票帧"
                        + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            Files.writeString(abs, line, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
        catch (IOException e)
        {
            // 抽查池写失败不能影响核验结果：老人已经认证完了，不能因为记账失败回头拒他
            log.error("抽查池写入失败 uid={}：{}", item.userId(), e.getMessage());
        }
    }

    /** 最近 N 条，倒序。userId 为空则返回全部。 */
    public List<Item> list(String userId, int limit)
    {
        List<Item> out = new ArrayList<>();
        synchronized (recent)
        {
            for (Item it : recent)
            {
                if (userId == null || userId.isBlank() || userId.equals(it.userId()))
                {
                    out.add(it);
                    if (out.size() >= limit)
                    {
                        break;
                    }
                }
            }
        }
        return out;
    }

    public int size()
    {
        synchronized (recent)
        {
            return recent.size();
        }
    }

    private static String safe(String s)
    {
        return (s == null || s.isBlank()) ? "-" : s.replace('\t', ' ').replace('\n', ' ').trim();
    }
}
