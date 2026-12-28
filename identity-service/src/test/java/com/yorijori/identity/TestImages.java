package com.yorijori.identity;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;

public final class TestImages {

    private TestImages() {
    }

    public static byte[] png() {
        return encode("png");
    }

    public static byte[] jpeg() {
        return encode("jpg");
    }

    /** 설명(tEXt)을 채워 정확히 size 바이트로 만든 PNG */
    public static byte[] png(int size) {
        byte[] text = new byte[size - png().length - 12];
        Arrays.fill(text, (byte) 'a');
        return pngWith("tEXt", text);
    }

    /** IEND 앞에 청크를 넣은 PNG */
    public static byte[] pngWith(String type, byte[] data) {
        byte[] base = png();
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(name);
        crc.update(data);
        return ByteBuffer.allocate(base.length + data.length + 12)
                .put(base, 0, base.length - 12)
                .putInt(data.length).put(name).put(data).putInt((int) crc.getValue())
                .put(base, base.length - 12, 12).array();
    }

    /** SOI 바로 뒤에 세그먼트를 넣은 JPEG */
    public static byte[] jpegWith(int marker, byte[] data) {
        byte[] base = jpeg();
        return ByteBuffer.allocate(base.length + data.length + 4)
                .put(base, 0, 2)
                .put((byte) 0xFF).put((byte) marker).putShort((short) (data.length + 2)).put(data)
                .put(base, 2, base.length - 2).array();
    }

    private static byte[] encode(String format) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), format, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }
}
