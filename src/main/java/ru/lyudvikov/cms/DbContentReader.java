package ru.lyudvikov.cms;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** A separate proxy ensures that the existence-read transaction ends before calling Redis. */
@Service
public class DbContentReader {
    private final ContentRepository contents;
    public DbContentReader(ContentRepository contents) { this.contents = contents; }
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public void ensureExists(long id) {
        if (!contents.existsById(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found");
    }
}
