package com.nivas.media;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;

/**
 * Turns an uploaded original into the JPEG derivatives the site serves
 * (§A5.4). Pure and stateless, so it is tested without storage.
 *
 * <p>The declared content type is ignored: the format comes from the magic
 * bytes. Dimensions are read from the header before anything is decoded, so a
 * decompression bomb is refused without allocating it, and decoding subsamples
 * to a bounded size. Only re-encoded pixels leave this class: ImageIO writes
 * no EXIF, so GPS and camera data never reach the public bucket, and a polyglot
 * file loses whatever it was hiding.
 */
public final class ImageProcessor {

    public static final List<Integer> WIDTHS = List.of(320, 640, 1024, 1600);
    public static final int OG_WIDTH = 1200;
    public static final int OG_HEIGHT = 630;
    static final long MAX_PIXELS = 40_000_000L;
    static final int MAX_ASPECT = 4;
    static final int MAX_DECODE_EDGE = 3200;
    static final float QUALITY = 0.82f;

    /** What became of an upload. */
    public sealed interface Outcome {
    }

    /**
     * @param files  derivative name ({@code 320.jpg} … {@code 1600.jpg}, {@code og.jpg}) to JPEG bytes
     * @param width  width of {@code 1600.jpg}, the one listings link to
     * @param height its height
     */
    public record Ready(Map<String, byte[]> files, int width, int height, long dhash) implements Outcome {
    }

    /** @param reason {@code unsupported_type}, {@code too_small}, {@code too_many_pixels} or {@code corrupt} */
    public record Rejected(String reason) implements Outcome {
    }

    private ImageProcessor() {
    }

    public static Outcome process(byte[] bytes) {
        String format = sniff(bytes);
        if (format == null) {
            return new Rejected("unsupported_type");
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            ImageReader reader = reader(format);
            if (reader == null) {
                return new Rejected("unsupported_type");
            }
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                int orientation = orientation(bytes);
                boolean turned = orientation >= 5 && orientation <= 8;
                int shown = turned ? height : width;
                int shownHeight = turned ? width : height;
                if ((long) width * height > MAX_PIXELS) {
                    return new Rejected("too_many_pixels");
                }
                int longEdge = Math.max(shown, shownHeight);
                int shortEdge = Math.min(shown, shownHeight);
                // 800x600 either way round; a strip more than 4:1 is not a photo of a home.
                if (longEdge < ImageMinimums.LONG || shortEdge < ImageMinimums.SHORT
                        || longEdge > (long) shortEdge * MAX_ASPECT) {
                    return new Rejected("too_small");
                }
                ImageReadParam param = reader.getDefaultReadParam();
                int step = (int) Math.ceil(Math.max(width, height) / (double) MAX_DECODE_EDGE);
                if (step > 1) {
                    param.setSourceSubsampling(step, step, 0, 0);
                }
                BufferedImage decoded = reader.read(0, param);
                BufferedImage image = flatten(orient(decoded, orientation));
                return derivatives(image);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            return new Rejected("corrupt");
        }
    }

