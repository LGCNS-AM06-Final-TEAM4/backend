package com.yorijori.order.domain;

import java.util.List;

/**
 * 조합 대표 사진을 불러오지 못할 때 화면이 대신 쓸 사진 (WBS 2.6.9).
 *
 * 피드에서 가져온 조합의 대표 사진은 S3 주소만 복사해 둔 것이라, 작성자가 탈퇴하거나 파일이 지워지면
 * 주소는 남아도 파일이 없다. 서버는 파일이 있는지 모르므로 대표 사진은 그대로 주고,
 * 구성 상품 사진을 하나 더 준다. 화면은 대표 사진 → 이 사진 → 기본 이미지 순서로 보여 준다.
 */
public final class ImageFallback {

    /** 응답 필드 fallbackImageUrl의 Swagger 설명. */
    public static final String DESCRIPTION = "대표 사진(imageUrl·thumbnailUrl)을 불러오지 못할 때 대신 쓸 사진. "
            + "구성 순서(메인 먼저)대로 보고 사진이 있는 첫 상품의 사진, 모두 없으면 null. "
            + "화면은 대표 사진 → 이 사진 → 기본 이미지 순서로 보여 준다";

    private ImageFallback() {}

    /** 구성 순서대로 보고 사진 주소가 있는 첫 상품의 사진. 1번이 비었으면 2번, 그다음 3번. 모두 없으면 null. */
    public static String firstUsable(List<String> productImageUrls) {
        if (productImageUrls == null) {
            return null;
        }
        for (String url : productImageUrls) {
            if (url != null && !url.isBlank()) {
                return url;
            }
        }
        return null;
    }
}
