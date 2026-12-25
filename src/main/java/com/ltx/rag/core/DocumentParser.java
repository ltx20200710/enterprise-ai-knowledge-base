package com.ltx.rag.core;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 文档解析：PDF（PDFBox）、Word .docx（Apache POI，标题样式转 Markdown 标题以便切分保留章节）、
 * Markdown/纯文本（UTF-8 严格解码）。解析失败抛 IOException，由流水线落 FAILED 状态与分类错误信息。
 *
 * 上传前先做 magic bytes 嗅探（{@link #validateMagic}）：后缀与真实格式不一致直接拒绝，
 * 防伪造扩展名把可执行文件/压缩包等塞进解析器。
 */
public final class DocumentParser {
    private DocumentParser() {}

    /** 解析文本长度上限（字符）：超限在流水线层拒绝入库，防超大文档撑爆索引内存。 */
    public static final int MAX_TEXT_CHARS = 2_000_000;
    /** docx 解压总字节上限与条目数上限（防 Zip Bomb 压缩炸弹打爆内存）。 */
    static final long MAX_DOCX_UNCOMPRESSED_BYTES = 50L * 1024 * 1024;
    static final int MAX_DOCX_ENTRIES = 500;

    /**
     * magic bytes 与后缀一致性校验：
     * pdf 须以 %PDF- 开头；docx 须为 PK zip 且含 word/document.xml；
     * md/txt 须为可严格 UTF-8 解码的文本且不含 NUL 等二进制特征。
     * 不一致抛 IllegalArgumentException（上传接口转 400）。
     */
    public static void validateMagic(String fileType, byte[] content) {
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("文件内容为空");
        }
        switch (fileType.toLowerCase()) {
            case "pdf" -> {
                if (content.length < 5 || content[0] != '%' || content[1] != 'P'
                        || content[2] != 'D' || content[3] != 'F' || content[4] != '-') {
                    throw new IllegalArgumentException("文件内容与 .pdf 后缀不一致（非 PDF 文件）");
                }
            }
            case "docx" -> {
                if (content.length < 4 || content[0] != 'P' || content[1] != 'K'
                        || content[2] != 3 || content[3] != 4) {
                    throw new IllegalArgumentException("文件内容与 .docx 后缀不一致（非 Word 文档）");
                }
                // docx 是 zip 包：须含 word/document.xml，且校验条目数与解压总字节数上限防 Zip Bomb
                boolean hasDocumentXml = false;
                long totalUncompressed = 0;
                int entries = 0;
                byte[] buf = new byte[8192];
                try (java.util.zip.ZipInputStream zip =
                             new java.util.zip.ZipInputStream(new ByteArrayInputStream(content))) {
                    java.util.zip.ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        if (++entries > MAX_DOCX_ENTRIES) {
                            throw new IllegalArgumentException("docx 压缩包条目数超出安全上限");
                        }
                        if ("word/document.xml".equals(entry.getName())) hasDocumentXml = true;
                        int n;
                        while ((n = zip.read(buf)) > 0) {
                            totalUncompressed += n;
                            if (totalUncompressed > MAX_DOCX_UNCOMPRESSED_BYTES) {
                                throw new IllegalArgumentException("docx 解压后体积超出安全上限（50MB）");
                            }
                        }
                    }
                } catch (IOException e) {
                    throw new IllegalArgumentException("文件内容与 .docx 后缀不一致（压缩包损坏）");
                }
                if (!hasDocumentXml) {
                    throw new IllegalArgumentException("文件内容与 .docx 后缀不一致（非 Word 文档）");
                }
            }
            case "md", "txt" -> decodeTextStrict(content); // 解码失败即拒绝
            default -> throw new IllegalArgumentException("不支持的文件类型: " + fileType);
        }
    }

    /** md/txt 严格 UTF-8 解码：含非法字节序列或 NUL 视为二进制伪装，拒绝。 */
    static String decodeTextStrict(byte[] content) {
        for (byte b : content) {
            if (b == 0) throw new IllegalArgumentException("文件内容与文本后缀不一致（含二进制数据）");
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("文件不是有效的 UTF-8 文本，请另存为 UTF-8 后重试");
        }
    }

    public static String parse(String fileType, byte[] content) throws IOException {
        return switch (fileType.toLowerCase()) {
            case "pdf" -> parsePdf(content);
            case "docx" -> parseDocx(content);
            case "md", "txt" -> {
                try {
                    yield decodeTextStrict(content);
                } catch (IllegalArgumentException e) {
                    throw new IOException(e.getMessage(), e);
                }
            }
            default -> throw new IOException("不支持的文件类型: " + fileType);
        };
    }

    static String parsePdf(byte[] content) throws IOException {
        try (PDDocument doc = Loader.loadPDF(content)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(doc);
        }
    }

    static String parseDocx(byte[] content) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(content))) {
            for (Object el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph p) {
                    String text = p.getText() == null ? "" : p.getText().strip();
                    if (text.isEmpty()) continue;
                    String style = p.getStyle() == null ? "" : p.getStyle().toLowerCase();
                    if (style.contains("heading") || style.contains("title") || style.contains("标题")) {
                        sb.append("## ").append(text).append('\n');
                    } else {
                        sb.append(text).append('\n');
                    }
                } else if (el instanceof XWPFTable t) {
                    t.getRows().forEach(row -> {
                        row.getTableCells().forEach(cell -> sb.append(cell.getText()).append(' '));
                        sb.append('\n');
                    });
                }
            }
        }
        return sb.toString();
    }
}
