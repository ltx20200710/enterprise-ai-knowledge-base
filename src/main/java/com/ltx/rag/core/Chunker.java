package com.ltx.rag.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 标题/段落感知切分：识别 Markdown 标题（# ~ ######）与中文序号标题（一、/ 1. / 第X章 等），
 * 按章节聚合段落，chunk 目标约 400 字、相邻 chunk 重叠约 60 字，保留所属 section 供引用溯源。
 *
 * 边界处理：
 * - 编号列表行（如「1. 提交申请」「2、主管审批」短行）是正文不是标题，不得误判丢内容；
 *   只有带章节语义的编号（第X章/节/条、一、）或较长的编号标题行才作标题。
 * - chunk 硬上限 {@link #MAX_PIECE} 字：无标点超长文本也强制硬切，单个 chunk 不会失控。
 * - section 名截断 {@link #MAX_SECTION} 字（与 DB 列宽匹配，防超长标题入库失败）。
 */
public final class Chunker {
    private Chunker() {}
    public record Piece(String section, String content) {}

    static final int TARGET = 400;
    static final int OVERLAP = 60;
    /** 单 chunk 硬上限（含重叠尾巴）。 */
    static final int MAX_PIECE = 800;
    static final int MAX_SECTION = 200;
    private static final Pattern MD_HEADING = Pattern.compile("^#{1,6}\\s+(.+)$");
    /** 章节型标题：第X章/节/条、一、（中文序号）、（一）——语义明确，可短。 */
    private static final Pattern CN_HEADING = Pattern.compile(
            "^((第[一二三四五六七八九十百0-9]+[章节条])|([一二三四五六七八九十]+、)|(（[一二三四五六七八九十0-9]+）))\\s*\\S{1,40}$");
    /** 阿拉伯编号标题：1. / 1.1 / 2、——与编号列表同形，仅当标题文本较长且不以句号结尾时才认作标题。 */
    private static final Pattern NUM_HEADING = Pattern.compile("^(\\d+(\\.\\d+)*[.、．])\\s*(\\S.{7,39})$");

    public static List<Piece> split(String text) {
        List<Piece> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        String section = "正文";
        StringBuilder buf = new StringBuilder();
        String bufSection = section;
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.strip();
            if (line.isEmpty()) continue;
            String heading = headingOf(line);
            if (heading != null) {
                flush(out, buf, bufSection);
                section = truncateSection(heading);
                bufSection = section;
                continue;
            }
            if (buf.length() == 0) bufSection = section;
            for (String seg : splitLong(line)) {
                if (buf.length() + seg.length() > TARGET && buf.length() >= TARGET / 2) {
                    String done = buf.toString();
                    out.add(new Piece(bufSection, done));
                    buf = new StringBuilder(tail(done, OVERLAP));
                    bufSection = section;
                }
                if (buf.length() > 0 && !endsWithPunct(buf)) buf.append(' ');
                buf.append(seg);
                // 硬上限兜底：buf 仍超限时强制切出（无标点长串场景）
                while (buf.length() > MAX_PIECE) {
                    String done = buf.substring(0, MAX_PIECE);
                    out.add(new Piece(bufSection, done.strip()));
                    buf = new StringBuilder(tail(done, OVERLAP) + buf.substring(MAX_PIECE));
                    bufSection = section;
                }
            }
        }
        flush(out, buf, bufSection);
        return out;
    }

    private static void flush(List<Piece> out, StringBuilder buf, String section) {
        String s = buf.toString().strip();
        if (!s.isEmpty()) out.add(new Piece(section, s));
        buf.setLength(0);
    }

    static String headingOf(String line) {
        var m = MD_HEADING.matcher(line);
        if (m.matches()) return m.group(1).strip();
        if (line.length() <= 42 && !line.endsWith("。")) {
            if (CN_HEADING.matcher(line).matches()) return line;
            // 编号列表短行（如「1. 提交申请」）保留为正文；编号后文本 >=8 字才视为标题
            if (NUM_HEADING.matcher(line).matches()) return line;
        }
        return null;
    }

    public static String truncateSection(String section) {
        if (section == null) return null;
        String s = section.strip();
        return s.length() <= MAX_SECTION ? s : s.substring(0, MAX_SECTION);
    }

    private static List<String> splitLong(String line) {
        if (line.length() <= TARGET) return List.of(line);
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            cur.append(c);
            if ((c == '。' || c == '；' || c == ';') && cur.length() >= TARGET / 2) {
                parts.add(cur.toString());
                cur.setLength(0);
            } else if (cur.length() >= MAX_PIECE - OVERLAP) {
                parts.add(cur.toString()); // 无标点硬切，保证 seg 本身有界
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) parts.add(cur.toString());
        return parts;
    }

    private static String tail(String s, int n) {
        return s.length() <= n ? s : s.substring(s.length() - n);
    }
    private static boolean endsWithPunct(StringBuilder sb) {
        char c = sb.charAt(sb.length() - 1);
        return c == '。' || c == '；' || c == ' ' || c == '：';
    }
}
