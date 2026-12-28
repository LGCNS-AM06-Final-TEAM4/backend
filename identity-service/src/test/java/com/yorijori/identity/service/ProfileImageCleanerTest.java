package com.yorijori.identity.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.identity.TestImages;
import com.yorijori.identity.domain.ProfileImageType;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class ProfileImageCleanerTest {

    private static final String SECRET = "GPS 37.5665,126.9780";

    @ParameterizedTest
    @ValueSource(ints = {0xE1, 0xE2, 0xED, 0xEF, 0xFE})
    void removesJpegMetadata(int marker) throws Exception {
        byte[] cleaned = clean(ProfileImageType.JPEG, TestImages.jpegWith(marker, bytes(SECRET)));

        assertThat(cleaned).isEqualTo(TestImages.jpeg());
        expectReadable(cleaned);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tEXt", "iTXt", "zTXt", "eXIf", "tIME", "prVt"})
    void removesPngMetadata(String chunk) throws Exception {
        byte[] cleaned = clean(ProfileImageType.PNG, TestImages.pngWith(chunk, bytes(SECRET)));

        assertThat(cleaned).isEqualTo(TestImages.png());
        expectReadable(cleaned);
    }

    /** 색과 관련된 정보는 지우면 사진 색이 달라진다. */
    @Test
    void keepsColorInformation() {
        byte[] icc = TestImages.jpegWith(0xE2, bytes("ICC_PROFILE\0profile"));
        byte[] adobe = TestImages.jpegWith(0xEE, bytes("Adobe\0\0\0\0\0\0\0"));
        byte[] srgb = TestImages.pngWith("sRGB", new byte[] {0});

        assertThat(clean(ProfileImageType.JPEG, icc)).isEqualTo(icc);
        assertThat(clean(ProfileImageType.JPEG, adobe)).isEqualTo(adobe);
        assertThat(clean(ProfileImageType.PNG, srgb)).isEqualTo(srgb);
    }

    /** 휴대폰은 사진을 돌리지 않고 방향만 EXIF에 적는다. 방향까지 지우면 사진이 누워 보인다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void keepsOnlyOrientationFromExif(boolean littleEndian) throws Exception {
        ByteOrder order = littleEndian ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
        byte[] cleaned = clean(ProfileImageType.JPEG, TestImages.jpegWith(0xE1, exif(order, 6, SECRET)));

        assertThat(cleaned).isEqualTo(TestImages.jpegWith(0xE1, exif(ByteOrder.BIG_ENDIAN, 6, "")));
        assertThat(text(cleaned)).doesNotContain("GPS");
        expectReadable(cleaned);
    }

    @Test
    void ignoresBrokenExif() {
        byte[] exif = exif(ByteOrder.BIG_ENDIAN, 6, "");
        for (int length = 6; length < exif.length; length++) {
            byte[] cut = Arrays.copyOf(exif, length);
            assertThat(clean(ProfileImageType.JPEG, TestImages.jpegWith(0xE1, cut))).isNotNull();
        }
    }

    /** 일부 휴대폰은 사진 끝 뒤에 동영상이나 위치가 든 두 번째 사진을 붙인다. */
    @ParameterizedTest
    @EnumSource(ProfileImageType.class)
    void removesDataAfterEnd(ProfileImageType type) {
        byte[] image = type == ProfileImageType.PNG ? TestImages.png() : TestImages.jpeg();
        byte[] tail = bytes(SECRET);
        byte[] combined = ByteBuffer.allocate(image.length + tail.length).put(image).put(tail).array();

        assertThat(clean(type, combined)).isEqualTo(image);
    }

    @ParameterizedTest
    @EnumSource(ProfileImageType.class)
    void truncatedImageIsRejected(ProfileImageType type) {
        byte[] image = type == ProfileImageType.PNG ? TestImages.png() : TestImages.jpeg();
        for (int length = 0; length < image.length; length++) {
            assertThat(ProfileImageCleaner.clean(Arrays.copyOf(image, length), type)).isEmpty();
        }
    }

    @Test
    void imageWithoutPictureDataIsRejected() {
        byte[] png = TestImages.png();
        byte[] signatureAndEnd = ByteBuffer.allocate(20).put(png, 0, 8).put(png, png.length - 12, 12).array();
        byte[] startAndEnd = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};

        assertThat(ProfileImageCleaner.clean(signatureAndEnd, ProfileImageType.PNG)).isEmpty();
        assertThat(ProfileImageCleaner.clean(startAndEnd, ProfileImageType.JPEG)).isEmpty();
    }

    private static byte[] clean(ProfileImageType type, byte[] content) {
        return ProfileImageCleaner.clean(content, type).orElseThrow();
    }

    private static void expectReadable(byte[] image) throws Exception {
        assertThat(ImageIO.read(new ByteArrayInputStream(image)).getWidth()).isEqualTo(8);
    }

    /** 방향 하나만 있는 EXIF 뒤에 extra를 붙인다. */
    private static byte[] exif(ByteOrder order, int orientation, String extra) {
        byte[] tail = bytes(extra);
        ByteBuffer buffer = ByteBuffer.allocate(32 + tail.length).put(bytes("Exif\0\0")).order(order);
        buffer.put(bytes(order == ByteOrder.LITTLE_ENDIAN ? "II" : "MM")).putShort((short) 42).putInt(8);
        buffer.putShort((short) 1).putShort((short) 0x0112).putShort((short) 3).putInt(1)
                .putShort((short) orientation).putShort((short) 0);
        return buffer.putInt(0).put(tail).array();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.ISO_8859_1);
    }
}
