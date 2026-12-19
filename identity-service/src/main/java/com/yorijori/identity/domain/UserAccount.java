package com.yorijori.identity.domain;

import com.yorijori.common.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "identity__user_account")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class UserAccount extends BaseTimeEntity {

    // TODO [미정] 팀 공통 ID 규칙이 정해지면 맞춥니다. 지금은 UUID 문자열을 씁니다.
    @Id
    @UuidGenerator
    @Column(name = "user_id", length = 64)
    private String userId;

    @Column(name = "nickname", nullable = false, length = 10, unique = true)
    private String nickname;

    @Column(name = "profile_image_url", columnDefinition = "text")
    private String profileImageUrl;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private UserStatus status;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    public UserAccount(String nickname) {
        this.nickname = nickname;
        this.status = UserStatus.ACTIVE;
    }
}
