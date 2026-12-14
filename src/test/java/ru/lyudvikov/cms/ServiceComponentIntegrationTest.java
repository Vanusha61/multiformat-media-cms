package ru.lyudvikov.cms;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Isolated service/component tests: failure paths must not mutate unrelated storage. */
class ServiceComponentIntegrationTest {
    ContentRepository repository;
    UserRepository users;
    RedisAnalytics analytics;
    ContentService service;

    @BeforeEach void setup() {
        repository = mock(ContentRepository.class);
        users = mock(UserRepository.class);
        analytics = mock(RedisAnalytics.class);
        service = new ContentService(repository, users, analytics, new DbContentReader(repository));
    }

    ApiModels.ContentRequest article(String title) {
        return new ApiModels.ContentRequest(Content.Type.ARTICLE, title, "Body", null, null, null, null);
    }

    Content existing() {
        AppUser author = new AppUser("owner", "hash");
        ReflectionTestUtils.setField(author, "id", 2L);
        Content c = new Content(author);
        c.update(article("Original"));
        ReflectionTestUtils.setField(c, "id", 7L);
        return c;
    }

    @Test void createRequiresKnownPrincipalAndReturnsStoredContent() {
        when(users.findByUsername("missing")).thenReturn(Optional.empty());
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
                () -> service.create(article("Test"), "missing")).getStatusCode());
        verifyNoInteractions(repository);
        var stored = existing();
        when(users.findByUsername("owner")).thenReturn(Optional.of(stored.getAuthor()));
        when(repository.saveAndFlush(any())).thenAnswer(i -> {
            Content c = i.getArgument(0);
            ReflectionTestUtils.setField(c, "id", 8L);
            return c;
        });
        var result = service.create(article(" New title "), "OWNER");
        assertEquals(8L, result.id());
        assertEquals("New title", result.title());
        assertEquals("owner", result.author().username());
    }

    @Test void paginationMapsStoredEntitiesAndFiltersByType() {
        Content c = existing();
        when(repository.findPageIds(isNull(),any(Pageable.class))).thenReturn(new PageImpl<>(List.of(7L)));
        when(repository.findPageIds(eq(Content.Type.ARTICLE), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(7L)));
        when(repository.findPageContents(List.of(7L))).thenReturn(List.of(c));
        assertEquals(1, service.list(null, 0, 20).items().size());
        assertEquals(7L, service.list(Content.Type.ARTICLE, 0, 20).items().get(0).id());
        assertThrows(ResponseStatusException.class, () -> service.list(null, 0, 0));
    }

    @Test void authorCanUpdateAndDeleteAndRedisCleanupWaitsForCommit() {
        Content c = existing();
        when(repository.findById(7L)).thenReturn(Optional.of(c));
        when(repository.findForDelete(7L)).thenReturn(Optional.of(c));
        when(repository.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        assertEquals("Changed", service.update(7, article("Changed"), "OWNER").title());
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.delete(7, "owner");
            verify(repository).delete(c);
            verify(repository).flush();
            verifyNoInteractions(analytics);
            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
            verify(analytics).evict(7);
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }

    @Test void redisCleanupFailureDoesNotUndoCommittedSqlDeletion() {
        when(repository.findForDelete(7L)).thenReturn(Optional.of(existing()));
        doThrow(new IllegalStateException("Redis offline")).when(analytics).evict(7);
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.delete(7, "owner");
            assertDoesNotThrow(() -> TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCommit()));
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }

    @Test void missingViewOrDeleteDoesNotChangeRedisAndExistingViewRecordsCounter() {
        assertThrows(ResponseStatusException.class, () -> service.recordView(8));
        assertThrows(ResponseStatusException.class, () -> service.delete(8, "owner"));
        assertThrows(ResponseStatusException.class, () -> service.ensureExists(8));
        verifyNoInteractions(analytics);
        when(repository.existsById(7L)).thenReturn(true);
        when(analytics.views(7)).thenReturn(12L);
        service.ensureExists(7);
        assertEquals(12L, service.recordView(7).views());
        verify(analytics).recordView(7);
    }

    @Test void incompatibleContentFieldsAreRejected() {
        var episode = List.of(new ApiModels.EpisodeRequest("Episode", "https://example.org/a", 60));
        var invalid = List.of(
            new ApiModels.ContentRequest(null,"T","Body",null,null,null,null),
            new ApiModels.ContentRequest(Content.Type.ARTICLE,"T","Body","https://example.org/a",null,null,null),
            new ApiModels.ContentRequest(Content.Type.ARTICLE,"T","Body",null,1,null,null),
            new ApiModels.ContentRequest(Content.Type.ARTICLE,"T","Body",null,null,null,episode),
            new ApiModels.ContentRequest(Content.Type.VIDEO,"T",null,null,1,null,null),
            new ApiModels.ContentRequest(Content.Type.VIDEO,"T",null," ",1,null,null),
            new ApiModels.ContentRequest(Content.Type.VIDEO,"T",null,"https://example.org/a",0,null,null),
            new ApiModels.ContentRequest(Content.Type.VIDEO,"T","Body","https://example.org/a",1,null,null),
            new ApiModels.ContentRequest(Content.Type.VIDEO,"T",null,"https://example.org/a",1,null,episode),
            new ApiModels.ContentRequest(Content.Type.PODCAST,"T",null,null,null,null,episode),
            new ApiModels.ContentRequest(Content.Type.PODCAST,"T",null," ",null,null,episode),
            new ApiModels.ContentRequest(Content.Type.PODCAST,"T","Body","https://example.org/a",null,null,episode));
        invalid.forEach(r -> assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ResponseStatusException.class, () -> ContentService.validate(r)).getStatusCode()));
    }
}
