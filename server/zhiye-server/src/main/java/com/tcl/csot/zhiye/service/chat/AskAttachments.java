package com.tcl.csot.zhiye.service.chat;

import com.tcl.csot.zhiye.service.app.AssetService;
import com.tcl.csot.zhiye.util.EncryptedDocs;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 问答消息里附带的素材：图片作为视觉输入带给模型，PDF / Word / Excel / PPT 提取成文本片段。
 * 只在问答（不改代码）时使用；生成 / 修改任务仍由 TaskExecutor 把文件拷进项目。
 */
@Service
public class AskAttachments {
    private static final Logger log = LoggerFactory.getLogger(AskAttachments.class);

    /** text：提取出的文字片段（null 表示没能提取）；image：原始图片字节 */
    public record Attached(String id, String name, String mime, String text, byte[] image) {
        public boolean isImage() { return image != null; }
    }

    static final int MAX_ATTACH = 10;
    /** 单个文本附件带进模型的上限 */
    static final int TEXT_CHARS = 20000;
    /** 全部文本附件合计上限 */
    static final int TOTAL_TEXT_CHARS = 40000;
    /** 图片超过这个大小就不带（单文件上传上限 20MB，太大的 base64 会让多模态请求很慢） */
    static final long IMAGE_BYTES = 6L * 1024 * 1024;
    /** 单条消息直接发给多模态模型的图片总张数与总字节预算（超出仍保留在附件里，构建时会全部拷进项目） */
    static final int MAX_VISION_IMAGES = 8;
    static final long MAX_VISION_TOTAL_BYTES = 10L * 1024 * 1024;
    /** Word 内嵌图片带给多模态模型的上限（构建时会全部解压到 public/assets/） */
    static final int MAX_DOCX_VISION_IMAGES = 4;
    static final long MAX_DOCX_VISION_IMAGE_BYTES = 2L * 1024 * 1024;
    static final long MAX_DOCX_VISION_TOTAL_BYTES = 5L * 1024 * 1024;
    static final int HISTORICAL_CACHE_MAX_ENTRIES = 256;

    private record CachedHistorical(String name, boolean image, String text) {}

