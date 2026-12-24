package com.yorijori.community.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.community.client.IdentityClient;
import com.yorijori.community.dto.FeedComposition;
import com.yorijori.community.dto.FeedDetail;
import com.yorijori.community.dto.FeedDetailResponse;
import com.yorijori.community.exception.CommunityErrorCode;
import com.yorijori.community.repository.PostBookmarkRepository;
import com.yorijori.community.repository.PostRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class FeedService {

    private final PostRepository posts;
    private final PostBookmarkRepository bookmarks;
    private final IdentityClient identityClient;

    // identity 응답을 기다리는 동안 DB 연결을 잡고 있지 않도록 여기에는 트랜잭션을 걸지 않는다
    public FeedDetailResponse getDetail(String feedId, String userId) {
        FeedDetail feed = posts.findPublished(feedId, userId).orElseThrow(FeedService::feedNotFound);
        String profileImageUrl = identityClient.findProfileImageUrl(feed.post().authorUserId());
        return FeedDetailResponse.of(feed, profileImageUrl, userId);
    }

    public FeedComposition getComposition(String feedId) {
        return posts.findPublishedComposition(feedId).orElseThrow(FeedService::feedNotFound);
    }

    public void bookmark(String feedId, String userId) {
        if (findAuthor(feedId).equals(userId)) {
            throw new BusinessException(CommunityErrorCode.CANNOT_BOOKMARK_OWN_FEED);
        }
        bookmarks.save(userId, feedId);
    }

    public void cancelBookmark(String feedId, String userId) {
        findAuthor(feedId); // 없는 피드면 404
        bookmarks.cancel(userId, feedId);
    }

    private String findAuthor(String feedId) {
        return posts.findPublishedAuthor(feedId).orElseThrow(FeedService::feedNotFound);
    }

    private static BusinessException feedNotFound() {
        return new BusinessException(CommunityErrorCode.FEED_NOT_FOUND);
    }
}
