package com.nivas.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** Review B1-W2-4: image links are parsed and compared by component, never by string prefix. */
class MediaPropertiesTest {

    private static final UUID ID = UUID.fromString("3f2b8c1e-9d4a-4f6b-8a2e-1c5d7e9f0a1b");

    private static MediaProperties media(String baseUrl) {
        return new MediaProperties(true, new MediaProperties.S3("", "", "ap-south-1", false, "", ""),
                "nivas-uploads", "nivas-media", baseUrl, Duration.ofHours(24), List.of("images.unsplash.com", "cdn.test"),
                new MediaProperties.Worker(Duration.ofSeconds(2), 2, Duration.ofHours(1)));
    }

    @Test
    void ourOwnDerivativesAreRecognisedHoweverTheHostIsSpelled() {
        MediaProperties cdn = media("https://media.nivas.in");
        for (String url : List.of("https://media.nivas.in/m/" + ID + "/1600.jpg",
                "https://MEDIA.nivas.in/m/" + ID + "/1600.jpg", "https://media.nivas.in:443/m/" + ID + "/640.jpg",
                "HTTPS://media.nivas.in/./m/" + ID + "/og.jpg")) {
            assertThat(cdn.mediaIdOf(url)).as(url).isEqualTo(ID);
            assertThat(cdn.isAllowedImageUrl(url)).as(url).isFalse();
        }
    }

    @Test
    void lookalikeHostsAndOtherPathsAreNotOurs() {
        MediaProperties cdn = media("https://media.nivas.in");
        for (String url : List.of("https://media.nivas.in.evil.example/m/" + ID + "/1600.jpg",
                "https://media.nivas.in@evil.example/m/" + ID + "/1600.jpg",
                "https://user@media.nivas.in/m/" + ID + "/1600.jpg", "https://media.nivas.in:8443/m/" + ID + "/1600.jpg",
                "http://media.nivas.in/m/" + ID + "/1600.jpg", "https://media.nivas.in/m/" + ID + "/1600.jpg?x=1",
                "https://media.nivas.in/other/p.jpg", "https://media.nivas.in/m/" + ID + "/sub/1600.jpg",
                "https://media.nivas.in/m/not-a-uuid/1600.jpg")) {
            assertThat(cdn.mediaIdOf(url)).as(url).isNull();
            assertThat(cdn.isAllowedImageUrl(url)).as(url).isFalse();
        }
    }

    @Test
    void aBasePathMustBeMatchedExactly() {
        MediaProperties local = media("http://localhost:9000/nivas-media");
        assertThat(local.mediaIdOf("http://localhost:9000/nivas-media/m/" + ID + "/1600.jpg")).isEqualTo(ID);
        assertThat(local.mediaIdOf("http://LOCALHOST:9000/nivas-media/m/" + ID + "/1600.jpg")).isEqualTo(ID);
        assertThat(local.mediaIdOf("http://localhost:9000/nivas-media-x/m/" + ID + "/1600.jpg")).isNull();
        assertThat(local.mediaIdOf("http://localhost:9001/nivas-media/m/" + ID + "/1600.jpg")).isNull();
        assertThat(local.mediaIdOf("http://localhost:9000/other/../nivas-media/m/" + ID + "/1600.jpg")).isEqualTo(ID);
    }

    @Test
    void pastedLinksComeOnlyFromAllowedHostsOverHttps() {
        MediaProperties cdn = media("https://media.nivas.in");
        assertThat(cdn.isAllowedImageUrl("https://images.unsplash.com/photo-1.jpg")).isTrue();
        assertThat(cdn.isAllowedImageUrl("https://IMAGES.unsplash.com/photo-1.jpg")).isTrue();
        assertThat(cdn.isAllowedImageUrl("https://images.unsplash.com:443/photo-1.jpg")).isTrue();
        for (String url : List.of("http://images.unsplash.com/p.jpg", "https://images.unsplash.com.evil.example/p.jpg",
                "https://images.unsplash.com@evil.example/p.jpg", "https://a@images.unsplash.com/p.jpg",
                "https://images.unsplash.com:8443/p.jpg", "https://images.unsplash.com/p.jpg?c=1",
                "https://images.unsplash.com/p.jpg#x", "javascript:alert(1)", "data:text/html,hi", "//cdn.test/a.jpg",
                "not a url")) {
            assertThat(cdn.isAllowedImageUrl(url)).as(url).isFalse();
        }
    }
}
