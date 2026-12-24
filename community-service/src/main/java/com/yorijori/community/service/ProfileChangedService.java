package com.yorijori.community.service;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.event.EventInbox;
import com.yorijori.common.event.InvalidEventException;
import com.yorijori.community.client.IdentityApi;
import com.yorijori.community.client.IdentityClient;
import com.yorijori.community.repository.PostRepository;
import feign.FeignException;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

/**
 * EVT-004 프로필 변경을 게시글의 작성자 닉네임에 반영한다.
 * 이벤트에는 개인정보를 담지 않으므로 새 닉네임은 API-ID-I01로 조회한다. 프로필 사진은 저장하지 않는다.
 * 트랜잭션과 중복 확인은 common-event가 한다. 조회에 실패하면 inbox_event 기록도 함께 취소된다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProfileChangedService {

    public static final String CONSUMER_NAME = "community-service.EVT-004";

    private final EventInbox inbox;
    private final PostRepository posts;
    private final IdentityClient identityClient;
    private final JsonMapper jsonMapper;

    public void apply(EventEnvelope event) {
        ChangedProfile profile = jsonMapper.readValue(event.payload(), ChangedProfile.class);
        if (profile == null || !StringUtils.hasText(profile.userId())) {
            throw new InvalidEventException("userId 없음");
        }
        if (event.aggregateRevision() <= inbox.maxRevision(CONSUMER_NAME, event.aggregateId(), event.eventId())) {
            log.info("오래된 프로필 변경 이벤트 무시: eventId={}", event.eventId());
            return;
        }
        String nickname = findProfile(profile.userId())
                .orElseThrow(() -> new InvalidEventException("identity-service에 없는 사용자"))
                .nickname();
        int updated = posts.updateAuthorNickname(profile.userId(), nickname);
        log.info("작성자 닉네임 반영: eventId={}, 글 {}건", event.eventId(), updated);
    }

    private Optional<IdentityApi.UserProfile> findProfile(String userId) {
        try {
            return identityClient.findProfile(userId);
        } catch (RuntimeException e) {
            if (NestedExceptionUtils.getMostSpecificCause(e) instanceof FeignException.BadRequest) {
                throw new InvalidEventException("identity-service가 받지 않는 userId");
            }
            // common-event가 장애로 보고 풀릴 때까지 다시 시도하는 예외
            throw new TransientDataAccessResourceException("프로필 조회 실패", e);
        }
    }

    /** payload 중 쓰는 필드만. */
    private record ChangedProfile(String userId) {
    }
}