    /** {@code jpeg}, {@code png} or {@code webp} from the magic bytes; null for anything else. */
    static String sniff(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "jpeg";
        }
        byte[] png = { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A };
        if (bytes.length >= png.length && java.util.Arrays.equals(bytes, 0, png.length, png, 0, png.length)) {
            return "png";
        }
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "webp";
        }
        return null;
    }

    /** The minimum size, orientation-independent. */
    static final class ImageMinimums {
        static final int LONG = MediaProperties.MIN_WIDTH;
        static final int SHORT = MediaProperties.MIN_HEIGHT;

        private ImageMinimums() {
        }
    }

    private static ImageReader reader(String format) {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(format);
        return readers.hasNext() ? readers.next() : null;
    }

    /** EXIF orientation 1–8; 1 when absent or unreadable. */
    static int orientation(byte[] bytes) {
        try {
            Metadata metadata = ImageMetadataReader.readMetadata(new ByteArrayInputStream(bytes));
            ExifIFD0Directory exif = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
            if (exif != null && exif.containsTag(ExifIFD0Directory.TAG_ORIENTATION)) {
                int value = exif.getInt(ExifIFD0Directory.TAG_ORIENTATION);
                return value >= 1 && value <= 8 ? value : 1;
            }
        } catch (Exception e) {
            // No usable metadata: show it as stored.
        }
        return 1;
    }

    /** Applies an EXIF orientation so the derivative is upright with no tag needed. */
    static BufferedImage orient(BufferedImage image, int orientation) {
        if (orientation <= 1 || orientation > 8) {
            return image;
        }
        int w = image.getWidth();
        int h = image.getHeight();
        boolean turned = orientation >= 5;
        // x' = m00 x + m01 y + m02, y' = m10 x + m11 y + m12; arguments are (m00, m10, m01, m11, m02, m12).
        AffineTransform t = switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0); // mirrored
            case 3 -> new AffineTransform(-1, 0, 0, -1, w, h); // upside down
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, h); // flipped
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0); // transposed
            case 6 -> new AffineTransform(0, 1, -1, 0, h, 0); // turned left: rotate clockwise
            case 7 -> new AffineTransform(0, -1, -1, 0, h, w); // transversed
            default -> new AffineTransform(0, -1, 1, 0, 0, w); // 8, turned right: rotate anticlockwise
        };
        BufferedImage out = new BufferedImage(turned ? h : w, turned ? w : h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(image, t, null);
        g.dispose();
        return out;
    }

    /** sRGB, no alpha: transparent areas become white. */
    static BufferedImage flatten(BufferedImage image) {
        BufferedImage out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, out.getWidth(), out.getHeight());
        g.drawImage(image, 0, 0, null);
        g.dispose();
        return out;
    }

    private static Ready derivatives(BufferedImage image) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        int width = 0;
        int height = 0;
        for (int target : WIDTHS) {
            // Never upscaled: a narrower original keeps its own width in the larger names.
            int w = Math.min(target, image.getWidth());
            int h = Math.max(1, (int) Math.round(image.getHeight() * (w / (double) image.getWidth())));
            files.put(target + ".jpg", jpeg(scale(image, w, h)));
            width = w;
            height = h;
        }
        files.put("og.jpg", jpeg(cover(image, OG_WIDTH, OG_HEIGHT)));
        return new Ready(files, width, height, dhash(image));
    }

    /** Downscales in halving steps, then bicubic, which keeps fine detail without moiré. */
    static BufferedImage scale(BufferedImage image, int width, int height) {
        BufferedImage current = image;
        while (current.getWidth() / 2 >= width && current.getHeight() / 2 >= height) {
            current = draw(current, current.getWidth() / 2, current.getHeight() / 2, 0, 0,
                    current.getWidth(), current.getHeight());
        }
        if (current.getWidth() == width && current.getHeight() == height) {
            return current;
        }
        return draw(current, width, height, 0, 0, current.getWidth(), current.getHeight());
    }

    /** Scales to cover {@code width x height} and crops the centre. */
    static BufferedImage cover(BufferedImage image, int width, int height) {
        double scale = Math.max(width / (double) image.getWidth(), height / (double) image.getHeight());
        int sw = (int) Math.round(width / scale);
        int sh = (int) Math.round(height / scale);
        int sx = (image.getWidth() - sw) / 2;
        int sy = (image.getHeight() - sh) / 2;
        BufferedImage cropped = image.getSubimage(Math.max(0, sx), Math.max(0, sy), Math.min(sw, image.getWidth()),
                Math.min(sh, image.getHeight()));
        return scale(cropped, width, height);
    }

    private static BufferedImage draw(BufferedImage source, int width, int height, int sx, int sy, int sw, int sh) {
        BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(source, 0, 0, width, height, sx, sy, sx + sw, sy + sh, null);
        g.dispose();
        return out;
    }

    static byte[] jpeg(BufferedImage image) throws IOException {
        ImageWriter writer = jpegWriter();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(QUALITY);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream out = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(out);
            // No metadata passed: the file carries pixels and a JFIF header only.
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private static ImageWriter jpegWriter() {
        ImageWriter fallback = null;
        for (Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg"); writers.hasNext();) {
            ImageWriter writer = writers.next();
            // The JDK's own writer; TwelveMonkeys only adds readers we rely on.
            if (writer.getClass().getName().startsWith("com.sun.imageio")) {
                return writer;
            }
            fallback = fallback == null ? writer : fallback;
        }
        if (fallback == null) {
            throw new IllegalStateException("No JPEG writer");
        }
        return fallback;
    }

    /** A 64-bit difference hash: near-identical photos differ in few bits (F-26 duplicate check). */
    static long dhash(BufferedImage image) {
        BufferedImage small = new BufferedImage(9, 8, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = small.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(scale(image, Math.max(9, Math.min(image.getWidth(), 72)),
                Math.max(8, Math.min(image.getHeight(), 64))), 0, 0, 9, 8, null);
        g.dispose();
        long hash = 0;
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                int left = small.getRaster().getSample(x, y, 0);
                int right = small.getRaster().getSample(x + 1, y, 0);
                hash = (hash << 1) | (left > right ? 1 : 0);
            }
        }
        return hash;
    }
}
