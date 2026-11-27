package com.globalcodelabs.socialmediaplanner.studio;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class StudioAssetValidatorTest {
    private final StudioAssetValidator validator = new StudioAssetValidator();

    @Test void acceptsRealPosterAndTextPdf() throws Exception {
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", png);
        validator.validate("poster.png", "image/png", png.toByteArray());
        var bytes = new ByteArrayOutputStream();
        try (var document = new PDDocument()) {
            var page = new PDPage();
            document.addPage(page);
            try (var stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(20, 100);
                stream.showText("Program 21:00");
                stream.endText();
            }
            document.save(bytes);
        }
        validator.validate("program.pdf", "application/pdf", bytes.toByteArray());
    }

    @Test void rejectsMismatchedAndEmptyPdf() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> validator.validate("poster.png", "image/png", new byte[]{1, 2}));
        var bytes = new ByteArrayOutputStream();
        try (var document = new PDDocument()) {
            document.addPage(new PDPage());
            document.save(bytes);
        }
        assertThrows(IllegalArgumentException.class, () -> validator.validate("scan.pdf", "application/pdf", bytes.toByteArray()));
        assertThrows(IllegalArgumentException.class, () -> validator.validate("poster.pdf", "image/png", bytes.toByteArray()));
    }
    @Test void acceptsDocxAndUtf8TextAndRejectsInvalidContent() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new org.apache.poi.xwpf.usermodel.XWPFDocument()) {
            doc.createParagraph().createRun().setText("Concert program");
            doc.write(bytes);
        }
        String mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        validator.validate("program.docx", mime, bytes.toByteArray());
        var properties = new com.globalcodelabs.socialmediaplanner.infrastructure.extraction.ExtractionProperties();
        properties.setLinkTimeout(java.time.Duration.ofSeconds(1));
        var extractor = new com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor(null, properties);
        assertTrue(extractor.extractDocumentBytes("docx", bytes.toByteArray()).contains("Concert program"));
        validator.validate("program.txt", "text/plain", "Program 21:00".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> validator.validate("program.txt", "text/plain", new byte[]{(byte)0xff}));
        assertThrows(IllegalArgumentException.class, () -> validator.validate("program.docx", mime, new byte[]{1, 2, 3}));
    }

}
