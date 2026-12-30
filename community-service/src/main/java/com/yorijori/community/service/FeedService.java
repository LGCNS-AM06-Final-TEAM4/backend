package com.yorijori.community.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.community.client.IdentityClient;
import com.yorijori.community.dto.FeedComposition;
import com.yorijori.community.dto.FeedCursor;
import com.yorijori.community.dto.FeedDetail;
import com.yorijori.community.dto.FeedDetailResponse;
import com.yorijori.community.dto.FeedListResponse;
import com.yorijori.community.dto.FeedSearch;
import com.yorijori.community.dto.FeedSearchResponse;
import com.yorijori.community.dto.FeedSort;
import com.yorijori.community.dto.PopularCombinationsResponse;
import com.yorijori.community.exception.CommunityErrorCode;
import com.yorijori.community.repository.PostBookmarkRepository;
import com.yorijori.community.repository.PostRepository;
import com.yorijori.community.repository.PostRepository.FeedRow;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class FeedService {

    private static final int RELATED_HASHTAG_LIMIT = 5;

    private final PostRepository posts;
    private final PostBookmarkRepository bookmarks;
    private final IdentityClient identityClient;

    public FeedListResponse getFeeds(FeedSort sort, String cursor, int size) {
        return findPage(FeedSearch.NONE, sort, cursor, size);
    }

    public FeedSearchResponse search(FeedSearch search, FeedSort sort, String cursor, int size) {
        FeedListResponse page = findPage(search, sort, cursor, size);
        List<String> relatedHashtags = search.hasText()
                ? posts.findRelatedHashtags(search.withoutFilters(), RELATED_HASHTAG_LIMIT) : List.of();
        return new FeedSearchResponse(posts.countPublished(search), page.items(), relatedHashtags,
                page.nextCursor(), page.hasNext());
    }

    private FeedListResponse findPage(FeedSearch search, FeedSort sort, String cursor, int size) {
        FeedCursor after = cursor == null || cursor.isBlank() ? null : FeedCursor.decode(cursor, sort);
        // 하나 더 읽어서 다음 묶음이 있는지 확인한다
        List<FeedRow> rows = posts.findPublishedPage(search, sort, after, size + 1);
        boolean hasNext = rows.size() > size;
        return new FeedListResponse(
                rows.stream().limit(size).map(FeedRow::feed).toList(),
                hasNext ? rows.get(size - 1).cursor().encode() : null,
                hasNext);
    }

    public PopularCombinationsResponse getPopularCombinations(int size) {
        return new PopularCombinationsResponse(posts.findPublishedPage(
                        FeedSearch.NONE, FeedSort.POPULAR, null, size).stream()
                .map(row -> PopularCombinationsResponse.Item.of(row.feed())).toList());
    }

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
