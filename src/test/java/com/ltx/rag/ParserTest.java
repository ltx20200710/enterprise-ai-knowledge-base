package com.ltx.rag;

import com.ltx.rag.core.DocumentParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** 文档解析测试：测试内生成真实 docx/pdf 小文件并解析。 */
class ParserTest {

    @Test
    void parseMarkdownAndTxt() throws Exception {
        String text = DocumentParser.parse("md", "## 年假\n满五年十天".getBytes(StandardCharsets.UTF_8));
        assertTrue(text.contains("年假"));
        assertTrue(DocumentParser.parse("txt", "纯文本内容".getBytes(StandardCharsets.UTF_8)).contains("纯文本"));
    }

    @Test
    void parseDocxWithHeadingStyle() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var heading = doc.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("报销标准");
            var body = doc.createParagraph();
            body.createRun().setText("一线城市住宿每晚不超过五百元。");
            doc.write(out);
            bytes = out.toByteArray();
        }
        String text = DocumentParser.parse("docx", bytes);
        assertTrue(text.contains("报销标准"), text);
        assertTrue(text.contains("五百元"), text);
    }

    @Test
    void parsePdf() throws Exception {
        byte[] bytes;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(72, 720);
                cs.showText("Annual leave policy: 10 days after 5 years.");
                cs.endText();
            }
            doc.save(out);
            bytes = out.toByteArray();
        }
        String text = DocumentParser.parse("pdf", bytes);
        assertTrue(text.contains("Annual leave"), text);
    }

    @Test
    void parseUnsupportedTypeThrows() {
        assertThrows(Exception.class, () -> DocumentParser.parse("exe", new byte[]{1, 2, 3}));
    }

    @Test
    void validateMagicRejectsTooManyZipEntries() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
            zip.write("<w:document/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (int i = 0; i < 505; i++) {
                zip.putNextEntry(new java.util.zip.ZipEntry("extra/" + i + ".txt"));
                zip.write('x');
                zip.closeEntry();
            }
        }
        assertThrows(IllegalArgumentException.class,
                () -> DocumentParser.validateMagic("docx", out.toByteArray()));
    }
}
