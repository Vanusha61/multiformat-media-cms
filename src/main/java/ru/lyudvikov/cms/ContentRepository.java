package ru.lyudvikov.cms;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.Collection;
import java.util.List;

public interface ContentRepository extends JpaRepository<Content,Long> {
    @Query(value="select c.id from Content c where (:type is null or c.type = :type)",
           countQuery="select count(c) from Content c where (:type is null or c.type = :type)")
    Page<Long> findPageIds(@Param("type") Content.Type type, Pageable pageable);
    // Pagination belongs to the scalar ID query, never to a collection fetch join.
    @Query("select distinct c from Content c join fetch c.author left join fetch c.episodes where c.id in :ids")
    List<Content> findPageContents(@Param("ids") Collection<Long> ids);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Content c where c.id = :id")
    Optional<Content> findForDelete(@Param("id") long id);
}
