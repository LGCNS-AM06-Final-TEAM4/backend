package com.yorijori.catalog.service;

import static org.junit.jupiter.api.Assertions.*;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.repository.SearchRepository.Account;
import com.yorijori.common.exception.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SearchTokensTest {
    private static final Instant NOW = Instant.parse("2026-12-22T09:00:00Z");
    private SearchTokens tokens(Instant now, String key) {
        return new SearchTokens(new SearchProperties(key,null,Set.of(),List.of(),false,null,null,null),Clock.fixed(now,ZoneOffset.UTC));
    }
    private SearchTokens tokens(Instant now) { return tokens(now,"dGVzdC1vbmx5LXJhbmRvbS1rZXktMzItYnl0ZXMtbG9uZyEh"); }

    @Test
    void selectionRoundTripKeepsAccountSourcePageAndFixedExpiry() {
        var claim = new SearchTokens.Selection("u","life","RESULTS",UUID.randomUUID(),List.of("001","1"),
                NOW.getEpochSecond(),NOW.plusSeconds(1800).getEpochSecond());
        String value = tokens(NOW).selection(claim);
        assertEquals(claim,tokens(NOW.plusSeconds(1799)).selection(value));
        assertThrows(BusinessException.class,() -> tokens(NOW.plusSeconds(1800)).selection(value));
        assertThrows(BusinessException.class,() -> tokens(NOW).cursor(value));
    }

    @Test
    void invalidSignaturesAndUnconfiguredKeysAreRejected() {
        var claim = new SearchTokens.Selection("u","life","RESULTS",UUID.randomUUID(),List.of(),
                NOW.getEpochSecond(),NOW.plusSeconds(1800).getEpochSecond());
        String value = tokens(NOW).selection(claim);
        String altered = value.substring(0,value.lastIndexOf('.')+1)+"AAAA";
        assertThrows(BusinessException.class,() -> tokens(NOW).selection(altered));
        assertThrows(BusinessException.class,() -> tokens(NOW,"").selection(claim));
        assertThrows(BusinessException.class,() -> tokens(NOW,"invalid-base64").selection(claim));
    }

    @Test
    void historyTagChangesAcrossUsersLifetimesAndRevisions() {
        SearchTokens tokens = tokens(NOW);
        String tag = tokens.historyTag(new Account("u","life",1,null));
        assertEquals(tag,tokens.historyTag(new Account("u","life",1,null)));
        assertNotEquals(tag,tokens.historyTag(new Account("u","life",2,null)));
        assertNotEquals(tag,tokens.historyTag(new Account("u","other",1,null)));
        assertNotEquals(tag,tokens.historyTag(new Account("other","life",1,null)));
        assertTrue(tag.startsWith("\"") && tag.endsWith("\""));
    }
}
