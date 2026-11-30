/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.outline;

import com.openjiuwen.mvp.builder.DocParser;
import com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.errors.MinioException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 会话上传模板文件的读取器（「自由写作模板文件上传」方案 §3.3）。
 * 
 * <p>职责：把 lead 会话里已上传的文件引用（{@code minio://bucket/object}）下载到临时文件 →
 * 用 {@link DocParser} 解析成纯文本（docx/doc/pdf/md/txt）→ 按总预算截断 → 交给
 * {@link FreeOutlineHook#templateText} 的实现返回给工具。
 * 
 * <p><b>为什么在 lead 侧</b>：MinIO 引用活在 lead 的 {@code SessionManager} 会话态里，
 * standalone-mvp 的工具拿不到；解析器 {@code DocParser} 在 standalone-mvp 且 lead-agent 已依赖它。
 * 
 * <p><b>临时文件的扩展名必须保留原文件后缀</b>——{@code DocParser} 按扩展名分流（docx/pdf 走
 * agent-core 的 WordParser/PDFParser，其余按纯文本读），后缀丢了会把 docx 当二进制文本读成乱码。
 * 
 * <p><b>临时文件必须落在「传给 DocParser 的允许根目录」之下</b>（{@link DocParser#DocParser(Path)}）：
 * 上游 {@code PDFParser} 的路径闸门默认拿进程工作目录当根，{@code java.io.tmpdir} 不在其下 →
 * 抛 {@code SecurityException} → 被上游吞成空结果 → **pdf 模板 100% 解析失败**（docx/md 没事，
 * 所以只在 pdf 上显形）。实测：lead 进程工作目录与系统临时目录不在同一根下，临时文件落到
 * 允许根之外，日志坐实 {@code Failed to parse document: ...outline-template-*.pdf}，
 * 模型据此**猜**成「可能是扫描件」——两个坑一起犯。
 *
 * @since v1.0.0
 */
public final class OutlineTemplateReader {
    /** 模板全文总预算（字符）：超出按文件顺序累加截断（≈8k token，方案 §3.3）。 */
    public static final int MAX_TOTAL_CHARS = 12000;

    static final String TRUNCATED_NOTE = "\n…（模板过长，已截断）";

    /** 解析失败（无文字层）的文案——**只有这一句才允许模型说「可能是扫描件」**。 */
    static final String EMPTY_TEXT_NOTE = "文件里没有可提取的文字（可能是扫描件或纯图片）";

    /** 平台侧错误（下载/解析器异常）的文案前缀——**不是文件的问题**，模型不得往文件上引。 */
    static final String PLATFORM_ERROR_PREFIX = "平台侧错误（不是文件的问题）：";

    private final MinioClient minio;
    private final String defaultBucket;

    public OutlineTemplateReader(MinioClient minio, String defaultBucket) {
        this.minio = minio;
        this.defaultBucket = defaultBucket;
    }

    /**
     * 读本会话上传文件并解析为模板文本。
     *
     * @param docs         {@code [{name, ref}]}（{@code SessionManager.listDocRefs} 的输出）；空/null → 无模板
     * @param selectedName 用户指定的模板文件名（多份时由模型问清后传入）；null/空 = 未指定。
     *                     <b>多份且未指定 → 不猜，返回 {@link FreeOutlineHook.TemplateProbe#ambiguous()}</b>
     *                     让模型去问用户选哪份（家法：判据来自显式声明，不来自猜）。
     * @return 探测结果（**不返回 null**；三态 + 待选择态见 {@link FreeOutlineHook.TemplateProbe}）
     */
    public FreeOutlineHook.TemplateProbe read(List<Map<String, String>> docs, String selectedName) {
        if (docs == null || docs.isEmpty()) {
            return FreeOutlineHook.TemplateProbe.none();
        }
        List<Map<String, String>> ordered = orderByUploadTimeDesc(docs);
        List<String> names = new ArrayList<>();
        for (Map<String, String> d : ordered) {
            names.add(nameOf(d));
        }
        String nameList = String.join("、", names);

        boolean hasSelection = selectedName != null && !selectedName.isBlank();
        if (names.size() > 1 && !hasSelection) {
            // 多份且未指定 → 待用户选择（不拼接、不猜最新）
            return new FreeOutlineHook.TemplateProbe(true, nameList, null, null, names);
        }

        Map<String, String> target;
        if (!hasSelection) {
            target = ordered.get(0);                       // 单份：直接用
        } else {
            target = null;
            for (Map<String, String> d : ordered) {        // 同名多份 → 取最新那份
                if (selectedName.trim().equals(nameOf(d))) {
                    target = d;
                    break;
                }
            }
            if (target == null) {
                return new FreeOutlineHook.TemplateProbe(true, nameList, null,
                    "指定的模板《" + selectedName + "》不在本会话上传的文件里", names);
            }
        }

        String name = nameOf(target);
        Path tmpDir = null;
        try {
            // 临时目录本身要作为 DocParser 的允许根目录传下去（pdf 的路径闸门，见类注释）
            tmpDir = Files.createTempDirectory("outline-template-");
            Path tmp = download(tmpDir, target.get("ref"), name);
            String text = new DocParser(tmpDir).parse(tmp);
            if (text == null || text.isBlank()) {
                return new FreeOutlineHook.TemplateProbe(true, name, null, EMPTY_TEXT_NOTE, names);
            }
            return new FreeOutlineHook.TemplateProbe(true, name, truncate(text.trim()).orElse(null), null, names);
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException
                | IllegalArgumentException ex) {
            // 边界兜底：MinIO 下载/临时文件 IO/引用非法；解析器自身已降级为空文本
            return new FreeOutlineHook.TemplateProbe(true, name, null,
                PLATFORM_ERROR_PREFIX + brief(ex), names);
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    /**
     * 文件名（缺省占位）。 
     *
     * @param doc 文档。
     * @return 返回处理结果。
     */
    private static String nameOf(Map<String, String> doc) {
        String name = doc.get("name");
        return (name == null || name.isBlank()) ? "（未命名文件）" : name;
    }

    /**
     * 按上传时间**倒序**（最新在前）——上传时对象名写死了 {@code {sessionId}_{毫秒}_{原文件名}}
     * （{@code OrchestratorController} 的 /api/upload），故从 ref 里取毫秒排序。
     * 
     * <p>为什么要排：{@code SessionManager} 的 context 是 {@code ConcurrentHashMap}，
     * 遍历顺序不确定——不排的话候选清单每次可能不一样，模型/用户就没法稳定指认「第几份」。
     * 取不到时间戳的排最后（按文件名兜底，保证确定性）。
     *
     * @param docs 文档。
     * @return 返回处理结果。
     */
    static List<Map<String, String>> orderByUploadTimeDesc(List<Map<String, String>> docs) {
        List<Map<String, String>> copy = new ArrayList<>(docs);
        copy.sort((a, b) -> {
            long ta = uploadMillis(a.get("ref"));
            long tb = uploadMillis(b.get("ref"));
            if (ta != tb) {
                return Long.compare(tb, ta);
            }
            return nameOf(a).compareTo(nameOf(b));
        });
        return copy;
    }

    /**
     * 从 {@code minio://bucket/{sessionId}_{毫秒}_{文件名}} 取毫秒；取不到 → 0（排最后）。 
     *
     * @param ref 引用。
     * @return 返回处理结果。
     */
    static long uploadMillis(String ref) {
        if (ref == null) {
            return 0L;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("_(\\d{10,})_").matcher(ref);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    /**
     * 下载 MinIO 对象到**保留原扩展名**的临时文件（落在调用方给的允许根目录 {@code dir} 下）。 
     *
     * @param dir 目录。
     * @param ref 引用。
     * @param name 名称。
     * @return 返回下载的结果。
     * @throws MinioException MinIO 服务端/协议错误。
     * @throws IOException 临时文件或对象流读写失败。
     * @throws InvalidKeyException 访问密钥非法。
     * @throws NoSuchAlgorithmException 签名算法不可用。
     * @throws IllegalArgumentException 模板引用为空。
     */
    private Path download(Path dir, String ref, String name)
            throws MinioException, IOException, InvalidKeyException, NoSuchAlgorithmException {
        String bucket = defaultBucket;
        String object = ref;
        if (ref != null && ref.startsWith("minio://")) {
            String rest = ref.substring("minio://".length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                bucket = rest.substring(0, slash);
                object = rest.substring(slash + 1);
            }
        }
        if (object == null || object.isBlank()) {
            throw new IllegalArgumentException("模板引用为空");
        }
        Path tmp = Files.createTempFile(dir, "tpl-", extensionOf(name));
        try (InputStream in = minio.getObject(
                GetObjectArgs.builder().bucket(bucket).object(object).build())) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        return tmp;
    }

    /**
     * 取文件名后缀（含点）；未知/缺失 → {@code .txt}（DocParser 对未知扩展名按纯文本读）。 
     *
     * @param name 名称。
     * @return 返回处理结果。
     */
    static String extensionOf(String name) {
        if (name == null) {
            return ".txt";
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return ".txt";
        }
        String ext = name.substring(dot).toLowerCase(Locale.ROOT);
        // 只认已知的、DocParser 会分流的后缀；其余一律当纯文本（避免 .docx.exe 这类怪后缀）
        return switch (ext) {
            case ".docx", ".doc", ".pdf", ".md", ".markdown", ".txt" -> ext;
            default -> ".txt";
        };
    }

    /**
     * 按总预算截断（超长追加说明，不静默丢）。 
     *
     * @param text 文本。
     * @return 返回截断的结果。
     */
    static Optional<String> truncate(String text) {
        if (text == null) {
            return Optional.empty();
        }
        return Optional.of(text.length() <= MAX_TOTAL_CHARS
                ? text : text.substring(0, MAX_TOTAL_CHARS) + TRUNCATED_NOTE);
    }

    /**
     * 取最内层原因的消息（上游把真原因包在 {@code ParseFailedException("Failed to parse document: <路径>")}
     * 里，只报外层等于把「路径不在允许目录」这种真原因藏起来）。取不到则回落到最外层/类名。
     *
     * @param ex 异常。
     * @return 返回处理结果。
     */
    private static String brief(Exception ex) {
        if (ex == null) {
            return "未知错误";
        }
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String m = root.getMessage();
        if (m == null || m.isBlank()) {
            m = root.getClass().getSimpleName();
        }
        return m.length() <= 160 ? m : m.substring(0, 160) + "…";
    }

    /**
     * 递归删临时目录（失败不影响主流程）。 
     *
     * @param dir 目录。
     */
    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 单文件清理失败不影响主流程
                }
            });
        } catch (IOException ignored) {
            // 目录清理失败不影响主流程
        }
    }
}
