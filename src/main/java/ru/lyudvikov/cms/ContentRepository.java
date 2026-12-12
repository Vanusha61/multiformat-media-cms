package ru.lyudvikov.cms;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.Optional;

public interface ContentRepository extends JpaRepository<Content,Long> {
    Page<Content> findByType(Content.Type type, Pageable pageable);
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select c from Content c where c.id = :id")
    Optional<Content> findForView(@Param("id") long id);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Content c where c.id = :id")
    Optional<Content> findForDelete(@Param("id") long id);
}
