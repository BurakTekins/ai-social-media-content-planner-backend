package com.globalcodelabs.socialmediaplanner.studio;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;

@Component
public class StudioAssetValidator {
    public static final int MAX_BYTES = 20 * 1024 * 1024;
    private static final long MAX_PIXELS = 40_000_000;

    public void validate(String filename, String mime, byte[] content) {
        if (content == null || content.length == 0 || content.length > MAX_BYTES) throw new IllegalArgumentException("Invalid asset size");
        if (filename == null || mime == null) throw new IllegalArgumentException("File type is required");
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf") && mime.equals("application/pdf")) {
            validatePdf(content);
        } else if ((lower.endsWith(".png") && mime.equals("image/png")) ||
                ((lower.endsWith(".jpg") || lower.endsWith(".jpeg")) && mime.equals("image/jpeg"))) {
            validateImage(content, mime);
        } else throw new IllegalArgumentException("Unsupported file type");
    }

    private void validatePdf(byte[] content) {
        if (content.length < 5 || content[0] != '%' || content[1] != 'P' || content[2] != 'D' || content[3] != 'F' || content[4] != '-')
            throw new IllegalArgumentException("Invalid PDF");
        try (var pdf = Loader.loadPDF(content)) {
            if (pdf.isEncrypted() || pdf.getNumberOfPages() > 200) throw new IllegalArgumentException("Unsupported PDF");
            var stripper = new PDFTextStripper();
            if (stripper.getText(pdf).isBlank()) throw new IllegalArgumentException("PDF has no extractable text");
        } catch (IOException e) { throw new IllegalArgumentException("Invalid PDF", e); }
    }

    private void validateImage(byte[] content, String mime) {
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(content))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IllegalArgumentException("Invalid image");
            ImageReader reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!(mime.equals("image/png") ? format.equals("png") : Set.of("jpeg", "jpg").contains(format)))
                    throw new IllegalArgumentException("Image type mismatch");
                reader.setInput(stream, true, true);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_PIXELS) throw new IllegalArgumentException("Image too large");
                if (reader.read(0) == null) throw new IllegalArgumentException("Invalid image");
            } finally { reader.dispose(); }
        } catch (IOException e) { throw new IllegalArgumentException("Invalid image", e); }
    }
}
