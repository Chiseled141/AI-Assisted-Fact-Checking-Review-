package vn.claimtrace.account;

import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;

import javax.imageio.ImageIO;

import vn.claimtrace.api.ApiInput;

final class Avatar {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    static final String INVALID = "Choose a JPEG, PNG, or WebP image up to 4 MB and 20 megapixels.";

    private Avatar() {}

    static String thumbnail(String encoded) {
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length > MAX_BYTES) {
                throw ApiInput.invalid(INVALID);
            }
            try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) {
                    throw ApiInput.invalid(INVALID);
                }
                var reader = readers.next();
                try {
                    reader.setInput(input, true, true);
                    if (!Set.of("jpeg", "png", "webp").contains(reader.getFormatName().toLowerCase(Locale.ROOT))
                        || (long) reader.getWidth(0) * reader.getHeight(0) > 20_000_000) {
                        throw ApiInput.invalid(INVALID);
                    }
                    var image = reader.read(0);
                    int size = Math.min(image.getWidth(), image.getHeight());
                    int x = (image.getWidth() - size) / 2;
                    int y = (image.getHeight() - size) / 2;
                    var square = new BufferedImage(192, 192, BufferedImage.TYPE_INT_ARGB);
                    var graphics = square.createGraphics();
                    try {
                        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                        graphics.drawImage(image, 0, 0, 192, 192, x, y, x + size, y + size, null);
                    } finally {
                        graphics.dispose();
                    }
                    var output = new ByteArrayOutputStream();
                    ImageIO.write(square, "png", output);
                    return "data:image/png;base64," + Base64.getEncoder().encodeToString(output.toByteArray());
                } finally {
                    reader.dispose();
                }
            }
        } catch (IllegalArgumentException | IOException invalid) {
            throw ApiInput.invalid(INVALID);
        }
    }
}
