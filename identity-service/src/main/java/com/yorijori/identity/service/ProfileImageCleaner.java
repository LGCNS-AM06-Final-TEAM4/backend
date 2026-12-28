package com.yorijori.identity.service;

import com.yorijori.identity.domain.ProfileImageType;
import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/**
 * 사진 파일에서 촬영 위치 같은 부가 정보를 지웁니다. 프로필 사진은 누구나 열 수 있는 주소에 저장하기 때문입니다.
 * 화면에 보이는 데 필요한 정보(색, 회전 방향)만 남기고, 화질은 그대로입니다.
 */
final class ProfileImageCleaner {

    private static final int PNG_SIGNATURE_LENGTH = 8;
    private static final Set<String> PNG_OPTIONAL_CHUNKS =
            Set.of("tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "sBIT", "bKGD", "pHYs");

    private static final int JPEG_END = 0xD9;
    private static final int JPEG_SCAN = 0xDA;
    private static final byte[] EXIF = ascii("Exif\0\0");
    private static final byte[] ICC_PROFILE = ascii("ICC_PROFILE\0");
    private static final int ORIENTATION_TAG = 0x0112;

    private ProfileImageCleaner() {
    }

    /** 파일이 중간에 끊겼거나 형식이 맞지 않으면 비어 있습니다. */
    static Optional<byte[]> clean(byte[] content, ProfileImageType type) {
        ByteBuffer in = ByteBuffer.wrap(content);
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length);
        try {
            boolean complete = switch (type) {
                case PNG -> cleanPng(in, out);
                case JPEG -> cleanJpeg(in, out);
            };
            return complete ? Optional.of(out.toByteArray()) : Optional.empty();
        } catch (BufferUnderflowException e) {
            return Optional.empty();
        }
    }

    private static boolean cleanPng(ByteBuffer in, ByteArrayOutputStream out) {
        out.writeBytes(read(in, PNG_SIGNATURE_LENGTH));
        boolean hasPicture = false;
        while (true) {
            int length = in.getInt();
            byte[] name = read(in, 4);
            if (length < 0) {
                return false;
            }
            byte[] dataAndCrc = read(in, length + 4L);
            String chunk = new String(name, StandardCharsets.ISO_8859_1);
            // 첫 글자가 대문자인 청크는 사진을 그리는 데 꼭 필요합니다.
            if (Character.isUpperCase(chunk.charAt(0)) || PNG_OPTIONAL_CHUNKS.contains(chunk)) {
                out.writeBytes(ByteBuffer.allocate(4).putInt(length).array());
                out.writeBytes(name);
                out.writeBytes(dataAndCrc);
            }
            hasPicture |= chunk.equals("IDAT");
            if (chunk.equals("IEND")) {
                return hasPicture;
            }
        }
    }

    private static boolean cleanJpeg(ByteBuffer in, ByteArrayOutputStream out) {
        out.writeBytes(read(in, 2));
        boolean hasPicture = false;
        while (true) {
            if (unsigned(in.get()) != 0xFF) {
                return false;
            }
            int marker = unsigned(in.get());
            while (marker == 0xFF) {
                marker = unsigned(in.get());
            }
            if (marker == JPEG_END) {
                writeMarker(out, marker);
                return hasPicture;
            }
            int length = Short.toUnsignedInt(in.getShort());
            if (length < 2) {
                return false;
            }
            byte[] data = keep(marker, read(in, length - 2));
            if (data != null) {
                writeMarker(out, marker);
                out.write((data.length + 2) >> 8);
                out.write(data.length + 2);
                out.writeBytes(data);
            }
            if (marker == JPEG_SCAN) {
                copyScan(in, out);
                hasPicture = true;
            }
        }
    }

    /** 남길 내용. 지울 세그먼트면 null입니다. */
    private static byte[] keep(int marker, byte[] data) {
        boolean metadata = marker >= 0xE1 && marker <= 0xEF || marker == 0xFE;
        if (!metadata || marker == 0xEE || marker == 0xE2 && startsWith(data, ICC_PROFILE)) {
            return data;
        }
        if (marker == 0xE1 && startsWith(data, EXIF)) {
            int orientation = orientation(data);
            return orientation > 1 && orientation <= 8 ? exifWith(orientation) : null;
        }
        return null;
    }

    /** 다음 마커 앞까지가 사진 데이터입니다. FF00과 FFD0~FFD7은 데이터에 속합니다. */
    private static void copyScan(ByteBuffer in, ByteArrayOutputStream out) {
        int start = in.position();
        int end = start;
        while (true) {
            if (end + 1 >= in.limit()) {
                throw new BufferUnderflowException();
            }
            int next = unsigned(in.get(end + 1));
            if (unsigned(in.get(end)) == 0xFF && next != 0 && !(next >= 0xD0 && next <= 0xD7)) {
                break;
            }
            end++;
        }
        out.write(in.array(), start, end - start);
        in.position(end);
    }

    /** 찾지 못하면 0입니다. */
    private static int orientation(byte[] exif) {
        try {
            ByteBuffer tiff = ByteBuffer.wrap(exif, EXIF.length, exif.length - EXIF.length).slice();
            tiff.order(tiff.getShort() == 0x4949 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
            int directory = tiff.getInt(4);
            int entries = Short.toUnsignedInt(tiff.getShort(directory));
            for (int i = 0; i < entries; i++) {
                int entry = directory + 2 + i * 12;
                if (Short.toUnsignedInt(tiff.getShort(entry)) == ORIENTATION_TAG) {
                    return Short.toUnsignedInt(tiff.getShort(entry + 8));
                }
            }
            return 0;
        } catch (BufferUnderflowException | IndexOutOfBoundsException e) {
            return 0;
        }
    }

    private static byte[] exifWith(int orientation) {
        return ByteBuffer.allocate(EXIF.length + 26).put(EXIF)
                .put(ascii("MM")).putShort((short) 42).putInt(8)
                .putShort((short) 1)
                .putShort((short) ORIENTATION_TAG).putShort((short) 3).putInt(1)
                .putShort((short) orientation).putShort((short) 0)
                .putInt(0)
                .array();
    }

    private static byte[] read(ByteBuffer in, long length) {
        if (length > in.remaining()) {
            throw new BufferUnderflowException();
        }
        byte[] bytes = new byte[(int) length];
        in.get(bytes);
        return bytes;
    }

    private static void writeMarker(ByteArrayOutputStream out, int marker) {
        out.write(0xFF);
        out.write(marker);
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        return data.length >= prefix.length
                && Arrays.equals(data, 0, prefix.length, prefix, 0, prefix.length);
    }

    private static int unsigned(byte value) {
        return Byte.toUnsignedInt(value);
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
