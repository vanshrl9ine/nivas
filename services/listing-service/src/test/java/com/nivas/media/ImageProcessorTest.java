package com.nivas.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.GpsDirectory;

/** The derivative pipeline on its own (§A5.4, BE1-14; UAT-185, UAT-186). */
class ImageProcessorTest {

    @Test
    void aJpegBecomesFourWidthsAndAShareImage() throws Exception {
        ImageProcessor.Ready ready = ready(encode(picture(2000, 1500), "jpeg"));
        assertThat(ready.files().keySet()).containsExactly("320.jpg", "640.jpg", "1024.jpg", "1600.jpg", "og.jpg");
        assertThat(size(ready.files().get("320.jpg"))).containsExactly(320, 240);
        assertThat(size(ready.files().get("640.jpg"))).containsExactly(640, 480);
        assertThat(size(ready.files().get("1024.jpg"))).containsExactly(1024, 768);
        assertThat(size(ready.files().get("1600.jpg"))).containsExactly(1600, 1200);
        assertThat(size(ready.files().get("og.jpg"))).containsExactly(1200, 630);
        assertThat(ready.width()).isEqualTo(1600);
        assertThat(ready.height()).isEqualTo(1200);
        for (byte[] file : ready.files().values()) {
            assertThat(ImageProcessor.sniff(file)).isEqualTo("jpeg");
        }
    }

    @Test
    void neverUpscales() throws Exception {
        ImageProcessor.Ready ready = ready(encode(picture(1000, 800), "png"));
        assertThat(size(ready.files().get("1024.jpg"))).containsExactly(1000, 800);
        assertThat(size(ready.files().get("1600.jpg"))).containsExactly(1000, 800);
        assertThat(ready.width()).isEqualTo(1000);
    }

    @Test
    void gpsAndCameraDataAreGoneAndOrientationIsApplied() throws Exception {
        byte[] original = resource("photo-gps.jpg");
        Metadata before = ImageMetadataReader.readMetadata(new ByteArrayInputStream(original));
        assertThat(before.getFirstDirectoryOfType(GpsDirectory.class)).isNotNull();
        assertThat(ImageProcessor.orientation(original)).isEqualTo(6);

        ImageProcessor.Ready ready = ready(original);
        // Stored 1600x1000 and turned a quarter: shown 1000 wide and 1600 tall.
        assertThat(size(ready.files().get("1600.jpg"))).containsExactly(1000, 1600);
        for (Map.Entry<String, byte[]> file : ready.files().entrySet()) {
            Metadata after = ImageMetadataReader.readMetadata(new ByteArrayInputStream(file.getValue()));
            assertThat(after.getFirstDirectoryOfType(GpsDirectory.class)).as(file.getKey()).isNull();
            assertThat(after.getFirstDirectoryOfType(ExifIFD0Directory.class)).as(file.getKey()).isNull();
        }
    }

    @Test
    void webpIsRead() throws Exception {
        ImageProcessor.Ready ready = ready(resource("photo.webp"));
        assertThat(size(ready.files().get("1600.jpg"))).containsExactly(1000, 800);
    }

    @Test
    void transparencyBecomesWhite() throws Exception {
        BufferedImage clear = new BufferedImage(1000, 800, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = clear.createGraphics();
        g.setColor(new Color(200, 0, 0, 255));
        g.fillRect(0, 0, 500, 800);
        g.dispose();
        ImageProcessor.Ready ready = ready(encode(clear, "png"));
        BufferedImage out = ImageIO.read(new ByteArrayInputStream(ready.files().get("1600.jpg")));
        Color right = new Color(out.getRGB(900, 400));
        assertThat(right.getRed()).isGreaterThan(245);
        assertThat(right.getGreen()).isGreaterThan(245);
        assertThat(right.getBlue()).isGreaterThan(245);
        Color left = new Color(out.getRGB(100, 400));
        assertThat(left.getRed()).isGreaterThan(180);
        assertThat(left.getGreen()).isLessThan(40);
    }

    @Test
    void theContentDecidesNotTheName() throws Exception {
        byte[] exe = { 'M', 'Z', (byte) 0x90, 0, 3, 0, 0, 0, 4, 0, 0, 0, (byte) 0xFF, (byte) 0xFF };
        assertThat(ImageProcessor.process(exe)).isEqualTo(new ImageProcessor.Rejected("unsupported_type"));
        assertThat(ImageProcessor.process(encode(picture(1000, 800), "gif")))
                .isEqualTo(new ImageProcessor.Rejected("unsupported_type"));
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes();
        assertThat(ImageProcessor.process(svg)).isEqualTo(new ImageProcessor.Rejected("unsupported_type"));
        byte[] broken = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00, 0x01, 0x02, 0x03 };
        assertThat(ImageProcessor.process(broken)).isEqualTo(new ImageProcessor.Rejected("corrupt"));
    }

