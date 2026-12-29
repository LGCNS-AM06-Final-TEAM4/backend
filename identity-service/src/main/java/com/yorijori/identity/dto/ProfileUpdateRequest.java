package com.yorijori.identity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.web.multipart.MultipartFile;

/** multipart/form-data로 받습니다. 보내지 않은 항목은 null입니다. */
public record ProfileUpdateRequest(
        @Schema(description = "바꿀 닉네임. 한글·영문·숫자 2~10자", example = "요리왕")
        String nickname,
        @Schema(description = "바꿀 프로필 사진. PNG·JPG·JPEG, 최대 5MB")
        MultipartFile profileImage
) {
}
