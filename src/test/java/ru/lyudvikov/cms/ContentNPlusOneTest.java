package ru.lyudvikov.cms;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Real PostgreSQL query-count checks: collection fetching must remain bounded after pagination. */
@SpringBootTest(properties="spring.jpa.properties.hibernate.generate_statistics=true")
class ContentNPlusOneTest {
    @Autowired ContentService service;
    @Autowired ContentRepository contents;
    @Autowired UserRepository users;
    @Autowired EntityManager entityManager;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired PlatformTransactionManager transactions;
    @Autowired DataSource dataSource;
    @MockitoBean RedisAnalytics analytics;

    @Test void pageSizeDoesNotMultiplyQueriesAndOrderingIsStable(){
        List<Long> created=new ArrayList<>();
        TransactionTemplate tx=new TransactionTemplate(transactions);
        AppUser author=tx.execute(status->{
            AppUser user=users.saveAndFlush(new AppUser("n1"+UUID.randomUUID().toString().replace("-",""),"unused-hash"));
            Instant published=Instant.now();
            for(int i=0;i<30;i++){
                Content content=new Content(user);
                content.update(new ApiModels.ContentRequest(Content.Type.PODCAST,"N+1 fixture "+i,null,
                    "https://example.org/podcast",null,published,
                    List.of(new ApiModels.EpisodeRequest("Episode 1","https://example.org/1",20),
                            new ApiModels.EpisodeRequest("Episode 2","https://example.org/2",30))));
                created.add(contents.saveAndFlush(content).getId());
            }
            entityManager.clear();return user;
        });
        try {
            var statistics=entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
            statistics.clear();
            var small=service.list(Content.Type.PODCAST,0,5);
            long smallQueries=statistics.getPrepareStatementCount();
            statistics.clear();
            var large=service.list(Content.Type.PODCAST,0,20);
            long largeQueries=statistics.getPrepareStatementCount();
            assertThat(smallQueries).isEqualTo(3); // scalar IDs, count, bounded author/episode fetch
            assertThat(largeQueries).isEqualTo(smallQueries);
            assertThat(small.items()).hasSize(5);
            assertThat(large.items()).hasSize(20);
            assertThat(small.items()).isEqualTo(large.items().subList(0,5));
            assertThat(large.items()).allSatisfy(item->{
                assertThat(item.author().username()).isNotBlank();
                assertThat(item.episodes()).hasSize(2);
            });
            assertThat(service.list(Content.Type.PODCAST,1,20).items()).noneMatch(small.items()::contains);
        } finally {
            tx.executeWithoutResult(status->{created.forEach(contents::deleteById);contents.flush();users.deleteById(author.getId());});
        }
    }

    @Test void recordViewReleasesSqlConnectionBeforeEveryRedisCall() throws Exception {
        TransactionTemplate tx=new TransactionTemplate(transactions);
        AppUser author=tx.execute(status->users.saveAndFlush(new AppUser("view"+UUID.randomUUID().toString().replace("-",""),"unused-hash")));
        Long id=tx.execute(status->{
            Content content=new Content(author);
            content.update(new ApiModels.ContentRequest(Content.Type.ARTICLE,"View fixture","Body",null,null,null,null));
            return contents.saveAndFlush(content).getId();
        });
        HikariDataSource pool=dataSource.unwrap(HikariDataSource.class);
        doAnswer(invocation->{assertNoSqlConnection(pool);return null;}).when(analytics).recordView(id,"test-fingerprint");
        doAnswer(invocation->{assertNoSqlConnection(pool);return null;}).when(analytics).recordView(id);
        when(analytics.views(id)).thenAnswer(invocation->{assertNoSqlConnection(pool);return 1L;});
        try {
            assertThat(service.recordView(id,"test-fingerprint").views()).isEqualTo(1);
            assertThat(service.recordView(id).views()).isEqualTo(1);
            verify(analytics).recordView(id,"test-fingerprint");
            verify(analytics).recordView(id);
        } finally {
            tx.executeWithoutResult(status->{contents.deleteById(id);contents.flush();users.deleteById(author.getId());});
        }
    }
    private static void assertNoSqlConnection(HikariDataSource pool){
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    }
}