    @Test
    void sizeRules() throws Exception {
        assertThat(ImageProcessor.process(encode(picture(400, 300), "jpeg")))
                .isEqualTo(new ImageProcessor.Rejected("too_small"));
        assertThat(ImageProcessor.process(encode(picture(799, 600), "jpeg")))
                .isEqualTo(new ImageProcessor.Rejected("too_small"));
        // Portrait 600x800 is fine; a 4.2:1 strip is not.
        assertThat(ImageProcessor.process(encode(picture(600, 800), "jpeg")))
                .isInstanceOf(ImageProcessor.Ready.class);
        assertThat(ImageProcessor.process(encode(picture(4200, 1000), "jpeg")))
                .isEqualTo(new ImageProcessor.Rejected("too_small"));
        // Over 40 megapixels is refused from the header, before decoding.
        BufferedImage huge = new BufferedImage(8000, 5001, BufferedImage.TYPE_BYTE_BINARY);
        assertThat(ImageProcessor.process(encode(huge, "png")))
                .isEqualTo(new ImageProcessor.Rejected("too_many_pixels"));
    }

    @Test
    void aDifferenceHashTellsNearCopiesApart() throws Exception {
        long one = ready(encode(picture(1600, 1200), "jpeg")).dhash();
        long again = ready(encode(picture(1600, 1200), "png")).dhash();
        // Another photo: bright on the left, dark on the right.
        BufferedImage other = new BufferedImage(1600, 1200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = other.createGraphics();
        for (int x = 0; x < 1600; x += 8) {
            int level = 255 - x * 255 / 1600;
            g.setColor(new Color(level, level, level));
            g.fillRect(x, 0, 8, 1200);
        }
        g.dispose();
        long different = ready(encode(other, "jpeg")).dhash();
        assertThat(Long.bitCount(one ^ again)).isLessThanOrEqualTo(4);
        assertThat(Long.bitCount(one ^ different)).isGreaterThan(10);
    }

    // -- helpers -------------------------------------------------------------

    static BufferedImage picture(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        for (int y = 0; y < height; y += 8) {
            g.setColor(new Color(40 + y * 150 / height, 90, 200 - y * 120 / height));
            g.fillRect(0, y, width, 8);
        }
        g.setColor(new Color(230, 200, 60));
        g.fillRect(width / 5, height / 4, width / 3, height / 2);
        g.setColor(Color.WHITE);
        g.fillOval(width * 3 / 5, height / 5, width / 5, height / 4);
        g.dispose();
        return image;
    }

    static byte[] encode(BufferedImage image, String format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, format, out)).as(format).isTrue();
        return out.toByteArray();
    }

    static byte[] resource(String name) throws IOException {
        try (InputStream in = ImageProcessorTest.class.getResourceAsStream("/media/" + name)) {
            return in.readAllBytes();
        }
    }

    private static ImageProcessor.Ready ready(byte[] bytes) {
        ImageProcessor.Outcome outcome = ImageProcessor.process(bytes);
        assertThat(outcome).isInstanceOf(ImageProcessor.Ready.class);
        return (ImageProcessor.Ready) outcome;
    }

    private static int[] size(byte[] jpeg) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(jpeg));
        return new int[] { image.getWidth(), image.getHeight() };
    }
}