    private final Map<String, CachedHistorical> historicalCache = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(HISTORICAL_CACHE_MAX_ENTRIES, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedHistorical> eldest) {
                    return size() > HISTORICAL_CACHE_MAX_ENTRIES;
                }
            });

    private final AssetService assets;

    public AskAttachments(AssetService assets) { this.assets = assets; }

    /** 供测试清理历史附件提取缓存。 */
    public void clearHistoricalCache() { historicalCache.clear(); }

    int historicalCacheSize() { return historicalCache.size(); }

    /** 校验归属并按类型整理。找不到或不属于这个工作空间的素材直接报错（请求线程里返回 404）。 */
    public List<Attached> load(String ws, List<String> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) return List.of();
        List<Attached> out = new ArrayList<>();
        int textTotal = 0;
        int docCount = 0;
        int visionImages = 0;
        long visionBytesTotal = 0;
        for (String id : assetIds) {
            if (id == null || id.isBlank() || docCount >= MAX_ATTACH) continue;
            AssetService.Content c;
            try {
                c = assets.content(ws, id);
            } catch (com.tcl.csot.zhiye.exception.ApiException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            if (c == null) continue;
            // 公司文档加密系统（TSD）包过的文件：不是有效 docx/zip，直接给明确说明，交给模型解释
            if (EncryptedDocs.isEncryptedContainer(c.data())) {
                out.add(new Attached(id, c.name(), c.mime(), "（" + EncryptedDocs.encryptedHint(c.name()) + "）", null));
                continue;
            }
            docCount++;
            // SVG 是 XML 文本，当文档处理（视觉模型对矢量图效果不好）
            if (c.mime().startsWith("image/") && !c.mime().equals("image/svg+xml")) {
                if (c.data().length > IMAGE_BYTES) {
                    out.add(new Attached(id, c.name(), c.mime(), "（图片超过大小限制，未能带给模型）", null));
                } else if (visionImages >= MAX_VISION_IMAGES || visionBytesTotal + c.data().length > MAX_VISION_TOTAL_BYTES) {
                    out.add(new Attached(id, c.name(), c.mime(), "（本条图片总体积较大，对话阶段略过视觉预览；构建应用时仍会完整拷入项目）", null));
                } else {
                    visionImages++;
                    visionBytesTotal += c.data().length;
                    out.add(new Attached(id, c.name(), c.mime(), null, c.data()));
                }
                continue;
            }
            if (textTotal >= TOTAL_TEXT_CHARS) {
                out.add(new Attached(id, c.name(), c.mime(), "（附件过多，这份没有读取）", null));
                continue;
            }
            // Word（.docx）：提取完整结构化 Markdown + 表格 + 内嵌图片（同时把关键内嵌图片带给视觉模型）
            if (isDocx(c.name(), c.mime())) {
                try {
                    DocxExtractor.Result docx = DocxExtractor.extract(c.data(), null);
                    if (docx.legacyBinaryDoc() || (!docx.hasContent() && docx.notice() != null)) {
                        out.add(new Attached(id, c.name(), c.mime(), "（" + docx.notice() + "）", null));
                        continue;
                    }
                    StringBuilder body = new StringBuilder();
                    if (!docx.images().isEmpty()) {
                        body.append("（该 Word 文档共解析出 ").append(docx.images().size())
                                .append(" 张内嵌图片，已附在下方供视觉参考；构建页面时全部原图会自动解压到 `public/assets/` 并生成带图片链接的 Markdown，可直接嵌入 HTML。）\n\n");
                    }
                    body.append(docx.markdown() == null || docx.markdown().isBlank() ? "（文档正文无文字，主要内容为内嵌图片）" : docx.markdown());
                    String text = body.toString();
                    int room = Math.min(TEXT_CHARS, TOTAL_TEXT_CHARS - textTotal);
                    if (text.length() > room) text = text.substring(0, room) + "\n……（内容过长，已截断；构建时完整内容会自动解压到项目目录）";
                    textTotal += text.length();
                    out.add(new Attached(id, c.name(), c.mime(), text, null));

                    long visionBytes = 0;
                    int visionCount = 0;
                    for (DocxExtractor.ExtractedImage img : docx.images()) {
                        if (visionCount >= MAX_DOCX_VISION_IMAGES) break;
                        if (!img.isRasterForVision() || img.bytes().length > MAX_DOCX_VISION_IMAGE_BYTES) continue;
                        if (visionBytes + img.bytes().length > MAX_DOCX_VISION_TOTAL_BYTES) continue;
                        visionBytes += img.bytes().length;
                        visionCount++;
                        out.add(new Attached(id + "#" + img.filename(), c.name() + " 内嵌图 " + visionCount + " (" + img.filename() + ")",
                                img.mime(), null, img.bytes()));
                    }
                    continue;
                } catch (Exception e) {
                    log.warn("提取 Word 附件失败 {}：{}", c.name(), e.getMessage());
                }
            }
            String text = extract(c.name(), c.mime(), c.data());
            if (text == null) {
                out.add(new Attached(id, c.name(), c.mime(), unreadableNote(c.data(), c.name()), null));
                continue;
            }
            int room = Math.min(TEXT_CHARS, TOTAL_TEXT_CHARS - textTotal);
            if (text.length() > room) text = text.substring(0, room) + "\n……（内容过长，已截断）";
            textTotal += text.length();
            out.add(new Attached(id, c.name(), c.mime(), text, null));
        }
        return out;
    }

    /**
     * 为多轮对话后续轮次提供持久化历史附件上下文（调用方按最新上传优先传入 earlierAssetIds）：
     * - 文档/表格/ZIP 压缩包保留结构化摘要与关键代码片段，并标注 assetId 供 read_uploaded_asset 按需查阅完整内容；
     * - ZIP 压缩包单独均衡文件清单与代码预览预算，绝不因文件列表过长把源码预览全部截掉；
     * - 图片保留文件名与 assetId 引用（避免重复传输 Base64），明确告知模型无需用户重传。
     */
    public String historicalContext(String ws, List<String> earlierAssetIds) {
        if (earlierAssetIds == null || earlierAssetIds.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int docCount = 0;
        int totalChars = 0;
        final int maxDocs = 8;
        final int perDocCap = 8000;
        final int totalCap = 24000;
        for (String id : earlierAssetIds) {
            if (id == null || id.isBlank()) continue;
            if (docCount >= maxDocs || totalChars >= totalCap) {
                // 超出文本预算时尽量复用已有缓存文件名，避免无谓重读大文件
                CachedHistorical meta = historicalCache.get(ws + ":" + id + ":" + perDocCap);
                String name = meta != null ? meta.name() : null;
                boolean isImg = meta != null && meta.image();
                if (name == null) {
                    AssetService.Content c;
                    try { c = assets.content(ws, id); } catch (Exception ignored) { continue; }
                    if (c == null) continue;
                    name = c.name();
                    isImg = c.mime().startsWith("image/") && !c.mime().equals("image/svg+xml");
                }
                if (isImg) {
                    sb.append("- 前序上传图片：`").append(name).append("` (assetId=").append(id)
                            .append(")（已持久化保存，已在上传当轮完成视觉识别；构建或修改应用时原图会自动拷贝至 `public/assets/`，无需用户重传）\n");
                } else {
                    sb.append("- 前序上传文件：`").append(name).append("` (assetId=").append(id)
                            .append(")（已持久化保存，可调用 `read_uploaded_asset` 读取完整内容；构建/修改应用时原文件会自动拷贝至 `public/assets/`）\n");
                }
                continue;
            }
            int room = Math.min(perDocCap, totalCap - totalChars);
            String cacheKey = ws + ":" + id + ":" + room;
            CachedHistorical cached = historicalCache.get(cacheKey);
            if (cached == null) {
                AssetService.Content c;
                try {
                    c = assets.content(ws, id);
                } catch (Exception ignored) {
                    continue;
                }
                if (c == null) continue;
                boolean isImg = c.mime().startsWith("image/") && !c.mime().equals("image/svg+xml");
                if (isImg) {
                    cached = new CachedHistorical(c.name(), true, null);
                } else {
                    String lower = c.name() == null ? "" : c.name().toLowerCase();
                    boolean isZip = lower.endsWith(".zip")
                            || "application/zip".equalsIgnoreCase(c.mime())
                            || "application/x-zip-compressed".equalsIgnoreCase(c.mime());
                    String text;
                    if (isZip && !EncryptedDocs.isEncryptedContainer(c.data())) {
                        try {
                            text = zipSummaryBounded(c.name(), c.data(), room);
                        } catch (Exception e) {
                            text = extract(c.name(), c.mime(), c.data());
                        }
                    } else {
                        text = extract(c.name(), c.mime(), c.data());
                    }
                    if (text != null && !text.isBlank() && text.length() > room) {
                        text = text.substring(0, room) + "\n……（历史附件摘要已截断；如需查看完整正文或压缩包内指定文件，请调用 read_uploaded_asset(asset_id=\"" + id + "\")，切勿要求用户重新上传）";
                    }
                    cached = new CachedHistorical(c.name(), false, (text == null || text.isBlank()) ? null : text);
                }
                historicalCache.put(cacheKey, cached);
            }
            if (cached.image()) {
                sb.append("- 前序上传图片：`").append(cached.name()).append("` (assetId=").append(id)
                        .append(")（已持久化保存，已在上传当轮完成视觉识别；构建或修改应用时原图会自动拷贝至 `public/assets/`，无需用户重传）\n");
                continue;
            }
            if (cached.text() == null) {
                sb.append("- 前序上传文件：`").append(cached.name()).append("` (assetId=").append(id)
                        .append(")（已持久化保存；构建/修改应用时原文件会自动拷贝至 `public/assets/`）\n");
                continue;
            }
            totalChars += cached.text().length();
            docCount++;
            sb.append("### 前序上传文件：").append(cached.name()).append(" (assetId=").append(id).append(")\n")
                    .append(cached.text()).append("\n\n");
        }
        if (sb.isEmpty()) return "";
        return "\n\n【本会话/本应用前序轮次已上传的附件上下文（已持久化保存在素材库中，多轮对话持续有效；构建或修改应用时原文件会自动拷贝/解压至 public/assets/。严禁要求用户「重新上传 / 再发一次」以下任何文件！如需查看某个文件或压缩包内某个具体源码文件，请直接调用 read_uploaded_asset 工具读取）】\n"
                + sb.toString().trim();
    }

    /**
     * 供对话模型按需读取已上传附件（或 ZIP 压缩包内指定路径文件）的完整文本内容。
     * 严格按工作空间校验归属，防止跨租户访问，并防 Zip-Slip 与内存膨胀。
     */
    public String readAssetContent(String ws, String assetId, String entryPath) {
        if (assetId == null || assetId.isBlank()) return "请提供有效的 asset_id（可从上下文里的 assetId=as_... 获取）。";
        AssetService.Content c;
        try {
            c = assets.content(ws, assetId.trim());
        } catch (com.tcl.csot.zhiye.exception.ApiException e) {
            return "未找到该附件或无权限访问：" + e.getMessage();
        } catch (Exception e) {
            return "读取附件失败：" + e.getMessage();
        }
        if (c == null) return "未找到该附件（asset_id=" + assetId + "）。";
        if (EncryptedDocs.isEncryptedContainer(c.data())) {
            return EncryptedDocs.encryptedHint(c.name());
        }
        if (c.mime().startsWith("image/") && !c.mime().equals("image/svg+xml")) {
            return "「" + c.name() + "」是图片文件（" + c.mime() + "，" + formatShortBytes(c.data().length)
                    + "），已持久化保存在本应用素材库中，构建/修改应用时会自动拷入 public/assets/，无需用户重新上传。";
        }
        String lower = c.name() == null ? "" : c.name().toLowerCase();
        boolean isZip = lower.endsWith(".zip")
                || "application/zip".equalsIgnoreCase(c.mime())
                || "application/x-zip-compressed".equalsIgnoreCase(c.mime());
        String wanted = entryPath == null ? "" : entryPath.trim();
        if (isZip && !wanted.isEmpty()) {
            try {
                return readZipEntryText(c.name(), c.data(), wanted);
            } catch (Exception e) {
                return "读取压缩包条目失败：" + e.getMessage();
            }
        }
        String text = extract(c.name(), c.mime(), c.data());
        if (text == null || text.isBlank()) return unreadableNote(c.data(), c.name());
        final int maxOut = 16000;
        if (text.length() > maxOut) {
            return text.substring(0, maxOut) + "\n……（内容较长，已截断至前 " + maxOut + " 字符）";
        }
        return text;
    }

    private static String readZipEntryText(String zipName, byte[] data, String rawPath) throws Exception {
        String normWanted = safeZipEntryPath(rawPath);
        if (normWanted == null) return "路径不合法：" + rawPath;
        try {
            return readZipEntryTextWithCharset(zipName, data, normWanted, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException gbkFallback) {
            return readZipEntryTextWithCharset(zipName, data, normWanted, java.nio.charset.Charset.forName("GBK"));
        }
    }

    private static String readZipEntryTextWithCharset(String zipName, byte[] data, String normWanted, java.nio.charset.Charset cs) throws Exception {
        List<String> available = new ArrayList<>();
        String suffixMatchPath = null;
        byte[] suffixMatchBytes = null;
        int suffixHits = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(data), cs)) {
            ZipEntry e;
            int seen = 0;
            while ((e = in.getNextEntry()) != null && seen++ < 2500) {
                if (e.isDirectory()) continue;
                String norm = safeZipEntryPath(e.getName());
                if (norm == null) continue;
                if (available.size() < 80) available.add(norm);
                if (norm.equals(normWanted) || norm.equalsIgnoreCase(normWanted)) {
                    byte[] bytes = readZipEntryBounded(in, 2L * 1024 * 1024);
                    if (bytes == null) return "压缩包内文件「" + norm + "」超过 2 MB，请改读更小的源码文件。";
                    return formatZipEntryResult(zipName, norm, bytes);
                }
                if (norm.toLowerCase().endsWith("/" + normWanted.toLowerCase())) {
                    suffixHits++;
                    if (suffixHits == 1) {
                        suffixMatchPath = norm;
                        suffixMatchBytes = readZipEntryBounded(in, 2L * 1024 * 1024);
                    }
                }
            }
        }
        if (suffixHits == 1 && suffixMatchPath != null && suffixMatchBytes != null) {
            return formatZipEntryResult(zipName, suffixMatchPath, suffixMatchBytes);
        }
        StringBuilder miss = new StringBuilder("压缩包「").append(zipName).append("」中未找到条目 `").append(normWanted).append("`。可用文件路径示例：\n");
        for (String p : available) miss.append("- `").append(p).append("`\n");
        return miss.toString();
    }

    private static String formatZipEntryResult(String zipName, String entryPath, byte[] bytes) {
        if (EncryptedDocs.isEncryptedContainer(bytes)) return EncryptedDocs.encryptedHint(entryPath);
        String text = extract(entryPath, "", bytes);
        if (text == null || text.isBlank()) {
            // 兜底按 UTF-8 文本尝试读取源码文件（如 .vue/.jsx/.less/.env 等）
            int ctrl = 0;
            int probe = Math.min(bytes.length, 512);
            for (int i = 0; i < probe; i++) {
                int b = bytes[i] & 0xff;
                if (b == 0) { ctrl = probe; break; }
                if (b < 9 || (b > 13 && b < 32)) ctrl++;
            }
            if (probe > 0 && ctrl < probe / 10) {
                text = new String(bytes, StandardCharsets.UTF_8);
            } else {
                return "压缩包内文件「" + entryPath + "」为二进制文件（" + formatShortBytes(bytes.length) + "），无法按纯文本预览；构建时会自动解压至 public/assets/。";
            }
        }
        final int maxOut = 16000;
        if (text.length() > maxOut) {
            text = text.substring(0, maxOut) + "\n……（文件较长，已截断至前 " + maxOut + " 字符）";
        }
        return "【压缩包「" + zipName + "」内文件：" + entryPath + "】\n" + text;
    }

    /** 面向历史上下文的均衡 ZIP 摘要：限制清单占比，保证多轮对话中始终同时看到文件结构与核心前端源码预览。 */
    private static String zipSummaryBounded(String zipName, byte[] data, int charBudget) throws Exception {
        String full = zipSummary(zipName, data);
        if (full.length() <= charBudget) return full;
        String marker = "\n### 关键文件内容预览";
        int previewIdx = full.indexOf(marker);
        if (previewIdx < 0) return full.substring(0, charBudget);
        String manifestPart = full.substring(0, previewIdx);
        String previewPart = full.substring(previewIdx);
        int manifestCap = Math.min(manifestPart.length(), Math.max(1200, (int) (charBudget * 0.38)));
        String clippedManifest = manifestPart.length() > manifestCap
                ? manifestPart.substring(0, manifestCap) + "\n- …（其余文件可用 read_uploaded_asset 按需查阅）"
                : manifestPart;
        int remain = Math.max(400, charBudget - clippedManifest.length());
        String clippedPreview = previewPart.length() > remain
                ? previewPart.substring(0, remain) + "\n…（更多源码可调用 read_uploaded_asset 读取压缩包内具体文件）"
                : previewPart;
        return clippedManifest + clippedPreview;
    }

    static boolean isDocx(String name, String mime) {
        String lower = name == null ? "" : name.toLowerCase();
        return lower.endsWith(".docx")
                || (mime != null && mime.toLowerCase().contains("wordprocessingml.document"));
    }

    /** 读不出正文时给模型的说明：加密文档要说清原因，不能让它建议用户「换个格式」或反复重试。 */
    static String unreadableNote(byte[] data, String name) {
        return EncryptedDocs.isEncryptedContainer(data)
                ? "（" + EncryptedDocs.encryptedHint(name) + "）"
                : "（暂时读不了这种格式的内容）";
    }

    /** 提取文档文字；对 CSV / XLSX 自动生成结构化数据画像 + 样例行；对 DOCX 保留标题/表格与图片标记；返回 null 表示这个格式读不了 */
    public static String extract(String name, String mime, byte[] data) {
        if (EncryptedDocs.isEncryptedContainer(data)) return EncryptedDocs.encryptedHint(name);
        String lower = name == null ? "" : name.toLowerCase();
        String m = mime == null ? "" : mime;
        try {
            if (lower.endsWith(".csv") || "text/csv".equalsIgnoreCase(m)) return csvProfile(data);
            if (m.startsWith("text/") || lower.matches(".*\\.(txt|md|markdown|json|log|xml|ya?ml|sql|html?|css|scss|js|jsx|mjs|ts|tsx|vue)$"))
                return new String(data, StandardCharsets.UTF_8);
            if (m.equals("application/pdf") || lower.endsWith(".pdf")) return pdfText(data);
            if (isDocx(name, m)) return docxText(data);
            if (lower.endsWith(".xlsx")) return xlsxText(data);
            if (lower.endsWith(".pptx")) return pptxText(data);
            if (lower.endsWith(".zip") || "application/zip".equalsIgnoreCase(m) || "application/x-zip-compressed".equalsIgnoreCase(m))
                return zipSummary(name, data);
            if (m.equals("image/svg+xml") || lower.endsWith(".svg")) return new String(data, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("提取附件文字失败 {}：{}", name, e.getMessage());
        }
        return null;
    }

    private static String pdfText(byte[] data) throws Exception {
        try (PDDocument doc = Loader.loadPDF(data)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return tidy(stripper.getText(doc));
        }
    }

    /** OOXML XML 提取：仅解码 .xml / .rels 文本条目，跳过图片等二进制条目，规范化路径分隔符，避免媒体文件撑爆条目上限 */
    private static Map<String, String> unzip(byte[] data) throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            int seen = 0;
            while ((e = in.getNextEntry()) != null && seen++ < 2000) {
                if (e.isDirectory() || files.size() > 300) continue;
                String norm = e.getName().replace('\\', '/').replaceFirst("^/+", "");
                String lower = norm.toLowerCase();
                if (!lower.endsWith(".xml") && !lower.endsWith(".rels")) continue;
                files.put(norm, new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return files;
    }

    private static String docxText(byte[] data) throws Exception {
        DocxExtractor.Result res = DocxExtractor.extract(data, null);
        if (res.legacyBinaryDoc()) return res.notice();
        if (res.hasContent()) {
            StringBuilder sb = new StringBuilder();
            if (!res.images().isEmpty()) {
                sb.append("（含 ").append(res.images().size()).append(" 张内嵌图片）\n\n");
            }
            sb.append(res.markdown());
            return tidy(sb.toString());
        }
        return res.notice();
    }

    private static String pptxText(byte[] data) throws Exception {
        Map<String, String> files = unzip(data);
        StringBuilder out = new StringBuilder();
        files.keySet().stream().filter(k -> k.matches("ppt/slides/slide\\d+\\.xml"))
                .sorted((a, b) -> Integer.compare(num(a), num(b)))
                .forEach(k -> {
                    if (!out.isEmpty()) out.append("\n\n");
                    out.append(stripTags(files.get(k).replaceAll("</a:p>", "\n")));
                });
        return out.isEmpty() ? null : tidy(out.toString());
    }

    private static int num(String path) {
        Matcher m = Pattern.compile("\\d+").matcher(path.substring(path.lastIndexOf('/') + 1));
        return m.find() ? Integer.parseInt(m.group()) : 0;
    }

    private static final Pattern SI = Pattern.compile("<si>(.*?)</si>", Pattern.DOTALL);
    private static final Pattern CELL = Pattern.compile("<c\\b([^>]*)>(.*?)</c>|<c\\b([^>]*)/>", Pattern.DOTALL);
    private static final Pattern ROW = Pattern.compile("<row\\b[^>]*>(.*?)</row>", Pattern.DOTALL);
    private static final Pattern V = Pattern.compile("<v>(.*?)</v>", Pattern.DOTALL);
    private static final Pattern T_ATTR = Pattern.compile("\\bt=\"([^\"]+)\"");
    private static final Pattern R_ATTR = Pattern.compile("\\br=\"([A-Z]+)\\d+\"");
    private static final Pattern SHEET_NAME = Pattern.compile("<sheet\\b[^>]*name=\"([^\"]+)\"");
    private static final Pattern DATE_LIKE = Pattern.compile("^\\d{4}[-/.]\\d{1,2}([-/.]\\d{1,2})?([ T]\\d{1,2}:\\d{2}(:\\d{2})?)?$");

    private static String csvProfile(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text = text.substring(1);
        List<List<String>> rows = parseCsvRows(text, 20000);
        if (rows.isEmpty()) return tidy(text);
        return formatTableProfile("CSV 数据表", rows);
    }

    private static List<List<String>> parseCsvRows(String text, int maxRows) {
        List<List<String>> rows = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    cur.add(field.toString().trim());
                    field.setLength(0);
                } else if (c == '\r' || c == '\n') {
                    if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') i++;
                    cur.add(field.toString().trim());
                    field.setLength(0);
                    if (cur.stream().anyMatch(s -> !s.isEmpty())) rows.add(cur);
                    cur = new ArrayList<>();
                    if (rows.size() >= maxRows) break;
                } else {
                    field.append(c);
                }
            }
        }
        if (rows.size() < maxRows && (!field.isEmpty() || !cur.isEmpty())) {
            cur.add(field.toString().trim());
            if (cur.stream().anyMatch(s -> !s.isEmpty())) rows.add(cur);
        }
        return rows;
    }

    private static int colIndex(String colLetters) {
        int idx = 0;
        for (int i = 0; i < colLetters.length(); i++) {
            idx = idx * 26 + (colLetters.charAt(i) - 'A' + 1);
        }
        return idx - 1;
    }

    private static String xlsxText(byte[] data) throws Exception {
        Map<String, String> files = unzip(data);
        List<String> shared = new ArrayList<>();
        String ss = files.get("xl/sharedStrings.xml");
        if (ss != null) {
            Matcher m = SI.matcher(ss);
            while (m.find()) shared.add(stripTags(m.group(1)));
        }
        List<String> sheetNames = new ArrayList<>();
        String wb = files.get("xl/workbook.xml");
        if (wb != null) {
            Matcher sm = SHEET_NAME.matcher(wb);
            while (sm.find()) sheetNames.add(unescape(sm.group(1)));
        }
        List<String> sheetKeys = files.keySet().stream()
                .filter(k -> k.matches("xl/worksheets/sheet\\d+\\.xml"))
                .sorted((a, b) -> Integer.compare(num(a), num(b)))
                .toList();
        if (sheetKeys.isEmpty()) return null;

        StringBuilder out = new StringBuilder();
        out.append("[Excel 工作簿概览] 共 ").append(sheetKeys.size()).append(" 个工作表");
        if (!sheetNames.isEmpty()) out.append("：").append(String.join("、", sheetNames));
        out.append("\n\n");

        int limitSheets = Math.min(sheetKeys.size(), 3);
        for (int si = 0; si < limitSheets; si++) {
            String k = sheetKeys.get(si);
            String title = si < sheetNames.size() ? sheetNames.get(si) : ("Sheet" + (si + 1));
            String sheet = files.get(k);
            List<List<String>> rows = new ArrayList<>();
            Matcher rowMatcher = ROW.matcher(sheet);
            while (rowMatcher.find() && rows.size() < 20000) {
                List<String> rowVals = new ArrayList<>();
                Matcher cells = CELL.matcher(rowMatcher.group(1));
                while (cells.find()) {
                    String attrs = cells.group(1) != null ? cells.group(1) : cells.group(3);
                    String inner = cells.group(2) == null ? "" : cells.group(2);
                    String attrStr = attrs == null ? "" : attrs;
                    Matcher rm = R_ATTR.matcher(attrStr);
                    int targetCol = rm.find() ? colIndex(rm.group(1)) : rowVals.size();
                    while (rowVals.size() < targetCol && rowVals.size() < 80) rowVals.add("");

                    String v = "";
                    Matcher tm = T_ATTR.matcher(attrStr);
                    String type = tm.find() ? tm.group(1) : "";
                    Matcher vm = V.matcher(inner);
                    if ("s".equals(type) && vm.find()) {
                        int idx;
                        try { idx = Integer.parseInt(vm.group(1).trim()); } catch (NumberFormatException e) { idx = -1; }
                        v = idx >= 0 && idx < shared.size() ? shared.get(idx).trim() : "";
                    } else if ("inlineStr".equals(type)) {
                        v = stripTags(inner).trim();
                    } else if (vm.find()) {
                        v = "b".equals(type) ? ("1".equals(vm.group(1).trim()) ? "TRUE" : "FALSE") : vm.group(1).trim();
                    }
                    if (targetCol < 80) {
                        if (targetCol == rowVals.size()) rowVals.add(v);
                        else rowVals.set(targetCol, v);
                    }
                }
                while (!rowVals.isEmpty() && rowVals.get(rowVals.size() - 1).isEmpty()) rowVals.remove(rowVals.size() - 1);
                if (!rowVals.isEmpty()) rows.add(rowVals);
            }
            if (!rows.isEmpty()) {
                out.append(formatTableProfile("工作表「" + title + "」", rows)).append("\n\n");
            }
        }
        return out.isEmpty() ? null : tidy(out.toString());
    }

    /** 为 Excel / CSV 生成结构化数据画像（行列规模、列类型、数值统计、分类分布）+ 前 25 行样例。 */
    private static String formatTableProfile(String title, List<List<String>> rows) {
        if (rows.isEmpty()) return "";
        List<String> header = rows.get(0);
        int colCount = Math.min(header.size(), 40);
        int dataRowCount = Math.max(0, rows.size() - 1);
        StringBuilder sb = new StringBuilder();
        sb.append("## ").append(title).append("（数据行 ").append(dataRowCount)
                .append(" 行 × ").append(colCount).append(" 列）\n");

        if (dataRowCount > 0 && colCount > 0) {
            sb.append("### 字段画像与统计摘要\n");
            for (int c = 0; c < colCount; c++) {
                String colName = c < header.size() && !header.get(c).isBlank() ? header.get(c) : ("列" + (c + 1));
                int nonEmpty = 0, numCount = 0, dateCount = 0;
                double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY, sum = 0;
                Map<String, Integer> freq = new LinkedHashMap<>();
                for (int r = 1; r < rows.size(); r++) {
                    List<String> row = rows.get(r);
                    String val = c < row.size() ? row.get(c).trim() : "";
                    if (val.isEmpty()) continue;
                    nonEmpty++;
                    Double num = parseNumeric(val);
                    if (num != null) {
                        numCount++;
                        if (num < min) min = num;
                        if (num > max) max = num;
                        sum += num;
                    } else if (DATE_LIKE.matcher(val).matches()) {
                        dateCount++;
                    }
                    if (freq.size() < 40 || freq.containsKey(val)) {
                        freq.merge(val, 1, Integer::sum);
                    }
                }
                String kind;
                String detail;
                if (nonEmpty == 0) {
                    kind = "空列";
                    detail = "无有效值";
                } else if (numCount >= nonEmpty * 0.85) {
                    kind = "数值";
                    double avg = sum / numCount;
                    detail = String.format(java.util.Locale.ROOT, "min=%.2f, max=%.2f, avg=%.2f, sum=%.2f", min, max, avg, sum);
                } else if (dateCount >= nonEmpty * 0.8) {
                    kind = "日期/时间";
                    List<String> keys = new ArrayList<>(freq.keySet());
                    detail = keys.size() <= 2 ? String.join(" ~ ", keys) : (keys.get(0) + " ~ " + keys.get(keys.size() - 1));
                } else if (freq.size() <= 15) {
                    kind = "分类维度";
                    detail = freq.entrySet().stream()
                            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                            .limit(6)
                            .map(e -> e.getKey() + "(" + e.getValue() + ")")
                            .collect(java.util.stream.Collectors.joining(", "));
                } else {
                    kind = "文本";
                    detail = "去重值 ≥ " + freq.size() + " 项";
                }
                sb.append("- `").append(colName).append("` [").append(kind).append("]：").append(detail).append('\n');
            }
        }

        int sampleRows = Math.min(rows.size(), 26);
        sb.append("\n### 数据样例（表头 + 前 ").append(Math.max(0, sampleRows - 1)).append(" 行，原始全量文件将随构建放入 public/assets/）\n");
        for (int r = 0; r < sampleRows; r++) {
            List<String> row = rows.get(r);
            int lim = Math.min(Math.max(row.size(), colCount), 40);
            for (int c = 0; c < lim; c++) {
                if (c > 0) sb.append('\t');
                String cell = c < row.size() ? row.get(c).replace('\t', ' ').replace('\n', ' ') : "";
                sb.append(cell.length() > 60 ? cell.substring(0, 60) + "…" : cell);
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static Double parseNumeric(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String s = raw.replace(",", "").replace("¥", "").replace("$", "").replace("%", "").trim();
        if (s.isEmpty()) return null;
        try {
            double v = Double.parseDouble(s);
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String stripTags(String xml) {
        return unescape(xml.replaceAll("<[^>]+>", ""));
    }

    private static String unescape(String s) {
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
        s = Pattern.compile("&#x([0-9a-fA-F]+);").matcher(s)
                .replaceAll(m -> new String(Character.toChars(Integer.parseInt(m.group(1), 16))));
        return Pattern.compile("&#(\\d+);").matcher(s)
                .replaceAll(m -> new String(Character.toChars(Integer.parseInt(m.group(1)))));
    }

    /** 收敛多余空行和首尾空白 */
    private static String tidy(String s) {
        return s.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").trim();
    }

    /** 校验 ZIP 条目安全路径（防 Zip-Slip 穿越、过滤系统垃圾与依赖目录）；非法返回 null。 */
    public static String safeZipEntryPath(String rawName) {
        if (rawName == null || rawName.isBlank() || rawName.indexOf('\0') >= 0) return null;
        String norm = rawName.replace('\\', '/').replaceFirst("^/+", "");
        if (norm.isEmpty() || norm.endsWith("/")) return null;
        String[] segs = norm.split("/");
        for (String s : segs) {
            if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return null;
            if ("__MACOSX".equals(s) || ".DS_Store".equals(s) || "Thumbs.db".equals(s)
                    || ".git".equals(s) || "node_modules".equals(s)) return null;
        }
        return norm;
    }

    /** 带硬上限地读取当前 ZipEntry，防止压缩炸弹撑爆内存。 */
    public static byte[] readZipEntryBounded(ZipInputStream in, long maxBytes) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) return null;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** 安全解读用户上传的 ZIP 压缩包：列出文件目录清单并提炼关键文本/文档/表格内容（防 Zip-Slip 与 Zip-Bomb，兼容 GBK 中文文件名）。 */
    static String zipSummary(String zipName, byte[] data) throws Exception {
        try {
            return zipSummaryWithCharset(zipName, data, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException gbkFallback) {
            return zipSummaryWithCharset(zipName, data, java.nio.charset.Charset.forName("GBK"));
        }
    }

    private static int zipEntryPriority(String normPath) {
        String lower = normPath.toLowerCase();
        String base = lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower;
        if ("skill.md".equals(base)) return 0;
        if ("readme.md".equals(base) || "agents.md".equals(base) || "claude.md".equals(base) || "index.html".equals(base) || "index.htm".equals(base)) return 1;
        if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".css") || lower.endsWith(".md") || lower.endsWith(".markdown")
                || base.equals("package.json") || lower.endsWith(".yaml") || lower.endsWith(".yml")) return 2;
        return 3;
    }

    private static String zipSummaryWithCharset(String zipName, byte[] data, java.nio.charset.Charset cs) throws Exception {
        record Candidate(String path, int priority, boolean text, byte[] bytes) {}
        List<String> manifest = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        int totalFiles = 0;
        long bytesBudget = 20L * 1024 * 1024;
        final int maxManifest = 120;
        final int maxCandidates = 40;
        final int maxPreviewFiles = 12;
        final int maxTotalPreviewChars = 16000;

        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(data), cs)) {
            ZipEntry e;
            int seen = 0;
            while ((e = in.getNextEntry()) != null && seen++ < 2000) {
                if (e.isDirectory()) continue;
                String norm = safeZipEntryPath(e.getName());
                if (norm == null) continue;
                totalFiles++;
                String lower = norm.toLowerCase();
                boolean previewableText = lower.matches(".*\\.(md|markdown|txt|csv|json|ya?ml|xml|sql|log|html?|css|scss|js|jsx|mjs|ts|tsx|vue|py|java|go|sh|properties|env\\.example)$");
                boolean previewableDoc = lower.matches(".*\\.(docx|xlsx|pptx|pdf)$");
                int prio = zipEntryPriority(norm);

                long declaredSize = e.getSize();
                // SKILL.md / README.md 即使排在压缩包末尾也始终优先读取，绝不因前序文件多而被跳过
                boolean shouldRead = (previewableText || previewableDoc)
                        && bytesBudget > 0
                        && (prio <= 1 || candidates.size() < maxCandidates);
                if (shouldRead) {
                    long cap = Math.min(2L * 1024 * 1024, bytesBudget);
                    byte[] entryBytes = readZipEntryBounded(in, cap);
                    if (entryBytes != null && entryBytes.length > 0) {
                        bytesBudget -= entryBytes.length;
                        declaredSize = entryBytes.length;
                        candidates.add(new Candidate(norm, prio, previewableText, entryBytes));
                    }
                }
                if (manifest.size() < maxManifest) {
                    manifest.add(declaredSize >= 0
                            ? norm + " (" + formatShortBytes(declaredSize) + ")"
                            : norm);
                }
            }
        }
        if (totalFiles == 0) {
            return "ZIP 压缩包「" + (zipName == null ? "archive.zip" : zipName) + "」内未检测到有效文件。";
        }
        candidates.sort(java.util.Comparator.comparingInt(Candidate::priority));
        StringBuilder previews = new StringBuilder();
        int previewCount = 0;
        int previewChars = 0;
        for (Candidate c : candidates) {
            if (previewCount >= maxPreviewFiles || previewChars >= maxTotalPreviewChars) break;
            String lower = c.path().toLowerCase();
            String content = c.text()
                    ? (lower.endsWith(".csv") ? csvProfile(c.bytes()) : new String(c.bytes(), StandardCharsets.UTF_8))
                    : extract(c.path(), "", c.bytes());
            if (content == null || content.isBlank()) continue;
            String trimmed = tidy(content);
            int perCap = c.priority() == 0 ? 6000 : 2400;
            int room = Math.min(perCap, maxTotalPreviewChars - previewChars);
            if (trimmed.length() > room) trimmed = trimmed.substring(0, Math.max(0, room)) + "\n…（已截断）";
            if (!trimmed.isBlank()) {
                previews.append("\n### 压缩包内文件：`").append(c.path()).append("`\n").append(trimmed).append('\n');
                previewChars += trimmed.length();
                previewCount++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("ZIP 压缩包「").append(zipName == null ? "archive.zip" : zipName)
                .append("」共包含 ").append(totalFiles).append(" 个有效文件（构建应用时会自动安全解压至 `public/assets/<文件名>-unpacked/` 供完整读取与引用）：\n\n");
        sb.append("### 文件清单\n");
        for (String item : manifest) sb.append("- `").append(item).append("`\n");
        if (totalFiles > manifest.size()) {
            sb.append("- … 其余 ").append(totalFiles - manifest.size()).append(" 个文件略\n");
        }
        if (!previews.isEmpty()) {
            sb.append("\n### 关键文件内容预览").append(previews);
        }
        return sb.toString().trim();
    }

    private static String formatShortBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
