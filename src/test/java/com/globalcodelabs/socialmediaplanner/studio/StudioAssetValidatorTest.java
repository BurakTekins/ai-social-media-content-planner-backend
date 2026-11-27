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
}
