package com.nivas.media;

import java.io.IOException;

/** Generated test photos, shared by the media tests. */
public final class ImageProcessorTestImages {

    private ImageProcessorTestImages() {
    }

    public static byte[] jpeg(int width, int height) throws IOException {
        return ImageProcessorTest.encode(ImageProcessorTest.picture(width, height), "jpeg");
    }

    public static byte[] png(int width, int height) throws IOException {
        return ImageProcessorTest.encode(ImageProcessorTest.picture(width, height), "png");
    }
}
