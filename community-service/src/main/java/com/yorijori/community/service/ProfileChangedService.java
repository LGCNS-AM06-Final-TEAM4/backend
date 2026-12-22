package com.yorijori.community.service;

import com.yorijori.community.dto.EventEnvelope;
import com.yorijori.community.exception.InvalidEventException;
import com.yorijori.community.repository.InboxEventRepository;
import com.yorijori.community.repository.PostRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

/** EVT-004 프로필 변경을 게시글의 작성자 닉네임에 반영한다. 프로필 사진은 저장하지 않고 조회할 때 받는다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProfileChangedService {

    static final String CONSUMER_NAME = "community-service.EVT-004";

    private final InboxEventRepository inboxEvents;
    private final PostRepository posts;
    private final JsonMapper jsonMapper;

    @Transactional
    public void apply(EventEnvelope event) {
        ChangedProfile profile = jsonMapper.readValue(event.payload(), ChangedProfile.class);
        if (profile == null || !StringUtils.hasText(profile.userId()) || !StringUtils.hasText(profile.nickname())) {
            throw new InvalidEventException("userId 또는 nickname 없음");
        }
        if (!inboxEvents.saveIfNew(CONSUMER_NAME, "identity-service", event)
                || !inboxEvents.isLatest(CONSUMER_NAME, event)) {
            log.info("이미 처리했거나 오래된 프로필 변경 이벤트 무시: eventId={}", event.eventId());
            return;
        }
        int updated = posts.updateAuthorNickname(profile.userId(), profile.nickname());
        log.info("작성자 닉네임 반영: eventId={}, 글 {}건", event.eventId(), updated);
    }

    /** payload 중 쓰는 필드만. */
    private record ChangedProfile(String userId, String nickname) {
    }
}
